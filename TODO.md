# Later (noted, not built)

The eight PC notes that used to be here are done: rocket landing, the USB empty-token fix, phone
names, several phones with their own keys, cancel from the phone, transfers that survive a
restart, a folder per phone, and tray mode that lets go of WebView2.

## PC app

- **Archive passwords are not saved.** By design they never touch the disk, so if the PC app
  restarts in the middle of an encrypted game, that game asks for its password again.
- **The first tray card or notification after closing the window is slow** (about a second):
  WebView2 has to start again. That is the price of tray mode using a few MB instead of ~190.
- **The shared pairing code still works for every request**, so the first Android app (which
  never asks for its own key) keeps working. "Remove" therefore only locks out phones on the new
  app. To lock out an old-app phone, make a new pairing code.

- **Low space mode does not cover every archive.** One huge single `.rar`, `.7z`, and `.z01`
  split sets are still unpacked the normal way (archive + game on disk at once). The zip trick
  (freeing bytes behind the reader) could be done for a single `.rar` only with our own RAR
  reader. Zips on a FAT/exFAT drive cannot be freed early either; it needs NTFS.
- **Low space mode: stopping or failing halfway means a resend** of the parts already freed.
  Old RAR4 archives only notice a wrong password late, so that is the likely way to hit it.
- **Unpacking does not start while parts are still arriving.** It would save time, not space.

## Android app: left out on purpose

- **Pause / Cancel buttons inside the progress notification.** The notification shows live
  progress; the buttons need a broadcast receiver wired into the keep-alive service.
- **Urbanist font.** The app uses the system font; drop `urbanist.ttf` into `res/font` and set a
  `Typography` in `ui/theme/TessuraTheme.kt`.
- **Merging differently named parts of one game** ("subnautica.part1" + "sub.part2"). Parts are
  grouped by the name in the file name; two different names are two games.
- Drag to reorder the queue. Games send in the order they finish downloading.
