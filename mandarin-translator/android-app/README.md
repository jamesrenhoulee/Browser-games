# Android app (offline, native CTranslate2)

Kotlin + WebView UI; translation runs natively via **CTranslate2 + SentencePiece** (the same engine and models Argos Translate uses), cross-compiled with the NDK for `arm64-v8a`. Pinyin is added in the UI with pinyin-pro.

- **Models are not in the APK.** The *Languages* screen downloads the Argos en→zh / zh→en translation packs and the PaddleOCR (PP-OCRv3, ONNX Runtime) text-in-photos pack (Chinese + English, ~13 MB; hosted as release `ocr-models`). One-time, needs internet.
- **Scan:** take or pick a photo; text regions are outlined. Tap one to highlight it and see the translation (with pinyin) replace it in place; tap again to flip back. Pinch-free zoom buttons let you reach small text.
- **Packs survive reinstall** if you grant “All files access”: they're stored in `/sdcard/Translator/`. Otherwise they're in app-private storage (kept across updates, lost on uninstall).
- Needs Android 11+ (minSdk 30), arm64 phone.

## Build (GitHub Actions)
Push, or run **Actions → Build Android APK → Run workflow**, then download the `mandarin-translator-apk` artifact and sideload `app-debug.apk`.
The APK is signed with the committed `debug.keystore`, so every build has the same signature and installs as an update over the previous one.

## Local build
```
scripts/fetch-native-deps.sh
gradle assembleDebug        # needs Android SDK, NDK 26.1.10909125, CMake 3.22.1, JDK 17
```
