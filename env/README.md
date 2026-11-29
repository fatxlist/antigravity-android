# Архитектура и Аудит Окружения Antigravity (env/)

> [!NOTE]
> Данный документ является официальной технической спецификацией и отчетом по аудиту корневого пространства `env/` в Antigravity (AGY v2).
> Он описывает состав rootfs, принципы работы пакетного менеджера `pkg`, систему динамического переписывания путей Android/Termux, механизмы совместимости ARMv8.1-A+ (LSE), а также выявленные костыли, узкие места и рекомендации по оптимизации.

---

## 1. Состав и Структура Rootfs (`env/`)

Окружение `env/` представляет собой легковесную, самодостаточную среду userspace Bionic на базе ARM64 (`aarch64`), предназначенную для работы внутри песочницы приложения Android без необходимости прав суперпользователя (`root`) или эмуляторов с перехватом системных вызовов (`proot` / `ptrace`).

### Карта каталогов

```
env/
├── README.md               # Данная техническая документация и отчет по аудиту
├── README                  # Базовое описание старого формата
├── build.sh                # Главный скрипт сборки и упаковки ассетов в dist/env
├── bootstrap/              # Базовый архив rootfs и утилиты модификации
│   ├── bootstrap-aarch64.zip # Исходный бинарный zip-архив Termux bootstrap
│   ├── bootstrap.tar.gz      # Оптимизированный tar.gz (генерируется build.sh bootstrap)
│   └── patch-prefix.py       # (Legacy) Скрипт бинарного патчинга ELF для dpkg
├── packages/               # Дополнительные пакеты, вшиваемые в bootstrap
│   └── git.deb             # Предварительно подготовленный пакет Git для автономности
├── seed-packages.txt       # Список предзагружаемых пакетов при первом запуске (`nodejs-lts`)
├── overlay/                # Наложение файлов поверх $PREFIX (etc, bin, lib)
│   ├── bin/                # Системные скрипты и утилиты AGY
│   │   ├── agy-daemon      # Фоновый автономный диспетчер задач и планировщик (ConnectRPC + shell + Doze alarm sync)
│   │   ├── agy-fix-paths   # Утилита динамической нормализации шебангов и путей
│   │   ├── agy-git-credential # Git credential helper поверх plugin-secrets.json
│   │   ├── agy-mcp-android # Нативный stdio MCP-сервер (SystemGateway, браузер, Shizuku, daemon)
│   │   ├── agy-mcp-browser # Chrome DevTools-совместимый stdio MCP-сервер поверх Android WebView
│   │   ├── agy-notify      # Утилита управления системными уведомлениями Android
│   │   ├── agy-plugin-env  # Резолвер плагинных CLI-токенов (GH_TOKEN/GITHUB_TOKEN, AGY_ACCOUNT)
│   │   ├── agy-upgrade     # Менеджер безопасного обновления, бэкапа и миграций
│   │   ├── rish            # Клиент Shizuku для привилегированного шелла (uid=2000)
│   │   └── cs              # Заглушка для language server
│   ├── etc/                # Системная конфигурация
│   │   ├── antigravity/    # AGENTS.md и встроенные скиллы (skills/android-{device,browser,daemon})
│   │   ├── pkg/repo.conf   # Конфигурация репозиториев pkg (зеркала Termux)
│   │   ├── profile.d/      # Скрипты инициализации оболочки (00-env.sh, 05-plugin-env.sh)
│   │   ├── tls/            # Сертификаты cert.pem и конфигурация openssl.cnf
│   │   ├── hosts           # Базовая таблица разрешения имен localhost
│   │   ├── motd            # Приветственное сообщение терминала
│   │   ├── profile         # Корневой профиль bash-сессии
│   │   └── resolv.conf     # Публичные DNS-серверы (1.1.1.1, 8.8.8.8)
│   └── lib/                # Системные разделяемые библиотеки
│       ├── libtermux-exec.so # Библиотека перехвата execve для трансляции путей
│       └── daemon/         # Модули Python для реализации agy-daemon
├── pkg/                    # Автономный пакетный менеджер pkg (Bash + AWK)
│   ├── pkg                 # Исполняемый интерфейс командной строки (CLI)
│   └── lib/                # Модульная библиотека функций pkg
│       ├── util.sh         # Утилиты, переменные окружения, rewrite_prefix
│       ├── deb.sh          # Парсинг ar/.deb архивов и распаковка без ar
│       ├── db.sh           # Локальная база установленных пакетов (.meta, .files)
│       ├── fetch.sh        # Загрузка по HTTP(S) с проверкой sha256 и прогрессом
│       ├── index.sh        # Работа с индексами Packages и генерация TSV
│       ├── index.awk       # AWK-парсер debian stanzas в формат TSV
│       ├── resolver.sh     # Рекурсивный граф зависимостей и валидация циклов
│       ├── version.sh      # Обертки сравнения версий Debian
│       └── vercmp.awk      # Реализация семантики dpkg vercmp на чистом AWK
├── liblse_compat/          # Модуль эмуляции инструкций ARMv8.1-A+ (LSE, SIMD)
│   ├── liblse_compat.c     # Исходный код перехвата SIGILL и софтверной эмуляции
│   ├── liblse_compat.so    # Скомпилированная разделяемая библиотека
│   └── build.sh            # Скрипт сборки liblse_compat.so
├── scripts/                # Инженерные скрипты сопровождения
│   ├── pack_bootstrap.py   # Конвертер zip -> tar.gz с очисткой doc/man и инъекцией extra-deb
│   ├── sanitize_stage.py   # Удаление __pycache__/.pyc/.pyo и нормализация CRLF -> LF
│   └── make_manifest.py    # Генератор/валидатор детерминированного manifest.json
├── dist/                   # Генерируется build.sh assets (или $ASSETS) для включения в APK
│   └── env/                # Зеркало assets/env (bootstrap, overlay, pkg, manifest.json)
└── tests/                  # Комплексный набор тестов
    ├── fixtures/           # Тестовые фикстуры (hello.deb, Packages)
    ├── selftest            # Автономное тестирование pkg (vercmp, db, resolver, deb)
    ├── invariant           # Проверка целостности ассетов и симлинков 1:1
    ├── e3                  # E2E-тест развертывания rootfs во временный каталог и запуска
    ├── test_executor.py    # Unit-тесты daemon executor (ConnectRPC, задачи)
    ├── test_mcp_android.py # Unit-тесты stdio MCP-сервера agy-mcp-android
    └── test_mcp_browser.py # Unit-тесты stdio MCP-сервера agy-mcp-browser

```

