# Antigravity for Android v2.7.0

## Спецификация пакетов релиза

| Файл пакета | Идентификатор приложения | Порт рантайма | Описание |
| :--- | :--- | :--- | :--- |
| **`antigravity.apk`** | `com.agy` | 45157 | Стандартная редакция с нативным Bionic-рантаймом, ядром `v2.36.0`, динамическими патчами (включая `pidfd`), ConnectRPC-наблюдателем, Backup/GitHub Sync, индикатором контекста и глобальным поиском по чатам. |
| **`SHA256SUMS.txt`** | — | — | Криптографические контрольные суммы бинарных файлов. |

---

## Новые возможности и улучшения (v2.7.0)

* **Быстрый холодный и тёплый старт (исправление задержки запуска):**
  * Неблокирующая загрузка `web/index.html` (`defer`), фильтрация и дебаунс `MutationObserver` в `terminal_scroll.js`, ленивый/неблокирующий декодер потоков в `resume-stream-recovery.js`, дедупликация и пакетная доставка заголовков в `agent-notifications.js`, отказ от синхронного `innerText`-рефлоу в `context_meter` и отложенный монтаж вспомогательных оверлеев.
  * Параллельный запуск `CoreServerService` и инициализации `WebView` в `MainActivity`, вынос `NativeAgentStateObserver` из main thread `CoreServerService`, параллельная распаковка `assets/runtime` и `assets/web`, а также быстрый путь тёплого старта в `CoreInstaller` (`isWarmLaunchFastPathReady`) без блокирующих проверок перед стартом `language_server`.
* **Ядро `v2.36.0` и динамические бинарные патчи (`modules/patches` + CI):**
  * Обновлён `language_server` и embedded `web/` до официального релиза `2.36.0-5596661662220288`.
  * Добавлен патч `syscalls/pidfd.py` (`pidfd_open` `0x1b2` -> `ENOSYS` `38`) для устранения `SIGSYS` на Android 7–9 (API 24–28); `crash_suppressor.py` переведён на динамическое масочное сканирование `.text`, `resolv_redirect.py` редиректит и `/etc/resolv.conf`, и `/etc/hosts`.
  * Добавлен автопроверщик апстрима `modules/runner/auto_update.py` и ежедневный workflow `.github/workflows/auto-update.yml`.
* **Нативный ConnectRPC-мониторинг ходов и синхронизация сайдбара:**
  * `NativeAgentStateObserver`, `NativeAgentStreamClient` (pinned TLS `StreamAgentStateUpdates`) и `ConnectFrameReader` отслеживают завершение генерации в фоне с per-conversation уведомлениями (`AgentNotifications`, `AgentCompletionQueue`) и восстановлением статусов сайдбара (`sidebar-reconcile.js`).
* **Устойчивость хоста Android, Shizuku, DNS и `env`:**
  * Поддержка Shizuku `V3_SUPPORT`/`API_V23`, `WifiManager.WifiLock` в `VoiceForegroundService`, VPN-изоляция DNS и удаление `rotate` в `DnsCollector`/`NetworkConfigWriter`, lock-защита `CoreInstaller`, очистка префикса перед fallback в `BootstrapExtractor`, обновление неизменённого `AGENTS.md` по маркеру `.seeded.sha256` и очистка `__pycache__`/CRLF в `sanitize_stage.py`.
* **WebView UX, мультиаккаунт, Backup/Restore, контекст и глобальный поиск:**
  * Инерционный скролл терминала, контрастность PrismJS, адаптация под складные cover-экраны `< 420px`, квота-кулдаун и однотапное переключение аккаунтов (`#ag-quota-banner`), экспорт/импорт SAF ZIP + GitHub Sync (`BackupRestoreHelper`), индикатор контекстного окна (`/compact` при `85%`) и глобальный поиск по чатам (`Ctrl+K`).

---

История предыдущих версий: [все прошлые релизы](https://github.com/fatxlist/antigravity-android/releases).
