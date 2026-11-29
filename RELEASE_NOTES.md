# Antigravity for Android v2.7.0

## Спецификация пакетов релиза

| Файл пакета | Идентификатор приложения | Порт рантайма | Описание |
| :--- | :--- | :--- | :--- |
| **`antigravity.apk`** | `com.agy` | 45157 | Стандартная редакция с нативным Bionic-рантаймом, ядром `v2.36.0`, динамическими патчами (включая `pidfd`), ConnectRPC-наблюдателем, Backup/GitHub Sync, индикатором контекста и глобальным поиском по чатам. |
| **`SHA256SUMS.txt`** | — | — | Криптографические контрольные суммы бинарных файлов. |

---

## Новые возможности и улучшения (v2.7.0)

* **Ядро `v2.36.0` и динамические бинарные патчи (`modules/patches` + CI):**
  * Обновлён `language_server` и embedded `web/` до официального релиза `2.36.0-5596661662220288`.
  * Добавлен патч `syscalls/pidfd.py` (`pidfd_open` `0x1b2` -> `ENOSYS` `38`) для устранения `SIGSYS` на Android 7–9 (API 24–28).
  * `crash_suppressor.py` переведён на динамическое масочное сканирование `.text` (24-байтный и 28-байтный atomic-сайты + CPU feature checks), `resolv_redirect.py` редиректит и `/etc/resolv.conf`, и `/etc/hosts`.
  * Добавлен автопроверщик апстрима `modules/runner/auto_update.py` и ежедневный workflow `.github/workflows/auto-update.yml`.
* **Нативный ConnectRPC-мониторинг ходов и синхронизация сайдбара:**
  * `NativeAgentStateObserver`, `NativeAgentStreamClient` (pinned TLS `StreamAgentStateUpdates`) и `ConnectFrameReader` отслеживают завершение генерации в фоне даже при свёрнутом WebView.
  * `AgentNotifications`, `AgentTaskTracker` и `AgentCompletionQueue` публикуют per-conversation уведомления с deep-link переходом, а `sidebar-reconcile.js` и неблокирующий сниффер `resume-stream-recovery.js` восстанавливают статусы чатов после возврата в приложение.
* **Устойчивость хоста Android, Shizuku, DNS, распаковка и `env`:**
  * В `AndroidManifest.xml` добавлены `moe.shizuku.client.V3_SUPPORT`, `API_V23` и `ACCESS_WIFI_STATE`; в `VoiceForegroundService` добавлен `WifiManager.WifiLock`.
  * `DnsCollector` и `NetworkConfigWriter` исправляют VPN-изоляцию DNS и убирают флаг `rotate` из `resolv.conf`.
  * `CoreInstaller` сериализует распаковку mutex-блокировкой `INSTALL_LOCK`, `BootstrapExtractor` очищает полураспакованный префикс перед fallback, `OnboardingSeeder` обновляет неизменённый `AGENTS.md` по маркеру `.seeded.sha256`, а `env/scripts/sanitize_stage.py` убирает `__pycache__`/CRLF при сборке `env`.
* **WebView производительность, скролл терминала, PrismJS и складные экраны:**
  * Кэширование записи cookie в `csrf.js`, direct-DOM трансформы свайпа и swipe-ignore терминала в `patch_main.py`, инерционный touch-скролл в `terminal_scroll.js`, улучшенная контрастность и выделение в `code-readability.js`, а также `--agy-vvw` + адаптивный drawer для cover-экранов `< 420px`.
