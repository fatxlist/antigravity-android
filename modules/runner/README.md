# Модуль запуска и управления рантаймом (`modules/runner`)

> **Архитектурный аудит и руководство по жизненному циклу рантайма Antigravity Standalone Core на платформе Android**

---

## 1. Архитектура и назначение файлов

Модуль `modules/runner` является оркестратором сборки, подготовки, запуска, контроля работоспособности и корректной остановки standalone-рантайма Antigravity v2 на устройствах Android (архитектура ARM64 / `aarch64`).

```
modules/runner/
├── prepare_runtime.py   # Сборщик и валидатор целостности рантайма
├── start_core.sh        # Скрипт фонового запуска ядра с интеграцией I/O шины
├── probe_server.py      # Монитор готовности сервера (liveness/readiness probe)
├── stop_core.sh         # Скрипт graceful-остановки и очистки ресурсов
├── test_e2e.sh          # Сквозной интеграционный E2E-тест всего цикла
└── README.md            # Спецификация жизненного цикла и результаты аудита
```

### Состав компонентов

| Файл | Язык | Назначение | Ключевые зависимости |
|---|---|---|---|
| `prepare_runtime.py` | Python 3 | Распаковка pristine ядра, применение патчей, компоновка `standalone_runtime/`, сверка `manifest.json` | `modules/core`, `modules/patches` |
| `start_core.sh` | Bash | Настройка glibc-загрузчика, Bionic-библиотек и запуск ядра | `libloader.so`, `liblse_compat.so` |
| `probe_server.py` | Python 3 | Опрос локального TCP/HTTP порта до подтверждения готовности или таймаута | `urllib.request`, `os.kill` |
| `stop_core.sh` | Bash | Остановка серверного процесса: чтение PID, отправка `SIGTERM`, ожидание, эскалация до `SIGKILL` | Linux `/proc`, `kill` |
| `test_e2e.sh` | Bash | Автоматический прогон полного цикла: сборка -> запуск -> probe -> проверка логов -> остановка | Все утилиты runner |

---

## 2. Жизненный цикл рантайма (Runtime Lifecycle)

Жизненный цикл процесса Antigravity Core состоит из 6 последовательных фаз:

```mermaid
stateDiagram-v2
    [*] --> PREPARATION: prepare_runtime.py

    state PREPARATION {
        CheckCache: Проверка кэша пропатченного ядра
        ExtractPristine: Распаковка pristine архива
        ApplyPatches: Применение пайплайна modules/patches
        AssembleAssets: Компоновка bin, lib, certs, seed
        VerifyManifest: Криптографическая сверка manifest.json
        
        CheckCache --> AssembleAssets: Cache Hit (SHA-256 совпал)
        CheckCache --> ExtractPristine: Cache Miss
        ExtractPristine --> ApplyPatches
        ApplyPatches --> AssembleAssets
        AssembleAssets --> VerifyManifest
    }

    PREPARATION --> PREFLIGHT: Рантайм собран и валидирован

    state PREFLIGHT {
        CheckStorage: Проверка приватной ФС (не noexec)
        CheckPort: Проверка доступности TCP-порта
        ConfigureEnv: Экспорт LD_LIBRARY_PATH, PATH, SSL_CERT_FILE
    }

    PREFLIGHT --> SPAWNING: start_core.sh

    state SPAWNING {
        ExecLoader: Запуск glibc libloader.so
        PipeSplitter: Подключение stdout/stderr к stream_splitter.py
        WritePID: Фиксация PID в standalone.pid
    }

    SPAWNING --> PROBING: probe_server.py

    state PROBING {
        CheckProcAlive: Проверка жизнеспособности PID в /proc
        PollTCP: Опрос 127.0.0.1:PORT
        ReadyOK: Получен ответ (HTTP 200/400)
        ReadyFail: Превышен таймаут или ранний краш
    }

    PROBING --> RUNNING: Сервер готов к запросам
    PROBING --> TEARDOWN: Ошибка запуска (Fail-fast)

    state RUNNING {
        StreamInterception: Фильтрация событий I/O шины
        ServeLSP: Обработка gRPC / LSP запросов
    }

    RUNNING --> TEARDOWN: stop_core.sh / Сигнал завершения

    state TEARDOWN {
        VerifyOwner: Проверка принадлежности PID ядру
        SendSIGTERM: kill -15 $PID (Graceful drain)
        WaitDrain: Цикл ожидания завершения (до 5-10 сек)
        SendSIGKILL: kill -9 $PID (принудительно при зависании)
        FreePort: Проверка освобождения TCP-сокета
        CleanupFiles: Удаление standalone.pid
    }

    TEARDOWN --> [*]: Остановка завершена
```

