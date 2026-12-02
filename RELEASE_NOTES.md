# Antigravity for Android v2.10.1

## Пакеты релиза

| Файл | Описание |
| :--- | :--- |
| **`antigravity.apk`** | Стандартная редакция (`com.agy`), ядро `v2.37.0`. |
| **`SHA256SUMS.txt`** | Контрольные суммы (используются встроенным OTA-установщиком). |

---

## Что нового (v2.10.1)

* **Стабильность Android-хоста и Doze:** бесшовный WakeLock bridge при пробуждении из Doze до захвата lease сервисом, ограниченный `ThreadPoolExecutor` и лимит keep-alive в `SystemGatewayServer`, исправление deadlock в `ProcessUtils.drainAndWait`, лимиты таймаутов в `PowerHandler` и `ExecHandler`, ограниченный `wifiLock` в `VoiceForegroundService`, LRU-кеш портов/cookies в `LoopbackSidecarProxy`, безопасное чтение хвоста логов (`RandomAccessFile`), атомарная запись с `0600` до записи байтов в `AtomicFileWriter` и сохранение рабочего DNS при сетевых переходах.
* **Надежность WebView и стриминга:** корректный порядок загрузки `bridge.core.js` до патчей, сохранение патча `EventTarget.prototype.addEventListener`, устранение цикла переподключений при синтетическом `online`, очистка `AbortSignal`-подписчиков, детектирование `grpc-status: 8` в gRPC-Web trailers, защита от ложного сброса кеша авторизации при сетевых сбоях и фильтрация шума `ResizeObserver loop`.
* **CloudCode Proxy и ARMv8.0-A LSE:** таймауты чтения/записи и лимиты SSE-строк/фреймов, защита от переполнения при chunked-декодировании и лимит блоков Anthropic, возврат пула idle-соединений (`16`/`8`) с мгновенным повтором на протухшем сокете, склейка SSE-событий в один `write_all`, профиль релиза `opt-level = 3`; исправления эмуляции 128-bit LL/SC, декодирования `LDAPR`/`FCMLA`, thread-safe `sigaction` и запрет outline-atomics в `liblse_compat`.
* **Ускорение старта, MCP, I/O-шины и Swarm UI:** кеширование порта в `RuntimeConfig`, pinned TLS и устранение busy-spin в `CoreReadyProbe`, маркеры версии в `OnboardingSeeder` и `CoreInstaller`, распаковка runtime по `manifest.json`, POSIX-совместимый `05-plugin-env.sh`, in-process резолвер токенов с mtime-кешем в `agy-mcp-github`, персистентный `O_RDWR` FIFO и параллельная отправка в `EventBroker`, защита от deadlock при запуске FIFO в `start_core.sh`, остановка фонового поллинга в скрытом Swarm Board.
* **Сборка и размер APK:** флаг `--release` для D8, дедупликация 2+ МБ дубликата `bin/agy` в `assets/env` с синхронизацией в `EnvInstaller`, очистка `README.md`/`__pycache__`/`*.pyc` из ассетов, хранение `.mp3`/`.deb`/`.webp`/`.woff2` без повторного сжатия и многопоточный deflate в `align.py`.
