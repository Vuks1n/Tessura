# Instructions for the AI working in this repo

## Your job: build the Android APK. Nothing else.

The owner opened this Codespace to get an installable APK of the phone app in `android/`.
Produce `android/app/build/outputs/apk/debug/app-debug.apk` and tell the owner where it is.

```bash
cd android
gradle testDebugUnitTest assembleDebug --stacktrace
```

There is no Gradle wrapper; use the `gradle` on PATH (8.7). Java 17 and the Android SDK
(platform 34, build-tools 34.0.0) were installed by `.devcontainer/setup-android.sh`, which also
wrote `android/local.properties`. If the SDK is missing, run `bash .devcontainer/setup-android.sh`.

## Expect compile errors, and fix them

The Kotlin in `android/` was rewritten without ever being compiled. The first build will very
likely fail. Fix what the compiler reports and build again until it passes.

- Make the smallest fix that compiles: a missing import, a wrong parameter name or order, a type
  mismatch, an API that differs in this library version.
- Do not change what the app does or how it looks. Behaviour and design are settled.
- Do not upgrade or add dependencies to get around an error. Versions are pinned on purpose:
  AGP 8.5.2, Kotlin 1.9.24, Compose compiler 1.5.14, Compose BOM 2024.06.00 (Material 3 1.2.x),
  compileSdk 34, minSdk 26. If an API truly does not exist in these versions, replace the call
  with the closest one that does.
- Where the errors are most likely: `ui/TessuraMainScreen.kt` and `ui/Scene.kt` (Compose calls),
  then `ui/TessuraViewModel.kt` and `transfer/PcTransferClient.kt`.
- `LinkParserTest` and `ArchivePartDetectorTest` must pass. If one fails, the code is wrong, not
  the test, unless the test itself does not compile.

## Leave everything else alone

- Do not touch the PC app: `core/`, `app/`, `ui/`, `protocol/`, `scripts/`, `Cargo.*`.
- Do not build the PC app (it is Windows-only and does not build in this container).
- Do not work through `TODO.md`. Those are notes for later.
- Do not commit build output (`android/build`, `android/app/build`, `*.apk` are git-ignored).

## When the build passes

1. Say the APK path and its size, and that in the Codespace file explorer the owner can
   right-click it and choose Download.
2. List every file you changed and why, in a few lines.
3. Commit only the source fixes, as the repo owner. Never add `Co-Authored-By` lines or any other
   AI attribution to commits or pull requests.

Only a debug APK is needed. A release build is already set to sign with the debug key
(`gradle assembleRelease`) if the owner asks for one.
