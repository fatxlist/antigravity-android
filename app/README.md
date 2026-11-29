# Архитектура Android-слоя Antigravity (`app/`)

Модуль `app/` представляет собой нативный Android-хост (Native Host Shell) для среды **Antigravity v2.4+ (Android ARM64, Bionic + Glibc userspace, targetSdk 28 / minSdk 24)**. 

Хост отвечает за запуск и супервизию Go-ядра `language_server`, предоставление защищенного UI-контейнера на базе Chromium WebView, локальный HTTP-шлюз системных функций (System Gateway Server) и интеграцию с платформой Android (уведомления, энергосбережение, буфер обмена, хранилище, Shizuku/rish).

---

## 1. Общая архитектура компонентов

```mermaid
graph TD
    subgraph UI_Layer ["Слой представления (UI Layer)"]
        LDA["LauncherDarkActivity / LauncherLightActivity"] --> MA["MainActivity"]
        MA --> SC["SplashController (NativeSplashDotsView / Lazy WebView)"]
        MA --> WVH["WebViewHost (Chromium WebView)"]
        WVH --> AWVC["AgyWebViewClient (OAuth & Asset Interceptor)"]
        WVH --> AWCC["AgyWebChromeClient (Console, Files, Popups)"]
        WVH --> LAS["LocalAssetServer (Внутрипроцессная раздача files/web/)"]
        WVH --> AHI["AppHtmlInjector (Инжекция __APP_CONFIG__ и токенов)"]
    end

    subgraph Bridge_Layer ["Bridge & Security"]
        MA --> AB["AndroidBridge (JavascriptInterface 'Android')"]
        AB --> UB["UiBridge (onUiReady, fatal errors, desktop mode)"]
        AB --> TB["ThemeBridge (Синхронизация тем)"]
        AB --> EB["EngineBridge (Статус и параметры ядра)"]
        AB --> ECJ["EngineConfigJson (Сериализация конфигурации)"]
    end

    subgraph Core_Layer ["Фоновые сервисы и супервизия (Core Layer)"]
        CSS["CoreServerService (Foreground Service + WakeLock)"]
        CSS --> CPS["CoreProcessSupervisor (Управление жизненным циклом ядра)"]
        CPS --> CL["CoreLauncher (Установка фазы 1 и запуск процесса)"]
        CPS --> CRP["CoreReadyProbe (Зондирование https://127.0.0.1:port)"]
        CPS --> OUW["OpenUrlWatcher (Перехват OAuth/URL из stdout потока)"]
        CPS --> LS["Процесс language_server (Glibc / ARM64)"]
        CSS --> NSO["NativeAgentStateObserver (Pinned ConnectRPC StreamAgentStateUpdates)"]
        CSS --> AGD["Фоновый демон agy-daemon (Scheduler + ConnectRPC)"]
    end

    subgraph Gateway_Layer ["Системный шлюз (System Gateway)"]
        CSS --> SGS["SystemGatewayServer (HTTP Server на 127.0.0.1:45160 release / 45161 dev)"]
        SGS --> GD["GatewayDispatcher"]
        GD --> NH["NotificationHandler (Каналы задач, алертов и субагентов)"]
        GD --> BH["BrowserHandler (Открытие системного браузера)"]
        GD --> PH["PowerHandler (Управление частичными WakeLock)"]
        GD --> CH["ClipboardHandler (Чтение/запись системного буфера)"]
        GD --> DH["DeviceHandler (Батарея, сеть, вибро, тосты, фонарик)"]
        GD --> DOC["DoctorHandler (Самодиагностика и safe-ремонт)"]
        GD --> WBA["WebBrowserAutomationHandler (Offscreen WebView)"]
        GD --> EH["ExecHandler (Локальное выполнение команд и rish)"]
    end

    subgraph Platform_Layer ["Интеграция с Android"]
        AFP["AppFileProvider (${applicationId}.fileprovider)"]
        DCH["DocumentsContractHelper (Преобразование SAF в /storage/...)"]
        SHB["ShizukuBridge / RishExecutor (ADB Shell uid=2000)"]
        LIS["LauncherIconSwitcher (Динамическая смена иконки)"]
        AGN["agy-notify / CLI (Чтение logs/gateway.port)"]
    end

    WVH -.->|JS Call| AB
    LS -.->|Stdout Stream| OUW
    NSO -.->|Agent Completions| NH
    AGD -.->|ConnectRPC / Gateway HTTP| SGS
    AGN -.->|HTTP POST /gateway/notify| SGS
    NH -.->|Android Notifications| Platform_Layer
    EH -.->|Elevated Shell| SHB
```

