# AGENTS.md — BT Music Remote working notes

Read `TODO.md` first for the current stop-point and remaining tasks.

## Machine environment

- Windows + PowerShell. Working dir: `E:\project\bl music remote`.
- Bun 1.4.4 on PATH (`bun` / `bunx`); Node/npm are NOT installed.
- Python 3.13 + pip on PATH.
- ADB: `D:\android studio files\platform-tools\adb.exe` (not on PATH by default; assign `$adb`).
- Build: `$env:JAVA_HOME='C:\Users\AADI SHEKHAR\AppData\Roaming\PrismLauncher\java\java-runtime-epsilon'` then `.\gradlew.bat assembleDebug --no-daemon` (or `assembleRelease`, `testDebugUnitTest`).
- keytool: `$env:JAVA_HOME\bin\keytool.exe`.
- GitHub CLI: `gh` is installed and authenticated as **AadiVIP** (https).

## Test devices (as of 2026-12-25)

| Role | Serial | Device | OS | Notes |
| --- | --- | --- | --- | --- |
| Phone (Host) | `15965315750004W` | vivo V2202 (vivo V25) | Android 15 / API 35, 1080×2404 @ 440 dpi | BT name `vivo V25`, MAC `48:8A:E8:0C:AE:24`, app UID 10346, notification listener granted, `deviceidle whitelist +com.nhg.btmusic` |
| Tablet (Controller) | `HA15T4MD` | Lenovo `Phh-Treble with GApps` (GSI) | Android 11 / API 30, 800×1280 @ 240 dpi | BT name `Lenovo tb8505x`, MAC `94:BE:46:66:44:5F`, landscape via `user_rotation=1`, `accelerometer_rotation=0` (restore to 1 after testing) |

Both are paired (`48:8A:E8:0C:AE:24 [BR/EDR] vivo V25` on tablet). Never target `emulator-*` for the real-device E2E.

### Tablet landscape coordinates (1280×800 logical)
- Play/Pause: (737, 345); Next: (878, 345); Prev: (596, 345)
- Volume Down: (590, 441); Volume Up: (743, 441)
- Seek slider: x 558..1227 at y=217 (tap/swipe x = 558 + fraction × 669)
- `uiautomator dump` on tablet can be flaky/stale; prefer `screencap -p /sdcard/x.png` + `adb pull` and tablet logcat (`MainActivity: applyTrackState ...`).
- Phone host toggle button: find `com.nhg.btmusic:id/hostToggleButton` bounds via `uiautomator dump /sdcard/ui.xml`.

## App architecture (quick map)

- `MainActivity.kt`: mode selector, host screen, controller kiosk UI, album art + palette gradient (`gradientOverlay` is first child, full-screen behind content), HID volume first then RFCOMM fallback.
- `host/BluetoothHostServer.kt`: RFCOMM server (SPP UUID), line JSON protocol, sends art only when title/artist changes.
- `host/MediaBridgeListenerService.kt`: NotificationListenerService; MediaSession callbacks → `pushState()`; album art 512×512 JPEG q90; volume sync via `ContentObserver(Settings.System.CONTENT_URI)` + 300 ms poll; `CMD_VOL_*` calls `adjustStreamVolume`.
- `host/HostForegroundService.kt`: connectedDevice FGS keeping host server alive.
- `client/BluetoothClientManager.kt`: RFCOMM client, 3 s reconnect loop, `StateFlow<TrackState>`.
- `client/BluetoothHidVolumeClient.kt`: `BluetoothHidDevice` (API 28+) Consumer Control HID report sender (Report ID 1: 0x01 Vol+, 0x02 Vol−, release 0x00 after 40 ms). `registerApp` with SDP name `BTMusicRemote`; connects to the phone when registered; falls back to RFCOMM if not connected/unsupported.
- `protocol/BluetoothProtocol.kt`: `TrackState`, `RemoteCommand`, JSON, SPP UUID; 7 unit tests in `app/src/test/.../BluetoothProtocolTest.kt`.

## Critical findings (don't re-investigate)

