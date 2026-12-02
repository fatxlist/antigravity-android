# Antigravity for Android v2.10.0

## Пакеты релиза

| Файл | Описание |
| :--- | :--- |
| **`antigravity.apk`** | Стандартная редакция (`com.agy`), ядро `v2.37.0`. |
| **`SHA256SUMS.txt`** | Контрольные суммы (используются встроенным OTA-установщиком). |

---

## Что нового (v2.10.0)

* **Ядро v2.37.0 и окружение:** обновление ядра и веба до `v2.37.0`, поддержка разделённого Termux-пакета `npm`, dockerless GitHub MCP (`agy-mcp-github`) с автомиграцией и диагностика PTY/Node для Android 17 в `DoctorHandler`.
* **Авто-фэйловер аккаунтов:** автоматическое переключение на запасной аккаунт при HTTP 429 / исчерпании квоты с cooldown и защитой от циклов.
* **Нативный Rust-мультиколл (`agy`):** перенос `agy-plugin-env`, `agy-git-credential`, `runtime/bin`-мостов (относительные симлинки, `BRIDGE_FORMAT = 9`), stdio MCP-серверов (`android`, `browser`, `github` с Keep-Alive `GatewayClient`), `agy-daemon` (`inotify` + `poll`), `pkg-core` (интеграция в `pkg` с fallback при `AGY_DISABLE_NATIVE=1`) и параллельный `fix-paths --normalize-crlf`.
* **CloudCode Proxy:** фиксация upstream `CLOUDCODE_DAILY`, 2x транспортных ретрая и отключение протухающего upstream-пула соединений; быстрый байпас `memchr::memmem`, пул из 16 воркеров, входящий HTTP/1.1 Keep-Alive и `opt-level = "s"`.
* **Производительность WebView и Java-хоста:** единый `window.__AG_DOM_HUB__` (`MutationObserver` + rAF) для 7 патчей, ленивые словари RU/ZH и инкрементальный обход `i18n`; потоковая распаковка bootstrap с `DigestInputStream`, расширенный кэш `LocalAssetServer` (256 KiB / 4 MiB), Keep-Alive в `SystemGatewayServer`, zero-alloc `CoreEventWatcher` и 256 KiB `IoUtil.pipe`.