### Размещение в памяти и песочнице Android

При запуске приложения Android класс `com.agy.install.EnvInstaller` распаковывает ассеты в изолированное файловое пространство приложения:
- **`$HOME`**: `/data/user/<id>/<package_id>/files` (или `/data/data/<package_id>/files` на старых версиях Android).
- **`$PREFIX`**: `$HOME/usr` — корень Bionic rootfs.
- **`$PREFIX/bin`**: исполняемые файлы (`bash`, `sh`, `git`, `pkg`, `agy-daemon` и др.).
- **`$PREFIX/lib`**: разделяемые библиотеки Bionic (`libtermux-exec.so`).
- **`$PREFIX/etc`**: конфигурационные файлы, включая TLS-сертификаты (`etc/tls/cert.pem`).
- **`$PREFIX/libexec/pkg`**: системные модули менеджера `pkg`.
- **`$PREFIX/etc/profile.d/00-env.sh`**: автоматически обнаруживает установленный OpenJDK в `$PREFIX/lib/jvm/java-*-openjdk`, экспортирует `JAVA_HOME`, добавляет `$JAVA_HOME/bin` в `PATH` и очищает унаследованный `GODEBUG=netdns=go` (чтобы Bionic Go-утилиты `gh`, `go` и др. использовали нативный DNS-резолвер Android).
- **`$PREFIX/var/lib/pkg`**: база данных установленных пакетов (`installed/`), кэш `.deb` (`cache/`) и индексы (`index/`).

---

## 2. Логика и Архитектура Пакетного Менеджера `pkg`

Менеджер пакетов `pkg` спроектирован для полного устранения зависимости от тяжелых утилит `dpkg`, `apt`, `ar` и `python` на этапе работы в терминале. Он написан исключительно на POSIX-совместимом `Bash` и `AWK`.

