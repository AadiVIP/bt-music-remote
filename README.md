# BT Music Remote

Turn an old Android tablet into a full-screen Bluetooth media controller for your phone's music playback — no Wi-Fi, no cloud, no accounts, just Bluetooth Classic RFCOMM (+ a tiny HID Consumer Control channel for volume).

| Tablet controller (landscape) | Next / previous track | Phone host |
| --- | --- | --- |
| ![Tablet landscape](docs/screenshots/tablet-landscape.png) | ![Next track](docs/screenshots/tablet-next-track.png) | ![Phone host](docs/screenshots/phone-host.png) |

## Features

- **Two modes in one APK**
  - **Host (phone):** reads the active media session (title, artist, album art, position, duration, play state, music volume) via `NotificationListenerService` and serves it over Bluetooth Classic RFCOMM.
  - **Controller (tablet):** connects to the paired phone, renders a full-screen kiosk UI with play/pause, next/prev, seek slider, live position ticker, volume, and synced album art with a palette-matched full-bleed gradient background.
- **Album art**: host encodes 512×512 JPEG (quality 90) and sends it only on track change; the controller recolors the whole background from the artwork with AndroidX Palette.
- **Live volume sync**: a `ContentObserver` on system volume settings + a 300 ms fallback poll keep the controller's volume readout in sync with phone hardware volume keys (measured ~0.3–0.4 s end-to-end).
- **Volume control from the tablet**: sends standard Consumer Control HID Volume Increment/Decrement reports (`BluetoothHidDevice`, Android 9+), which the phone's input stack handles like a headset volume key. On devices where HID isn't available/connected, the controller falls back to the RFCOMM `VOL_UP` / `VOL_DOWN` commands.
- **Auto-reconnect**: controller retries the RFCOMM connection every 3 s and recovers the session automatically.
- **Immersive full-screen controller** with landscape support, moving marquee title, and Material 3 styling.

## How it works

```
 Phone (Host)                                    Tablet (Controller)
 ┌──────────────────────────┐                    ┌───────────────────────────┐
 │ NotificationListenerSvc  │  RFCOMM (SPP UUID) │ BluetoothClientManager    │
 │  └─ MediaController      │ ─── TrackState ──▶ │  └─ StateFlow<TrackState> │
 │ BluetoothHostServer      │ ◀── RemoteCommand ─│ MainActivity (kiosk UI)   │
 │ HostForegroundService    │                    │ BluetoothHidVolumeClient  │
 └──────────────────────────┘                    │  └─ HID volume reports    │
               ▲                                 └─────────────┬─────────────┘
               │  MediaSession + audio volume                  │ Bluetooth HID (Consumer Control)
       Music apps on phone                             Phone input stack → system volume
```

- **Transport:** Classic Bluetooth RFCOMM socket using the well-known SPP UUID (`00001101-0000-1000-8000-00805F9B34FB`) with a custom JSON line protocol (`app/src/main/java/com/nhg/btmusic/protocol/BluetoothProtocol.kt`).
- **Commands:** `PLAY_PAUSE`, `NEXT`, `PREV`, `SEEK`, `VOL_UP`, `VOL_DOWN`, `SYNC`.
- **Volume bypass (why HID?):** On some OEM ROMs (notably vivo Android 15) a vendor *PlaybackVolumePolicy* in the audio service silently drops `setStreamVolume` / `adjustStreamVolume` / `adjustSuggestedStreamVolume` calls from any non-whitelisted package. The controller's HID Volume Increment/Decrement reports are processed by the system input stack as if they came from a Bluetooth headset, so volume up/down still works from the tablet.

## Permissions

- `BLUETOOTH_CONNECT` (Android 12+), `BLUETOOTH` / `BLUETOOTH_ADMIN` (≤ Android 11)
- `POST_NOTIFICATIONS` (Android 13+)
- `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_CONNECTED_DEVICE` (host server notification)
- `MODIFY_AUDIO_SETTINGS` (fallback RFCOMM volume commands)
- **Notification access** (special access, enabled from the Host screen) — required for media session metadata on the host.

## Setup

1. Pair the phone and tablet once in Bluetooth settings.
2. Install the APK on both devices (debug or release from [Releases](https://github.com/AadiVIP/bt-music-remote/releases)).
3. **Phone:** grant Notification access when prompted, pick **Host Mode**, tap **Start Host Server**.
4. **Tablet:** pick **Controller Mode**, select the paired phone from the device picker. Rotate to landscape for the kiosk layout.
5. Allow the tablet (Android 9+) to use the HID channel when the controller connects.

## Build

Requirements: JDK 17, Android SDK (compileSdk 36, build-tools 36.0.0), Android Studio or Gradle wrapper.

```powershell
# Debug
.\gradlew.bat assembleDebug
# Release (R8 minified + resource shrinking; uses keystore.properties if present)
.\gradlew.bat assembleRelease
# Unit tests
.\gradlew.bat testDebugUnitTest
```

APK outputs:
- Debug: `app/build/outputs/apk/debug/app-debug.apk`
- Release: `app/build/outputs/apk/release/app-release.apk`

### Release signing

Create `keystore.properties` in the repo root (ignored by git) and a keystore:

```properties
storeFile=keystore/release.jks
storePassword=…
keyAlias=btmusic
keyPassword=…
```

Without `keystore.properties`, release builds fall back to debug signing so the build still works on a fresh clone.

## Device notes & known limitations

- **vivo phones (tested on vivo V2202, Android 15):** third-party `AudioManager` volume APIs are blocked by `com.vivo.vivoaudiopolicy` (including hidden APIs and `MediaController.adjustVolume`). The tablet's HID volume buttons work around this and were verified on the test device (stream volume 1→2→1). The RFCOMM fallback `VOL_UP`/`VOL_DOWN` commands remain available for other devices.
- **HID support:** requires Android 9+ on the tablet and a phone that exposes the Bluetooth HID Host profile. If the phone rejects the HID connection after the tablet previously had a stale SDP cache, unpair/re-pair once.
- **Phone asleep (vivo):** with the phone screen off, RFCOMM transport controls (play/pause, next/prev, seek) still work, but vivo drops HID volume reports until the screen is woken; volume buttons work again immediately after wake.
- **Notification access** is mandatory for media metadata; if revoked, the host screen reports it and the controller shows "Nothing playing".
- **Previous button** calls `MediaTransportControls.skipToPrevious()`. Some players (e.g., Musicolet) restart the current track instead of jumping to the previous track depending on playback position and player settings.
- **Album art** is only pushed on track change; the controller caches the last art.

## Project structure

```
app/src/main/java/com/nhg/btmusic/
├── MainActivity.kt                 # Mode selector, host screen, controller UI, palette gradient
├── client/
│   ├── BluetoothClientManager.kt   # RFCOMM client + reconnect loop
│   └── BluetoothHidVolumeClient.kt # HID Consumer Control volume sender (API 28+)
├── host/
│   ├── BluetoothHostServer.kt      # RFCOMM server + state/command dispatch
│   ├── HostForegroundService.kt    # Keeps host alive in background
│   └── MediaBridgeListenerService.kt # MediaSession bridge, art encoding, volume polling
└── protocol/
    └── BluetoothProtocol.kt        # TrackState / RemoteCommand JSON protocol
app/src/test/.../BluetoothProtocolTest.kt  # 7 protocol unit tests
```

## Roadmap / TODO

See [TODO.md](TODO.md). Release notes live in GitHub Releases.
