# Antigravity for Android v2.8.0

## Пакеты релиза

| Файл | Описание |
| :--- | :--- |
| **`antigravity.apk`** | Стандартная редакция (`com.agy`), ядро `v2.36.0`. |
| **`SHA256SUMS.txt`** | Контрольные суммы (используются встроенным OTA-установщиком). |

---

## Что нового (v2.8.0)

* **Обновления:** прямой In-App OTA (загрузка APK, fail-closed проверка SHA-256, установка через системный установщик) и превью changelog.
* **Патчи ядра:** `sigprocmask` (сохранение `SIGILL` через `posix_spawn`) и `sandbox_bypass` (`isSandboxEnabled` -> false, bwrap не работает на Android).
* **Сеть:** DNS-guard больше не затирает VPN `resolv.conf`; восстановление WebView после смены сети; `X-Sidecar-Token` для sidecar-прокси; `blob:`/`data:` subframes.
* **Авторизация:** Plugin OAuth в redirect-режиме, принудительный выбор Google-аккаунта, GitHub Device Flow (RFC 8628), `agy-plugin-env` + `agy-git-credential`, плагин `github`.
* **UX:** пошаговая навигация «Назад» + double-back; Swarm UI с кнопкой быстрого открытия; мобильная вёрстка Plugins/MCP; безопасное удаление папки проекта; расширенный Backup (`.agents/skills`, плагины, исключение секретов).
* **Аккаунты:** дашборд квот 5h/7d с таймером сброса и бейджем «Best available».
* **Фон:** умный приоритет WebView (15 с grace), `MAX_WATCHES = 4` с вытеснением старейшего; `agy-daemon` просыпается из Doze (AlarmManager), опциональный автозапуск после загрузки.
