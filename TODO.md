# Later (noted, not built)

## PC app: changes the new Android app is waiting for

Nothing here blocks the Android app; it works with PC 2.0 as it is. These make the two match.

1. **Rocket landing, in sync with the phone.** The phone launches its rocket the moment the PC has
   verified the last part of a game. The PC knows that same moment (batch goes `READY_TO_EXTRACT`,
   or `COMPLETED` without auto-extract), so no protocol change is needed: on that transition play
   the rocket arriving along the light and bursting into the tiles, then the existing win
   animation on `EXTRACTED`. Reference: `ui/mockups/rocket.html` (right-hand side).
2. **Bug: USB with an empty token is rejected.** `core/src/server.rs` `auth` allows loopback only
   when the `X-Tessura-Token` header is absent; the Python version also allowed an empty one. The
   new Android app leaves the header out, but the *old* Android app sends it empty and gets 401
   over USB. Fix: treat an empty header as absent.
3. **Show the phone's name.** The phone now sends `device_name` (its model) in the batch manifest.
   Store it on the batch and show it in the status pill, under the phone outline, in the tray card
   and in notifications, instead of "Phone on Wi-Fi".
4. **More than one phone.** A list of paired phones, each with its own key (remove one without
   re-pairing the rest), and transfers labelled by phone. Needs a per-device id in the protocol.
5. **Cancel from the phone.** "Stop and remove from the PC" currently calls `DELETE` on every part,
   which leaves an empty batch stuck on `RECEIVING` in the PC list. Add
   `DELETE /api/v1/batches/{id}` (drop the batch and its staged files) and show "Cancelled on the
   phone" instead.
6. **Remember batches across a PC restart.** Batches live in memory. If the PC app restarts
   mid-transfer the phone recreates the batch under the same id and re-verifies what is on disk
   (this works today because the staging folder is named after the game), but persisting batches
   would keep the list and the verified state.
7. **Same game name from two phones** shares one staging folder. Key the folder by batch id (or
   device id) once item 4 exists.
8. Tray mode still keeps WebView2 loaded (~190 MB). Closing the webview when hidden would drop it
   to ~6 MB at the cost of a ~1 s reopen.

Already fine on the PC: two games at once (separate batches and folders), a different password
per game (sent in each game's manifest, or typed on the phone and sent to `/extract`).

## Android app: left out on purpose

- **Pause / Cancel buttons inside the progress notification.** The notification shows live
  progress; the buttons need a broadcast receiver wired into the keep-alive service.
- **Urbanist font.** The app uses the system font; drop `urbanist.ttf` into `res/font` and set a
  `Typography` in `ui/theme/TessuraTheme.kt`.
- **Merging differently named parts of one game** ("subnautica.part1" + "sub.part2"). Parts are
  grouped by the name in the file name; two different names are two games.
- Drag to reorder the queue. Games send in the order they finish downloading.