---

## 2. Ключевые подсистемы

### 2.1. Фоновые сервисы и управление ядром (`com.agy.core`)

Ядро системы (`language_server`) компилируется под Linux/Glibc и выполняется в окружении Android через кастомный загрузчик `libloader.so` с эмуляцией инструкций LSE (`liblse_compat.so`).

- **`CoreServerService`**: 
  - Запускается как `ForegroundService` с типом `dataSync` и иконкой в трее (`ForegroundNotification`).
  - Удерживает CPU WakeLock (`WakeLockHolder`) с флагом `PARTIAL_WAKE_LOCK`, гарантируя непрерывную работу агента при выключенном экране.
  - Управляет жизненным циклом супервизора ядра, HTTP Gateway и фонового демона `agy-daemon`.
- **`CoreLauncher`**:
  - Управляет установкой фазы 1 (распаковка и верификация ядра) и запуском нативного процесса.
  - Содержит `killOrphanCoreProcesses()`: сканирует `/proc` и принудительно завершает (`SIGKILL`) любые зависшие orphan-процессы `language_server` от предыдущих сессий перед стартом, исключая ошибку `EADDRINUSE` (`listen: address already in use`) на фиксированных loopback-портах 45157/45158.
- **`CoreProcessSupervisor`**:
  - Запускает ядро в выделенном рабочем потоке (`CoreServerThread`).
  - Непрерывно стримит объединенный поток stdout/stderr в `files/logs/core.log` и кольцевой буфер `LogRingBuffer`.
  - Реализует политику самовосстановления (`CoreRestartPolicy`): экспоненциальный backoff при неожиданном падении (до 3 перезапусков). Если ядро проработало стабильно более 60 секунд (`SUSTAINED_READY_MS`), счетчик падений обнуляется.
  - При фатальных ошибках фиксирует детальный стек в `CrashRecorder`.
- **`CoreReadyProbe`**:
  - Выполняет опрос готовности локального HTTPS порта с таймаутом до 60 секунд (`READY_TIMEOUT_MS = 60000`) для стабильного первого холодного запуска на процессорах ARMv8.0-A (Snapdragon 660 и др.).
  - Выполняет криптографический Certificate Pinning по SHA-256 дайджесту сертификата `@raw/agy_core_cert`.
- **`OpenUrlWatcher`**:
  - Решает проблему перехвата OAuth-авторизации Google (Google блокирует авторизацию внутри встроенного WebView).
  - Считывает строки вывода `language_server` в реальном времени, выявляя маркеры `AGY_OPEN_URL=`, `ANTIGRAVITY_OPEN_URL:` и ссылки `accounts.google.com`.
  - Перенаправляет пользователя в дефолтный внешний браузер через `CustomTabLauncher`.
  - Также слушает защищенный broadcast `com.agy.ACTION_OPEN_URL`.

### 2.2. WebView, UI и загрузка приложения (`com.agy.ui`)

- **Двухфазная схема запуска (Splash & Ready Flow)**:
  1. `MainActivity` стартует с нативным Canvas-экраном (`NativeSplashDotsView`), не инициализируя тяжелый Chromium WebView для анимации трех точек (экономия ~40 МБ RAM).
  2. Параллельно `CoreServerService` распаковывает ядро и ожидает готовности локального HTTPS порта (зонд `CoreReadyProbe`).
  3. После ответа порта `WebViewHost.loadApp()` инжектирует HTML и конфигурацию.
  4. Скрытие сплэша происходит только по сигналу первого рендера из JavaScript (`window.Android.onUiReady()`), исключая мерцание белого экрана.
- **`LocalAssetServer`**:
  - Перехватывает вызовы `shouldInterceptRequest` в `AgyWebViewClient` для Same-Origin адреса `https://127.0.0.1:<port>/*`.
  - Статические файлы (`files/web/*`) отдаются напрямую из локального кэша приложения в памяти, не нагружая Go-сервер ядра. RPC и веб-сокеты (`/exa.*`, `/jetski.*`, streaming) прозрачно пропускаются к ядру.
