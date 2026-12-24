<div align="center">

<img src="docs/logo.png" width="112" alt="CastPanel logo">

# CastPanel

**Make your old TV smart — cast from your phone.**

CastPanel gives any HDMI TV a smart upgrade: an Android app on your phone and a small receiver on a Raspberry Pi plugged into the TV. Send links and YouTube videos, browse Live TV, browse Movies & TV in the built-in WatchWave browser, play local movies, or leave the TV on a photo slideshow — all over your own LAN, with no cloud account in the middle. Pair more than one phone and every phone sees what is playing on the TV and can control it.

![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)
![Raspberry Pi 3B+](https://img.shields.io/badge/Raspberry%20Pi-3B%2B-C51A4A?logo=raspberrypi&logoColor=white)
![Python stdlib only](https://img.shields.io/badge/Pi-Python%20stdlib%20only-3776AB?logo=python&logoColor=white)
![Kotlin Compose](https://img.shields.io/badge/Android-Kotlin%20%2B%20Compose-7F52FF?logo=kotlin&logoColor=white)
![License GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue)

**[Download the latest release](https://github.com/BibaPutt/castpanel/releases/latest)** — phone APK + Pi receiver zip.

<img src="pi/nowplaying-preview.png" width="720" alt="CastPanel TV now-playing card">

<sub>On the TV — the now-playing card drawn by the receiver (design preview).</sub>

</div>

---

## What is CastPanel?

CastPanel is two pieces that work as one:

- **An Android phone app** that discovers receivers, pairs with one, and controls what the TV is doing: browse and start playback, use the watch transport bar, browse Live TV, manage ambient photos, use the TV as a remote, and change settings.
- **A Raspberry Pi receiver** that owns the TV's HDMI output. A single Python process (`receiverd.py`) handles discovery, pairing, the control WebSocket and state machine, while one long-lived `mpv` process does the actual decoding and rendering on DRM/KMS.

Everything runs on your local network. The Pi is headless, boots straight into an idle card or ambient slideshow, and waits for your phone.

```mermaid
flowchart LR
    Phone["Android app<br/>discovery + remote + resolver"]
    Receiver["receiverd.py<br/>mDNS · pairing · HTTP · WebSocket"]
    IPTV["iptv.py<br/>Live TV catalogue · HLS · web resolver"]
    MPV["mpv (one process per boot)<br/>V4L2 zero-copy → DRM/KMS"]
    TV["TV over HDMI"]

    Phone -- "mDNS _castpanel._tcp" --> Receiver
    Phone -- "POST /pair · WS /control" --> Receiver
    Receiver --> IPTV
    Receiver -- "IPC /run/castpanel/mpv.sock" --> MPV
    MPV --> TV
```

## What it is not

Being clear about the boundaries matters more than a long feature list.

| It is… | It is not… |
| --- | --- |
| A self-hosted LAN casting system for your phones and a Pi | A Chromecast / Google Cast device. It does **not** speak the CastV2 protocol, so the Google Cast SDK and "Cast" buttons in other apps will not discover it. |
| A player for links, YouTube, public HLS/IPTV streams, local files and public web pages | A DRM workaround. It cannot play Netflix, Prime Video, Disney+ Hotstar, etc., and does not capture DRM-protected apps. |
| A small, readable Python receiver (stdlib only) + an Android app | A media server like Plex/Jellyfin. Local movies are just a folder of files on the Pi. |
| A private, actively used project shared as source | A polished consumer product. There is no Play Store release or stable release channel; builds are debug builds. |

## Features

- **Pair once, control from your phone** — mDNS discovery, a 6-digit code shown on the TV, a token that survives reboots, and WebSocket state shared across paired phones.
- **Multi-phone sync** — every paired phone receives the Pi's playback snapshot, so any phone can see the title, progress and paused state and control the TV. Controls adapt to what is playing: seek, ±10 s, speed, captions and audio for seekable links/YouTube; pause, captions/audio and volume for Live TV; play/pause, volume and **Stop on TV** for screen mirror and music cast; an ambient note when the TV is on the photo slideshow. The phone that is casting keeps its own local controls.
- **Movies & TV (WatchWave)** — a built-in WebView browser for the WatchWave site, with a TV-only "Play on TV" sheet. The sheet lists the player servers found for the title (Orion, Titan, Atlas, Lyra, BigBang, Polaris and others; Vela when the site enables it) plus StreamRip and a Harbour fallback. Flickola/VidRift sources are fetched through a hidden WebView so their embed-host headers can be sent to the Pi.
- **Link & YouTube casting** — YouTube links resolve on the phone with NewPipeExtractor (quality choice, SponsorBlock-style skip segments, watch progress); other pages/streams go through the Pi's resolver. Captions and audio track pickers, English audio preferred by default, and an optional TV debug stats overlay.
- **Live TV** — a searchable iptv-org catalogue (10,000+ channels at first build; Channels tab opens first), your own M3U playlists and "My TV" list, HLS source ranking for the Pi 3B+, auto/manual source switching and quality chips.
- **Local movies** — drop video/audio files into a folder on the Pi and browse them from the phone.
- **Ambient idle** — a photo slideshow on the TV from public Google Photos albums or a public Google Drive folder, with smart rotation, delete/resync/undo, and a weather/clock overlay.
- **TV remote & CEC** — HDMI-CEC navigation, volume and TV power from the phone.
- **Bluetooth headphone audio** — route the TV audio to a paired Bluetooth headset while video stays on HDMI.
- **Extras** — an optional 3-channel RGB LED panel driver (GPIO), Pi memory clean/reboot/power-off helpers, and a diagnostics screen showing temperature, throttling and stream stats.

More detail: **[docs/FEATURES.md](docs/FEATURES.md)**.

## Screenshots

**On the TV** — the now-playing card drawn by the receiver:

<img src="pi/nowplaying-preview.png" width="760" alt="TV now-playing preview">

Phone-app screens (Cast, Live TV, Movies & TV / WatchWave, Remote, Receivers, Settings) are described in [docs/ANDROID-APP.md](docs/ANDROID-APP.md); paired-state captures will be added as they are taken.

## How it works in one minute

1. **The Pi boots** into `castpanel-mpv.service` (the TV player) and `castpanel-receiver.service` (`receiverd.py`). The TV shows an idle card with a fresh 6-digit pairing code.
2. **The phone finds the Pi** over mDNS (`_castpanel._tcp`) and sends the code to `POST /pair` on port `8787`. The Pi returns a persistent token.
3. **The phone sends commands** over `ws://<pi>:8787/control`, authenticated with that token. The Pi's single state machine decides whether the TV shows idle, ambient photos, or playback.
4. **Playback never spawns its own player.** `receiverd.py` talks to one long-lived `mpv` over `/run/castpanel/mpv.sock`. That mpv is started with a Pi 3B+-specific pipeline: 1920×1080@60 KMS output, V4L2 hardware H.264 decode, zero-copy DRM_PRIME overlay, and ALSA HDMI audio.
5. **Live TV and web links** reuse the same player through `iptv.py`, which builds the catalogue, ranks HLS variants for the Pi, and resolves pages.

The full version — protocol messages, state machine, storage map and performance notes — is in **[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)**.

## Requirements

| Part | Needs |
| --- | --- |
| Phone | Android 8.0+ (minSdk 26). Built and tested on a real phone; no emulator-only features. |
| Receiver | Raspberry Pi 3B+ (1 GB RAM) as the tuned target, minimal Debian/Raspberry Pi OS Lite (tested on Debian 13 with kernel 6.18), HDMI TV, and a **good 5 V / 2.5 A power supply**. |
| Network | Phone and Pi on the same LAN; multicast allowed for mDNS discovery. |
| Build machine | JDK 17+ and Android SDK platform 36 / build-tools; Python 3 for the test helpers. |

## Quick start

1. **Prepare the Pi** — flash Raspberry Pi OS Lite, set the user to `cast`, enable SSH and connect it to your LAN.
2. **Install the receiver** — copy `pi/` to `/home/cast/castpanel`, install the two systemd units and `castpanel-stats.lua`, create the data folders, then enable the services.
3. **Pair** — power the Pi on with the TV connected. The TV shows a 6-digit code; open the phone app, pick the receiver, and enter the code.
4. **Cast something** — share a YouTube link or page to CastPanel, or use the Cast / Live TV / Movies & TV tabs. Open CastPanel on a second paired phone to see and control the same playback.

Step-by-step commands, the firmware settings, the helper scripts and troubleshooting are in the **[Raspberry Pi setup guide](docs/SETUP-RASPBERRY-PI.md)**.

To build the phone app:

```bash
cd android
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

See **[docs/ANDROID-APP.md](docs/ANDROID-APP.md)** for SDK setup, permissions and a tour of the screens.

## Documentation

| Document | What is inside |
| --- | --- |
| **[Raspberry Pi setup](docs/SETUP-RASPBERRY-PI.md)** | Flash to first playback: OS, packages, `config.txt`, files/folders, systemd units, sudo helpers, boot tuning, pairing, verification and troubleshooting. |
| **[Features](docs/FEATURES.md)** | What each feature does and how to use it. |
| **[Architecture](docs/ARCHITECTURE.md)** | Components, protocol, state machine, data flow, security model, file map and Pi playback pipeline. |
| **[Android app](docs/ANDROID-APP.md)** | Build, install, permissions, screen guide and phone-side resolving. |
| **[Development & testing](docs/DEVELOPMENT.md)** | Unit tests, Pi deploy scripts, test helper flags, and the repository's test-data caveats. |
| **[Pi directory reference](pi/README.md)** | What each file in `pi/` is for. |
| **[Third-party notices](third_party/NOTICE.md)** | Pattern references, linked dependencies and license notes. |

## Project structure

```text
castpanel/
├─ android/                 Android app (Kotlin, Jetpack Compose, Material 3)
│  └─ app/src/main/java/app/castpanel/
│     ├─ net/               discovery, pairing, WebSocket, ambient, IPTV, LED clients
│     ├─ ui/                Compose state, screens and components
│     ├─ session/           media-session transport control
│     ├─ capture/           experimental RTSP audio/video capture services
│     └─ adfree/            YouTube resolving (NewPipeExtractor) and SponsorBlock
├─ pi/                      Raspberry Pi receiver
│  ├─ receiverd.py          mDNS + pairing + HTTP + WebSocket + state machine
│  ├─ iptv.py               Live TV catalogue, M3U, HLS ranking, web resolver
│  ├─ led.py                optional GPIO RGB LED driver
│  ├─ castpanel-mpv.service one long-lived mpv (DRM/KMS, zero-copy)
│  ├─ castpanel-receiver.service  receiverd.py as the cast user
│  ├─ castpanel-stats.lua   optional TV watch-stats overlay
│  ├─ boot-tuning.sh        optional boot-time trimming
│  └─ settings.json         receiver name/ports template
├─ docs/                    guides, screenshots and logo
├─ tests/                   Python unit tests and Pi deploy/setup/test helpers
├─ third_party/NOTICE.md    attribution and dependency licenses
└─ LICENSE                  GPL-3.0
```

## Status and known limits

CastPanel is in active personal use on a Raspberry Pi 3B+ and two Android phones. Things that work well: multi-phone sync, Movies & TV (WatchWave) browsing and casting, link/YouTube playback, Live TV, local movies, ambient photos, CEC remote, captions/audio pickers, Bluetooth audio. Things to know before you rely on it:

- **What syncs between phones.** Each phone follows the Pi's snapshot. Seek and speed are only offered for seekable link/YouTube video; Live TV never gets a seek bar; screen mirror and music cast offer play/pause, volume and stop only. Next/previous/seek are not relayed back to the casting phone's source app.
- **Movies & TV depends on a third-party site.** WatchWave and its player servers (including Flickola/VidRift) are external services that can change, rate-limit or switch servers off at any time; the sheet only lists servers the site reports as enabled.

- **Raspberry Pi 3B+ is the target.** 1080p H.264 is hardware-decoded. VP9/AV1 have no hardware decoder on a 3B+, so those streams may stutter. Other Pi models are untested.
- **Power matters.** An under-voltage Pi will reset its GPU, drop off the network or freeze. If `vcgencmd get_throttled` is not `0x0`, fix the PSU/cable before debugging anything else.
- **No Google Cast compatibility and no DRM.** See "What it is not".
- **LAN only.** There is no cloud account, relay or remote access. Public internet is used only when fetching catalogues, album links, stream URLs, SponsorBlock segments or `yt-dlp` data.
- **Experimental code is present.** The phone-side RTSP capture services under `android/.../capture/` are not part of the documented, tested flow; treat them as in progress.
- **Debug builds only.** The APK is signed with the local debug key; building on a different machine produces a different signature (uninstall first, which wipes app data).
- **The Pi's test helper scripts contain the author's old LAN defaults** (host/user/password). Override them with your own values; see the setup guide.

## License

CastPanel is licensed under **[GPL-3.0](LICENSE)**. The Android app links [NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor) (GPL-3.0), and `third_party/NOTICE.md` already records the app as GPL-3.0. Pattern references and linked dependencies are listed in **[third_party/NOTICE.md](third_party/NOTICE.md)**.

## Credits

Built by [Arshdeep Singh (BibaPutt)](https://github.com/BibaPutt). Thanks to the open-source projects whose public behaviour and documentation informed parts of the design — listed with their licenses in `third_party/NOTICE.md` — and to the mpv, FFmpeg, NewPipeExtractor and iptv-org communities, plus the maintainers of the public stream and catalogue services CastPanel talks to at runtime (WatchWave and its player servers, VidRift/Flickola, iptv-org, public Google Photos/Drive album links). No code from those services is bundled.

---

<p align="center">
  <sub><b>#Android</b> · <b>#Kotlin</b> · <b>#JetpackCompose</b> · <b>#RaspberryPi</b> · <b>#Python</b> · <b>#Casting</b> · <b>#LiveTV</b> · <b>#IPTV</b> · <b>#mpv</b> · <b>#HDMICEC</b> · <b>#AmbientPhotos</b> · <b>#SelfHosted</b> · <b>#HomeLab</b> · <b>#CastPanel</b></sub>
</p>