### Детальное описание фаз:

1. **Фаза сборки (Preparation):**
   - Выполняется скриптом `prepare_runtime.py`.
   - Проверяется кэш пропатченного бинарника (`language_server_patched_ed342837`, префикс `TARGET_SHA[:8]`). Если кэш отсутствует или не проходит проверку SHA-256, из `modules/core/pristine/language_server.tar.gz` извлекается оригинальное ядро и пропускается через `modules/patches/pipeline.py`.
   - В целевой каталог (`standalone_runtime`) компонуются каталоги: `bin/` (с `liblanguage_server.so`, `libloader.so` и browser-шимами), `lib/` (glibc-библиотеки), `certs/` (`ca-certificates.crt`), `seed/` (шаблоны конфигураций).
   - Проверяется криптографический манифест `manifest.json` по алгоритму SHA-256.

2. **Фаза предстартовой подготовки (Pre-flight):**
   - Проверяется файловая система: каталог запуска должен быть доступен для выполнения (`noexec` недопустим).
   - Проверяется отсутствие конфликтов портов: целевой порт (по умолчанию `45159`) должен быть свободен.

3. **Фаза запуска и изоляции (Spawning):**
   - Выполняется скриптом `start_core.sh`.
   - Поскольку Android использует Bionic libc (`/system/bin/linker64`), а бинарник ядра скомпилирован под стандартный glibc Linux (`aarch64-linux-gnu`), ядро запускается через динамический загрузчик `libloader.so` (`ld-linux-aarch64.so.1`):
     ```bash
     "$LOADER" --library-path "$RT/lib" [--preload "$LSE_COMPAT"] "$CORE" [аргументы...]
     ```
   - Потоки `stdout` и `stderr` направляются через конвейер в перехватчик `stream_splitter.py`, который фильтрует логи и транслирует события в шину `EventBroker`.
   - В файл `standalone.pid` записывается PID процесса.

4. **Фаза проверки готовности (Probing):**
   - Скрипт `probe_server.py` периодически опрашивает сокет сервера на порту `45159`.
   - Ядро слушает TLS на порту `--https_server_port 45159`. При подключении по HTTP сервер возвращает `400 Bad Request`, что сигнализирует о том, что сокет активен и стек готов принимать запросы.

5. **Фаза активной работы (Running):**
   - Сервер обслуживает запросы Language Server Protocol и gRPC.
   - События (открытие URL, изменение задач, алерты об ошибках) обрабатываются шиной I/O.

6. **Фаза остановки (Teardown):**
   - Выполняется скриптом `stop_core.sh`.
   - Извлекается PID из `standalone.pid`.
   - Процессу отправляется сигнал `SIGTERM` (`kill -15`) для штатного завершения фоновых потоков, коммита транзакций SQLite и сброса буферов.
   - Скрипт ожидает завершения процесса. Если процесс не завершился в течение таймаута, отправляется `SIGKILL` (`kill -9`).
   - Удаляется PID-файл.

---

## 3. Специфика и ограничения Android

1. **Монтирование `noexec` на общем хранилище:**
   - Внешняя память (`/storage/emulated/0`, `/sdcard`) смонтирована с флагом `noexec`. Попытка запустить бинарник или загрузчик из `/storage/emulated/0` возвращает ошибку ядра `EACCES (Permission denied)`.
   - **Требование:** Рантайм обязан размещаться строго во внутреннем каталоге приложения (`/data/user/0/$APP_ID/files/...`).