- **`AppHtmlInjector`**:
  - Внедряет в `<head>` веб-бандла строгую директиву Content-Security-Policy (CSP).
  - Инициализирует глобальные объекты `window.__APP_CONFIG__`, `window.__AG_ENDPOINTS__`, `window.__AG_CSRF__` и одноразовый криптографический токен `blobBridgeToken`.
- **Файловый пикер и загрузки (`FileDownloader`)**:
  - Обрабатывает загрузки обычных файлов и Base64 Blobs (`saveBlob`).
  - Поддерживает выбор файлов и папок через Storage Access Framework (SAF) и сохранение персистентных разрешений (`takePersistableUriPermission`).

### 2.3. Системный шлюз (`com.agy.gateway`)

Встроенный высокопроизводительный HTTP-сервер (`SystemGatewayServer`), слушающий строго на `127.0.0.1` (по умолчанию `45160` в release-сборке и `45161` в dev-сборке из `config/app.env`, с авто-фоллбэком на порт `+2` при занятости). Номер порта сохраняется в `files/logs/gateway.port`.

Шлюз обеспечивает мост между окружением Linux (bash-скрипты, CLI-утилиты `agy-notify`, `agy-daemon`) и нативными Android API:

| Команда / Маршрут | Обработчик | Описание |
| :--- | :--- | :--- |
| `notify` (`POST /gateway/notify`) | `NotificationHandler` | Публикация, обновление прогресса и отмена уведомлений в каналах `agy_tasks`, `agy_alerts` и `agy_subagents` (с опциональным `cascade_id` deep-link). |
| `subagent_notify` | `NotificationHandler` | Публикация и обновление прогресса субагентов с кнопкой отмены (`Cancel`). |
| `approval_poll` (`GET /gateway/approval`) | `ApprovalActionReceiver` | Опрос результата интерактивного подтверждения (`Approve`/`Deny` + inline-комментарий). |
| `voice_service` (`GET /gateway/voice/status`) | `VoiceForegroundService` | Управление и чтение статуса голосовой сессии (`start`, `stop`, `mute`, `unmute`, `toggle_mute`, `status`, `audio_route`). |
| `open_url` | `BrowserHandler` | Открытие внешних ссылок и системных документов через `UriDispatcher`. |
| `browser_auto` | `WebBrowserAutomationHandler` | Автоматизация изолированного offscreen WebView (`navigate`, `eval`, `click`, `type`, `get_text`, `screenshot`, `console_logs`, `close`). |
| `wakelock` | `PowerHandler` | Захват и освобождение именованных частичных WakeLock'ов для длительных скриптов. |
| `clipboard` / `clipboard_set` | `ClipboardHandler` | Асинхронное чтение и запись в системный буфер обмена на UI-потоке. |
| `system_info` | `DeviceHandler` | Сбор телеметрии: уровень заряда батареи, статус зарядки, тип сети, свободная память и диск. |
| `vibrate` | `DeviceHandler` | Тактильный отклик (Haptic Feedback) заданной длительности. |
| `toast` | `DeviceHandler` | Отображение нативных всплывающих сообщений (Toast). |
| `torch` | `DeviceHandler` | Управление вспышкой/фонариком через Camera2 / `TorchReceiver`. |
| `exec` / `exec_start` / `exec_status` / `exec_poll` / `exec_cancel` / `exec_list` / `tasks` | `ExecHandler` | Синхронное и асинхронное выполнение команд в шелле (`/system/bin/sh` или повышенный `rish` через Shizuku) с таймаутом и захватом потоков. |
| `doctor` / `repair` | `DoctorHandler` | Самодиагностика 10 компонентов окружения (включая `daemon`, `notification_permission`, `microphone_permission`) и безопасная очистка кэша. |
| `status` / `health` (`GET /gateway/status`, `GET /gateway/health`) | `GatewayDispatcher` / `SystemGatewayServer` | Проверка состояния шлюза и готовности `language_server` (health check). |
| `logs` (`GET /gateway/logs`) | `GatewayDispatcher` / `SystemGatewayServer` | Чтение последних строк системного лога из кольцевого буфера памяти. |
| `commands` / `command_get` (`GET /gateway/commands`) | `GatewayDispatcher` / `SystemGatewayServer` | История выполненных шлюзом команд и их детальных статусов. |
| `crash` (`GET /gateway/crash`) | `GatewayDispatcher` / `SystemGatewayServer` | Диагностический снимок последнего падения ядра. |

