# Tessura

![Tessura: from your phone to your PC](docs/cover.png)

Tessura moves games and files from an Android phone to a Windows PC. The phone downloads.
The PC receives, checks every byte, and unpacks archives by itself.

> **Beta.** Tessura works, but it is young. Expect rough edges, and keep a copy of anything you
> could not download again. There is no ready-made APK yet: the Android app is built from source.

![A game in six parts, received and unpacked](docs/screenshots/receive-done.png)

Six parts arrived, were checked and unpacked.

| | |
|---|---|
| ![One part arrived damaged](docs/screenshots/receive-broken.png) | ![Settings, with low space mode](docs/screenshots/settings.png) |
| One part arrived damaged. Only that part is sent again. | Low space mode, in Settings. |

## What makes it different

**It finishes the job by itself.** Download a game in parts on the phone and walk away. When
the last part is done, the phone sends everything to the PC. The PC checks each part against
its SHA-256, unpacks the archive (and asks for the password if it has one), and only then lets
the phone delete its copies. You come back to a folder that is ready to use.

**Low space mode.** Normally an archive and what comes out of it sit on the disk at the same
time, so an 89 GB game needs about 178 GB. Tessura can give the archive's space back *while* it
unpacks: a zip is hollowed out behind the reader, and RAR parts are deleted the moment they are
finished with. That same game then needs about 89 GB plus one part. It switches itself on when
a game would not fit otherwise.

**Only the broken part is sent again.** If one part of a set arrives damaged, Tessura names that
part, keeps the rest, and the phone sends just that one again.

**Any file, many at once.** A video, an app, a script: each is its own download. A game in
parts is one entry with a tile per part. Paste a pile of links and the phone sorts them out.

**Queues that run while you sleep.** Each queue has its own limit and schedule, can wait for
Wi-Fi or the charger, and can send to the PC as each download finishes.

**Cable or Wi-Fi, several phones.** Pair over Wi-Fi with a code, or plug in a USB cable. Each
phone gets its own key and its own folder, and can be removed without touching the others.

## Get it

### Windows

Build the installer (see below) and run `Tessura-Setup-<version>.exe`. It installs for you only,
so Windows does not ask for an administrator password, and it has these check marks:

| Check mark | Default | What it does |
|---|---|---|
| 7-Zip | on | Puts `7z.exe` in Tessura's `tools` folder, so `.rar` and `.7z` unpack |
| ADB | on | Puts `adb.exe` there, so a phone can send over a USB cable |
| Desktop shortcut | on | |
| Start Tessura when Windows starts | off | Starts it in the tray at sign-in, without a window |

Tessura keeps receiving from the tray when its window is closed.

### Android

Build the APK from `android/` (see below), or open this repository in a GitHub Codespace, where
the tools are set up for you. Android 8 or later.

## Build from source

**PC app.** Needs Rust (stable). WebView2 ships with Windows 10 and 11.

```powershell
cargo test -p tessura-core
cargo run -p tessura-pc
cargo build -p tessura-pc --release
```

**Installer.** Downloads 7-Zip, ADB, Microsoft's WebView2 setup program and the NSIS compiler
into `%TEMP%\tessura-installer` the first time (the sources are listed at the top of the
script), then writes the installer to `dist\`. Nothing is installed on the build PC.

```powershell
powershell -ExecutionPolicy Bypass -File installer\build.ps1
```

**Android app.** Java 17, Gradle 8.7 and Android SDK 34.

```bash
cd android
gradle testDebugUnitTest assembleRelease
```

**Trying the PC window without a phone.** `ui/` runs in a plain browser with sample data:

```powershell
python -m http.server 5178 --directory ui
```

Then open `http://localhost:5178/?state=done` (also `corrupt`, `receiving`, `empty`).
`scripts/fake-phone.sh` sends a small two-part archive to a running Tessura over loopback.

## How it is put together

```
core/        the receiver: HTTP server, checksums, extraction, low space mode (Rust, no UI)
app/         the Windows app around it (Tauri 2): tray, notifications, settings
ui/          the window itself: plain HTML, CSS and JavaScript, no build step
android/     the phone app (Kotlin, Jetpack Compose): downloads, queues, sending
installer/   the Windows installer (NSIS) and the logo
protocol/    how the phone and the PC talk
```

The phone talks to the PC over plain HTTP on port 54820, on your own network or through the USB
cable. Uploads resume where they stopped, and every file is checked against its SHA-256 on
arrival. The whole exchange is described in [protocol/SPEC.md](protocol/SPEC.md).

## Beta: what is not there yet

- **No ready-made downloads.** You build the installer and the APK yourself for now.
- **The update check only tells you.** With the switch on, Tessura looks at this project's
  GitHub releases and shows a notice when a newer one exists. It does not install anything.
- **Low space mode does not cover every archive.** One huge single `.rar`, `.7z`, and `.z01`
  split sets are unpacked the normal way. Zips need an NTFS drive to be freed early.
- **Low space mode trades safety for space.** If unpacking stops halfway, the parts already
  freed have to be sent again.
- **Archive passwords are not saved on the PC.** If it restarts in the middle of a protected
  archive, it asks again.
- **A queue's schedule can start a few minutes late** while the phone is in deep sleep.
- **Parts of one game must share a name.** `game.part1.rar` and `gm.part2.rar` are two games.

## Credits

Made by Vuks1n.

Tessura uses the typefaces [Hanken Grotesk](https://github.com/marcologous/hanken-grotesk) and
[Urbanist](https://github.com/coreyhu/Urbanist) (both SIL Open Font License 1.1), and two
interface sounds from uisfx (CC0). Their licence texts are in `android/licenses/` and
`ui/fonts/OFL.txt`. The installer can bundle [7-Zip](https://www.7-zip.org) (LGPL, with the
unRAR restriction) and ADB from the Android Open Source Project (Apache 2.0); both are fetched
when the installer is built and are not part of this repository.

## License

Tessura's own code is under the [MIT License](LICENSE): use it, change it, share it, keep the
copyright notice. The fonts and sounds keep their own licences, listed above.