2. **Сосуществование Glibc и Bionic:**
   - Системный интерпретатор Python 3 и bash используют библиотеки Bionic (`$PREFIX/lib`).
   - Ядро использует библиотеки glibc из `$RT/lib`.
   - `start_core.sh` изолирует переменные окружения, передавая пути библиотек glibc через аргумент `--library-path` загрузчика, предотвращая поломку хостовых бинарников.
3. **Эмуляция атомиков ARMv8.1-A LSE:**
   - На ядрах без аппаратной поддержки LSE используется перехватчик `liblse_compat.so`, устанавливающий ядровый обработчик сигнала `SIGILL` (4).
4. **Управление жизненным циклом и LowMemoryKiller (LMK):**
   - Процессы в Android могут быть принудительно вытеснены ядром при нехватке памяти. Запуск в составе Foreground Service с Partial WakeLock минимизирует этот риск.

---

## 4. Результаты аудита и статус устранения дефектов (Заход 2)

В ходе системного аудита и рефакторинга подсистемы `modules/runner` все выявленные дефекты были полностью устранены:

### Проблема 1: Подмена PID в конвейере subshell (Устранено)
- **Файл:** `start_core.sh`
- **Было:** `( CMD | python3 ... ) &; SERVER_PID=$!` сохранял PID оболочки subshell вместо бинарника ядра.
- **Реализовано:** Запуск через именованный канал FIFO (`core_stream.fifo`) и активация управления заданиями `set -m`.
  1. Фоновый перехватчик `stream_splitter.py` читает из FIFO и пишет в `core_output.log` (`SPLITTER_PID`).
  2. Ядро запускается напрямую с выводом в FIFO (`CORE_PID`), без промежуточных subshell.
  3. Фиксируются реальный PID ядра, PID перехватчика и PGID группы процессов в файлах `standalone.pid`, `standalone.splitter_pid`, `standalone.pgid` и JSON-метаданных `standalone.json`.

### Проблема 2: Жесткий `sleep 1` перед `kill -9` (Устранено)
- **Файл:** `stop_core.sh`
- **Было:** Фиксированная пауза `sleep 1` с последующим жестким `kill -9`.
- **Реализовано:** Заменено на циклический опрос `kill -0 "$PID"` каждые 0.1 с с таймаутом до 5.0 с (до 50 итераций).
  - Если ядро завершилось штатно за доли секунды, остановка происходит мгновенно без лишнего ожидания.
  - Только при зависании процесса свыше 5 секунд отправляется эскалационный сигнал `SIGKILL` (`kill -9`).

### Проблема 3: Опасность повторного использования PID (PID Recycling Hazard) (Устранено)
- **Файл:** `stop_core.sh`
- **Было:** Слепой вызов `kill -0 "$PID"` без валидации владельца.
- **Реализовано:** Перед отправкой любых сигналов проверяется содержимое `/proc/$PID/cmdline`. Сигналы отправляются исключительно в том случае, если сигнатура процесса действительно содержит `language_server`. При несовпадении выводится предупреждение, а чужой процесс не затрагивается.

### Проблема 4: Отсутствие pre-flight проверки занятости порта (Устранено)
- **Файл:** `start_core.sh`
- **Было:** Попытка привязки к уже занятому порту приводила к скрытой ошибке и маскировке состояния.
- **Реализовано:** 
  1. Встроена проверка доступности порта через сокетное соединение `/dev/tcp/127.0.0.1/$PORT`.
  2. Добавлена строгая защита служебных портов: порты 45157 и 45158 зарезервированы за основным рантаймом Antigravity IDE, запуск standalone-ядра на них блокируется с ошибкой.
  3. При обнаружении занятости порта 45159 скрипт сначала пытается корректно остановить предыдущий экземпляр через `stop_core.sh`, а затем сканирует `/proc` на наличие процессов-зомби standalone ядра (`antigravity-app-standalone` + `language_server` + `$PORT`) и завершает их.
  4. Если порт не освобождается в течение 2 секунд, запуск прерывается с информативной ошибкой.