### Поддерживаемые команды
| Команда | Описание |
| :--- | :--- |
| `pkg update` | Скачивание `Packages.gz` из зеркал Termux, распаковка в `repo.N.Packages` и компиляция в оптимизированный TSV-индекс `index.awk`. |
| `pkg install <pkg...>` | Разрешение графа зависимостей (DFS), загрузка `.deb`, валидация SHA256, извлечение, динамическое переписывание путей (`rewrite_prefix`), автоматический проброс бинарников OpenJDK (`java`, `javac`, `keytool` и др.) в `$PREFIX/bin`, регистрация в БД и генерация мостов `runtime/bin`. |
| `pkg upgrade` | Сравнение версий установленных пакетов с репозиторием (`deb_vercmp`), обновление устаревших пакетов. |
| `pkg remove <pkg...>` | Чтение `.files`, безопасное удаление файлов пакета и пустых родительских каталогов, удаление `.meta`. |
| `pkg list [regex]` | Вывод всех доступных пакетов из TSV-индексов с фильтрацией. |
| `pkg installed` | Список локально установленных пакетов и их версий. |
| `pkg info <pkg>` | Подробные метаданные пакета (размер, архитектура, зависимости, хэш, провайдеры). |
| `pkg search <query>` | Поиск пакетов по подстроке/регулярному выражению. |
| `pkg why <file>` | Определение пакета-владельца указанного файла через реверсивный поиск по `.files`. |
| `pkg clean` | Очистка загруженных архивов `.deb` в `$PKG_CACHE`. |
| `pkg selftest` | Встроенный оффлайн-тест целостности шелла, сертификатов и конфигурации репозиториев. |

### Механизм разрешения зависимостей (`resolver.sh`)
Разрешение зависимостей работает на базе топологической сортировки и поиска в глубину (DFS):
1. **Предотвращение циклов:** Поддерживаются каталоги состояний `$work/doing/<pkg>` и `$work/done/<pkg>`. Если алгоритм повторно заходит в вершину с меткой `doing`, фиксируется циклическая зависимость и операция безопасно прерывается без частичной установки.
2. **Виртуальные пакеты (`Provides`):** Если пакет не найден по имени, функция `index_provider` сканирует столбец `Provides` в индексах репозиториев.
3. **Ограничения версий:** Условия вида `(>= 1.0)`, `(<< 2.0)`, `(= 1.2)` парсятся и валидируются через AWK-реализацию `deb_vercmp`.

### Формат базы данных (`db.sh`)
Логика хранения предельно минималистична и устойчива к сбоям:
- `$PKG_DB/<package>.meta`: ключевые поля формата `key=value` (`name`, `version`, `arch`). Запись ведется через атомарный `mv` из временного файла `.tmp`.
- `$PKG_DB/<package>.files`: сортированный список относительных путей файлов, принадлежащих пакету.
- Синхронизация с dpkg (`db_sync_dpkg`): при наличии `$PREFIX/var/lib/dpkg/status` (из базового bootstrap) база `pkg` автоматически импортирует предустановленные пакеты без дублирования.

---

## 3. Динамическая Трансляция Путей Termux/Android

Поскольку пакеты Termux собираются с жестко зашитым путем `/data/data/com.termux/files/usr`, а приложение AGY работает в произвольном контексте (например, `/data/user/0/com.agy/files/usr` или `/data/user/10/com.agy.dev/files/usr`), применяется трехуровневая система адаптации:

### Уровни переписывания
```
┌─────────────────────────────────────────────────────────────┐
│ 1. Уровень установки (Install-Time / Java)                  │
│    TermuxShebangRewriter, TermuxPrefixRewriter,             │
│    TermuxSymlinkFixer в EnvInstaller.java                   │
│    -> Распаковка, нормализация путей и прав chmod           │
├─────────────────────────────────────────────────────────────┤
│ 2. Уровень среды исполнения (Runtime / LD_PRELOAD)         │
│    libtermux-exec.so перехватывает execve / execv           │
│    -> Перенаправляет вызовы /bin/sh и Termux-пути в $PREFIX │
├─────────────────────────────────────────────────────────────┤
│ 3. Уровень динамических пакетов (Post-Install / CLI)        │
│    - rewrite_prefix в pkg/lib/util.sh                       │
│    - agy-fix-paths для сторонних pip / npm скриптов         │
└─────────────────────────────────────────────────────────────┘
```