* **Продвинутый мультиаккаунт, Backup/Restore, контекст и глобальный поиск:**
  * **Quota Cooldown Switcher (`AccountVaultStore`):** отслеживание временного лимита квоты, подбор здорового профиля и однотапный баннер переключения (`#ag-quota-banner`).
  * **Backup & Restore + GitHub Sync (`BackupRestoreHelper`):** экспорт/импорт SAF ZIP по скоупам (`Skills`, `Conversations`, `Projects`, `Configs`) без секретов и опциональная синхронизация в GitHub repository по PAT (`0600`).
  * **Индикатор контекста (`context_meter/install.js`):** круговой SVG-индикатор заполнения контекстного окна и ручной/автоматический запуск `/compact` при достижении `85%`.
  * **Глобальный поиск по чатам (`ConversationSearchHelper` + `global_search/install.js`):** модал `Ctrl+K` / кнопка в шапке с быстрым поиском по транскриптам и переходом к нужному сообщению с подсветкой.

---

# Antigravity for Android v2.6.1

## Спецификация пакетов релиза

| Файл пакета | Идентификатор приложения | Порт рантайма | Описание |
| :--- | :--- | :--- | :--- |
| **`antigravity.apk`** | `com.agy` | 45157 | Стандартная редакция с нативным Bionic-рантаймом, ядром `v2.35.2`, Rust-утилитой `agy`, исправлениями SAF/планшетов и оптимизациями для средних устройств. |
| **`SHA256SUMS.txt`** | — | — | Криптографические контрольные суммы бинарных файлов. |

---

## Новые возможности и улучшения (v2.6.1)

* **Нативный бинарник `agy` (Rust) и защита окружения:**
  * Добавлен многофункциональный Rust-бинарник `agy` для `agy-fix-paths` и `agy-notify` (с резервным fallback и однопроходной фильтрацией).
  * Усилена изоляция резервных копий `agy-upgrade` и права доступа файлов демона `agy-daemon`.
* **Исправление `sandboxMode` для пресетов `Default` и `Auto` (`web/patch_main.py`):** отключён desktop `sandboxMode` (`sandboxMode:!1`), устранявший падение первого `run_command` с `fork/exec .../libloader.so: invalid argument` под Android SELinux.
* **Поддержка папок «Загрузки» в SAF (`SafPathResolver` + `DocumentsContractHelper`):** корректное разрешение числовых и `msd:` идентификаторов `com.android.providers.downloads.documents` через `ContentResolver` (`_data`, MediaStore API 29+ и `COLUMN_DISPLAY_NAME` в `Download/`).
* **Масштабирование интерфейса на планшетах (`tablet-scale.js` + `WebSettingsFactory`):** адаптивное сужение layout viewport через `<meta name="viewport">` (`1.2x` / `1.3x` / `1.4x` от `600px+` с сохранением `interactive-widget=resizes-content`), без затрагивания смартфонов и Desktop Mode.
* **Оптимизации для средних устройств и долгих сессий:**
  * Гранулярное определение ARMv8-расширений в `CoreEnvironment` (`parseCpuFeatures`, `buildArmGodebugFlags`, `asyncpreemptoff=1`) и отключение `--enable_sidecars` на бюджетных SoC/MT676x и устройствах с `< 4200 MiB` RAM.
  * Внутрисессионная ротация `core.log` (`CoreLogWriter.RotatingWriter`) и `daemon.log` (512 KB), переход `CommandHistory`/`LogRingBuffer` на `ArrayDeque`, буферизация `SystemGatewayServer` (`BufferedInputStream`), кэширование и debounce DNS (`NetworkConfigWriter`/`NetworkMonitorHolder`), адаптивный сон `agy-daemon` (`_compute_sleep_seconds`) и stat-кэш `tasks.json`.
  * Устойчивость WebView: `RENDERER_PRIORITY_BOUND`, автоматическое пересоздание WebView при `onRenderProcessGone`, cooldown для `trimMemory`, освобождение битмапа сплэша (`NativeSplashDotsView.releaseResources`), фильтрация мутаций в `touch_model_menu` и отключение `backdrop-filter` на `.surface-glass`.
