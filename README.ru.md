<div align="center">

  <p>
    <a href="README.md">English</a> &nbsp;&bull;&nbsp; <b>Русский</b>
  </p>

  <br/>

  <img src="docs/assets/logo.png" alt="Antigravity" width="88" height="88" style="border-radius: 20px;" />

  # Antigravity для Android

  **Автономная среда разработки на базе ИИ, работающая нативно на Android и ARM64.**

  [![Android](https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://android.com)
  [![Arch](https://img.shields.io/badge/ARM64-v8.0--A%2B-blue?style=flat-square)](https://arm.com)
  [![Release](https://img.shields.io/badge/Версия-2.10.2-blueviolet?style=flat-square)](https://github.com/fatxlist/antigravity-android/releases)
  [![Core](https://img.shields.io/badge/Ядро-v2.37.0-0A7EA4?style=flat-square)](modules/core)
  [![CI](https://github.com/fatxlist/antigravity-android/actions/workflows/build-and-release.yml/badge.svg)](https://github.com/fatxlist/antigravity-android/actions/workflows/build-and-release.yml)
  [![License](https://img.shields.io/badge/Лицензия-Apache_2.0-orange?style=flat-square)](LICENSE)

  <p>
    <a href="#обзор">Обзор</a> &nbsp;&bull;&nbsp;
    <a href="#основные-возможности">Возможности</a> &nbsp;&bull;&nbsp;
    <a href="#безопасность-и-укрепление-архитектуры">Безопасность</a> &nbsp;&bull;&nbsp;
    <a href="#быстрый-старт">Быстрый старт</a> &nbsp;&bull;&nbsp;
    <a href="#сборка-подпись-и-тестирование">Сборка</a> &nbsp;&bull;&nbsp;
    <a href="#структура-проекта">Структура</a>
  </p>

  <br/>

  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/hero_dark.png">
    <source media="(prefers-color-scheme: light)" srcset="docs/assets/hero_light.png">
    <img alt="Интерфейс Antigravity" src="docs/assets/hero_dark.png" width="100%" style="border-radius: 12px; border: 1px solid rgba(128,128,128,0.2);" />
  </picture>

</div>

---

## Обзор

**Antigravity для Android** переносит автономное агентное программирование прямо на мобильное устройство.

Никаких PRoot, chroot или накладных расходов виртуализации. Antigravity исполняется **нативно в пространстве пользователя Android (Bionic)** с glibc-загрузчиком для встроенного `language_server`, раскрывая полную скорость накопителей UFS и физических ядер CPU. Агент на базе моделей Gemini и внешних провайдеров анализирует репозитории, правит код по всему дереву проекта, использует инструменты терминала/браузера и запускает тесты прямо на устройстве.

---

## Основные возможности

* **Ядро и веб-слой v2.36.0:** Обновлённый `language_server` и веб-бандл с динамическими бинарными патчами (`pidfd`, `sigprocmask`, `sandbox_bypass`, масочный `crash_suppressor`, редирект `/etc/hosts`), CI-автопроверкой обновлений (`auto-update.yml`), VPN-безопасным DNS (`resolv.conf` без `rotate`), умным приоритетом фонового WebView (`MAX_WATCHES = 4` + 15 с grace-таймер) и нативным ConnectRPC-мониторингом завершения ходов + синхронизацией сайдбара.
* **Нативный Rust `agy` и CloudCode-прокси:** Многофункциональный бинарник (`native/agy`) для `agy-fix-paths`, `agy-notify` и локального CloudCode-прокси под DeepSeek и OpenAI-совместимые внешние модели.
* **Нативные MCP-серверы и плагинная авторизация:** Автоматическая настройка `agy-mcp-android`, `agy-mcp-browser` (`chrome_devtools`) и `plugins/github` в `~/.gemini/config/` вместе с `agy-plugin-env` / `agy-git-credential`, GitHub Device Flow (RFC 8628), Google OAuth в redirect-режиме (`prompt=select_account`) и неразрушающий Swarm UI sidecar (`plugins/swarm` + кнопка быстрого открытия + `nodejs-lts`).
* **Мобильный UX:** Дашборд квот для нескольких аккаунтов (прогресс-бары 5h/7d, таймеры сброса, бейдж `Best available`), расширенный Backup & Restore (`.agents/skills`, плагины, строгое исключение секретов), пошаговая навигация «Назад» + защита двойным нажатием за 2 с, безопасное удаление папки проекта (`ProjectFolderDeleter`) и прямой in-app OTA-установщик APK с проверкой SHA-256 (`UpdateChecker`).
* **Шлюз и микро-демон:** Многопоточный `SystemGatewayServer` (`doctor`/`repair`, асинхронные задачи `exec_*`, `daemon_alarm_sync`, `daemon_boot_autostart`, кликабельные уведомления), пробуждение из Doze и опциональный автозапуск после загрузки (`DaemonAlarmReceiver`, `BootCompletedReceiver`), ограниченная ротация `CrashRecorder` и легковесный `agy-daemon` (`flock`, ConnectRPC-диспетчеризация, cron/file/GitHub триггеры, watchdog `resolv.conf`).
* **Поддержка ARMv8.0-A:** Прозрачная эмуляция атомиков и SIMD (`liblse_compat.so` с флагом `SA_ONSTACK`), совместимость системных вызовов seccomp (`faccessat`/`fchmodat`) и перенацеливание PTY-оболочки.
* **Встроенный `pkg` и опциональный Shizuku:** Ускоренный менеджер пакетов Termux (`pkg_core.py`, параллельная загрузка `curl -Z --http2`, `--keep-cache`), а также необязательный ADB-доступ (`uid=2000`) через Shizuku без root.

---

## Безопасность и укрепление архитектуры

* **Аутентификация локального шлюза:** Для каждой установки генерируется 256-битный токен в `files/logs/gateway.token` (права `0600`), проверяемый за константное время через заголовки `X-Agy-Gateway-Token` или `Authorization: Bearer` во всех клиентах (`/gateway/*`, `agy-mcp-android`, `agy-mcp-browser`, `agy-notify`, Python CLI/bridge).
* **Certificate Pinning на Loopback:** Callback-запросы апрувов и ConnectRPC в `ApprovalActionReceiver` привязаны к встроенному сертификату `res/raw/agy_core_cert` и строго проверяют loopback-хост (`127.0.0.1` / `localhost`) через `CoreReadyProbe.configurePinnedLoopbackTls`.
* **Строгая изоляция `AppFileProvider`:** Отказ при отсутствии `Context`, исключён широкий доступ ко всему `appDataDir`, а пути `.gemini`, `logs/gateway.token`, `logs/core.state.json`, `logs/approvals.json`, `shared_prefs` и `databases` заблокированы явным deny-листом.
* **Изоляция установок и лимиты процессов:** `OnboardingSeeder` подменяет шаблонный UUID на уникальный `UUID.randomUUID()` при первичной инициализации; `RishExecutor` ограничивает выполнение команд таймаутом 60 с (`destroyForcibly()`) и буфером 256 КБ; `agy-upgrade` защищён от shell/Python-инъекций (`<< 'PYEOF'`, переменные окружения, `printf %q`).
* **Fail-closed подпись релизов и отказ от обхода ограничений:** Модули и сборки для обхода проверок учётной записи/региона удалены. Релизная сборка `build.sh` завершается ошибкой, если не заданы учётные данные подписи `AGY_RELEASE_*` (для локальной отладки используйте `--dev` или `--allow-debug-sign`).

---

## Быстрый старт

1. **Скачайте `antigravity.apk`** со страницы [Releases](https://github.com/fatxlist/antigravity-android/releases) (или из артефактов GitHub Actions CI).
2. **Выдайте разрешения:**
   * Доступ **«Ко всем файлам»** (`MANAGE_EXTERNAL_STORAGE`) для работы с проектами и загрузками на Android 11+.
   * Разрешение на **уведомления** на Android 13+ (`POST_NOTIFICATIONS`) для интерактивных апрувов и фоновых задач.
   * *(Опционально)* Подключите **Shizuku** для привилегий ADB (`uid=2000`) без root.
3. **Установите рабочее окружение** в терминале или через агента:
   ```bash
   pkg update && pkg install git python nodejs
   ```

---

## Сборка, подпись и тестирование

### Сборка APK

```bash
# Dev-сборка для отладки (com.agy.dev, порт 45158, debuggable):
bash build.sh --dev

# Локальная релизная сборка с debug.keystore (только для тестирования на своём устройстве):
bash build.sh --allow-debug-sign

# Продакшен-сборка (dist/antigravity.apk; без переменных окружения прерывается ошибкой):
export AGY_RELEASE_KEYSTORE=/path/to/release.keystore
export AGY_RELEASE_KEY_ALIAS=release_alias
export AGY_RELEASE_KEY_PASS=...
export AGY_RELEASE_STORE_PASS=...
bash build.sh
```

> [!IMPORTANT]
> Для публикации теговых релизов (`v*`) в GitHub Actions необходимо задать секреты репозитория: `AGY_RELEASE_KEYSTORE_B64`, `AGY_RELEASE_KEY_ALIAS`, `AGY_RELEASE_KEY_PASS` и `AGY_RELEASE_STORE_PASS`. Не распространяйте APK, собранные с `--allow-debug-sign`, как продакшен-релизы. Описание релиза берётся из `RELEASE_NOTES.md`, а совпадение версий с `config/app.env` проверяет `modules/builder/check_versions.py`.

### Автоматические тесты

```bash
# Полный прогон всех локальных проверок и E2E-теста ядра:
bash test_all_modules.sh

# Отдельные наборы проверок (выполняются локально перед пушем/релизом):
python3 modules/builder/check_versions.py
bash modules/core/tests/run_all.sh
bash modules/patches/tests/run_all.sh
bash modules/io/tests/run_all.sh
bash modules/env/tests/run_all.sh
bash modules/builder/tests/run_all.sh
cargo test --manifest-path native/agy/Cargo.toml
python3 -B -m unittest discover -s env/tests -v
bash env/build.sh assets && bash env/tests/invariant
bash web/build.sh && bash web/tests/selftest.sh && node web/tests/test_split_main.mjs && node web/tests/test_web_patches.mjs
bash app/src/test/run_java_tests.sh
```

---

## Структура проекта

```text
antigravity-android/
├── .github/workflows/  # Релизная сборка APK (теги v*/вручную) и ручная синхронизация ядра
├── config/             # Константы приложения (app.env, tools.env) и правила проекта
├── modules/            # Модульная архитектура ядра
│   ├── core/           # Исходный бинарник ядра, glibc-линковщик, шимы, сиды, SHA-256
│   ├── patches/        # Движок совместимости ядра (seccomp, SIGILL, resolv, failfast, PTY, sandbox)
│   ├── io/             # Шина ввода-вывода (I/O Bus): event broker, FIFO, сокеты
│   ├── env/            # Резолвер путей, защищённый bridge-клиент, диагностика, CLI
│   ├── builder/        # Сборщик APK без Gradle (javac, D8, aapt, align.py, fail-closed подпись)
│   └── runner/         # Подготовка рантайма, health probe, auto-update, E2E-тест
├── app/                # Android-хост
│   ├── src/main/       # Нативный сплэш, WebView, шлюз, уведомления, мосты MCP/Shizuku
│   └── src/test/       # Host-JVM unit-тесты (UnitTests.java, run_java_tests.sh)
├── native/agy/         # Многофункциональный Rust-бинарник (fix-paths, notify, CloudCode-прокси)
├── plugins/            # Встроенные плагины Antigravity (github, swarm)
├── web/                # Веб-интерфейс, восстановление SSE, синхронизация тем, BiDi, Desktop Mode
├── env/                # Bionic userspace, оверлей Termux, менеджер pkg, agy-daemon, liblse_compat
├── docs/assets/        # Скриншоты и графические ресурсы
├── RELEASE_NOTES.md    # Описание изменений для теговых CI-релизов
├── build.sh            # Корневой скрипт сборки APK
└── test_all_modules.sh # Полный раннер модульных тестов
```

> [!TIP]
> Каждый модуль в `modules/`, `app/`, `web/`, `env/`, `native/agy/` и `plugins/` содержит собственный файл `README.md` с подробной технической документацией.

---

<div align="center">
  <sub>Лицензия <a href="LICENSE">Apache 2.0</a> &bull; Форк репозитория <a href="https://github.com/werdio325-png/antigravity-android">werdio325-png/antigravity-android</a></sub>
</div>
