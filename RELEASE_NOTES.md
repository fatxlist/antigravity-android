# Antigravity for Android v2.7.0

## Спецификация пакетов релиза

| Файл пакета | Идентификатор приложения | Порт рантайма | Описание |
| :--- | :--- | :--- | :--- |
| **`antigravity.apk`** | `com.agy` | 45157 | Стандартная редакция с нативным Bionic-рантаймом, ядром `v2.36.0`, динамическими патчами (включая `pidfd`), ConnectRPC-наблюдателем и Backup/GitHub Sync. |
| **`SHA256SUMS.txt`** | — | — | Криптографические контрольные суммы бинарных файлов. |

---

## Новые возможности и улучшения (v2.7.0)

* **Кэширование V8 bytecode и параллельная загрузка UI (split `main.js`):**
  * Патченный бандл `web/generated/main.js` (~12.6 МБ, превышавший лимит записи дискового V8 `Code Cache`) теперь нарезается на стадии сборки (`web/tools/split_main.cjs` + вендорный `acorn`) на 12 классических `defer`-скриптов `web/generated/main/main-00..11.js` (~0.6–1.6 МБ) с сохранением `'use strict'`, hoisting `FunctionDeclaration` и глобальных `var`, что включает кэширование скомпилированного байткода между запусками и параллельную фоновую компиляцию в Chromium WebView (`CoreInstaller` также очищает устаревший `web/generated/main.js` при обновлении).
* **Ускорение холодного запуска (HTTP/2 gRPC-Web, SWR-кэш старта и параллельный preload WebView):**
  * `AppLoader` и `AppHtmlInjector` по умолчанию задают `?useWebSocket=false` (переводя ConnectRPC с WebSocket `/connect-websocket` на прямой HTTP/2 `fetch` через `m0d` без задержки dial/priming и в обход перехватчика).
  * В `bridge.core.js` (`web/src/core/boot-auth-cache.js`) реализован Stale-While-Revalidate кэш для форматов `application/grpc-web+json` и JSON по всем 4 стартовым RPC: `GetAuthStatus` (`agy_boot_auth_status_v1`, после локального `HasAuthToken` с фоновой ревалидацией и fail-closed сбросом), а также привязанным к версии приложения `GetMendelFlags`, `GetLocalUserInfo` и `GetServerConfiguration`, плюс ретраи для прямых loopback ConnectRPC-вызовов.
  * `MainActivity` предзагружает WebView сразу в `onCreate()` параллельно со стартом `language_server` (через общий `CoreRuntimeState.getOrCreateCsrfToken()` при уже распакованных ассетах `CoreInstaller.isWebExtracted`), анимация скрытия сплэш-скрина в `SplashController` ускорена до `120` мс, а `WebViewLifecycle.ensureResumed` устраняет утечку глобального `WebView.pauseTimers()` при пересоздании Activity.
* **Быстрый холодный и тёплый старт (исправление задержки запуска):**
  * Неблокирующая загрузка `web/index.html` (`defer`), фильтрация и дебаунс `MutationObserver` в `terminal_scroll.js`, ленивый/неблокирующий декодер потоков в `resume-stream-recovery.js` и дедупликация/пакетная доставка заголовков в `agent-notifications.js`.
  * Параллельный запуск `CoreServerService` и инициализации `WebView` в `MainActivity`, вынос `NativeAgentStateObserver` из main thread `CoreServerService`, параллельная распаковка `assets/runtime` и `assets/web`, а также быстрый путь тёплого старта в `CoreInstaller` (`isWarmLaunchFastPathReady`) без блокирующих проверок перед стартом `language_server`.
* **Ядро `v2.36.0` и динамические бинарные патчи (`modules/patches` + CI):**
  * Обновлён `language_server` и embedded `web/` до официального релиза `2.36.0-5596661662220288`.
  * Добавлен патч `syscalls/pidfd.py` (`pidfd_open` `0x1b2` -> `ENOSYS` `38`) для устранения `SIGSYS` на Android 7–9 (API 24–28); `crash_suppressor.py` переведён на динамическое масочное сканирование `.text`, `resolv_redirect.py` редиректит и `/etc/resolv.conf`, и `/etc/hosts`.
  * Добавлен автопроверщик апстрима `modules/runner/auto_update.py` и ежедневный workflow `.github/workflows/auto-update.yml`.
* **Нативный ConnectRPC-мониторинг ходов и синхронизация сайдбара:**
  * `NativeAgentStateObserver`, `NativeAgentStreamClient` (pinned TLS `StreamAgentStateUpdates`) и `ConnectFrameReader` отслеживают завершение генерации в фоне с per-conversation уведомлениями (`AgentNotifications`, `AgentCompletionQueue`) и восстановлением статусов сайдбара (`sidebar-reconcile.js`).
* **Устойчивость хоста Android, Shizuku, DNS и `env`:**
  * Поддержка Shizuku `V3_SUPPORT`/`API_V23`, `WifiManager.WifiLock` в `VoiceForegroundService`, VPN-изоляция DNS и удаление `rotate` в `DnsCollector`/`NetworkConfigWriter`, lock-защита `CoreInstaller`, очистка префикса перед fallback в `BootstrapExtractor`, обновление неизменённого `AGENTS.md` по маркеру `.seeded.sha256` и очистка `__pycache__`/CRLF в `sanitize_stage.py`.
* **WebView UX, мультиаккаунт и Backup/Restore:**
  * Инерционный скролл терминала, контрастность PrismJS, адаптация под складные cover-экраны `< 420px`, квота-кулдаун и однотапное переключение аккаунтов (`#ag-quota-banner`), экспорт/импорт SAF ZIP + GitHub Sync (`BackupRestoreHelper`).

---

История предыдущих версий: [все прошлые релизы](https://github.com/fatxlist/antigravity-android/releases).