1. **`TermuxShebangRewriter` & `TermuxPrefixRewriter` (Java):** При установке или обновлении приложения сканируются каталоги `bin`, `libexec`, `etc`, `share`, `var`. Все текстовые вхождения регулярного выражения `/data/(?:data|user/[0-9]+)/[^/]+/files/usr` заменяются на активный `$PREFIX`.
2. **`TermuxSymlinkFixer` (Java):** Абсолютные символические ссылки, указывающие на несуществующий префикс `com.termux`, динамически пересоздаются с указанием на локальный `$PREFIX`.
3. **`libtermux-exec.so` (C / Bionic Hook):** Библиотека внедряется через `LD_PRELOAD` во все дочерние процессы шелла (через `00-env.sh`). Она перехватывает семейство функций `execve`, `execvp`, `fexecve`, подменяя вызовы `/bin/sh` и устаревшие пути Termux на исполняемые файлы активного `$PREFIX/bin`.
4. **`agy-fix-paths` & `pkg rewrite_prefix` (Bash):** При установке пакетов через `pkg` или установке глобальных CLI-утилит через `pip install` / `npm install -g`, скрипты содержат пути интерпретаторов. `agy-fix-paths` производит безопасное сканирование только текстовых файлов (пропуская бинарники и ELF) и атомарно заменяет пути на текущий `$PREFIX`.

---

## 4. Совместимость с ARMv8.1-A+ и Модуль `liblse_compat`

### Проблема LSE на мобильных процессорах
Современные бинарные файлы (включая Go-рантаймы, Node.js, компиляторы и утилиты Core) собираются под современную архитектуру `ARMv8.1-A+` с флагом аппаратных атомиков LSE (Large System Extensions).
Однако ряд популярных мобильных SoC (например, **Snapdragon 685** на ядрах Cortex-A53 / Redmi Note 12) аппаратно поддерживают только базовый набор инструкций **ARMv8.0-A**. При выполнении инструкций LSE на таких ядрах процессор генерирует исключение **`SIGILL` (Illegal Instruction, сигнал 4)**, приводя к падению приложения с ошибкой:
`FATAL ERROR: This binary was compiled with lse enabled`.

### Принцип работы `liblse_compat`
Библиотека `liblse_compat.so` решает эту проблему прозрачно на уровне ядра Linux без изменения бинарных файлов:
1. **Установка ядерного обработчика:** Конструктор с наивысшим приоритетом `__attribute__((constructor(101)))` вызывает системный вызов ядра `rt_sigaction(134)` напрямую через ассемблер (`svc #0`), минуя обертки libc. Это гарантирует установку обработчика до запуска других библиотек.
2. **Защита от перезаписи (`sigaction` hook):** `liblse_compat` экспортирует собственную функцию `sigaction`, перехватывающую попытки гостевых сред (например, рантайма Go или JVM) затереть обработчик `SIGILL`. Пользовательский обработчик сохраняется в `old_sigill_act` и вызывается только в том случае, если упавшая инструкция не принадлежит к эмулируемым.
3. **Софтверный декодер и эмулятор:**
   - **FEAT_LSE (ARMv8.1-A):** Эмулирует атомарные операции памяти: `LDADD`, `LDCLR`, `LDEOR`, `LDSET`, `SWP`, знаковые и беззнаковые максимумы/минимумы (`LDSMAX`, `LDSMIN`, `LDUMAX`, `LDUMIN`), а также атомарные Compare-and-Swap (`CAS`, `CASA`, `CASL`, `CASAL`, `CASP`, `CASPA`, `CASPL`, `CASPAL`) с использованием стандартных встроенных атомиков GCC/Clang (`__atomic_fetch_add`, `__atomic_compare_exchange_n`).
   - **FEAT_LRCPC / LRCPC2 (ARMv8.3-A / 8.4-A):** Эмулирует операции Load-Acquire RCpc: `LDAPR`, `LDAPRB`, `LDAPRH`, `LDAPUR`, `STLUR` с барьерами памяти `__atomic_thread_fence`.
   - **FEAT_DotProd (ARMv8.2-A / 8.4-A):** Эмулирует векторные и элементные инструкции скалярного произведения `SDOT`, `UDOT` для SIMD-регистров `V0`–`V31` (структура контекста `fpsimd_context`).
   - **FEAT_RDM (ARMv8.1-A):** Эмулирует векторные операции с округлением и удвоением `SQRDMLAH`, `SQRDMLSH`.
   - **FEAT_FCMA (ARMv8.3-A):** Эмулирует комплексное векторное сложение и умножение с накоплением `FCADD`, `FCMLA` (для типов `_Float16`, `float`, `double`).
4. **Смещение PC:** После успешной эмуляции программный счетчик смещается на 4 байта (`uc->uc_mcontext.pc += 4`), и управление немедленно возвращается в прерванный поток.

