# Antigravity for Android v2.10.5

## Пакеты релиза

| Файл | Описание |
| :--- | :--- |
| **`antigravity.apk`** | Стандартная редакция (`com.agy`), ядро `v2.41.0`. |
| **`SHA256SUMS.txt`** | Контрольные суммы (используются встроенным OTA-установщиком). |

---

## Что нового по сравнению с v2.10.4

### Ядро v2.41.0
* Обновлено встроенное ядро и веб-интерфейс upstream Antigravity с `v2.40.0` до `v2.41.0-4809739280973824` (`language_server`, `web/main.js`, `compiled_tailwind.css`, `page_agent_bundle.js`, `page_facade_bundle.js`).

### Material 3 Expressive и интерфейс
* Добавлена тема **Material 3 Expressive** (`MaterialExpressivePalette`, `m3_expressive.css`) с поддержкой динамической палитры (`isM3DynamicColor` / `isM3Expressive`), обновлением нативных экранов (`ExtraKeysBarView`, `LocalPreviewDialog`, `NativeSplashDotsView`, `SplashController`) и переключателями в `Settings → Android Tools`.
* Уточнена динамическая палитра через системные роли Android 14+ / API 34 (`resolveDynamicApi34`), доработаны бесрамочные клавиши и стили M3 (`MaterialExpressivePalette`, `ExtraKeysBarView`, `LocalPreviewDialog`, `m3_expressive.css`).

### Локализация (i18n)
* Включены 15 upstream-каталогов Chrome i18n (`web/i18n/*.json`), пользовательские RU/ZH-переопределения вынесены в `web/i18n_agy/` и сохраняются при OTA-обновлениях (`auto_update.py`).

### Уведомления и Live Island
* Добавлен `AgentProgressSnapshot` и обновления Live Island / уведомлений о ходе выполнения агента в реальном времени (`AgentNotifications`, `AgentTaskTracker`, `NativeAgentStreamClient`, `agent-notifications.js`), а также интеграционные тесты `IslandIntegrationTests`.

### Производительность и сборка
* Освобождение контроллера частоты кадров в `onDestroy`, сброс в idle при `stop()` и ограничение частоты при стриминге на 60 Гц.
* Консервативные пороги памяти на 10 GiB (`CoreEnvironment`, `UiReclaimPolicy`), отсутствие удержания `pidfd`-блокировки на время `process_madvise` в JNI (`agy_jni.c`), удаление лишнего idle-prefetch вендоров и встраивание ART `baseline.prof` с учётом R8 mapping (`tools/perf_snapshot.sh`, `build_apk.sh`).

**Полный список изменений:** https://github.com/fatxlist/antigravity-android/compare/v2.10.4...v2.10.5
