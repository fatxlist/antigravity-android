<div align="center">

  <p>
    <a href="README.md">English</a> &nbsp;&bull;&nbsp; <b>Русский</b>
  </p>

  <img src="docs/assets/logo.png" alt="Antigravity" width="88" height="88" style="border-radius: 20px;" />

  # Antigravity для Android

  **Автономный ИИ-агент для программирования, который работает прямо на телефоне. Без PRoot, chroot и виртуальных машин.**

  [![Android](https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://android.com)
  [![Arch](https://img.shields.io/badge/ARM64-v8.0--A%2B-blue?style=flat-square)](https://arm.com)
  [![Release](https://img.shields.io/badge/Версия-2.10.6-blueviolet?style=flat-square)](https://github.com/fatxlist/antigravity-android/releases)
  [![Core](https://img.shields.io/badge/Ядро-v2.43.1-0A7EA4?style=flat-square)](modules/core)
  [![Build](https://github.com/fatxlist/antigravity-android/actions/workflows/build-and-release.yml/badge.svg)](https://github.com/fatxlist/antigravity-android/actions/workflows/build-and-release.yml)
  [![License](https://img.shields.io/badge/Лицензия-Apache_2.0-orange?style=flat-square)](LICENSE)

  <p>
    <a href="#обзор">Обзор</a> &nbsp;&bull;&nbsp;
    <a href="#как-это-работает">Как это работает</a> &nbsp;&bull;&nbsp;
    <a href="#возможности">Возможности</a> &nbsp;&bull;&nbsp;
    <a href="#безопасность">Безопасность</a> &nbsp;&bull;&nbsp;
    <a href="#быстрый-старт">Быстрый старт</a> &nbsp;&bull;&nbsp;
    <a href="#разработка">Разработка</a> &nbsp;&bull;&nbsp;
    <a href="#структура-проекта">Структура</a>
  </p>

  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/hero_dark.png">
    <source media="(prefers-color-scheme: light)" srcset="docs/assets/hero_light.png">
    <img alt="Интерфейс Antigravity" src="docs/assets/hero_dark.png" width="100%" style="border-radius: 12px; border: 1px solid rgba(128,128,128,0.2);" />
  </picture>

</div>

---

## Обзор

Antigravity для Android запускает официального агента Antigravity **прямо в пользовательском пространстве Android (Bionic)**. Бинарник `language_server` стартует через встроенный glibc-загрузчик, поэтому между агентом и железом нет слоя эмуляции.

Агент работает на Gemini и на внешних моделях с OpenAI-совместимым API (DeepSeek и другие). Он читает репозитории, правит код по всему дереву проекта, запускает инструменты терминала и браузера и гоняет тесты, и всё это на самом устройстве.

| | |
| :--- | :--- |
| **Нативно** | Без PRoot, chroot и виртуализации. Полная скорость накопителя UFS и ядер CPU. |
| **Совместимо** | Прозрачная эмуляция атомиков LSE и SIMD для устройств ARMv8.0-A. |
| **Автономно** | Свой менеджер пакетов `pkg`, MCP-серверы, фоновый демон и вспомогательный Rust-бинарник. |
| **Без Gradle** | APK собирается обычными `javac`, D8 и `aapt`, на телефоне или в CI. |

---

## Как это работает

```mermaid
flowchart LR
    UI["WebView UI<br/>(web/)"] <-->|"loopback"| APP["Android-приложение<br/>(app/)"]
    APP -->|"запускает"| CORE["language_server<br/>патчи, glibc-загрузчик<br/>:45157"]
    APP --- GW["SystemGatewayServer<br/>:45160"]
    GW --- MCP["MCP-серверы<br/>android-device, chrome_devtools"]
    GW --- DAEMON["agy-daemon<br/>cron, файловые и GitHub-триггеры"]
    CORE -->|"запросы CloudCode"| PROXY["Rust-прокси CloudCode<br/>:45162"]
    PROXY --> MODELS["Gemini и внешние модели"]
```

При сборке `modules/patches` применяет к исходному ядру бинарные патчи, найденные по сигнатурам инструкций (системные вызовы, обработка SIGILL, DNS, PTY, sandbox). Пропатченный runtime попадает в APK вместе с веб-бандлом и окружением `env/`.

---

## Возможности

### Рантайм агента

* **Пропатченное ядро.** Динамические бинарные патчи без фиксированных смещений (`faccessat`, `fchmodat`, `pidfd`, `sigill`, `sigprocmask`, `resolv`, `failfast`, `pty_shell`, `sandbox`). Если патч не находит свою сигнатуру, сборка останавливается с ошибкой.
* **Внешние модели.** Локальный Rust-прокси CloudCode обслуживает DeepSeek и OpenAI-совместимые эндпоинты, в настройках есть панель External Models.
* **Мультиагентные рои.** Swarm UI sidecar (`plugins/swarm`) с кнопкой быстрого открытия.

### Мобильный интерфейс

* **Дашборд квот** для нескольких аккаунтов: прогресс-бары 5h/7d, таймеры сброса, подсказка `Best available`.
* **Резервное копирование и восстановление** скиллов, плагинов и настроек. Секреты в копию не попадают.
* **Навигация и управление:** пошаговая кнопка «Назад» с защитой от двойного нажатия, панель Extra-Keys, Desktop Mode, предпросмотр localhost, меню «Поделиться» Android, голосовой режим.
* **OTA-обновления внутри приложения.** `UpdateChecker` ставит новый APK после проверки SHA-256.
* **Экономия батареи.** `CoreServerService` сам останавливается при простое. Пробуждение из Doze и автозапуск после загрузки включаются вручную.

### Инструменты и автоматизация

* **MCP-серверы** `agy-mcp-android` и `agy-mcp-browser` (`chrome_devtools`) настраиваются автоматически в `~/.gemini/config/`.
* **Плагин GitHub:** Device Flow (RFC 8628), `agy-plugin-env` и `agy-git-credential`.
* **`agy-daemon`:** лёгкий планировщик с одиночным экземпляром на `flock`, триггерами cron, файлов и GitHub и запуском задач через ConnectRPC.
* **`pkg`:** менеджер пакетов, совместимый с Termux, с параллельной загрузкой по HTTP/2.
* **Shizuku (по желанию)** даёт команды уровня ADB (`uid=2000`) без root.
* **Rust-бинарник `agy`** (`native/agy`) содержит `agy-fix-paths`, `agy-notify`, прокси CloudCode и другие утилиты.

---

## Безопасность

| Область | Что сделано |
| :--- | :--- |
| **Локальный шлюз** | Для каждой установки создаётся 256-битный токен в `files/logs/gateway.token` (`0600`). Он сравнивается за константное время в каждом вызове `/gateway/*`. |
| **TLS на loopback** | Колбэки подтверждений и ConnectRPC привязаны к сертификату текущего процесса ядра и принимают только `127.0.0.1` и `localhost`. |
| **Доступ к файлам** | `AppFileProvider` при ошибке закрывает доступ и блокирует `.gemini`, `gateway.token`, `core.state.json`, `approvals.json`, `shared_prefs` и `databases`. |
| **Лимиты процессов** | `RishExecutor` ограничен таймаутом 60 с и буфером вывода 256 КБ. `agy-upgrade` защищён от shell- и Python-инъекций. |
| **Идентичность установки** | `OnboardingSeeder` создаёт уникальный UUID для каждой установки. |
| **Подпись релизов** | Релизная сборка не запустится без явных `AGY_RELEASE_*`. Для подписи debug-ключом нужен `--dev` или `--allow-debug-sign`. |

---

## Быстрый старт

1. **Скачайте `antigravity.apk`** со страницы [Releases](https://github.com/fatxlist/antigravity-android/releases).
2. **Установите его** и выдайте разрешения:
   * **«Доступ ко всем файлам»** (`MANAGE_EXTERNAL_STORAGE`) на Android 11+, для проектов и загрузок.
   * **Уведомления** (`POST_NOTIFICATIONS`) на Android 13+, для запросов подтверждения и фоновых задач.
   * *(Необязательно)* **Shizuku** для привилегий уровня ADB.
3. **Поставьте нужные инструменты** во встроенном терминале или попросите агента:
   ```bash
   pkg update && pkg install git python nodejs
   ```

**Требования:** Android 7.0+ (API 24), ARM64 (ARMv8.0-A или новее).

| Порт | Назначение |
| :--- | :--- |
| `45157` | Сервер ядра (релиз). Для dev-редакции `45158`. |
| `45160` | `SystemGatewayServer`. Для dev-редакции `45161`. |
| `45162` | Прокси CloudCode. Для dev-редакции `45163`. |

Эти порты зарезервированы. Свои dev-серверы запускайте на `127.0.0.1` и портах `3000`, `5173`, `8000` или `8080`.

---

## Разработка

### Сборка APK

```bash
bash build.sh --dev                # dev-редакция для отладки (com.agy.dev), dist/antigravity-dev.apk
bash build.sh --allow-debug-sign   # релизный пакет с debug-ключом, только для локальной проверки
bash build.sh                      # продакшен-релиз, нужны переменные AGY_RELEASE_*
```

Переменные для продакшен-подписи: `AGY_RELEASE_KEYSTORE`, `AGY_RELEASE_KEY_ALIAS`, `AGY_RELEASE_KEY_PASS`, `AGY_RELEASE_STORE_PASS`.

> [!IMPORTANT]
> Сборки с `--allow-debug-sign` нельзя распространять как продакшен-релизы.

### Тесты

Тесты запускаются локально перед пушем. В CI их нет.

```bash
bash test_all_modules.sh   # все наборы проверок и живой запуск ядра (E2E)
```

Скрипт проверяет совпадение версий, `modules/*`, Rust-крейт, `env/`, веб-бандл и Java-тесты. Каждый набор можно запустить отдельно, точные команды лежат в `test_all_modules.sh`.

### Обновление ядра

```bash
python3 modules/runner/auto_update.py check   # сравнить с последней сборкой upstream
python3 modules/runner/auto_update.py apply   # скачать, пропатчить, обновить спецификации, суммы и бейджи
bash web/build.sh                             # пересобрать веб-бандлы, проверить предупреждения [web-patch]
bash test_all_modules.sh                      # полная проверка вместе с живым запуском ядра
```

Если после релиза upstream бинарный патч или веб-якорь перестал совпадать, `apply` остановится с ошибкой. Поправьте сигнатуру в `modules/patches` или якорь в `web/patch_main.py` и запустите заново.

### CI

GitHub Actions нужен только для сборки:

| Workflow | Запуск | Что делает |
| :--- | :--- | :--- |
| `build-and-release.yml` | тег `v*` или вручную | Собирает `antigravity.apk`, для тегов публикует релиз. |
| `auto-update.yml` | вручную | Синхронизирует ядро upstream и открывает PR. |
| `sync-core.yml` | вручную | Синхронизирует конкретную версию и build ID upstream. |

Для релизов по тегам нужны секреты `AGY_RELEASE_KEYSTORE_B64`, `AGY_RELEASE_KEY_ALIAS`, `AGY_RELEASE_KEY_PASS` и `AGY_RELEASE_STORE_PASS`. Описание релиза берётся из `RELEASE_NOTES.md`, а `modules/builder/check_versions.py` проверяет, что версии совпадают с `config/app.env`.

---

## Структура проекта

```text
antigravity-android/
├── app/                # Android-хост: сплэш, WebView, шлюз, уведомления, мосты MCP/Shizuku
├── web/                # Веб-интерфейс, патчер бандла upstream, восстановление SSE, темы, Desktop Mode
├── native/agy/         # Rust-бинарник (fix-paths, notify, прокси CloudCode)
├── env/                # Bionic userspace, оверлей Termux, pkg, agy-daemon, liblse_compat
├── modules/
│   ├── core/           # Исходное ядро, glibc-загрузчик, шимы, сиды, манифест SHA-256
│   ├── patches/        # Бинарный патчер (syscalls, SIGILL, resolv, failfast, PTY, sandbox)
│   ├── io/             # Шина ввода-вывода: event broker, FIFO, сокеты
│   ├── env/            # Резолвер путей, защищённый bridge-клиент, диагностика, CLI
│   ├── builder/        # Сборщик APK без Gradle с fail-closed подписью
│   └── runner/         # Подготовка рантайма, health probe, автообновление ядра, E2E-тест
├── plugins/            # Встроенные плагины (github, swarm)
├── config/             # Константы приложения (app.env, tools.env) и правила агента
├── .github/workflows/  # Релизная сборка и ручная синхронизация ядра
├── docs/assets/        # Логотип и скриншоты
├── build.sh            # Точка входа сборки APK
└── test_all_modules.sh # Полный локальный прогон тестов
```

> [!TIP]
> В каждой папке выше есть свой `README.md` с интерфейсами, инвариантами и командами проверки.

---

<div align="center">
  <sub>Лицензия <a href="LICENSE">Apache 2.0</a> &bull; Форк <a href="https://github.com/werdio325-png/antigravity-android">werdio325-png/antigravity-android</a></sub>
</div>