### Проблема 5: Валидация кэша в `prepare_runtime.py` (Устранено)
- **Файл:** `prepare_runtime.py`
- **Было:** `TARGET_SHA` не проверялся, любой поврежденный файл с подходящим именем слепо копировался.
- **Реализовано:** Добавлена поблочная проверка SHA-256 кэшированного бинарника ядра (`ed342837...`, `prepare_runtime.py:TARGET_SHA`). При несовпадении хэша кэш признается невалидным, и ядро заново распаковывается и патчится.

### Проблема 6: Зависание `probe_server.py` при раннем краше сервера (Устранено)
- **Файл:** `probe_server.py`
- **Было:** 40-секундное блокирующее ожидание HTTP ответа, даже если процесс ядра упал на первой секунде.
- **Реализовано:** Реализован fail-fast механизм: в каждой итерации опроса проверяется жизнеспособность процесса через `os.kill(target_pid, 0)`. При раннем падении ядра `probe_server.py` мгновенно прерывает работу с кодом возврата 1 и выводом ошибки.

### Проблема 7: Отсутствие обработчика аварийного завершения в `test_e2e.sh` (Устранено)
- **Файл:** `test_e2e.sh`
- **Было:** При ошибке на любом шаге процесс сервера зависал в системе.
- **Реализовано:** Установлен обработчик `trap 'bash "$SCRIPT_DIR/stop_core.sh" "$RT"' EXIT INT TERM` с разоружением после успешного шага остановки.

### Проблема 8: Динамическое определение APP_ID (Устранено)
- **Файлы:** `start_core.sh`, `stop_core.sh`, `test_e2e.sh`
- **Реализовано:** Значение `APP_ID` (`com.agy` vs `com.agy.dev`) определяется динамически по переменной `AGY_APPLICATION_ID`, регулярному выражению из `$HOME` (`/data/user/0/<app_id>`), либо проверке существования директорий приложения.

---

## 5. Архитектурная модель супервизора

Текущая реализация `modules/runner` использует надежную модель с координацией через FIFO и процессные группы:

```
[start_core.sh]
       │
       ├──> set -m (активация job control и PGID)
       │       │
       │       ├──> stream_splitter.py (Python) <──stdin── FIFO (/data/user/0/.../core_stream.fifo)
       │       │       └──> core_output.log (с фильтрацией и шиной EventBroker)
       │       │
       │       └──> language_server (Glibc via libloader.so) ──stdout/err──> FIFO
       │               └──> Real PID записан в standalone.pid
       │               └──> PGID записан в standalone.pgid
       │
       └──> probe_server.py (Fail-Fast мониторинг порта 45159 и os.kill(pid, 0))
       │
       └──> stop_core.sh (Проверка cmdline, kill -15 -$PGID, polling 0.1s..5s, fallback kill -9)
```

### Ключевые гарантии стабильности:
1. **Групповые сигналы (`-$PGID`):** Остановка гарантированно охватывает ядро, перехватчик потоков и любые дочерние воркеры / sidecars.
2. **Мгновенный Fail-Fast:** `probe_server.py` не ожидает таймаута при краше ядра.
3. **Безопасность системных процессов Android:** Защита от PID recycling предотвращает случайное завершение системных служб.
4. **Бесконфликтный запуск:** Pre-flight валидация освобождает порт 45159 от зомби-процессов перед стартом.

---

## 6. Команды тестирования и валидации

```bash
# 1. Запуск сквозного E2E-теста рантайма:
bash modules/runner/test_e2e.sh

# 2. Запуск генерального теста всех модулей Antigravity v2:
bash test_all_modules.sh

# 3. Ручной изолированный запуск компонентов:
# Подготовка рантайма:
python3 modules/runner/prepare_runtime.py /data/user/0/com.agy.dev/files/standalone_runtime

# Запуск ядра на выбранном порту:
bash modules/runner/start_core.sh /data/user/0/com.agy.dev/files/standalone_runtime 45159

# Проверка доступности (с таймаутом 10 сек):
python3 modules/runner/probe_server.py 45159 10

# Корректная остановка:
bash modules/runner/stop_core.sh /data/user/0/com.agy.dev/files/standalone_runtime
```