* **Расширенные загрузки и смена сети:** расширение фильтров `onShowFileChooser` (`MainActivity.expandFileChooserMimeTypes`) для удобного выбора `.md`, `.json`, `.yaml` и навыков, а также grace-период (до 4 повторов при сетевой ошибке) для POST-запросов в `fetch-rewrite.js` при переключении Wi-Fi ↔ LTE.
* **Автоматизация CI:** добавлен workflow `.github/workflows/sync-core.yml` (`workflow_dispatch`) для скачивания, перепаковки и проверки обновлений `language_server` с открытием PR.

---

# Antigravity for Android v2.6.0

## Спецификация пакетов релиза

| Файл пакета | Идентификатор приложения | Порт рантайма | Описание |
| :--- | :--- | :--- | :--- |
| **`antigravity.apk`** | `com.agy` | 45157 | Стандартная редакция с нативным Bionic-рантаймом, ядром `v2.35.2`, Account Vault и ускоренным `pkg`. |
| **`SHA256SUMS.txt`** | — | — | Криптографические контрольные суммы бинарных файлов. |

---

## Новые возможности и улучшения (v2.6.0)

* **Быстрое переключение аккаунтов и Account Vault (`AccountVaultStore`):** автоматическое сохранение профилей и OAuth-токенов в защищённом хранилище с правами `0600`, раздел **Saved Accounts** и экран **Accounts** в настройках, мгновенная смена аккаунта без повторного входа (с резервным перезапуском ядра `restartCorePreservingRuntime` при необходимости).
* **Ускоренный менеджер пакетов `pkg` (`pkg_core.py` + `curl -Z --http2`):** перенос парсинга/индексации APT, разрешения зависимостей, проверки `SHA256` и безопасной установки `.deb` с переписыванием префиксов и симлинков в движок `pkg_core.py`, параллельная загрузка `curl -Z --parallel-max 6` с поддержкой HTTP/2, флаг `--keep-cache` и обновлённый приоритет зеркал (`packages-cf.termux.dev` первым).
* **Улучшения UX в чате и Android-интеграции:**
  * **Кликабельные пути и карточка установки APK (`mobile_bridge/paths.js` + `UriDispatcher`):** нажатие по `file://`-ссылкам, путям `/storage/emulated/...` в `<code>` или тегам вложений открывает карточку действий (`Install APK`, `Open`, `Open Folder`, `Copy`) с поддержкой `REQUEST_INSTALL_PACKAGES`.
  * **Расширенные вложения в композере (`patch_main.py`):** увеличен лимит текстовых файлов с 100 КБ до 10 МБ, добавлены расширения кода и конфигов (`.ts`, `.tsx`, `.jsx`, `.kt`, `.kts`, `.gradle`, `.yaml`, `.toml`, `.sh`, `.rs`, `.go`, `.java`, `.sql`, `.xml` и др.) и пропуск текстовых/JSON/octet-stream MIME-типов.
  * **Видео-бейджи и статус сети:** скрытие битых `data:video/*` миниатюр в `web_optimizations` с показом бейджа формата (`▶ MP4`) и баннер переподключения (`#ag-net-banner`) с экспоненциальным backoff в `bridge.core.js`.
  * **Пассивная проверка обновлений (`UpdateChecker`):** проверка `latest` релиза `fatxlist/antigravity-android` раз в 24 часа после готовности UI с кнопками «Download», «Later» и «Skip version».
* **Надёжность демона и логов:** файловая блокировка `fcntl.flock` (`daemon.lock`) и проверка командной строки PID в `agy-daemon`, а также ограничение количества сохранённых crash-отчётов в `CrashRecorder` (`MAX_CRASH_REPORTS = 10`).

---

# Antigravity for Android v2.5.2

## Спецификация пакетов релиза

| Файл пакета | Идентификатор приложения | Порт рантайма | Описание |
| :--- | :--- | :--- | :--- |
| **`antigravity.apk`** | `com.agy` | 45157 | Стандартная редакция с нативным Bionic-рантаймом (чистая версия без модификаций кода аутентификации). |
| **`SHA256SUMS.txt`** | — | — | Криптографические контрольные суммы бинарных файлов. |

