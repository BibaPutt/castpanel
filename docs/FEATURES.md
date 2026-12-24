# Features — what CastPanel does and how to use it

CastPanel has one job: let the phone decide what the TV shows, then get out of the way. This page walks through each feature, what the phone does, and what the Pi does.

> New here? Start with [SETUP-RASPBERRY-PI.md](SETUP-RASPBERRY-PI.md) to get the receiver running and paired, then come back.

## At a glance

| Feature | Phone side | Pi side |
| --- | --- | --- |
| Discovery & pairing | mDNS browse, 6-digit code entry, token stored on device | mDNS responder, `POST /pair`, fresh code every boot, 3-attempt lockout |
| Watch (links / YouTube) | NewPipeExtractor resolve on the phone, quality choice, SponsorBlock segments, share-sheet intake | mpv plays the chosen stream, watch monitor saves progress and skips segments |
| Live TV | Search/browse the catalogue, filters, sources, quality chips | `iptv.py` builds the catalogue, ranks HLS variants, resolves streams for mpv |
| Movies & TV (WatchWave) | Built-in WebView browser with a TV-only cast sheet; lists the player servers found for the title (Orion, Titan, Atlas, Lyra, BigBang, Polaris…), StreamRip rows and a Harbour fallback; Flickola/VidRift sources fetched via hidden WebView | mpv plays the chosen stream with the extra embed-host headers sent by the phone |
| Local movies | Folder browser over HTTP | Serves and plays files from `/var/lib/castpanel/media` |
| Ambient idle | Add album links, pick active albums, rotate/delete/show photos, resync | Downloads public albums/Drive folders, manages the index, runs the slideshow |
| TV remote | Direction pad, select/back/home, volume, power | `cec-ctl` over HDMI-CEC |
| Bluetooth audio | Scan, pair, connect/disconnect headphones | BlueZ + BlueALSA; mpv keeps video on HDMI and switches audio output |
| LED panel (optional) | Mode, colour, brightness, speed | `led.py` drives GPIO 17/27/22 through PWM |
| Diagnostics | Temperature, uptime, PSU/throttle state, stream info, debug overlay switch | `vcgencmd`, procfs, mpv properties |
| Multi-phone sync | Every paired phone follows the Pi's `state.snapshot` and can control the TV (link/YouTube, Live TV, mirror, music cast, ambient); the casting phone keeps its local bar | One WebSocket registry broadcasts snapshots on every state change, live-TV start and cast metadata update; cast/audio snapshots report pause + interpolated position |

---

## Pairing and receivers

Open the app on the **Receivers** tab. Any Pi on the same LAN announcing `_castpanel._tcp` appears with its name, address and status. If mDNS is blocked, enter the receiver's IP under **Manual IP**.

1. Read the 6-digit code on the TV idle card. The code is regenerated every 120 seconds and on every boot; it survives in `/home/cast/castpanel/pair-code.txt` if you need it over SSH.
2. Type the code and tap **Pair**. A correct code returns a token which the phone stores; the Pi keeps the same token in `token.txt` (mode `0600`).
3. Three wrong codes lock pairing for 60 seconds. The idle card reads *"Paired · this code also pairs a new phone"* after the first successful pairing — you can pair additional phones with the same current code.
4. **Reset pairing token** (Settings) / unpair tells the Pi to rotate its token and clear the paired flag, revoking all phones. You will need the new code on the TV to pair again.

