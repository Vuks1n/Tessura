# Tessura PC 2.0 (Rust)

![Tessura: from your phone to your PC](docs/cover.png)

Rewrite of the Tessura Windows companion from Python/Tkinter to **Rust + Tauri 2**.
It receives multi-part archives from the Tessura Android app over USB or Wi-Fi,
checks every part's SHA-256, extracts the set, and pinpoints the exact broken volume
so the phone resends only that part.

The wire protocol is unchanged (see `protocol/SPEC.md` in the original repo), so the
existing Android app works with it as-is.

## What changed from the Python version

- One native `.exe` (~10 MB installer), no Python runtime, no PyInstaller.
- Async receiver (axum/tokio) streams parts straight to disk with a 4 MB write buffer
  and hashes while it writes.
- New UI: navy-black canvas with light rays (WebGL shader), Urbanist type, pill tabs,
  a composer card for password + actions, recent-transfer cards, a parts table.
- The pair key and extract folder are remembered between launches, so the phone stays
  paired. **New pair key** in *Pair phone* rotates it.
- Resume is stricter: a resume past what the PC actually has returns `409` with
  `X-Received-Bytes`, and a stale tail beyond the resume point is truncated.
  A dropped connection leaves the part resumable instead of marking it corrupt.
- If port 54820 is taken, it falls back to a free port (the QR code carries the port).
- `tessura-headless` binary runs the receiver without a window.

## Layout

```
core/            tessura-core: the receiver, verifier, extractor (no UI)
  src/server.rs        HTTP protocol v1 (axum)
  src/state.rs         batches, parts, CUT safety, extraction orchestration
  src/extractor.rs     UnRAR / 7-Zip / built-in zip, broken-volume parser
  src/archive_parts.rs part01 / part1 / .zip.001 / .z01 / .r00 grouping
  src/usb.rs           adb detection, reverse tunnel, USB speed probe
  src/pairing.rs       LAN IP, pair token, QR matrix
  src/bin/headless.rs  CLI receiver
  tests/e2e.rs         end-to-end tests (ported from the Python suite)
android/         the phone app (Kotlin + Compose): downloads parts, sends them here.
                 Redesigned to match; written but not yet compiled. Open in Android Studio.
app/             tessura-pc: Tauri shell, commands the UI calls
ui/              HTML/CSS/JS (no build step), fonts, light-ray shader
scripts/run.ps1  dev helper (builds in the background, logs to build.log)
```

## Build and run

Needs Rust (stable) and, for the installer, the Tauri CLI (`cargo install tauri-cli`).
WebView2 ships with Windows 10/11.

```powershell
cargo test -p tessura-core          # 16 tests
cargo run -p tessura-pc             # desktop app (debug)
cargo tauri build                   # run inside app/: NSIS installer in target/release/bundle/nsis
cargo run -p tessura-core --bin tessura-headless -- --port 54820
```

If the project sits in a very deep folder, Windows' 260-character path limit can break
the build. `scripts/run.ps1` builds into `%TEMP%\tessura-target` in that case.

### Optional helpers

Put these in a `tools` folder next to `tessura-pc.exe` (or install them normally):

- `7z.exe` + `7z.dll`: needed for `.rar` and `.7z`. Plain `.zip` and `.zip.001` sets work without it.
- `UnRAR.exe`: most precise broken-volume reports for `.rar`.
- `adb.exe` + `AdbWinApi.dll` + `AdbWinUsbApi.dll`: needed for the USB cable connection.

## Previewing the UI in a browser

`ui/` runs in a plain browser with mock data, for design work:

```powershell
python -m http.server 5178 --directory ui
```

Then open `http://localhost:5178/?state=corrupt` (also `empty`, `receiving`, `done`).

## Windows installer

```powershell
powershell -ExecutionPolicy Bypass -File installer\build.ps1
```

Makes `Tessura-Setup-<version>.exe` (in `dist\`, with a copy in your Downloads folder). The first
run downloads 7-Zip, ADB, Microsoft's WebView2 setup program and the NSIS compiler into
`%TEMP%\tessura-installer`; nothing is installed on the build PC. The sources are listed at the
top of [installer/build.ps1](installer/build.ps1).

The installer is per-user (no administrator prompt) and has these check marks:

| Check mark | Default | What it does |
|---|---|---|
| 7-Zip | on | Puts `7z.exe` in Tessura's `tools` folder, so `.rar` and `.7z` unpack |
| ADB | on | Puts `adb.exe` there, so a phone can send over a USB cable |
| Desktop shortcut | on | |
| Start Tessura when Windows starts | off | Runs `tessura-pc.exe --tray` at sign-in: in the tray, no window |

The logo is a vector drawing, `installer/art/logo.svg`. `cargo tauri icon` makes every icon size
from it, `installer/art/make.ps1` makes the installer pictures and the phone's launcher layers
(from `logo-mark.svg`, the mosaic without its plate), and `installer/art/cover.ps1` draws the
cover picture.

Made by Vuks1n.