---

## Interface
- `[prepare_runtime.py:TARGET_SHA]`: Expected SHA-256 hex digest (`"ed34283741793bdda9c47ca5d54ee31804ead7c648f2f71a1f799b02ceb1c272"`) used to validate the cached patched core binary.
- `[prepare_runtime.py:DEFAULT_DEST]`: Default standalone runtime destination path (`"/data/user/0/com.agy/files/standalone_runtime"`), plus `[prepare_runtime.py:RUNNER_DIR]` and `[prepare_runtime.py:MODULES_DIR]`.
- `[prepare_runtime.py:prepare]`: `prepare(dest_runtime_dir: str = DEFAULT_DEST) -> bool` — extracts/patches (or reuses SHA-256-verified cached) core binary, assembles runtime assets into `dest_runtime_dir`, and verifies `manifest.json`.
- `[prepare_runtime.py:main]`: CLI entry point accepting an optional non-`-`-prefixed destination path argument and optional `[prepare_runtime.py:AGY_CACHE_DIR]` environment variable.
- `[probe_server.py:resolve_target_pid]`: `resolve_target_pid(pid_arg: Optional[Union[str, int]] = None) -> Optional[int]` — resolves target PID from argument (int, digit string, or PID file path), env vars (`[probe_server.py:STANDALONE_PID]`, `[probe_server.py:AGY_PID]`), or candidate `standalone.pid` files (`[probe_server.py:RT]`, `[probe_server.py:HOME]`).
- `[probe_server.py:is_process_alive]`: `is_process_alive(pid: int) -> bool` — checks process liveness via `os.kill(pid, 0)`.
- `[probe_server.py:probe]`: `probe(port: int = 45159, timeout_sec: int = 20, pid: Optional[Union[str, int]] = None) -> bool` — polls `http://127.0.0.1:<port>` with fail-fast PID monitoring.
- `[probe_server.py:main]`: CLI entry point accepting positional args `[port=45159] [timeout=20] [pid=None]`.
- `[start_core.sh:RT]`: CLI entry script accepting positional args `$1` (`[start_core.sh:RT]`, default `$HOME/standalone_runtime`) and `$2` (`[start_core.sh:PORT]`, default `45159`), consuming `[start_core.sh:AGY_APPLICATION_ID]`, `[start_core.sh:HOME]`, `[start_core.sh:TMPDIR]`, and `[start_core.sh:PREFIX]`, defining helper `[start_core.sh:is_port_in_use]`, and launching `[start_core.sh:CMD]` (`[start_core.sh:LOADER]` with `[start_core.sh:--library-path]`, optional `[start_core.sh:--preload]` `[start_core.sh:LSE_COMPAT]`, and `[start_core.sh:CORE]` with `[start_core.sh:--standalone]`, `[start_core.sh:--override_ide_name]`, `[start_core.sh:--subclient_type]`, `[start_core.sh:--override_ide_version]`, `[start_core.sh:--override_user_agent_name]`, `[start_core.sh:--https_server_port]`, `[start_core.sh:--csrf_token]` `[start_core.sh:CSRF_TOKEN]`, `[start_core.sh:--app_data_dir]`, `[start_core.sh:--enable_sidecars]`).
- `[stop_core.sh:RT]`: CLI entry script accepting positional arg `$1` (`[stop_core.sh:RT]`, default `/data/user/0/$APP_ID/files/standalone_runtime`), consuming `[stop_core.sh:AGY_APPLICATION_ID]` and `[stop_core.sh:HOME]`, and defining `[stop_core.sh:cleanup_stale_files]`.