The lockout and fresh-code rules are deliberately simple: the receiver is meant for a home LAN, not the open internet. See [ARCHITECTURE.md](ARCHITECTURE.md#security-model).

## Watch: links, YouTube and transport controls

CastPanel's main playback lane is a **Watch session**. Once a link is playing, the phone becomes a transport bar for the TV:

- **Play / pause** — works from the in-app transport bar and from the phone's notification shade / media buttons (handled by the session controller, not a separate player).
- **Seek** — drag the timeline or use relative skip buttons.
- **Playback speed** — 0.25× to 4×.
- **Volume / mute** — controls mpv volume (0–130 %) and mute, separate from the TV's own volume unless CEC volume is used.
- **Captions** — a dropdown listing subtitle tracks reported by mpv/the resolver. Captions start **off**; pick a track to enable it, or turn them off again.
- **Audio** — a dropdown listing audio tracks. On start, the receiver prefers an English track when one is advertised (`--alang=en,eng,english` plus a track-selection pass in `receiverd.py`); the picker lets you switch if a stream has multiple languages.
- **Next / previous** — in Live TV this switches sources; in an ambient playlist it moves between photos.

### Link and YouTube casting

- **YouTube links** are resolved **on the phone** with NewPipeExtractor v0.27.1. The phone picks a video/audio stream suitable for the Pi (the quality picker lets you choose when several are available) and sends the resolved URLs to the receiver. The extractor also fetches SponsorBlock-style skip segments on a best-effort basis; the Pi's watch monitor seeks over those intervals as playback reaches them.
- **Share sheet**: CastPanel accepts `text/plain` shares, so a link copied from a browser or another app's Share menu can be handed straight to it.
- **Other pages and direct streams** go through the Pi's resolver in `iptv.py`: direct media files, iframe/embed scraping (including packed players) and HLS validation, with `yt-dlp` as a fallback. The Pi only uses `yt-dlp` when it is installed.
- **Live streams / adaptive streams** are handled by the same single mpv process; the receiver can step down to another quality rung when the output path drops frames.

> What is not supported: DRM-protected services (Netflix, Prime Video, Disney+ Hotstar, etc.). CastPanel does not bypass logins or DRM, and it does not capture DRM-protected apps.

### TV debug stats overlay

Off by default. When enabled, a Lua script (`/opt/castpanel/castpanel-stats.lua`) draws a compact stats panel over the video: FPS, decoder, codec, resolution, bitrate and audio information. It is intended for diagnosing playback, not for normal viewing.

Turn it on or off from:

- **Phone → Settings → Diagnostics → "TV video debug overlay"**, or
- **long-press the "CastPanel" wordmark on the Home screen**.

The setting is sent as a `session.command` with `action: "stats"`, persisted on the Pi as `videoStatsOverlay` in `settings.json`, and survives restarts. The flag is acknowledged by the Pi before the UI reports it (`command.ack`), in line with the project's "state comes from the Pi" rule.

## Movies & TV (WatchWave)

The **Movies & TV** tab opens the WatchWave site inside the app in a WebView. The site is browsed as-is; the app only adds a cast sheet that plays on the TV instead of in the phone.

- **Follow what you are looking at** — tapping a card, a search suggestion or opening a title's details dialog tells the app which title is selected, so the cast sheet is about that title.
- **TV-only sheet** — "Play on TV" rows list the player servers the site reports for the title: Orion, Titan, Atlas, Lyra, BigBang, Polaris and others, in a fixed order and without servers the site has switched off (Vela is currently off on the site). Below them come StreamRip rows and a Harbour fallback note.
- **Flickola / VidRift** — provider sources are fetched inside a hidden WebView with the embed site's cookies, so same-origin requests work; the extra headers the embed host requires (Origin, Sec-Fetch-*, client hints) travel with the stream to the Pi and are set on mpv's `http-header-fields`.
- **Back first stays in the site** — the app bar arrow and the Android back button walk back through WatchWave history before returning to CastPanel.
- **Phone stays silent** — the phone does not play the video while the TV does.

> WatchWave, Flickola/VidRift and their player servers are third-party services. They can change, rate-limit or switch servers off at any time.

## Multi-phone sync

Pair a second phone with the same Pi (see above) and both phones stay in step through the Pi's `state.snapshot` broadcasts.

- **Every phone sees what is playing** — title, kind (link/YouTube, Live TV, screen mirror, music cast, ambient), progress, paused state and the stream's capabilities. The Home card shows "On TV" with the title; the mini player follows the same state.
- **Controls match the stream** — seek bar, ±10 s, speed and captions/audio for seekable link/YouTube video; a **LIVE** label with play/pause, captions/audio and volume for Live TV (never a seek bar); play/pause, volume and **Stop on TV** for screen mirror and music cast; an ambient note when the TV is showing photos.
- **Stop on TV** — any phone can stop playback and return the TV to its idle/ambient screen.
- **Casting phone keeps its own controls** — while a phone is itself casting audio or video, its Home screen keeps the local source bar and Stop casting; the other phones drive the TV through the shared snapshot.
- **Limits** — mirror and music cast do not offer seek; next/previous/seek from another phone are not relayed back to the casting phone's source app.

## Live TV

The Live TV tab turns the Pi into a small IPTV box without any provider account. The **Channels** tab opens first.

- **Catalogue** — the Pi mirrors the public [iptv-org](https://iptv-org.github.io/) API into SQLite at `/var/lib/castpanel/iptv.db` and caches the API responses in `iptv-cache/`. The first build on the reference Pi indexed **10,518 channels across 182 countries, 29 categories and 223 languages**. Rebuilds run daily with `ETag` / `Last-Modified`; if the network or API fails, the old catalogue is kept.
- **Search and filters** — find channels by name and narrow by country, category or language.
- **My TV / user playlists** — add an M3U link from the phone. The M3U reader tolerates BOM/CRLF, reads the title after the last comma in `#EXTINF`, honours `group-title`, `#EXTGRP`, `#EXTVLCOPT` / `#KODIPROP` and Kodi-style `url|User-Agent=...&Referer=...` headers, and accepts plain URL lists. User playlists can be removed again.
- **Source ranking** — a channel often lists several stream URLs. For each one, `iptv.py` parses the HLS master playlist and ranks variants for this Pi: at most 1080p, H.264 preferred, at most 30 fps. The phone shows the available sources as chips.
- **Auto and manual source switching** — in Auto, the Pi tries sources in ranked order and moves on if one fails. If a manual pick fails, the session and source chips stay on screen so you can choose another source instead of being kicked back to idle.
- **Quality chips** — when the HLS master exposes several variants, the phone lists them so you can pin a lower or higher rung for the current network/stream.
- **Graceful codec messaging** — if the selected stream is not H.264, the Pi reports a codec warning (VP9/AV1 are software-decoded on a 3B+ and may not keep up).

Live TV starts are kept as no-buffer / low-latency starts on the same mpv process. There is no separate TV app or tuner process.

## Local movies and music

The Pi serves a simple file browser over HTTP from `/var/lib/castpanel/media` (a custom root can be written in the media root pointer file if you relocate the library). Drop `.mp4`, `.mkv`, `.webm`, `.mov`, `.m4v`, `.ts`, audio files and folders into it, and the phone's local media browser lists them by directory. Selecting a file plays it through the same mpv / DRM path as any other Watch session.

There is no metadata scraper, transcode-on-the-fly or library database: local media is deliberately just files in folders. For codec compatibility on a Pi 3B+, H.264 video with AAC/MP3 audio is the safest choice.

## Ambient idle

When nothing is casting, the TV becomes a photo frame.

- **Sources** — add links to **public Google Photos albums** or **public Google Drive folders**. The Pi downloads the photos itself; there is no Google sign-in, no OAuth, no upload and no phone loop.
- **Albums** — add up to 10 links, name them, and choose which are active. Only active albums are downloaded and shown. If an album is removed, its downloaded files are cleaned up.
- **PIN** — the phone can set a label for each album (up to 60 characters) so long URLs are not shown in the list.
- **Slideshow** — the TV shows a shuffled playlist of the downloaded photos. A bottom overlay chip shows the date/time and weather, and photos cross-fade at boundaries instead of flashing.
- **Smart rotation** — optional face-detection check (`python3-opencv` + Haar cascades) can flag sideways photos and rotate them upright. It is deliberately conservative; a manual **rotate** action is also available per photo. Without OpenCV the feature reports unavailable and leaves images alone.
- **Show a photo now** — display a chosen photo immediately for a bounded time (for example, 30 seconds) without waiting for its turn.
- **Delete and undo** — deleting a photo removes it from the Pi's local copy and from the album's local index so a resync does not bring it straight back. The phone exposes the delete/undo and **Resync** flow for when a public album changes.
- **Safety limits** — 8,000 photos and 3 GiB per album index by default (overridable with `CASTPANEL_AMBIENT_MAX_PHOTOS` and `CASTPANEL_AMBIENT_MAX_BYTES`). A failed refresh keeps the existing index and retries; it does not wipe the TV to a blank screen.
- **Link errors are explicit** — an album that is not public returns *"Make the album link public in Google Photos"* (or the Drive equivalent) rather than silently showing nothing.

Enabling ambient while something is playing sets the desired state; it never interrupts live playback. The slideshow starts when playback ends.

## TV remote and HDMI-CEC

The **TV Remote** screen sends navigation and transport keys through the Pi to the TV using `cec-ctl`. It needs:

- a TV with HDMI-CEC enabled,
- the Pi connected through the TV's CEC-capable HDMI input (on a Pi 3B+, the HDMI port carries CEC; no extra adapter is needed for basic CEC),
- the `cec-utils` package installed.

Available actions include the direction pad, select/OK, back, home, menu, info, play/pause/stop, channel/next/previous, TV volume up/down and TV power. Transport keys go to mpv; TV keys go over CEC. TV power (`tv_off` / power) over CEC is separate from **Power off TV** in the receiver sheet, which powers off the **Pi** itself.

CEC support varies a lot between TV brands. If `cec-ctl --list-devices` (or the remote screen) finds no adapter, CEC is unavailable on that wiring/TV combination — the rest of CastPanel still works.

Volume keys are paced: rapid taps are coalesced on the phone and the Pi sends at most a small capped burst of CEC steps (about one every 120 ms), pausing whenever another TV key needs the adapter, so fast tapping never builds a long queue or makes the remote feel stuck.

## Bluetooth headphone audio

CastPanel can send the TV's audio to a Bluetooth headset while the picture stays on HDMI.

- Enable **Bluetooth audio** in Settings. The Pi's onboard Bluetooth radio is used; do **not** disable it with `dtoverlay=disable-bt`.
- From the phone, scan for nearby audio devices (a 12-second scan), pair/trust a device, and connect. The Pi's `bluetoothctl` pairing state is reflected back to the phone.
- While a headset is connected, mpv switches its audio output to the BlueALSA device; video stays on the HDMI DRM plane. Switching back to **TV** returns mpv to the HDMI ALSA device.
- `bluealsa-aplay.service` is disabled by the helper installer so two players never fight over the same A2DP stream.
- Battery level is shown when BlueZ reports it.

The root helper `/usr/local/sbin/castpanel-bt start|stop` brings the Bluetooth stack up or down on demand, so the radio does not need to run when no headset is in use. If the helper or sudoers rule is missing, the Bluetooth section reports an error; playback is unaffected.

## LED panel (optional hardware)

`pi/led.py` drives a 3-channel RGB LED strip/backlight on **GPIO 17 (red), 27 (green), 22 (blue)** through low-side transistors. It is an optional maker extra, not needed for any casting feature.

- **Modes**: manual colour/brightness, ambient colour flow, and sound-responsive brightness.
- **Persistence**: settings are stored in `/var/lib/castpanel/led.json` (falls back to `~/castpanel/led.json`).
- **Driver**: uses `RPi.GPIO` or `lgpio`; without either, the LED screen opens but reports `driverOK: false` and the TV playback is unaffected.

> Do not connect an LED directly to a GPIO pin. Use a transistor/MOSFET driver with a suitable resistor and a separate 5 V supply for the LED. The default pins are 3.3 V logic only.

## System helpers and diagnostics

These actions run from the phone but execute on the Pi through narrowly scoped root helpers (see [setup step 7](SETUP-RASPBERRY-PI.md#7-install-the-privileged-helpers-optional-but-recommended)):

| Action | What it actually does |
| --- | --- |
| **Clean memory** | `sync; echo 3 > /proc/sys/vm/drop_caches` — releases unused page cache only. Running apps and buffers are not killed. |
| **Reboot Pi** | `/usr/bin/systemctl reboot` on the Pi after confirmation. |
| **Power off Pi** | `/usr/bin/systemctl poweroff` on the Pi after confirmation. |
| **Bluetooth audio** | Starts/stops `bluetooth.service` and `bluealsa.service`. |

The **Diagnostics** area reports what the Pi can measure: SoC temperature (`vcgencmd measure_temp`), uptime, model, current PSU throttle flags (`vcgencmd get_throttled`), and live stream information from the active watch session. The **TV picture scale** control adjusts how the video plane is fitted to the panel (useful if your TV overscans).

## Phone screens

| Screen | What you do there |
| --- | --- |
| **Home / Cast** | Shows what is on TV — including playback started from another paired phone — with transport controls that fit the stream kind, "Stop on TV", the receiver chip and the main action button. The watch transport adds caption and audio dropdowns when a session is active. Long-press the "CastPanel" title to toggle the TV debug overlay. |
| **Movies & TV** | WatchWave in a built-in WebView browser with a TV-only "Play on TV" cast sheet listing the player servers found for the title, StreamRip rows and a Harbour fallback. Back first walks the site history. |
| **Settings** | **Receiver** (discovered receivers, pairing code entry, manual IP fallback, paired receiver, reset pairing, **TV status** card with live TV screen preview + Clean memory / Reboot Pi / Power off Pi), quality/bitrate preferences, playback and ambient idle controls, Bluetooth audio, LED panel, TV picture scale, diagnostics, and About. |
| **Live TV** | Catalogue search and filters, M3U playlists, My TV, channel sources and quality chips. |
| **TV Remote** | CEC direction pad, media keys, volume and TV power. |
| **Ambient Photos** | Album links, active album selection, photo grid, rotate, show now, delete/undo, resync. |
| **LED Panel** | RGB mode, colour, brightness, speed and sensitivity; shows whether the GPIO driver is available. |

The UI is Jetpack Compose with Material 3, a dark theme, a 5-tab bottom bar (Cast / Live TV / Movies & TV / Remote / Settings), and a content cap on large screens/tablets. Status shown in the app is driven by acknowledgements and snapshots from the Pi rather than optimistic local toggles, which is what lets every paired phone show the same playback state.

## Known limitations

- No Google Cast / CastV2 compatibility, no DRM playback or DRM app capture.
- Raspberry Pi 3B+ is the tuned target; other boards are untested. Hardware H.264 only — VP9/AV1 fall back to software.
- LAN only. There is no remote-access relay, cloud account or TLS; do not expose port 8787 to the internet.
- The experimental RTSP capture services under `android/.../capture/` are not part of the stable feature set documented here.
- Public IPTV streams and public album links can disappear or be region-locked; those failures are outside CastPanel's control.
- Movies & TV relies on the third-party WatchWave site and its player servers (including Flickola/VidRift); their availability, server list and required headers can change without notice.
- Multi-phone sync covers play/pause/stop/volume for all kinds, but seek, ±10 s and speed only for seekable link/YouTube video; other phones cannot send next/previous/seek to the casting phone's source app.
