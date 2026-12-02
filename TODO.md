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

## Android app

Rewritten as a general download manager (any file, queues, folders, batch add, pick several and
send) in the third-pass design. The source has never been compiled here; the Codespace does that.

Left out on purpose:

- **Speed limit and connections apply to downloads added afterwards.** A running download keeps
  the values it started with.
- **A schedule can start a few minutes late** while the phone is in deep sleep. Android only
  allows exact alarms with an extra permission that Google Play restricts.
- **A queue only wakes up by itself while its "waiting" notification is showing.** If the phone
  restarts, or the app is force-stopped, open Tessura once and the queue is armed again.
- **The rocket on the phone** from the second design is gone; the PC still plays its landing.
  The phone shows short dashes travelling to the PC, and the tiles turn green part by part.
- **Pause / Cancel buttons inside the progress notification**, swipe actions on rows, drag to
  reorder a queue, per-site settings, and a built-in browser.
- **Merging differently named parts of one game** ("subnautica.part1" + "sub.part2"). Parts are
  grouped by the name in the file name; two different names are two games.
- **Installing an APK from the Open button.** Open hands the file to another app; installing
  needs one more permission.
