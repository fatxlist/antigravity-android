# Antigravity for Android v2.10.2

## Пакеты релиза

| Файл | Описание |
| :--- | :--- |
| **`antigravity.apk`** | Стандартная редакция (`com.agy`), ядро `v2.37.0`. |
| **`SHA256SUMS.txt`** | Контрольные суммы (используются встроенным OTA-установщиком). |

---

## Что нового (v2.10.2)

* **Исправление обновления runtime (`CoreInstaller`):** `CoreInstaller.wipe()` / `wipeDirectory()` теперь определяет символические ссылки через `Os.lstat` (с fallback на `Files.isSymbolicLink`) до вызова `exists()`, корректно удаляя битые/висячие симлинки в `runtime/bin` при обновлении с `v2.10.0` (исправляет ошибку `cannot delete .../files/runtime/bin` с сохранением пользовательских данных `.gemini`); добавлены юнит-тесты в `UnitTests.java`.
* **Энергосбережение и автостоп при простое:** автоматическая остановка `CoreServerService` при полном простое (`CoreIdleController`, `CoreIdlePolicy`, `CoreIdleProbe`) с настройками в UI и мосте.
