# Android app (offline, Google ML Kit)

Kotlin + WebView UI; translation runs on-device with **Google ML Kit Translation** (needs Google Play Services), language detection with ML Kit Language ID, text-in-photos with PaddleOCR via ONNX Runtime. Pinyin is added in the UI with pinyin-pro.

- **Models are not in the APK.** The *Languages* screen downloads one ML Kit model per language (managed by Google Play Services; no progress bar) and the PaddleOCR (PP-OCRv3, ONNX Runtime) text-in-photos pack (Chinese + English, ~13 MB; hosted as release `ocr-models`). One-time, needs internet.
- **Scan:** take or pick a photo; text regions are outlined. Tap one to highlight it and see the translation (with pinyin) replace it in place; tap again to flip back. Pinch-free zoom buttons let you reach small text.
- **OCR packs survive reinstall** if you grant “All files access”: they're stored in `/sdcard/Translator/`. Otherwise they're in app-private storage. ML Kit language models are stored by Play Services.
- Needs Android 11+ (minSdk 30), arm64 phone.

## Build (GitHub Actions)
Push, or run **Actions → Build Android APK → Run workflow**, then download the `translator-apk` artifact and sideload `app-debug.apk`.
The APK is signed with the committed `debug.keystore`, so every build has the same signature and installs as an update over the previous one.

## Local build
```
gradle assembleDebug        # needs Android SDK 34, JDK 17
```