### Разделение миров: Bionic vs Glibc (Критический аспект)
В Antigravity сосуществуют две различные среды исполнения:
1. **Core Language Server / Core Daemon:** Работает под управлением **Glibc** в `runtime/`.
2. **Терминал, bash, утилиты pkg:** Работают под управлением **Android Bionic libc** в `$PREFIX/`.

> [!WARNING]
> Текущая сборка `env/liblse_compat/liblse_compat.so` скомпилирована против `libc.so.6` и `libdl.so.2` (GNU Glibc).
> По этой причине она **НЕ ДОЛЖНА** добавляться в глобальный `LD_PRELOAD` для Bionic-процессов терминала. Если Bionic linker (`linker64`) встречает библиотеку, требующую `libc.so.6`, запуск любого процесса (`/system/bin/sh`, `bash`, `ls`) немедленно аварийно завершается с ошибкой линковки:
> `CANNOT LINK EXECUTABLE: library "libc.so.6" not found`.
>
> Для Bionic-окружения код `00-env.sh` безопасно проверяет наличие `$PREFIX/lib/liblse_compat.so`, которого там нет. Библиотека `liblse_compat.so` загружается исключительно Glibc-загрузчиком через аргумент `--preload` в `RuntimeManager.java`.

---

## 5. Результаты Аудита: Выявленные Костыли, Оверхеды и Ошибки

В ходе глубокого анализа исходных кодов `env/` были зафиксированы следующие замечания:

### 1. Катастрофический оверхед в `pkg/lib/deb.sh` (I/O Bottleneck)
- **Проблема:** Парсинг формата `ar` в `ar_members` и `ar_member` реализован через цикл вызова внешнего процесса `dd` с размером блока `bs=1` и `count=60` для чтения заголовков каждого файла:
  ```bash
  hdr="$(dd if="$file" bs=1 skip="$off" count=60 2>/dev/null)"
  ```
  При распаковке пакета `install_one` функция `deb_member_name` вызывается многократно, заново сканируя весь deb-архив с диска через десятки форков `dd`.
- **Многократная распаковка:** В процессе одной установки пакета `data.tar` распаковывается/сканируется 4 раза:
  1) `deb_field` распаковывает `control.tar` дважды;
  2) `deb_validate_data` распаковывает `data.tar` для валидации путей;
  3) `deb_extract_data` распаковывает `data.tar` в файловую систему;
  4) `deb_files` распаковывает `data.tar` еще раз для получения списка файлов.
- **Оценка потерь:** На больших пакетах (от 10 МБ) это создает до 3–7 секунд лишнего времени ожидания и сотни вызовов `fork()/execve()`.

### 2. Захардкоженные пути в скриптах `overlay/bin/`
- **`env/overlay/bin/agy-notify` [ИСПРАВЛЕНО - Заход 1]:**
  Ранее содержал абсолютный путь разработчика `SRC_LOGO="/storage/emulated/0/Documents/antigravity_release/docs/assets/logo.png"`.
  Устранен локальный путь; добавлен поиск по `$AGY_LOGO` и стандартным путям ассетов (`$PREFIX/share/antigravity/logo.png`, `$PREFIX/share/pixmaps/antigravity.png`) с безопасным fallback на системную иконку Android при отсутствии файла.
- **`env/overlay/bin/agy-upgrade` [ИСПРАВЛЕНО - Заход 1]:**
  Исправлено вычисление пути `HOME`:
  Ранее ошибочно использовалось `export HOME="${HOME:-/data/user/0/$(basename "$(dirname "$PREFIX")")/files}"`, приводившее к пути вида `/data/user/0/files/files`.
  Исправлено на стандартное и корректное: `export HOME="${HOME:-$(dirname "$PREFIX")}"`.
- **Шебанги `com.agy` / `com.agy.dev`:**
  В файлах `env/pkg/pkg`, `env/overlay/bin/agy-fix-paths`, `env/overlay/bin/agy-notify`, `env/overlay/bin/agy-upgrade` первой строкой указан шебанг вида `#!/data/data/com.agy/files/usr/bin/bash`, `#!/data/user/0/com.agy/files/usr/bin/bash` или `#!/data/user/0/com.agy.dev/files/usr/bin/bash`.
  `TermuxShebangRewriter` перезаписывает их при установке APK.

