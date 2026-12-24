# TODO

_Last updated: 2026-12-25 (early morning, devices disconnected before Step F testing)_

## Done

- [x] RFCOMM host ↔ controller end-to-end on real phone (vivo V2202, Android 15) + tablet (Lenovo GSI Android 11).
- [x] Play/Pause, Next, Seek (~40% tap → phone position 00:00 → 01:44), metadata/art sync verified.
- [x] **Bug 1 – phone volume not synced to tablet:** added `ContentObserver` on `Settings.System.CONTENT_URI` + 300 ms fallback poll; measured phone keyevent → tablet log applyTrackState **283–402 ms** (was ~2 s perception / stale until Next).
- [x] **Bug 2 – black border / not full-bleed around album art:** `gradientOverlay` moved to first child (behind content) and stretched to full screen in both portrait and landscape layouts.
- [x] **Bug 3 – pixelated cover:** host now encodes album art at 512×512 JPEG quality 90 (was 160×160 quality 65); only sent on track change.
- [x] **Bug 4 – tablet VOL_UP/VOL_DOWN not changing vivo media volume:**
  - Attempt A (`MediaController.adjustVolume`) failed: `1 -> 1` (vivo policy drops it).
  - Attempt B (HID Consumer Control) works: `BluetoothHidVolumeClient` on tablet registers HID Device (`registerApp returned true`), connects to phone, sends Report ID 1 (Vol+ 0x01 / Vol− 0x02, release 0x00, 40 ms apart). Verified on phone: `STREAM_MUSIC` 1→2→1, 2→3, 4→5, 5→6→7→6→5.
- [x] Release build configured: R8 minify + resource shrinking, release signing via local `keystore.properties` (gitignored).
- [x] GitHub repo, README, TODO, AGENTS, debug + release APKs published.

## Remaining (next session, devices reconnected)

- [ ] **Step F.1 – Screen-off test:** `adb -s 15965315750004W shell input keyevent KEYCODE_SLEEP`, wait 5 s, tap Play/Pause + Vol+ on tablet, confirm phone state/volume changed while asleep (RFCOMM/HID stay connected), then wake phone.
  - Note: `KEYCODE_SLEEP`/`KEYCODE_WAKEUP` may land on lock screen; use `input keyevent KEYCODE_WAKEUP` then swipe if needed.
- [ ] **Step F.2 – Auto-reconnect:** stop & restart Host Server from phone UI without touching tablet; confirm `Client connected` + `SYNC` within ≤10 s and tablet re-syncs title/artist/art.
- [ ] **Step F.3 – Cleanup:** pause playback from tablet; **restore `adb -s HA15T4MD shell settings put system accelerometer_rotation 1`** (currently 0 with `user_rotation=1` from landscape testing); check `logcat *:E` on both for zero `FATAL EXCEPTION` / unhandled `IOException` / `SecurityException`.
- [ ] Re-run `.\gradlew.bat testDebugUnitTest` and confirm 7/7 protocol tests pass on final tree.
- [ ] Optional: verify PREV on a player that honors `skipToPrevious` (Musicolet restarts current track when position > ~3 s).
- [ ] Optional: remove verbose debug logs (`applyTrackState` D-log in `MainActivity`) if they feel noisy.
- [ ] Final Steps A–F pass/fail table with observed values/screenshots for the test report (screenshots in `test_artifacts/`, curated ones in `docs/screenshots/`).

## Ideas / backlog

- Reconnect HID channel automatically if the phone restarts Bluetooth while the controller stays connected (currently HID survives app reinstall; add retry on `STATE_DISCONNECTED` if needed).
- Optional haptic/tap feedback on controller buttons.
- Settings entry to clear last paired device.