> [!IMPORTANT]
> Начиная с `v2.5.2`, релизный APK подписывается отдельным release-ключом. При переходе с предыдущих сборок, подписанных `debug.keystore` (включая `v2.5.1`), Android не установит APK поверх старого — сохраните проекты, удалите старое приложение и установите `v2.5.2` начисто.

---

## Изменения и исправления (v2.5.2)

* **Релизная подпись и безопасность репозитория:** удалён `tools/debug.keystore` из индекса Git, в `.gitignore` добавлены `*.keystore` и `*.jks`.
* **DNS для Bionic Go-инструментов (`gh`, `go` и др.):** Bionic-мосты (`ShellBridgeInstaller` `BRIDGE_FORMAT = 6`, `pkg` и `00-env.sh`) очищают унаследованный от glibc-ядра токен `GODEBUG=netdns=go`, возвращая нативный DNS-резолвер Android.
* **CI и автоматизация релизов:**
  * Описание GitHub Release теперь автоматически берётся из `RELEASE_NOTES.md`, добавлен `concurrency` в `.github/workflows/build-and-release.yml`.
  * Добавлен скрипт `modules/builder/check_versions.py` для проверки согласованности версий между `config/app.env`, `README.md`, `README.ru.md`, `RELEASE_NOTES.md` и тегом релиза.
* **Тесты:** исправлено зависание `modules/core/tests/test_shims.py` на Android-хосте (`AGY_SHIM_NO_AM=1` и таймаут), а `test_all_modules.sh` синхронизирован с полным набором проверок CI.

---

## Предыдущие изменения (v2.5.1)

* **Устранена ложная ошибка `Antigravity Core Error` (`[lse_compat] INIT: installing kernel SIGILL handler`):** в `CoreEventWatcher.isFatalErrorLine()` диагностические сообщения инициализации `liblse_compat.so` (`INIT:` / `SUCCESS:`) отделены от реальных падений (`FATAL:`, `ERROR:`, `panic:`, `fatal error:`, `SIGSEGV`, необработанный `SIGILL`).
* **Настоящий full-bleed Edge-to-Edge без чёрных полос сверху и снизу:**
  * Убраны внешние системные отступы у `contentColumn`; системные инсеты (`systemBars | displayCutout`) передаются в `WebView` через `EdgeToEdge.passSafeAreasConsumeIme()`, а начальные CSS-переменные `--agy-inset-*` и `agy-extra-keys` предзагружаются в `<head>` (`AppHtmlInjector` / `AppLoader`) до первого кадра.
  * Унифицированы safe-area отступы в web-слое (`web_optimizations/bundle.js`, `mobile_bridge/controls.js`), выровнен базовый `--bg-main` в `web/index.html` (`#101010`), улучшена синхронизация живого цвета поверхности (`theme_sync` / `MainActivity`) и добавлен `android:resizeableActivity="true"`.
* **Плавная анимация клавиатуры (IME):**
  * Удалён постоянный `LAYER_TYPE_HARDWARE` с полноэкранного `WebView` (`WebViewFactory`), устранявший переаллокацию GPU FBO на каждом кадре ресайза.
  * `ImeInsetsAnimator` координирует `OnApplyWindowInsetsListener` и `WindowInsetsAnimation.Callback` (`onPrepare` + `DISPATCH_MODE_STOP`), исключая скачок до старта и отскок `requestApplyInsets()` в конце, а `web_optimizations` приостанавливает шторм `window.resize` / `ResizeObserver` и `--agy-vvh` на время анимации.

---

## Предыдущие изменения (v2.5.0)

