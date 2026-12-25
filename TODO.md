# TODO

_Last updated: 2026-12-25 (Step F completed on real devices)_

## Done

- [x] RFCOMM host ↔ controller end-to-end on real phone (vivo V2202, Android 15) + tablet (Lenovo GSI Android 11).
- [x] Play/Pause, Next, Seek (~40% tap → phone position 00:00.3 → 01:44.7), metadata/art sync verified.
- [x] **Bug 1 – phone volume not synced to tablet:** added `ContentObserver` on `Settings.System.CONTENT_URI` + 300 ms fallback poll; measured phone keyevent → tablet log applyTrackState **283–402 ms** (was ~2 s perception / stale until Next).
- [x] **Bug 2 – black border / not full-bleed around album art:** `gradientOverlay` moved to first child (behind content) and stretched to full screen in both portrait and landscape layouts.
- [x] **Bug 3 – pixelated cover:** host now encodes album art at 512×512 JPEG quality 90 (was 160×160 quality 65); only sent on track change.
- [x] **Bug 4 – tablet VOL_UP/VOL_DOWN not changing vivo media volume:**
  - Attempt A (`MediaController.adjustVolume`) failed: `1 -> 1` (vivo policy drops it).
  - Attempt B (HID Consumer Control) works: `BluetoothHidVolumeClient` on tablet registers HID Device (`registerApp returned true`), connects to phone, sends Report ID 1 (Vol+ 0x01 / Vol− 0x02, release 0x00, 40 ms apart). Verified on phone: `STREAM_MUSIC` 1→2→1, 2→3, 4→5, 5→6→7→6→5, 15→14.
- [x] Release build configured: R8 minify + resource shrinking, release signing via local `keystore.properties` (gitignored).
- [x] GitHub repo, README, TODO, AGENTS, debug + release APKs published (v1.0.0).
- [x] **Step F.1 – Screen-off test:** `KEYCODE_SLEEP` → phone `mWakefulness=Asleep`; tablet PLAY_PAUSE executed (PLAYING→PAUSED, phone log `Received command: PLAY_PAUSE`), RFCOMM stayed connected. Note: HID VOL_UP/VOL_DOWN reports were sent while asleep (`HidVolume: ... sent=true released=true`) but vivo did NOT apply them (15→15, 14→14); after wake VOL_DOWN applied immediately (15→14).
- [x] **Step F.2 – Auto-reconnect:** Stop Host Server → phone `Client disconnected`; Start Host Server → `Client connected: Lenovo tb8505x` after **1127 ms**, `SYNC` 421 ms later; tablet reconnected & re-synced track „MAMA MA (Slowed)" / SUKA., art + palette (`test_artifacts/stepf_reconnected_track.png`).
- [x] **Step F.3 – Cleanup:** paused playback from tablet (phone PAUSED, tablet playing=false); restored tablet `accelerometer_rotation=1` + `user_rotation=0`; crash buffer / logcat `*:E` show 0 `FATAL EXCEPTION` / unhandled `IOException` / `SecurityException` for our package on both devices.

## Remaining / optional

- [ ] Optional: try re-enabling HID volume while screen is off (e.g., re-send after a short wake hint / keep HID report again) — currently RFCOMM controls work with screen off, only HID volume is dropped by vivo when asleep.
- [ ] Optional: verify PREV on a player that honors `skipToPrevious` (Musicolet restarts the current track when position > ~3 s).
- [ ] Optional: remove verbose debug logs (`applyTrackState` D-log in `MainActivity`) if they feel noisy.
- [ ] Optional: delete `%TEMP%\vivo_fw` diagnostic dumps (~700 MB).

## Ideas / backlog

- Reconnect HID channel automatically if the phone restarts Bluetooth while the controller stays connected (currently HID survives app reinstall; add retry on `STATE_DISCONNECTED` if needed).
- Optional haptic/tap feedback on controller buttons.
- Settings entry to clear last paired device.
