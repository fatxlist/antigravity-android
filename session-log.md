# Session Log

## Current State
- [x] Починить отображение и логирование TanStack Router ErrorBoundary (`vva` в `web/patch_main.py` + `detect-ui.js`) и персистентный лог JS-ошибок (`$HOME/logs/js_errors.log` в `AgyWebChromeClient.java`) — коммит `d4007d9`, run `52188747198`
- [x] Найти и исправить падение `TypeError: _out[(_out.length - 1)].slice is not a function` в стриминг-троттлинге `CodeBlock` (`web/patch_main.py`) + регрессионный Node-тест — коммит `181b832`, run `52271763836`, APK установлен и проверен вживую (`lastUpdateTime=2026-12-28 14:13:45`)
- [ ] Проверить нефатальный `Uncaught ReferenceError: Prism is not defined` на `:24` из `js_errors.log` (появляется до ленивого `ensurePrism()`)
- [ ] Прогнать живой стриминг длинного блока кода (>512 символов быстрее 320 мс) в новой сборке

---

## 2026-12-28 10:15 UTC
- **Сделано:**
  - Проанализирован скрин и логи (`core.log`, `core.prev.log`, `crashes/`, `logcat`): выяснено, что `vva` залезал под статус-бар из-за отсутствия safe-area отступов, `onCatch` глотал ошибку мимо `error-capture.js`, `logcat` вымывался SELinux audit-спамом, а натив не писал JS-ошибки на диск.
  - Реализован патч `_patch_error_boundary_ui` в `web/patch_main.py` (safe-area отступы, раскрытый по умолчанию стек, `Copy`, `Reload`, `window.__agLastUiError`, `console.error("[ErrorBoundary] ...")`, `data-agy-error-boundary="1"`).
  - В `web/src/patches/startup_ready/detect-ui.js` исключён `[data-agy-error-boundary="1"]` из признаков готового UI.
  - В `app/src/main/java/com/agy/ui/webview/AgyWebChromeClient.java` добавлено ленивое сохранение `ERROR`-сообщений (кроме `ResizeObserver loop`) в `$HOME/logs/js_errors.log` через существующий `CoreLogWriter` (`256 KB`, ротация в `.old`).
  - После сборки и установки `d4007d9` (run `52188747198`) новый ErrorBoundary и `js_errors.log` сразу поймали реальное падение `TypeError: _out[(_out.length - 1)].slice is not a function` в `main-08.js:2334` — оказалось, что `_optimize_code_highlighting` считал элементы `_pv.lines` массивами токенов вместо `{ lineNumber, tokens }`.
  - Исправлен быстрый путь `_optimize_code_highlighting` (`Object.assign({}, _el, { tokens: _el.tokens.slice() })` с проверкой `Array.isArray(_el.tokens)` и `{ lineNumber: _out.length + 1, tokens: [...] }`), добавлен Node-прогон `CodeBlockStreamingThrottleTest` в `web/tests/test_patch_main_sandbox.py`.
  - Запушен `181b832` в `origin/pixel10`, собран APK в GitHub Actions (run `52271763836`, `2m46s`, SHA-256 `b71fe9fcc7fcf7d3e76a4603faf88dd25f98bf61c3eedbb0a292ee9e307e0a8e`), установлен через Shizuku; подтверждено обновление `/data/user/0/com.agy/files/web/generated/main/main-08.js` (`Array.isArray(_el.tokens)` на месте, старый `.slice()` отсутствует), временные файлы в `/data/local/tmp/` удалены.
- **Решения / идеи / техдолг:**
  - Переиспользован `CoreLogWriter` вместо нового ротатора; ленивое открытие `js_errors.log` защищает логи предыдущей сессии при чистом запуске.
  - Отдельно в `js_errors.log` / `js_errors.log.old` видны нефатальные `ReferenceError: Prism is not defined` (при загрузке до `ensurePrism()`) и `ConnectError: [unknown] missing trailer` на `plugins_fetch_failed` / `streamAgentStateUpdates`.
- **Трения / улучшения процесса:**
  - `agy-fast_fast.run_checks` падает с `spawn /data/data/com.termux/files/usr/bin/sh EACCES` на нативном Android (`com.agy`).
  - Запуск `nohup ... &` через `android_shizuku_exec` завис по таймауту (3 мин), из-за чего установка `181b832` не стартовала до прямого вызова `pm install -r` и проверки `lastUpdateTime`.
  - Скилл `/cycle` лежит только в `projects/iOS/.agents/skills/cycle/SKILL.md`, а не глобально.
  - При `pm install -r` на работающий `com.agy` процесс убивается и перезапускается — нужно всегда проверять `lastUpdateTime`, живой `main-*.js` и чистку `/data/local/tmp/*.apk` после рестарта.
- **Файлы:** `app/src/main/java/com/agy/ui/webview/AgyWebChromeClient.java`, `web/patch_main.py`, `web/src/patches/startup_ready/detect-ui.js`, `web/tests/test_patch_main_sandbox.py`, `session-log.md`