### 3. Оверхед генерации мостов в `pkg/pkg` [ИСПРАВЛЕНО - Заход 1]
- **Проблема:** Ранее при установке каждого пакета скрипт `pkg` выполнял цикл `for bin_file in "$PREFIX/bin"/*; do` и пересканировал все бинарники в `$PREFIX/bin`.
- **Решение:** Цикл оптимизирован: теперь генерация мостов в `$PREFIX/../runtime/bin` запускается исключительно для бинарников из состава текущего устанавливаемого пакета (`$pkg_files` с префиксом `bin/`), без повторного сканирования `$PREFIX/bin/*`.

### 4. Разрыв цепочки сборки `liblse_compat` в `env/build.sh`
- Скрипт `env/build.sh` собирает `bootstrap.tar.gz` и копирует каталоги `pkg` и `overlay` в `dist/env`.
- При этом `liblse_compat` собирается отдельным скриптом `env/liblse_compat/build.sh`, но не включается в процесс `env/build.sh all` и не копируется в `dist/`.

### 5. Дублирование кода нормализации путей
Логика замены путей Termux на активный `$PREFIX` дублируется в 4 независимых местах:
1. `com.agy.install.TermuxPrefixRewriter` / `TermuxShebangRewriter` (Java);
2. `env/pkg/lib/util.sh` -> функция `rewrite_prefix` (Bash/sed);
3. `env/overlay/bin/agy-fix-paths` (Bash/sed);
4. `env/bootstrap/patch-prefix.py` (Python).

---

## 6. Рекомендации по Устранению и Оптимизации

1. **Оптимизация распаковщика `deb.sh`:**
   - Сохранять смещения ar-членов в один проход без многократных вызовов `dd`.
   - Объединить валидацию путей (`deb_validate_data`), извлечение данных (`deb_extract_data`) и генерацию списка файлов (`deb_files`) в **один единственный проход распаковки** `tar -x -v`, читая список распакованных файлов прямо из `stdout`/`stderr` tar. Это ускорит установку пакетов в 3–4 раза.
2. **Исправление путей:**
   - [x] Исправить вычисление `$HOME` в `env/overlay/bin/agy-upgrade` на `HOME="${HOME:-$(dirname "$PREFIX")}"` (выполнено в Заходе 1).
   - [x] Заменить жесткий путь к логотипу в `env/overlay/bin/agy-notify` на относительный путь через ассеты приложения или `$PREFIX/share/antigravity/logo.png` с fallback на системную иконку (выполнено в Заходе 1).
   - Использовать переносимый шебанг `#!/usr/bin/env bash` или `#!/bin/sh` для всех скриптов репозитория перед упаковкой.
3. **Оптимизация bridge-генератора в `pkg`:**
   - [x] Генерировать runtime-мосты только для тех файлов, которые были добавлены текущим установленным пакетом (из списка `$pkg_files`), а не для всех файлов каталога `$PREFIX/bin` (выполнено в Заходе 1).
4. **Интеграция LSE-компонентов:**
   - Добавить цель `liblse_compat` в `env/build.sh`.
   - При необходимости использования LSE-эмуляции в Bionic предусмотреть явную сборку `liblse_compat_bionic.so` через Android NDK без зависимостей от `libc.so.6`.

---

## 7. Инструкция по Сборке и Тестированию

### Сборка окружения
```bash
# 1. Принудительная сборка bootstrap.tar.gz из bootstrap-aarch64.zip и packages/*.deb
bash env/build.sh bootstrap

# 2. Упаковка всех слоев окружения в dist/env (собирает bootstrap.tar.gz только если он отсутствует)
bash env/build.sh assets

# 3. Псевдоним для assets (по умолчанию, без принудительной пересборки существующего bootstrap.tar.gz)
bash env/build.sh all
```

### Запуск тестов
```bash
# 1. Python unit-тесты (executor, agy-mcp-android, agy-mcp-browser)
python3 -B -m unittest discover -s env/tests -v

# 2. Автономный модульный тест ядра pkg (vercmp, resolver, db, deb)
bash env/tests/selftest

# 3. Проверка инвариантов и целостности дерева ассетов (после сборки assets)
bash env/build.sh assets && bash env/tests/invariant

# 4. Полный интеграционный E2E-тест развертывания префикса
bash env/tests/e3
```

---

