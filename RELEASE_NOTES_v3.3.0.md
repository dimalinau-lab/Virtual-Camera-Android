# Release v3.3.0 — VirtualCam Companion (Android)

**Release Date:** 2026-12-08  
**Build Profile:** Release (`versionCode = 330`, `versionName = "3.3.0"`)  
**Target Platform:** Android 8.0+ (`minSdk = 26`, `targetSdk = 35`)

---

## Technical Changes

- **[Android/Crypto]** Added hardware-accelerated AES-256-GCM payload encryption in `StreamCrypto.kt` (`AES/GCM/NoPadding`, 12-byte random salt + monotonic counter nonce, 16-byte GCM auth tag, `MC_FLAG_ENCRYPTED = 0x04`) integrated into `RawH265Streamer.kt` with 16-byte `McPacketHeader` AAD verification compatible with Windows CNG `StreamCrypto` (`src/stream_crypto.hpp`).
- **[Android/Pairing]** Added `vcam://pair` deep-link handler (`AndroidManifest.xml`, `QrPairingHelper.kt`, `MainActivity.kt`) with private LAN IP validation, synchronous token persistence (`SharedPreferences.commit()`), and 3x UDP pairing confirmation beacons.
- **[Android/Control & Camera2]** Added pairing request rate-limiting in `ControlServer.kt`, `closeCameraSync(resetBusy)` lifecycle hardening in `FloatingCameraService.kt`, and `AutoFramingController.kt` / `CameraGlRenderer.kt` updates.
- **[Build/Packaging]** Configured `buildTypes.release` in `app/build.gradle.kts` to use release keystore when `VCAM_KEYSTORE_PATH` is provided and fall back to debug signing when unset, plus unit tests in `StreamAuthAndUpdateTest.kt` (`testDebugUnitTest`, `lintVitalRelease`, and `assembleRelease` verified).

## Binary Artifact

| Artifact Name | Platform | Size | SHA-256 Checksum |
| :--- | :--- | :--- | :--- |
| `VirtualCam-v3.3.0.apk` | Android 8.0+ | 6,056,523 B | `91bb210822ac6514e3d4dca93d6a75bbac7fb5d8b9096b45242425d34e693325` |
