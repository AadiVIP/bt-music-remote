# BT Music Remote

Turn an old Android tablet into a full-screen Bluetooth media controller for your phone — no Wi-Fi, no cloud, no accounts.

[![Release](https://img.shields.io/github/v/release/AadiVIP/bt-music-remote?style=flat-square)](https://github.com/AadiVIP/bt-music-remote/releases)
[![CI](https://github.com/AadiVIP/bt-music-remote/actions/workflows/android.yml/badge.svg)](https://github.com/AadiVIP/bt-music-remote/actions/workflows/android.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![API 24+](https://img.shields.io/badge/API-24%2B-brightgreen.svg)](https://developer.android.com/)
[![Kotlin](https://img.shields.io/badge/Kotlin-7F52FF.svg?logo=kotlin&logoColor=white)](#)

## Screenshots

![BT Music Remote controller in landscape](docs/screenshots/controller-landscape.png)

| Controller (portrait) | Host (phone) |
| --- | --- |
| ![Controller portrait](docs/screenshots/controller-portrait.png) | ![Host phone](docs/screenshots/host-phone.png) |

## Features

- **Bluetooth Classic RFCOMM + HID Consumer Control** — media metadata and transport commands travel over an RFCOMM socket; volume uses standard HID Volume Increment/Decrement reports so it works even on OEM ROMs that block third-party `AudioManager` volume calls.
- **Rich now-playing screen** — 320×320 WebP album art (delivered asynchronously in its own `ART` packet, decoded + palette-extracted off the main thread) plus an animated Material Palette full-bleed glow that recolors the whole controller background per track. Text and art are decoupled so track switches update the title instantly while the cover follows.
- **Low-RAM kiosk UI** — plain XML layouts + ViewBinding, no Compose runtime; immersive full-screen in portrait and landscape.
- **Tiny footprint** — ~1.5 MB R8-minified and resource-shrunk release APK (~7 MB debug).
- **Automatic reconnect** — the controller retries every 3 s and recovers the session in ~1 s; live phone volume changes sync to the controller in ~0.3–0.4 s.
- **Zero Wi-Fi / internet required** — the app requests no network permission at all.

## Installation & Setup

1. Download the latest APK from [Releases](https://github.com/AadiVIP/bt-music-remote/releases) (`bt-music-remote-*-release.apk` recommended) and install the **same APK on both the phone and the tablet**.
2. Pair the phone and tablet once in Android Bluetooth settings.
3. **Phone:** open BT Music Remote → **Host (Phone)**.
   - On Android 13+, if Notification Access is greyed out, go to *App Info → ⋮ → Allow restricted settings*, then enable **Notification access** for BT Music Remote.
   - Set the app's battery usage to **Unrestricted** so the host foreground service keeps running.
   - Tap **Start Host Server**.
4. **Tablet:** open BT Music Remote → **Controller (Tablet)** → pick the paired phone. Landscape is recommended for the kiosk layout.
5. Grant the nearby-devices/notification permissions when prompted, and accept the HID connection request on the phone if shown (Android 9+ tablet).
6. Optional: on the phone's Host Mode screen, **Wake screen for remote volume** (default ON on vivo) lets the tablet briefly wake the phone to apply a volume press while the phone screen is off.

**Troubleshooting:** if tablet volume buttons do nothing, make sure the phone screen is on or the wake switch is enabled; if HID never connects after upgrading from an older build, unpair and re-pair the devices once to refresh the Bluetooth SDP cache.

## Architecture & Wire Protocol

| Component | Role |
| --- | --- |
| `MainActivity` | Mode selector, Host screen (status, wake switch, current track), Controller kiosk UI (album art, palette gradient, seek slider, ticker) |
| `host/HostForegroundService` | Keeps the host RFCOMM server alive with a foreground notification |
| `host/BluetoothHostServer` | RFCOMM server: pushes `STATE` packets, dispatches incoming `CMD` packets |
| `host/MediaBridgeListenerService` | Notification-listener media bridge: MediaSession metadata/playback/art (512×512 JPEG q90), volume sync (`ContentObserver` + 300 ms poll), screen-on state, wake lock for HID volume |
| `client/BluetoothClientManager` | RFCOMM client with 3 s reconnect loop and `StateFlow<TrackState>` |
| `client/BluetoothHidVolumeClient` | `BluetoothHidDevice` HID Device (Consumer Control, Report ID 1) for tablet → phone volume |
| `protocol/BluetoothProtocol` | Packet models, JSON codec, commands, UUID |

- **Transport:** Bluetooth Classic RFCOMM (SPP) using UUID `8ce255c0-200a-11e0-ac64-0800200c9a66`, service name `BTMusicRemote`.
- **Framing:** one UTF-8 JSON object per line (`\n` terminated), either a `STATE` packet (host → controller) or a `CMD` packet (controller → host).

```json
{"type":"STATE","title":"Hot n Cold","artist":"Katy Perry","isPlaying":true,"positionMs":60000,"durationMs":220000,"volume":14,"maxVolume":15,"screenOn":true,"trackKey":"Hot n Cold|Katy Perry","hasArt":true}
{"type":"ART","trackKey":"Hot n Cold|Katy Perry","artHash":123456789,"artBase64":"<base64 WebP, 320x320 q78>"}
{"type":"CMD","cmd":"SEEK","pos":60000}
```

- `STATE` packets are tiny text-only snapshots and never carry image bytes (legacy hosts may still inline `artBase64`, which is parsed for backward compatibility). The host coalesces pending `STATE`s, always writes the newest `STATE` ahead of a queued `ART`, and encodes art asynchronously (CRC32 `artHash` dedupes identical covers).
- `ART` packets carry the cover separately; `artBase64: ""` clears the cover to the placeholder icon. The controller ignores stale `ART` packets whose `trackKey` no longer matches the latest `STATE`. `screenOn` defaults to `true` when absent for backward compatibility.

| Command | `pos` | Meaning |
| --- | --- | --- |
| `PLAY_PAUSE` | – | Toggle play/pause on the active media session |
| `NEXT` | – | `skipToNext()` |
| `PREV` | – | `skipToPrevious()` |
| `SEEK` | ms | `seekTo(pos)` |
| `VOL_UP` / `VOL_DOWN` | – | RFCOMM fallback: `adjustStreamVolume(STREAM_MUSIC, …)` |
| `SYNC` | – | Request a fresh `STATE` snapshot |
| `WAKE_SCREEN` | – | Briefly wake the phone screen so an incoming HID volume report is applied |

## OEM Notes (Vivo / OriginOS / FuntouchOS)

- Vivo's `PlaybackVolumePolicy` (in `com.vivo.vivoaudiopolicy`) silently ignores `setStreamVolume`, `adjustStreamVolume`, `adjustSuggestedStreamVolume` and similar volume calls from non-whitelisted third-party packages, even with `MODIFY_AUDIO_SETTINGS`.
- **Automatic Bluetooth HID volume bypass:** the tablet registers a Consumer Control HID Device (Report ID 1: bit 0 = Volume Increment `0x01`, bit 1 = Volume Decrement `0x02`, released with `0x00` after 40 ms). Android routes these reports through the phone's input stack like a headset volume key, so the system applies them. No user action is needed beyond the initial pairing/HID connection; if HID is unavailable the controller falls back to RFCOMM `VOL_UP`/`VOL_DOWN`.
- **Screen-off volume:** vivo drops HID volume reports while the phone is asleep. With **Wake screen for remote volume** enabled (default ON for `Build.MANUFACTURER == vivo`), the controller sees `screenOn=false` in the last `STATE` packet, sends `WAKE_SCREEN`, waits 200 ms, then fires the HID report. The host acquires a 1.5 s `SCREEN_DIM_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP` wake lock (tag `BTMusicRemote:HidVolWake`, `WAKE_LOCK` permission), which briefly wakes the display so the volume step applies. Play/pause, next/previous and seek over RFCOMM already work with the screen off without waking the phone.

## Building from Source

Requirements: JDK 17 or newer (CI uses Temurin 21), Android SDK Platform 36, Build-Tools 36.0.0, Gradle wrapper 9.6.0 / AGP 9.5.3 (built-in Kotlin). The Android SDK location is read from `ANDROID_HOME` or `local.properties`.

```bash
# Unit tests + debug APK
./gradlew testDebugUnitTest assembleDebug --no-daemon

# Minified, resource-shrunk release APK (R8 strips Log.v/d/i)
./gradlew assembleRelease --no-daemon
```

On Windows use `gradlew.bat` instead of `./gradlew`. Release outputs land in `app/build/outputs/apk/release/app-release.apk`; debug in `app/build/outputs/apk/debug/app-debug.apk`.

**Release signing (optional):** create a git-ignored `keystore.properties` in the repo root with `storeFile`, `storePassword`, `keyAlias`, `keyPassword`. Without it, `assembleRelease` falls back to debug signing so the build still works on a fresh clone.

```text
app/src/main/java/com/nhg/btmusic/
├── MainActivity.kt                 # Modes, Host UI, Controller kiosk UI, palette gradient
├── client/                         # RFCOMM client + HID volume sender
├── host/                           # RFCOMM server, foreground service, media bridge
└── protocol/                       # Wire protocol models + JSON codec
app/src/test/.../BluetoothProtocolTest.kt   # Unit tests for STATE/CMD serialization
```

## License

[MIT](LICENSE) © 2026 Aadi Shekhar