- **vivo volume block:** vivo V2202 Android 15 runs a vendor `com.vivo.vivoaudiopolicy` `PlaybackVolumePolicy` inside `AudioService`; `checkChangeStreamVolumeAllow` returns `false` for any non-whitelisted package on `STREAM_MUSIC` (even fake package names return false; only `com.android.systemui`/whitelisted packages pass). All of these are silently dropped for our app: `setStreamVolume`, `adjustStreamVolume`, `adjustSuggestedStreamVolume`, `setVolumeIndexForAttributes`, `setVolumeGroupVolumeIndex` (needs privileged perm), `adjustVolumeGroupVolume`, `MediaController.adjustVolume`, and even `cmd media_session volume` from shell. Hardware/system volume keys work (system uid). Do not waste time retrying AudioManager APIs on this phone.
- **Working bypass = HID Consumer Control:** `BluetoothHidDevice` on the tablet sends Volume Increment/Decrement reports; the phone's system input stack handles them → volume changes 1→2→1 etc. Verified with logs: `HidVolume: registerApp returned true`, `onAppStatusChanged(registered=true)`, `onConnectionStateChanged(..., state=2)`, `sendReport ... sent=true released=true`.
- Hardware `input keyevent KEYCODE_VOLUME_UP/DOWN` is flaky for tests (can jump volume); note vivo's `input keyevent` behaves oddly with concurrent physical presses. Use tablet taps/ADB commands when possible.
- **Latency fix measurement:** phone logcat `MediaBridge: Volume changed to X/15` vs tablet logcat `MainActivity: applyTrackState vol=X/15`. Clocks differ: use `adb shell date +%s%3N` on both and compare (measured tab−phone offset about −1322 ms at test time). Result: keyevent command end → tablet render ≈ **283–402 ms**; `input keyevent` command itself takes ~220–260 ms.
- `logcat -c` then app `Log.d` on phone may not show reliably for MediaBridge; `Log.i` shows. System logcat on phone is sparse (vivo filters AudioService logs).

## Step F results (2026-12-25, final debug APK)

- **Screen off:** phone `mWakefulness=Asleep`; tablet PLAY_PAUSE works (phone PLAYING→PAUSED, `Received command: PLAY_PAUSE`), RFCOMM stays connected. HID VOL reports are sent (`HidVolume ... sent=true released=true`) but vivo does NOT apply volume while asleep (tested VOL_DOWN 15→15 and VOL_UP 14→14); after `KEYCODE_WAKEUP` VOL_DOWN applied 15→14. After wake the phone may sit on the lock screen/NotificationShade: `wm dismiss-keyguard` + swipe up, or wait until `mCurrentFocus` is MainActivity.
- **Auto-reconnect:** stopping/starting Host Server on phone → `Client connected: Lenovo tb8505x` **1127 ms** after Start tap, `SYNC` 421 ms later; tablet `Connected to vivo V25` and re-synced track + art. Screenshot: `test_artifacts/stepf_reconnected_track.png`.
- **Cleanup:** playback paused from tablet, tablet `accelerometer_rotation=1` + `user_rotation=0`, crash buffer 0 entries and no FATAL/SecurityException for our package on either device.
- Tablet coordinates are landscape-only: if tablet is rotated portrait (user_rotation=0) set `settings put system user_rotation 1` before tapping.

## Build & release

- Debug APK: `app\build\outputs\apk\debug\app-debug.apk`
- Release APK (R8 minified + shrinkResources, signed with local keystore): `app\build\outputs\apk\release\app-release.apk`
- `keystore.properties` + `keystore/release.jks` exist locally and are **gitignored** (alias `btmusic`, password `btmusic2026`). Fresh clones without them build release with debug signing fallback.
- Publish: `gh release create v1.0.0 <apks> --title ... --notes ...`
- Repo: `AadiVIP/bt-music-remote`.

## Verification checklist (when devices are back)

See `TODO.md` → Remaining. Key commands:

```powershell
$adb = 'D:\android studio files\platform-tools\adb.exe'
$P = '15965315750004W'; $T = 'HA15T4MD'
& $adb -s $P shell "cmd media_session volume --stream 3 --get"   # phone media volume (no `media` shell cmd on vivo)
& $adb -s $P shell "dumpsys media_session | grep -E 'package=in.krosbits|state=PlaybackState|metadata: size' | head -n 3"
& $adb -s $T logcat -d -v time | Select-String 'HidVolume|applyTrackState'
& $adb -s $T shell screencap -p /sdcard/x.png; & $adb -s $T pull /sdcard/x.png test_artifacts\x.png
```

- Cleanup: restore `adb -s $T shell settings put system accelerometer_rotation 1`; pause playback from tablet; check `logcat *:E` on both for `FATAL EXCEPTION` / unhandled `IOException` / `SecurityException`.
- Temp diagnostic files `%TEMP%\vivo_fw` (decompiled vivo/system jars, ~700 MB) can be deleted.
