# Notes for coding agents

This repository's Codespace exists to build the Android app. If you are an AI assistant working
here, that is your job unless the owner says otherwise.

## Build the Android APK

Produce the **release** APK, `android/app/build/outputs/apk/release/app-release.apk`, and tell
the owner where it is.

```bash
cd android
gradle testDebugUnitTest assembleRelease --stacktrace
```

- There is no Gradle wrapper; use the `gradle` on PATH (8.7). Java 17 and the Android SDK
  (platform 34, build-tools 34.0.0) are installed by `.devcontainer/setup-android.sh`, which also
  writes `android/local.properties`. If the SDK is missing, run that script.
- Release, not debug: a debug build of a Compose app is several times slower on a real phone.
  The release build signs with the debug key, so it installs like any APK. If it will not
  install over an older debug copy, the owner uninstalls the old one first.
- If `assembleRelease` fails only in the shrinking step (R8), set `isMinifyEnabled = false` for
  `release` in `android/app/build.gradle.kts`, build again, and say that you did.

## Before each build: take what is on GitHub, keep your earlier fixes

The source changes on GitHub between builds. Fixes made here earlier and not pushed are still
wanted wherever the code they touch is unchanged:

```bash
git stash -u                                      # set local edits aside (nothing to stash is fine)
git fetch origin && git reset --hard origin/main  # take the current source
git stash pop                                     # bring the earlier fixes back
```

Where `git stash pop` reports a conflict, the file was rewritten on GitHub. Take GitHub's version
of that file (`git checkout origin/main -- <file>`) and fix whatever the compiler reports in it
afresh. If `git log origin/main..HEAD` showed local commits before the reset, tell the owner.

## If it does not compile

Parts of the Kotlin may not have been compiled since they last changed. Fix what the compiler
reports and build again until it passes.

- Make the smallest fix that compiles: a missing import, a wrong parameter name or order, a type
  mismatch, an API that differs in this library version.
- Do not change what the app does or how it looks.
- Do not upgrade or add dependencies to get around an error. The versions are pinned: AGP 8.5.2,
  Kotlin 1.9.24, Compose compiler 1.5.14, Compose BOM 2024.06.00 (Material 3 1.2.x),
  compileSdk 34, minSdk 26. If an API does not exist in these versions, use the closest one that
  does.
- Errors are most likely in `ui/Controls.kt`, `ui/MainScreen.kt`, `ui/Sheets.kt` and
  `ui/Pages.kt` (Compose calls), then `core/TessuraCore.kt` and
  `engine/SegmentedDownloadEngine.kt`.
- Typical fixes: an `AnimatedVisibility` called inside a `Box` that sits in a `Column` or `Row`
  moves into its own `@Composable` function; an experimental API gets an `@OptIn`; an icon that
  is missing from `material-icons-extended` is swapped for the closest one that exists.
- The look is drawn by hand in `ui/Controls.kt` (`Modifier.glass`, `GlassButton`, `Toggle`,
  `Underline`, `Tiles`). Do not replace these with stock Material controls to get past an
  error; fix the call instead.
- `LinkParserTest`, `ArchivePartDetectorTest` and `QueueConfigTest` must pass. If one fails, the
  code is wrong, not the test, unless the test itself does not compile.

## Leave the rest alone

- Do not touch the PC app (`core/`, `app/`, `ui/`, `installer/`, `protocol/`, `scripts/`,
  `Cargo.*`) and do not build it: it is Windows-only.
- Do not commit build output (`android/build`, `android/app/build` and `*.apk` are git-ignored).

## When the build passes

1. Say the APK path and its size, and that in the Codespace file explorer the owner can
   right-click it and choose Download.
2. List every file you changed and why, in a few lines.
3. Commit only the source fixes, as the repo owner, and push them (`git push origin main`).
   Never add `Co-Authored-By` lines or any other AI attribution to commits or pull requests.