## Invariants
- `[prepare_runtime.py:prepare]`: Reuses `<cache_dir>/language_server_patched_<TARGET_SHA[:8]>` only when its full SHA-256 matches `[prepare_runtime.py:TARGET_SHA]`; otherwise extracts `modules/core/pristine/language_server.tar.gz` and runs `pipeline.run_pipeline(staged_bin, dry_run=False, verify=False, allow_missing=False)`.
- `[prepare_runtime.py:prepare]`: Enforces patch pipeline success and byte-for-byte `manifest.json` verification via `assert`, and always removes the temporary `agy_staging_*` directory in a `finally` block.
- `[probe_server.py:resolve_target_pid]`: Follows strict PID precedence: `pid_arg` -> `STANDALONE_PID` -> `AGY_PID` -> `$RT/standalone.pid` -> `$HOME/standalone_runtime/standalone.pid` -> `/data/user/0/com.agy.dev/files/standalone_runtime/standalone.pid` -> `/data/user/0/com.agy/files/standalone_runtime/standalone.pid` -> `standalone.pid`.
- `[probe_server.py:probe]`: Polls only `http://127.0.0.1:<port>` (`User-Agent: AntigravityProbe/1.0`, `1.5s` request timeout, `0.2s` retry sleep), treats any HTTP response including `urllib.error.HTTPError` as ready (`True`), and aborts immediately (`False`) if `[probe_server.py:is_process_alive]` returns `False` (`PermissionError` counts as alive; `ProcessLookupError`/`OSError` as dead).
- `[start_core.sh:PORT]`: Runs under `set -euo pipefail`, rejects reserved primary ports `45157` and `45158` (exit `1`), requires both `[start_core.sh:LOADER]` and `[start_core.sh:CORE]` to exist, and requires an occupied target port to clear within `2.0s` (`20 x 0.1s`, `[start_core.sh:PORT_FREED]`) or aborts (exit `1`).
- `[start_core.sh:APP_ID]`: Resolves `APP_ID` in order `AGY_APPLICATION_ID` -> `/data/user/0/([^/]+)` regex on `HOME` -> `com.agy.dev` (if directory exists) -> `com.agy` (identical logic in `[stop_core.sh:APP_ID]`).
- `[start_core.sh:orphan_pid]`: Orphan cleanup over `/proc/[0-9]*/cmdline` strictly requires all three substrings `"language_server"`, `"antigravity-app-standalone"`, and `"$PORT"` to avoid affecting the primary IDE server.
- `[start_core.sh:LD_PRELOAD]`: Unsets host `LD_PRELOAD` before launch and enables job control (`set -m`) so the core process runs in its own process group (`[start_core.sh:CORE_PGID]`).
- `[stop_core.sh:IS_LANGUAGE_SERVER]`: Runs under `set -euo pipefail` and checks `/proc/$PID/cmdline` contains `"language_server"` before sending signals; on mismatch, aborts without killing (exit `0`) and removes stale PID/FIFO/metadata files to prevent PID recycling hazards.
- `[stop_core.sh:TERMINATED]`: Sends `SIGTERM` to `-$PGID` (only if `PGID` is non-empty and `> 1`, falling back to field 5 of `/proc/$PID/stat`), `$PID`, and `$SPLITTER_PID`, polls `kill -0` every `0.1s` up to `5.0s` (50 iterations), escalates to `SIGKILL` and polls up to `1.0s` (10 iterations), and exits `1` only if `$PID` survives `SIGKILL`.

