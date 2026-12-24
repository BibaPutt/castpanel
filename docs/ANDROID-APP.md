# Android app — build, install and use

The phone side of CastPanel is a native Android app written in **Kotlin + Jetpack Compose (Material 3)**. It discovers the Pi, pairs with it, resolves links, and acts as the remote control and state display.

| | |
| --- | --- |
| Application ID | `app.castpanel` |
| Version | `0.3.0` (versionCode 3) |
| Min SDK | 26 (Android 8.0) |
| Target / compile SDK | 36 |
| Kotlin / AGP / Gradle | Kotlin 2.0.21, Android Gradle Plugin 8.9.2, Gradle 8.11.1 |
| UI | Jetpack Compose BOM 2024.12.01, Material 3, dark theme |
| Networking | OkHttp 4.12.0, org.json, NewPipeExtractor v0.27.1 (JitPack) |

> There is no release signing configuration or Play Store listing. Builds are **debug APKs**. Each machine's debug keystore is different, so an APK built elsewhere will not install over an existing copy unless signed with the same key.

## Prerequisites

- **JDK 17 or newer** (the project compiles to Java 17; JDK 21 is used by the test runner).
- **Android SDK** with platform 36 and build-tools (36.x). Android Studio is optional; the Gradle wrapper is committed.
- `adb` (platform-tools) and a phone with **USB debugging** enabled, or an emulator image (API 29+ recommended; the app's minSdk is 26).

Create `android/local.properties` if Android Studio has not already done so:

```properties
sdk.dir=C\:\\path\\to\\android-sdk
```

`local.properties` is machine-specific and ignored by git. Do not commit it.

## Build and install

From the repository root:

```bash
cd android

# optional: unit tests + lint + debug APK in one go
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug

# build just the APK
./gradlew :app:assembleDebug
```

The APK is written to:

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

Install over USB:

```bash
adb devices
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The app requests the following permissions at runtime as needed: notifications, nearby Wi-Fi/network state (for discovery), microphone/audio capture (only if you use the experimental capture lane) and screen capture/MediaProjection (same). Notification-listener access is optional and used for media transport controls. Pairing and casting links work without the capture permissions.

### If `adb install -r` fails with a signature error

`INSTALL_FAILED_UPDATE_INCOMPATIBLE` means the APK is signed with a different debug key than the installed app. Either:

- rebuild with the same Android user home / debug keystore that produced the installed APK (on a shared machine, check `ANDROID_USER_HOME`), or
- uninstall the old package first (`adb uninstall app.castpanel`) and install fresh. This wipes the app's stored receiver token, so you will pair again.

A quick signature check with build-tools:

```bash
apksigner verify --print-certs app/build/outputs/apk/debug/app-debug.apk
```

## First run

1. Connect the phone to the **same Wi-Fi/LAN** as the Pi. Allow local-network/multicast traffic if Android asks.
2. Open the app → **Receivers**. The Pi appears after its mDNS announcement (`_castpanel._tcp`). Wait a few seconds or use the manual IP field (`<pi-ip>`) if discovery is blocked.
3. Enter the **6-digit code shown on the TV** and tap **Pair**.
4. Go to **Home**. When you start a link or channel, the transport bar shows play/pause, seek, speed, volume, captions and audio menus.

If pairing fails, the Pi may be showing a newer code (codes rotate every 120 s and on boot) or pairing may be in its 60-second lockout after three wrong attempts. See [SETUP-RASPBERRY-PI.md](SETUP-RASPBERRY-PI.md#9-pair-your-phone).

## What is on each screen

### Home / Cast tab

The control panel. It shows the selected receiver, what is currently playing, the transport controls and the main cast action. It is the entry point for a Watch session:

- play / pause (also reachable from the notification shade),
- timeline scrubbing and skip,
- speed, volume, mute,
- **Captions** and **Audio** track dropdowns (when the stream exposes tracks),
- quality/stream choices when the resolver offers them,
- a link field / share-handled text for links and pages.

When **another paired phone** starts something, the Home screen switches to the TV view on its own: the card shows "On TV" with the title, and the transport bar follows what the Pi reports. Seek, ±10 s and speed appear only for seekable link/YouTube video; Live TV shows a **LIVE** label with play/pause, captions/audio and volume; screen mirror and music cast show play/pause, volume and **Stop on TV**; ambient photos show a short note instead of a transport bar. The phone that is casting keeps its own local controls.

**Long-press the "CastPanel" wordmark** at the top to toggle the TV debug stats overlay. The same switch lives in **Settings → Diagnostics**.

### Receiver (in Settings)

Discovered receivers with latency/status, the selected receiver, the pairing-code field and **Pair**, plus **Manual IP**. Use this to switch between Pis or pair a second device.

### Settings

Grouped sections:

- **Receiver** — current receiver, reset pairing token, pairing a new receiver, and a **TV status** card: live TV screen preview (refreshed every few seconds while the section is open), TV screen state, latency, ambient slideshow, Pi temperature/power/memory, and **Clean memory**, **Reboot Pi**, **Power off Pi**. Reboot and power-off ask for confirmation.
- **LED Panel** — open the LED controls; shows driver/availability.
- **Bluetooth audio** — enable, scan, pair/connect a headset, switch audio back to TV.
- **Playback / quality** — stream quality and audio/video bitrate preferences used by the resolver.
- **Ambient idle** — slideshow on/off, album management, smart rotation.
- **Diagnostics** — "TV video debug overlay" switch, Pi temperature/uptime/throttle/stream details.
- **TV picture scale** — fit/scale the video plane for your TV.
- **About** — app and build information.

### Live TV

Browse/search the Pi's iptv-org catalogue, filter by country/category/language, open **My TV** and add user M3U playlist URLs. Picking a channel starts it on the TV. Inside the session, source chips let you switch mirrors and quality chips let you pick an HLS variant.

### Movies & TV (WatchWave)

A built-in WebView browser that opens the WatchWave site, with a **TV-only** cast sheet (rows that play on the TV). The app follows the site's search suggestions, cards and title dialogs to learn what you are looking at, opens the site's title page, and the sheet lists the player servers found for that title — **Orion, Titan, Atlas, Lyra, BigBang, Polaris** and others (Vela appears only when the site has it enabled, currently off on the site) — followed by StreamRip rows and a Harbour fallback note.

Flickola (VidRift) sources are fetched inside a hidden WebView so the same-origin request carries the browser context; the extra playback headers the embed host wants are sent to the Pi with the stream and applied to mpv. `StreamRip`, `Harbour` and the file/mirror rows come from the same page data. The system back button and the app bar back arrow step back through the WatchWave page history first and only then leave to CastPanel. Phone audio stays silent while the TV plays.

> WatchWave and its player servers are third-party services outside this project; the sheet only lists servers the site returns at that moment.

### TV Remote

A CEC remote: direction pad, OK/select, back, home, menu, info, media transport keys, volume up/down and TV power. It has its own **Remote** tab in the bottom bar (also reachable from the floating button in Settings and Live TV). Requires the Pi's `cec-utils` package and a CEC-capable TV connection. Fast volume taps are coalesced and paced so the remote stays responsive.

### Ambient Photos

Add up to 10 public Google Photos album or Google Drive folder links, name them, choose active albums, view the photo grid, rotate a photo, show one now, delete with undo, and resync. If OpenCV is missing on the Pi, smart rotation is simply unavailable.

### LED Panel

Controls for the optional GPIO RGB driver: mode (manual / ambient / sound), RGB colour, brightness, speed and sensitivity.

## How link resolving works on the phone

```text
User shares / pastes a link
        │
        ▼
Is it YouTube? ── yes ──► NewPipeExtractor (on phone) ──► pick video/audio streams
        │                                               └► SponsorBlock segments (best effort)
        │ no
        ▼
Send page/stream URL to Pi ──► iptv.py resolver (direct media, embeds, HLS, yt-dlp fallback)
        │
        ▼
receiverd.py starts the session in the one mpv via IPC
```

The phone does **not** mirror its screen for normal casting; it sends stream/page URLs (or catalogue IDs for Live TV) to the Pi, and the Pi plays them directly. Resolving YouTube on the phone keeps the Pi free from extractor work and lets the APK carry the pinned NewPipeExtractor dependency.

## Experimental / in-progress code

The tree contains phone-side capture services (`capture/AudioCaptureService.kt`, `capture/VideoCaptureService.kt`, RTSP/RTP packetizers) and a loopback control API (`control/`, `127.0.0.1:8790`, used by the test harness). These are not part of the stable "link + Live TV + local media + ambient" flow described in this guide. Treat them as work in progress: they may require extra permissions/device support and are not what the main screens depend on.

## Project layout

```text
android/app/src/main/java/app/castpanel/
├─ MainActivity.kt, CastPanelApp.kt   entry + app shell
├─ adfree/          NewPipeExtractor-based resolver, SponsorBlock fetch, OkHttp downloader
├─ capture/         experimental RTSP capture services (audio/video)
├─ compat/          device checks
├─ control/         loopback test API (127.0.0.1:8790) and its token store
├─ data/            DataStore token and whitelist storage
├─ net/             discovery, pairing, WebSocket protocol, ambient/IPTV/LED/Bluetooth HTTP clients
├─ session/         media-session transport control, notification access
├─ ui/              CastPanelState, screens (Home, Live TV, Settings, ReceiverSheet, …), components, theme
└─ test/            JVM unit tests (e.g. LinkStreamPickerTest)
```

Test commands and the test harness are described in [DEVELOPMENT.md](DEVELOPMENT.md). Protocol messages are documented in [ARCHITECTURE.md](ARCHITECTURE.md).

## Troubleshooting

| Symptom | Check |
| --- | --- |
| Gradle cannot find the Android SDK | `android/local.properties` has the right `sdk.dir`; open the project once in Android Studio or create the file manually. |
| Wrong Java version | Use JDK 17+; do not override the JDK in individual commands if the project pins one in `gradle.properties`. |
| App cannot see the Pi | Same LAN/subnet; no AP/client isolation; `http://<pi-ip>:8787/health` opens from the phone's browser; add the phone IP to `announceUnicastTo` on the Pi if multicast is blocked. |
| Pairing code rejected | Code rotates every 120 s and changes on boot; after three wrong tries wait 60 s. `cat /home/cast/castpanel/pair-code.txt` gives the current code. |
| Install fails with signature mismatch | Rebuild with the same debug keystore or uninstall first (wipes pairing). |
| Bluetooth scan finds nothing | Phone is not what pairs with the headset — the **Pi** is. Enable Bluetooth audio, make sure `bluez`/`bluealsa` are installed and the helper `/usr/local/sbin/castpanel-bt` exists, then scan from the app. |