### 2.4. Безопасность и JavaScript Bridge (`com.agy.bridge`)

Класс `AndroidBridge` предоставляет минимальный, жестко изолированный интерфейс для фронтенда (`@JavascriptInterface`).

- **Защита от сторонних фреймов:** Все 34 привилегированных метода `@JavascriptInterface` (`onUiReady`, `onUiError`, `setSurfaceColor`, `openLocalPreview`, `openRemotePortal`, `startVoiceDictation`, `stopVoiceDictation`, `startVoiceService`, `stopVoiceService`, `setVoiceMuted`, `showAgentNotification`, `readClipboardImage`, `saveBlob`, `listSavedAccounts`, `syncCurrentAccount`, `switchSavedAccount`, `removeSavedAccount`, `markAccountQuotaLimited`, `getRecommendedSwitchAccount`, `restartCoreForAccountSwitch`, `openLocalPath`, `installLocalApk`, `onAgentState`, `onConversationSummary`, `setVisibleConversation`, `wasAgentRecentlyFinished`, `getBackupInventory`, `startBackupExport`, `startBackupImport`, `getGitHubSyncStatus`, `configureGitHubSync`, `runGitHubSyncPush`, `runGitHubSyncPull`, `searchConversations`) требуют передачи криптографического токена `blobBridgeToken`, известного только доверенному верхнеуровневому документу. Сравнение токенов производится через `MessageDigest.isEqual` во избежание timing-атак.
- **Фоновый наблюдатель ConnectRPC (`NativeAgentStateObserver` / `NativeAgentStreamClient` / `AgentNotifications`):** Подписывается на `StreamAgentStateUpdates` по pinned loopback TLS, детектирует завершение ходов при свёрнутом WebView и публикует уведомления по диалогам с deep-link переходом (`EXTRA_CASCADE_ID`), а также сохраняет метку недавнего завершения для `wasAgentRecentlyFinished`.
- **Backup, GitHub Sync и поиск (`BackupRestoreHelper` / `ConversationSearchHelper`):** Экспорт/импорт scoped-архивов через Android SAF с проверкой path traversal и исключением секретных файлов, PAT хранится локально с правами `0600` (не передаётся в WebView), а `ConversationSearchHelper` индексирует транскрипты с жёстким лимитом размера строк и результатов.
- **Изоляция:** Из интерфейса `AndroidBridge` исключен доступ к выполнению шелла, отправке произвольных нотификаций и прямому доступу к Shizuku. Все привилегированные операции вынесены в локальный шлюз `SystemGatewayServer`.

### 2.5. Динамические иконки и темы (`com.agy.theme`)

- **Архитектурный паттерн Duolingo-style Launcher:**
  Вместо `activity-alias` в манифесте объявлены два реальных Activity:
  - `LauncherDarkActivity extends MainActivity` (тема `@style/SplashThemeDark`)
  - `LauncherLightActivity extends MainActivity` (тема `@style/SplashThemeLight`)
  Это необходимо для того, чтобы системный Window Splash на Android 12+ (API 31) отображал правильный цвет фона и логотип в соответствии с выбранной темой приложения, а не системной темой дня/ночи.
- **`LauncherIconSwitcher`**:
  Переключает включенное состояние (`setComponentEnabledSetting`) между активностями с флагом `DONT_KILL_APP` строго в момент ухода приложения в фон (`onStop`), предотвращая сброс сессии пользователя.
- **`HostActivityResolver`**:
  Определяет активный или включённый экземпляр хост-активности (`LauncherDarkActivity` / `LauncherLightActivity` / `MainActivity`) для уведомлений (`ForegroundNotification`, `VoiceForegroundService`, `NotificationHandler`) и Share Sheet (`ShareReceiverActivity`), предотвращая создание дублирующих экземпляров `MainActivity`.