## Side Effects
- `[prepare_runtime.py:sys.path]`: Prepends `modules/core/unpack`, `modules/core/bundle`, `modules/core/manifest`, and `modules/patches` to `sys.path` at import time.
- `[prepare_runtime.py:prepare]`: Creates cache and staging directories, extracts and patches the binary, writes the cached binary into `cache_dir`, recursively deletes any existing `dest_runtime_dir` (`shutil.rmtree`), writes assembled runtime assets to `dest_runtime_dir`, deletes the staging directory, and prints to `stdout` (`[prepare_runtime.py:main]` calls `sys.exit`).
- `[probe_server.py:probe]`: Reads candidate PID files (`[probe_server.py:resolve_target_pid]`), probes process liveness via `os.kill(pid, 0)` (`[probe_server.py:is_process_alive]`), sends loopback HTTP GET requests to `127.0.0.1:<port>`, writes to `stdout`/`stderr`, and exits via `sys.exit` in `[probe_server.py:main]`.
- `[start_core.sh:PORT]`: When the target port is occupied, invokes `bash "$RUNNER_DIR/stop_core.sh" "$RT"` (if `[start_core.sh:PID_FILE]` exists) and sends `SIGTERM`/`SIGKILL` to matching orphaned processes (`[start_core.sh:orphan_pid]`).
- `[start_core.sh:HOME]`: Exports `HOME`, `TMPDIR`, `SSL_CERT_FILE`, `PATH`, `SHELL`, `LANG`, `LC_ALL`, `GODEBUG`, `ANTIGRAVITY_VSCODE_HOST`, `BROWSER`, and `LD_LIBRARY_PATH`, and unsets `[start_core.sh:LD_PRELOAD]`.
- `[start_core.sh:FIFO_FILE]`: Recreates named FIFO `$RT/core_stream.fifo`, spawns background `python3 -u $MODULES_DIR/io/interceptors/stream_splitter.py` (`[start_core.sh:SPLITTER_PID]`) writing `[start_core.sh:LOG_FILE]` (`$RT/core_output.log`), spawns background core server (`[start_core.sh:CORE_PID]`), and writes `[start_core.sh:PID_FILE]` (`standalone.pid`), `[start_core.sh:SPLITTER_PID_FILE]` (`standalone.splitter_pid`), `[start_core.sh:PGID_FILE]` (`standalone.pgid`), and `[start_core.sh:META_FILE]` (`standalone.json`).
- `[stop_core.sh:PID]`: Sends `SIGTERM` and (on timeout) `SIGKILL` to `$PID`, process group `-$PGID` (`[stop_core.sh:PGID]`), and `[stop_core.sh:SPLITTER_PID]`.
- `[stop_core.sh:cleanup_stale_files]`: Deletes `$RT/standalone.pid`, `$RT/standalone.splitter_pid`, `$RT/standalone.pgid`, `$RT/standalone.json`, and `$RT/core_stream.fifo` (preserving `core_output.log`) and writes status/warnings to `stdout`/`stderr`.

## Verification
- Run: `bash modules/runner/test_e2e.sh`

### Проверка TLS после обновления ядра

Для ядра 2.43.1 оставлен веб-интерфейс 2.41.0. В комплектном интерфейсе 2.43.1 пока не совпадают сигнатуры Android-патчей настроек, переключения аккаунтов и Desktop Mode.

На Linux с JDK и QEMU можно проверить два запуска пропатченного ARM64-ядра. Укажите в `PATCHED_CORE` абсолютный путь к исполняемому файлу после применения патчей. Выполните из корня проекта в Bash со свободным портом 45159.

```bash
work=$(mktemp -d)
cp -r modules/core/glibc "$work/lib"
chmod +x "$work/lib/ld-linux-aarch64.so.1"
javac -d "$work" app/src/main/java/com/agy/{core/CoreTlsPin,util/ProcessUtils,util/StreamDrain}.java modules/runner/CoreTlsSmoke.java
HOME="$work" timeout 210 java -cp "$work" com.agy.core.CoreTlsSmoke \
  qemu-aarch64 "$work/lib/ld-linux-aarch64.so.1" --library-path "$work/lib" \
  "${PATCHED_CORE:?}" --standalone --disable_telemetry --override_ide_name antigravity \
  --subclient_type hub --override_ide_version 2.43.1 --override_user_agent_name antigravity \
  --https_server_port 45159 --csrf_token test-token --app_data_dir antigravity-app-standalone \
  --web_bundle_path "$PWD/web"
```

Тест ждёт сообщения дочернего процесса об открытии HTTPS-порта и проверяет соединение с закреплённым сертификатом. После перезапуска соединение с отпечатком предыдущего запуска должно завершиться ошибкой TLS.