### 1. Полноэкранный режим Edge-to-Edge (API 24–36)
* Добавлен нативный helper `EdgeToEdge` и обновлены `ActivityPainter`, версионированные стили `values-v27`..`values-v30` и темы системного сплэша (`SplashThemeDark` / `SplashThemeLight`): прозрачные status bar и navigation bar (на API 24–25 в светлой теме используется защитный скрим `LEGACY_LIGHT_SCRIM`), отключение системного контраста на API 29+, расширение под вырезы экрана (`shortEdges` / `always`) и корректное переключение полярности иконок.
* Обработка `WindowInsets` (`systemBars | displayCutout | ime`) внедрена в `MainActivity`, `ExtraKeysBarView` (плавное продление фона панели доп. клавиш под жестовую панель при закрытой клавиатуре), `LocalPreviewDialog` и `SplashOverlayHtml` (`viewport-fit=cover`, `env(safe-area-inset-*)`), а также в web-слой (`viewport.js`, `controls.js`, передача `--agy-inset-*` и `--agy-ime-bottom`).

### 2. Производительность, плавные анимации и навигация Android
* **Нативный сплэш + ленивый `WebView` для ошибок:** `SplashController` переведён на лёгкий `Canvas`-виджет `NativeSplashDotsView`; вспомогательный `WebView` создаётся лениво только при показе ошибок/перезапуска и освобождается при скрытии.
* **Плавная анимация клавиатуры (API 30+):** добавлен изолированный `ImeInsetsAnimator` на базе `WindowInsetsAnimation.Callback` для покадрового перемещения панели доп. клавиш и контента синхронно с IME.
* **Живая синхронизация цвета поверхности:** добавлен защищённый токеном мост `AndroidBridge.setSurfaceColor` + `ActivityPainter.applySurfaceColor`, синхронизирующий цвет окна и системных баров с реальным фоном Web UI (`theme_sync`).
* **Предиктивный жест «Назад» (API 33+):** добавлен `PredictiveBackHelper` и включён `android:enableOnBackInvokedCallback="true"` с сохранением совместимости `onBackPressed()` на API 24–32.

### 3. Стабильность, безопасность и автонастройка среды
* Исправлены коллизия кодов разрешений (`REQUEST_POST_NOTIFICATIONS`), потеря режима `MODE_SYSTEM` в `ThemeController`, гонки анимаций/watchdog и очистка `WebView` в `SplashController`, утечка `Activity` и очистка незавершённых файлов в `FileDownloader`, динамическое `INTERNAL_BROADCAST` разрешение в dev-сборках `VoiceForegroundService`, а также адресация уведомлений/Share Sheet через общий `HostActivityResolver`.
* Настроены автопоиск `JAVA_HOME`/`PATH` в `00-env.sh` и автоматический проброс бинарников OpenJDK (`java`, `javac`, `keytool` и др.) в `$PREFIX/bin` при установке через `pkg`.
* Удалён неиспользуемый код (`DeepLinkHandler`, `SplashLoadingHtml`), изолированы переменные окружения в MCP-тестах, и включена строгая проверка `javac` (`-Xlint:all,-deprecation,-options,-serial -Werror`).

---

## Предыдущие изменения (v2.4.1)

### 1. Поддержка встроенного веб-терминала и спавнера PTY (PR #19)
* **Низкоуровневый бинарный патч PTY-шеллы:** Устранено аварийное завершение терминала из-за отсутствия `/bin/bash` на Android. Реализован модульный бинарный патч с сохранением длины строки (`/bin/bash` ➔ `/bin///sh`, ровно 9 байт), безопасно перенаправляющий запросы спавнера ядра в системный шелл Android без сдвига смещений ELF-секций.
* **Приоритетная иерархия `$SHELL` в супервизоре процесса (`CoreEnvironment`):** Вместо жестко заданного `runtime/bin/bash` выстроена отказоустойчивая цепочка разрешения шелла:
  1. `$PREFIX/bin/bash` (полноценный bash окружения пользователя со всей поддержкой `.bashrc`, автодополнения и истории);
  2. `runtime/bin/bash` (встроенный bridge-рантайм);
  3. `/system/bin/sh` (гарантированный системный шелл Android).