- **Полноэкранный режим Edge-to-Edge (`EdgeToEdge`, `ActivityPainter`, `ImeInsetsAnimator`, `WindowInsets`)**:
  - Прозрачные status bar и navigation bar (на API 24–25 для светлой темы используется полупрозрачный защитный скрим `LEGACY_LIGHT_SCRIM`), отключение системного принудительного контраста на API 29+ (`setStatusBarContrastEnforced(false)` / `setNavigationBarContrastEnforced(false)`), расширение в область выреза экрана (`shortEdges` на API 28–29, `always` на API 30+) через версионированные стили `values-v27`..`values-v30`, `android:resizeableActivity="true"` и повторное применение в `onWindowFocusChanged`.
  - Переключение полярности иконок статус-бара и навигационной панели через `WindowInsetsController` (API 30+) и legacy-флаги `SYSTEM_UI_FLAG_LIGHT_*` (API 24–29).
  - Полноразмерный (full-bleed) WebView без черных отступов сверху/снизу: `MainActivity` передаёт safe-area insets системных баров и выреза экрана внутрь `WebView` через `EdgeToEdge.passSafeAreasConsumeIme(...)`, предварительно инъектирует начальные CSS-переменные `--agy-inset-*` в `AppHtmlInjector`/`AppLoader` до первого кадра и управляет `ExtraKeysBarView.setBottomInset(...)` при видимой панели быстрых клавиш.
  - Плавная анимация клавиатуры (IME): `WebViewFactory` не форсирует постоянный `LAYER_TYPE_HARDWARE` (исключая переаллокацию GPU FBO на каждом кадре ресайза), а `ImeInsetsAnimator` координирует `OnApplyWindowInsetsListener` с `WindowInsetsAnimation.Callback` (`onPrepare` + `DISPATCH_MODE_STOP`), обновляя только нижний IME-отступ `computeImeBottomPadding(imeBottom, navBottom)` и синхронизируя паузу/сброс ресайзов Web UI через `__agSetImeAnimating`.
  - Фильтр фатальных ошибок ядра (`CoreEventWatcher.isFatalErrorLine`): диагностические сообщения инициализации `liblse_compat.so` (`[lse_compat] INIT:` и `[lse_compat] SUCCESS:`) игнорируются, тогда как реальные `[lse_compat] FATAL:`, `[lse_compat] ERROR:`, `panic:`, `fatal error:`, `SIGSEGV` и необработанные `SIGILL` продолжают вызывать алерт.
  - Динамическая синхронизация цвета поверхности: `AndroidBridge.setSurfaceColor` + `ActivityPainter.applySurfaceColor` обновляют фон окна, WebView и полярность системных баров под живой цвет фона Web UI (`theme_sync/notify.js`), сохраняя актуальный `liveSurfaceColor` при возврате фокуса.
- **Предиктивный жест «Назад» (`PredictiveBackHelper`)**:
  - На Android 13+ (API 33+) активирован `android:enableOnBackInvokedCallback="true"` и регистрация `OnBackInvokedCallback` в изолированном классе `PredictiveBackHelper` с сохранением совместимости `onBackPressed()` для API 24–32.
  - Сборка и юнит-тесты Java компилируются со строгими флагами `-Xlint:all,-deprecation,-options,-serial -Werror`.

---

## 3. Результаты аудита и рекомендации

### 3.1. Утечки памяти (Memory Leaks)
1. **Утечка `MainActivity` через `UiBridge` (ИСПРАВЛЕНО):** В `MainActivity.onDestroy()` добавлен вызов `androidBridge.setActivity(null)`. В `UiBridge` и `AndroidBridge` ссылки на `MainActivity` заменены на `WeakReference<MainActivity>`, что предотвращает утечку активити при смене ориентации и пересоздании.
2. **Утечка WebView в `PopupWindowHandler` (ИСПРАВЛЕНО):** При срабатывании `window.open` после передачи URL во внешний браузер через `oauth.openInBrowser()` вызывается `popup.destroy()`, освобождая нативные ресурсы WebView всплывающего окна.
3. **Статическая ссылка на Base64 в `FileDownloader` и утечка `Activity` (ИСПРАВЛЕНО):** Base64-поток декодируется во временный кэш-файл (`pending_downloads/blob_*.tmp`) вместо удержания в статическом поле, `downloadDirect` использует `applicationContext`, очищает частичный файл при ошибке и гарантированно закрывает `HttpURLConnection` в `finally`.
4. **Накопление объектов `WakeLock` в `PowerHandler` (ИСПРАВЛЕНО):** Реализована автоматическая очистка неактивных или отпущенных блокировок (`!lock.isHeld()`) через метод `cleanupUnheld()`, а также удаление блокировок из `ConcurrentHashMap` при проверке `status` и после `acquire`, что устраняет утечку памяти при истечении таймаута (`timeout_ms`).
5. **Защита от OOM в `SystemGatewayServer` (ИСПРАВЛЕНО):** В методе `readHeaderLine` добавлен лимит максимальной длины строки заголовка (8192 байта), предотвращающий DoS/OOM при отправке бесконечных заголовков.
6. **Жизненный цикл `SplashController` и `ThemeController` (ИСПРАВЛЕНО):** Добавлен идемпотентный `SplashController.destroy()` (с очисткой анимаций, `removeJavascriptInterface("SplashRetry")` и `WebView.destroy()`) и защита от гонки `dismiss()` / `setVisible()` и `splashWatchdog`; в `ThemeController.onVisualThemeChanged` устранена перезапись режима `MODE_SYSTEM`, добавлен `ThemeChangeListener` для мгновенного обновления `rootLayout` и `ExtraKeysBarView`.
7. **Коллизия request code и dev-разрешения (ИСПРАВЛЕНО):** `MainActivity.REQUEST_POST_NOTIFICATIONS` перенесён с `1004` на `1005` (исключён конфликт с `VoiceDictationController.REQUEST_RECORD_AUDIO_DICTATION`); `VoiceForegroundService` использует динамическое разрешение `context.getPackageName() + ".permission.INTERNAL_BROADCAST"`.

