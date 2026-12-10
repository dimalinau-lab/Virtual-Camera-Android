# Release v3.5.0 — VirtualCam Companion (Android)

**Дата релиза:** 2026-12-10  
**Профиль сборки:** Release (`versionCode = 350`, `versionName = "3.5.0"`)  
**Платформа:** Android 8.0+ (`minSdk = 26`, `targetSdk = 35`)

---

## Что нового и исправлено

- **[Android/UI] Обновлённый интерфейс One UI (`activity_main.xml`, `sheet_oneui_settings.xml`, `overlay_floating_widget.xml`, `MainActivity.kt`):**
  - Полноэкранный видоискатель, верхний HUD-индикатор статуса подключения, горизонтальная прокручиваемая панель выбора камер/объективов (`HorizontalScrollView`), эргономичная нижняя зона управления с тайлами и кольцом энергосбережения, а также обновлённый плавающий оверлей-виджет.
  - Адаптивные размеры под разные экраны (`values/dimens.xml`, `values-sw360dp/dimens.xml`, `values-w600dp/dimens.xml`) и раздел диагностики фоновой работы с OEM-подсказками для Samsung, Xiaomi / HyperOS, OPPO / OnePlus / realme, vivo / iQOO и Huawei / Honor.
- **[Android/HAL-Camera2 & DeviceCompat] Кросс-OEM совместимость и зум:**
  - Вынесен модуль `DeviceCompat.kt`: определение OEM-семейства, выбор основной камеры (`findPrimaryCameraId`), запрос диапазона логического зума `CONTROL_ZOOM_RATIO_RANGE` на Android 11+ (Pixel, Xiaomi / HyperOS, OPPO / OnePlus / realme, vivo / iQOO, Samsung).
- **[Android/HAL-Camera2] Исправлен переворот на 180° на фронтальной камере в горизонтальном режиме:**
  - Унифицирован расчёт `streamOrientation()` в `FloatingCameraService.kt` (`(deviceOrientationDegrees + sensorOrientation) % 360`), устраняющий перевёрнутое вверх ногами изображение при горизонтальном положении телефона с фронтальной камерой.
- **[Android/MediaCodec] Надёжный fallback кодека `HEVC → H.264/AVC`:**
  - В `RawH265Streamer.kt` реализован подбор аппаратного энкодера через `DeviceCompat.findHardwareEncoders` и автоматический откат на AVC, если устройство не поддерживает выбранный профиль HEVC.

## Бинарный артефакт

| Файл | Платформа | Размер | SHA-256 |
| :--- | :--- | :--- | :--- |
| `VirtualCam-v3.5.0.apk` | Android 8.0+ (Release-signed) | 6,109,020 B | `d2596631429c160e4450a89030824a6bfeb1f0a8770ec9deffd35c251939f349` |