* **Эмуляция терминала и база `terminfo`:** В окружение процесса добавлен экспорт `TERM=xterm-256color` и автоматическое подключение каталога `TERMINFO` из `$PREFIX/share/terminfo`, что предотвращает артефакты и искажения цветов и управляющих последовательностей ANSI в интерактивных консольных программах (`nano`, `htop`, mc).

### 2. Повышение стабильности локальной сборки пакетов (AAPT)
* В этапы сборки ресурсов `modules/builder/02_r_java.sh` и `modules/builder/06_package.sh` добавлен экспорт `export ANDROID_DATA="${ANDROID_DATA:-/data}"`. Это устраняет сбои компилятора `aapt` с кодом `SIGABRT (134)` при сборке APK непосредственно внутри ARM64 Android userspace.

---

## Ранее реализованные ключевые возможности (v2.4.0)

### 1. Безопасность и изоляция данных (Issue #6)
* Из релизных сборок полностью удален атрибут `android:debuggable="true"`.
* Устранена уязвимость, позволявшая локальному пользователю или стороннему приложению через `run-as com.agy` считывать OAuth-токены сессий и внутренние файлы конфигурации.
* Флаг отладки изолирован исключительно в dev-сборке (`com.agy.dev`).

### 2. Системный диалог выбора файлов (Issue #8)
* Устаревший ограниченный интерфейс Storage Access Framework (SAF) заменен на нативный системный Intent-селектор Android.
* Обеспечен прямой доступ к файлам, изображениям, видео и архивам из Галереи, Google Фото и любых сторонних файловых менеджеров.
* Реализовано автоматическое сохранение постоянных разрешений на чтение (`Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION`).

### 3. Совместимость с процессорами архитектуры ARMv8.0-A
* Добавлена библиотека динамической эмуляции атомарных инструкций `liblse_compat.so` и низкоуровневый перехватчик `sigill_handler`.
* Устранены аварийные завершения с кодом `SIGILL: illegal instruction` на устройствах с чипсетами Qualcomm Snapdragon 680/685 (Cortex-A53 / Redmi Note 12).

### 4. Оптимизация авторизации OAuth
* Полностью устранен дисковый опрос (polling с интервалом 80 мс) и создание промежуточных файлов при входе в учетную запись.
* Захват URL авторизации переведен на прямой перехват стандартного потока вывода ядра (stdout) с мгновенной отправкой Intent в системный браузер.

### 5. Аппаратный интерфейс фонарика
* Добавлена консольная утилита управления вспышкой камеры: `torch on` / `torch off`.

### 6. Фоновый планировщик задач (`agy-daemon`)
* Реализован системный микро-демон (<10 МБ RAM, 0% CPU в режиме ожидания) для выполнения отложенных и периодических задач по расписанию (cron, интервалы).
* Добавлена поддержка отслеживания изменений файлов и отправка нативных уведомлений в панель Android через `agy-notify`.

### 7. Диагностика запуска ядра
* В интерфейс ошибки инициализации сервера добавлены действия «Copy Logs» и «Save Logs» для быстрого экспорта журнала сбоя в буфер обмена или файл.

### 8. Модульная структура конвейера сборки
* Исходный код разнесен по изолированным модулям: `modules/patches`, `modules/runner`, `modules/builder`.
* Внедрена аргументная передача параметров компиляторам `@java_sources.txt` и `@class_files.txt`, исключающая ошибку переполнения буфера командной строки ядра Linux (`ARG_MAX` / `E2BIG`).

---

## Обновление и совместимость

Все сборки подписаны постоянным ключом проекта. Обновление устанавливается поверх предыдущих версий 2.x без удаления приложения. Пользовательские проекты в каталоге `Documents`, рабочее окружение и сессии полностью сохраняются.