### 3.2. Мертвый код (Dead Code)
Следующие классы удалены из проекта (не использовались ни одним компонентом):
- `com.agy.bridge.ShellBridge` (удален)
- `com.agy.bridge.ExternalUrlBridge` (удален)
- `com.agy.bridge.NotificationBridge` (удален)
- `com.agy.install.ChmodRunner` (удален)
- `com.agy.oauth.AuthReloader` (удален)
- `com.agy.oauth.AuthTokenPoller` (удален)
- `com.agy.oauth.DeepLinkHandler` (удален)
- `com.agy.ui.lifecycle.DeepLinkForwarder` (удален)
- `com.agy.ui.splash.SplashLoadingHtml` (удален)
- `com.agy.util.LoopbackHost` (удален)
- `com.agy.util.PackageInspector` (удален)

### 3.3. Костыли с путями и IPC
- **Интеграция `ExecHandler` с `rish` (ИСПРАВЛЕНО):** В `ExecHandler` реализован автоматический поиск пути к бинарнику `rish` (проверка `$PREFIX/bin/rish`, `files/runtime/bin/rish`), обязательная передача `RISH_APPLICATION_ID` (`context.getPackageName()`) для авторизации Shizuku и сброс потенциально конфликтующего `LD_LIBRARY_PATH`.
- **Хардкод `/storage/emulated/0/` (ИСПРАВЛЕНО):** В `DocumentsContractHelper` и `LogExporter` жестко прописанный путь первичного пользователя заменен на `Environment.getExternalStorageDirectory().getAbsolutePath()`, гарантируя корректную работу в рабочих профилях (Work Profile) и для мультипользовательских окружений (`/storage/emulated/<userId>/`).
- **Уязвимость `AppFileProvider` (ИСПРАВЛЕНО):** В `getFileForUri` добавлена проверка канонического пути (`file.getCanonicalPath()`) против разрешенных каталогов песочницы (`filesDir`, `cacheDir`, `dataDir`, `getExternalStorageDirectory()`, `getExternalFilesDir()`), защищающая от атак типа Path Traversal (`../`).
- **DNS-резолвинг в Bionic-мостах `ShellBridgeInstaller` (ИСПРАВЛЕНО):** `CoreEnvironment` задаёт `GODEBUG=netdns=go` для glibc-ядра `language_server`, из-за чего дочерние Bionic Go-инструменты (`gh` и др.) пытались читать `/data/data/com.termux/.../resolv.conf` и падали на `[::1]:53`. `ShellBridgeInstaller` (`BRIDGE_FORMAT = 6`) очищает токен `netdns=go` из `GODEBUG` при запуске Bionic-мостов (`writeBridge`, `writeNodeBridge`, `writeExecBridge`), возвращая им нативный cgo/netd-резолвер Android.

---

## Subdirectories & Boundaries
- `src`: [./src/README.md](./src/README.md) - Android host application manifest (`AndroidManifest.xml`), resources (`res/`), and production Java packages (`./src/main/java/com/agy/README.md`).