## Interface
- `[build.sh:case]` Host build CLI (`#!/usr/bin/env bash`, `set -eo pipefail`) accepting `${1:-all}`: `bootstrap` (`[build.sh:build_bootstrap_tar]`), `assets` (`[build.sh:pack_assets]`), or `all` (alias to `[build.sh:pack_assets]`).
- `[build.sh:ENV_DIR]` Dynamically resolved root directory of `env/`.
- `[build.sh:ASSETS]` Overridable output staging root environment variable (default `$ENV_DIR/dist`, writing bundle contents under `$ASSETS/env`).
- `[build.sh:PYTHON]` Resolved Python interpreter (`python3`, falling back to `python`) invoked with `-B`.
- `[build.sh:build_bootstrap_tar]` Packs `$ENV_DIR/bootstrap/bootstrap-aarch64.zip` plus all `$ENV_DIR/packages/*.deb` (`--extra-deb`) into `$ENV_DIR/bootstrap/bootstrap.tar.gz` via `scripts/pack_bootstrap.py`.
- `[build.sh:pack_assets]` Stages `pkg/`, `overlay/`, `bootstrap/bootstrap.tar.gz`, and optional `seed-packages.txt` into `$ASSETS/env`, sanitizes via `scripts/sanitize_stage.py`, and generates `$ASSETS/env/manifest.json` via `scripts/make_manifest.py`.
- `[build.sh:log]` Helper printing `build: <message>` diagnostics to stderr.
- Child contracts:
  - `bootstrap`: [./bootstrap/README.md](./bootstrap/README.md) — Base Termux `bootstrap-aarch64.zip` archive and optional legacy `patch-prefix.py` prefix rewriter.
  - `liblse_compat`: [./liblse_compat/README.md](./liblse_compat/README.md) — Standalone AArch64 `SIGILL` trap-and-emulate shared library (`liblse_compat.so`) for ARMv8.1–8.4 instructions on ARMv8.0-A CPUs.
  - `overlay`: [./overlay/README.md](./overlay/README.md) — Files overlaid onto `$PREFIX` (`bin/` CLIs & stdio MCP servers, `etc/` profiles/TLS/skills, `lib/` `libtermux-exec.so` & daemon package).
  - `pkg`: [./pkg/README.md](./pkg/README.md) — Pure Bash/AWK package manager CLI (`pkg`) and runtime library (`lib/`).
  - `scripts`: [./scripts/README.md](./scripts/README.md) — Host-side Python bundle tooling (`pack_bootstrap.py`, `sanitize_stage.py`, `make_manifest.py`).

## Invariants
- `[build.sh:set -eo pipefail]` Aborts immediately on command or pipeline failure.
- `[build.sh:PYTHON]` Requires `python3` or `python` on `PATH` (exits `1` otherwise) and passes `-B` to prevent writing `.pyc` files during builds.
- `[build.sh:build_bootstrap_tar]` Requires `$ENV_DIR/bootstrap/bootstrap-aarch64.zip` (`return 1` if missing) and injects every regular `$ENV_DIR/packages/*.deb` via `--extra-deb`.
- `[build.sh:pack_assets]` Builds `$ENV_DIR/bootstrap/bootstrap.tar.gz` only when absent (`all` aliases `assets` and does not force-rebuild an existing tarball); copies `pkg/` and `overlay/` with `cp -a`, sanitizes staged `pkg`, `overlay`, and optional `seed-packages.txt` before `make_manifest.py`, and omits `liblse_compat/liblse_compat.so` from `$ASSETS/env`.
- `[build.sh:case]` Rejects any subcommand outside `bootstrap|assets|all` with exit code `1`.

## Side Effects
- `[build.sh:build_bootstrap_tar]` Invokes `scripts/pack_bootstrap.py`, writing/replacing `$ENV_DIR/bootstrap/bootstrap.tar.gz` and logging archive size to stderr.
- `[build.sh:pack_assets]` Deletes `$ASSETS` via `rm -rf "$ASSETS"`, recreates `$ASSETS/env/bootstrap`, copies `pkg/`, `overlay/`, `bootstrap/bootstrap.tar.gz`, and optional `seed-packages.txt` into `$ASSETS/env`, strips Python bytecode and normalizes CRLF to LF in place via `scripts/sanitize_stage.py`, writes `$ASSETS/env/manifest.json` via `scripts/make_manifest.py`, and lists staged paths (`find "$ASSETS" -maxdepth 3`) to stderr.

## Verification
- Run: `python3 -B -m unittest discover -s env/tests -v`
- Run: `bash env/build.sh assets && bash env/tests/invariant`