## Global Invariants
- **Target SDK & Binary Execution Boundary**: `[src/main/AndroidManifest.xml:targetSdkVersion]` pins `targetSdkVersion="28"` (`minSdkVersion="24"`) so Android permits `exec` of `libloader.so` and `language_server` inside `<filesDir>/runtime/bin`.
- **Loopback Origin, TLS Pinning & Token Auth**: `[src/main/java/com/agy/core/CoreReadyProbe.java:configurePinnedLoopbackTls]` and `[src/main/java/com/agy/core/ApprovalActionReceiver.java:isLoopbackCallbackUrl]` restrict core callbacks to pinned loopback TLS (`res/raw/agy_core_cert`); `[src/main/java/com/agy/util/TrustedCoreOrigin.java:matches]` enforces `https://127.0.0.1:<port>` with null userinfo; `[src/main/java/com/agy/gateway/SystemGatewayServer.java:isAuthorized]` enforces constant-time token checks (`DEFAULT_PORT = 45160`, single `+2` fallback, `logs/gateway.token` mode `0600`); `[src/main/java/com/agy/bridge/AndroidBridge.java:matchesNativeBridgeToken]` gates sensitive WebView JS calls with a 32-byte `SecureRandom` token; `[src/main/java/com/agy/ui/webview/AgyWebViewClient.java:handleNavigation]` cancels all TLS errors fail-closed.
- **Canonical Sandbox Containment**: `[src/main/java/com/agy/util/PathSafety.java:isInside]` and `[src/main/java/com/agy/util/AppFileProvider.java:isAllowedPath]` enforce canonical path bounds and block `.gemini`, `logs/gateway.token`, `logs/core.state.json`, `logs/approvals.json`, `shared_prefs`, and `databases` from `ContentProvider` exposure.
- **Fail-Closed Phase 1 & Idempotent Phase 2 Install**: `[src/main/java/com/agy/runtime/CoreInstaller.java:installCore]` verifies extracted runtime SHA-256 via `[src/main/java/com/agy/runtime/ManifestVerifier.java:verifyError]` before readiness; `[src/main/java/com/agy/install/EnvInstaller.java:install]` serializes prefix installation on `EnvInstaller.class` with staging and 15s bash smoke-test rollback.
- **Process & IPC Bounding**: `[src/main/java/com/agy/core/CoreProcessSupervisor.java:runCoreLoop]` caps post-ready restarts at `MAX_RESTARTS = 3`; `[src/main/java/com/agy/gateway/handlers/ExecHandler.java:ExecTask.drainStream]` and `[src/main/java/com/agy/shell/RishExecutor.java:MAX_OUTPUT_BYTES]` bound stdout/stderr capture to `262144` bytes (with 60s timeout in `RishExecutor`); `[src/main/java/com/agy/ui/download/FileDownloader.java:MAX_BLOB_BYTES]` caps decoded blob downloads at 64 MiB.

## Global Side Effects
- **Managed App Storage**: Unpacks/maintains `<filesDir>/runtime/`, `<filesDir>/web/`, `<filesDir>/usr/`, `<filesDir>/etc/{resolv.conf,hosts}`, `<filesDir>/.gemini/`, and `<filesDir>/logs/{core.log,core.prev.log,core.state.json,gateway.port,gateway.token,approvals.json,crashes/}` (`[src/main/java/com/agy/runtime/CoreInstaller.java:installCore]`, `[src/main/java/com/agy/install/EnvInstaller.java:install]`, `[src/main/java/com/agy/gateway/SystemGatewayServer.java:loadOrCreateToken]`, `[src/main/java/com/agy/log/CrashRecorder.java:persistReport]`).
- **Processes, Sockets & Hardware**: Spawns/supervises `language_server` and `agy-daemon` child processes (`[src/main/java/com/agy/core/CoreProcessSupervisor.java:runCoreLoop]`), binds loopback HTTP server `127.0.0.1` (`[src/main/java/com/agy/gateway/SystemGatewayServer.java:start]`), acquires partial wake locks and audio focus (`[src/main/java/com/agy/core/CoreServerService.java:onStartCommand]`, `[src/main/java/com/agy/core/VoiceForegroundService.java:acquireWakeLock]`), and controls device camera torch/clipboard/notifications/external browser intents (`[src/main/java/com/agy/gateway/GatewayDispatcher.java:dispatch]`, `[src/main/java/com/agy/oauth/CustomTabLauncher.java:openInBrowser]`).

## Verification
- Run: `bash app/src/test/run_java_tests.sh`
