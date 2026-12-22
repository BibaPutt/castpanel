# Architecture — how CastPanel works

CastPanel is a two-machine system: an Android controller and a Raspberry Pi receiver. This document explains the pieces, the messages between them, how state is owned, and how the Pi turns a request into pixels and sound on a Pi 3B+.

## 1. System overview

```text
┌──────────────────────────── Phone (Android, Kotlin/Compose) ───────────────────────────┐
│  UI: Cast · Live TV · Remote · Receivers · Settings · Receiver sheet                   │
│  CastPanelState  ──  HTTP clients (pair, ambient, IPTV, Bluetooth, LED)                │
│         │                                                                              │
│         ├── WebSocket /control (token authenticated)                                   │
│         ├── adfree/  NewPipeExtractor + SponsorBlock (YouTube links, on the phone)     │
│         └── session/ media-button transport (notification shade)                        │
└──────────────────────────────────────────┬─────────────────────────────────────────────┘
                                           │ LAN (HTTP + WS, port 8787; mDNS discovery)
┌──────────────────────────────────────────▼─────────────────────────────────────────────┐
│                         Raspberry Pi (cast user, Debian/RPi OS Lite)                   │
│                                                                                        │
│  receiverd.py  (one stdlib-Python process, castpanel-receiver.service)                │
│   ├─ mDNS responder      _castpanel._tcp.local, UDP 5353                               │
│   ├─ HTTP + WS server    :8787  /pair /health /state /control /remote /ambient /iptv… │
│   ├─ state machine       BOOT → IDLE / AMBIENT_* / PLAYBACK_* → STOPPING / RECOVERING  │
│   ├─ screen generator    /opt/castpanel/idle.png, idle.ass, connecting.mp4, nowplaying │
│   ├─ ambient manager     /var/lib/castpanel/ambient (Google Photos / Drive downloads)  │
│   ├─ Bluetooth manager   bluetoothctl + bluealsa (audio route only)                    │
│   ├─ CEC remote          cec-ctl                                                       │
│   └─ mpv IPC client      JSON IPC on /run/castpanel/mpv.sock                           │
│                                                                                        │
│  iptv.py   catalogue (SQLite) · M3U · HLS ranking · web resolver                     │
│  led.py    optional GPIO PWM LED driver (loaded lazily)                                │
│                                                                                        │
│  mpv  (one long-lived process, castpanel-mpv.service)                                  │
│   └─ V4L2 H.264 → DRM_PRIME → KMS overlay/primary planes @ 1920×1080@60 → HDMI TV      │
└────────────────────────────────────────────────────────────────────────────────────────┘
```

The important rule: **the Pi owns the state; the phone renders it.** The phone does not spawn players on the Pi, and `receiverd.py` never spawns or kills mpv per session. Everything goes through the one mpv process over IPC.

## 2. Components

### 2.1 `pi/receiverd.py`

A single Python 3 process using only the standard library at its core. At startup it:

1. Loads `settings.json` (creating defaults when missing) and `state.json` (pairing attempts, lockout, paired flag).
2. Loads or generates the persistent pairing token in `token.txt` (32 random bytes as hex, mode `0600`). Generates a fresh 6-digit boot code (`secrets.randbelow`) and writes it to `pair-code.txt`.
3. Ensures the screens exist in `/opt/castpanel` (generated with Pillow/ffmpeg from templates in the code): `idle.png`, `idle.ass`, `connecting.mp4`, `nowplaying.png`/`nowplaying.jpg`, plus metadata in `screens.meta.json`.
4. Creates runtime FIFOs and overlay paths in `/run/castpanel`.
5. Starts the mDNS responder, the HTTP/WebSocket server on port 8787, the ambient worker, the watch monitor, the code-rotation timer and the state helpers.
6. Talks to the already-running mpv over `/run/castpanel/mpv.sock` and shows the idle card. It never launches mpv itself — systemd owns mpv.

`receiverd.py` is intentionally one file and one process because the Pi 3B+ has 1 GB RAM. Heavy or optional work lives in helper functions/modules (`iptv.py`, `led.py`, a short-lived `python3` + OpenCV helper for smart rotation).

### 2.2 `pi/iptv.py`

- **Catalogue** — downloads the iptv-org JSON API into a SQLite database at `/var/lib/castpanel/iptv.db`, caches raw JSON in `/var/lib/castpanel/iptv-cache/` and refreshes daily using `ETag` / `Last-Modified`. A first build on the reference Pi produced 10,518 channels. A failed refresh leaves the old database in place.
- **User playlists** — M3U parsing (BOM/CRLF-safe, title after the last comma in `#EXTINF`, `group-title`, `#EXTGRP`, `#EXTVLCOPT`/`#KODIPROP`, Kodi-style header suffixes, plain URL lists) feeding user playlists and the "My TV" list.
- **HLS ranking** — parses HLS master playlists and ranks variants for this Pi: ≤ 1080p, H.264 preferred, ≤ 30 fps.
- **Web resolver** — direct media URLs, generic page/iframe scraping (including packed players and HLS validation), and `yt-dlp -J` as a fallback for pages the built-in resolver cannot handle.
- **Local media** — helper that picks `/var/lib/castpanel/media` (fallback `~/castpanel/media`).

### 2.3 `pi/led.py`

Optional, lazily imported by `receiverd.py` at boot and for `/led` requests. Drives three PWM channels (GPIO 17 red, 27 green, 22 blue) with settings persisted to `/var/lib/castpanel/led.json`. It tries `RPi.GPIO` then `lgpio`; if neither is available it stays disabled without affecting playback.

### 2.4 `pi/castpanel-mpv.service`

The one long-lived player. Key parts of the command line (see the unit for the full line):

```text
mpv --no-config --terminal=no --idle=yes --force-window=yes
    --vo=gpu --gpu-context=drm --drm-device=/dev/dri/card0 --drm-mode=1920x1080@60
    --gpu-hwdec-interop=drmprime-overlay
    --drm-draw-plane=overlay --drm-drmprime-video-plane=primary
    --hwdec=v4l2m2m --profile=fast --gpu-dumb-mode=yes
    --ao=alsa --audio-device=alsa/plughw:CARD=vc4hdmi,DEV=0
    --audio-buffer=0.5 --cache=no --demuxer-max-bytes=64MiB
    --video-sync=audio --alang=en,eng,english
    --script=/opt/castpanel/castpanel-stats.lua
    --input-ipc-server=/run/castpanel/mpv.sock
```

Why these flags exist (all from measured Pi 3B+ work):

| Flag / setting | Reason |
| --- | --- |
| `--vo=gpu --gpu-context=drm --drm-mode=1920x1080@60` | KMS/DRM output without X/Wayland. 60 Hz gives 30 fps content an exact 2:1 cadence; the earlier 50 Hz mode caused systematic judder. |
| `--gpu-hwdec-interop=drmprime-overlay --drm-draw-plane=overlay --drm-drmprime-video-plane=primary` | Video decoded by the Pi's V4L2 M2M H.264 block goes to the primary DRM plane zero-copy; GUI/OSD is drawn on the overlay plane. No GPU copy/scale for 1080p. |
| `--hwdec=v4l2m2m --profile=fast` | Hardware decode when possible; cheap software fallback for other codecs (VP9/AV1) without high GPU load. |
| `--gpu-dumb-mode=yes` | Skips FBO passes the Pi 3B+ does not need to spend cycles on. |
| `--ao=alsa --audio-device=alsa/plughw:CARD=vc4hdmi,DEV=0 --audio-buffer=0.5` | Direct ALSA to the HDMI card; updated if the TV's card name differs. |
| `--cache=no --demuxer-max-bytes=64MiB --demuxer-max-back-bytes=8MiB` | Low memory footprint; streaming is handled by receiverd's own logic. |
| `--alang=en,eng,english` | Prefer an English audio track when the stream exposes several. receiverd also has an explicit default-English track selection pass. |
| `--script=/opt/castpanel/castpanel-stats.lua` | Loads the optional stats overlay; it is disabled until the phone turns `videoStatsOverlay` on. |
| `--input-ipc-server=/run/castpanel/mpv.sock` | The only way receiverd controls mpv. |
| `RuntimeDirectory=castpanel`, `RuntimeMode=0755` | systemd creates `/run/castpanel` as tmpfs on each boot; no stale sockets across reboots. |
| `Nice=-5`, `CPUWeight=800` | Playback outranks receiverd/ambient work when the SoC is busy or throttled. |
| `Restart=always`, `RestartSec=1` | Crash recovery: systemd restarts mpv; receiverd re-applies the current screen. |

The `SupplementaryGroups=video audio render` line is required for access to `/dev/dri/*` and ALSA.

### 2.5 `pi/castpanel-stats.lua`

An mpv Lua script that draws an ASS-formatted stats overlay (FPS, codec, decoder, resolution, bitrate, audio). It binds `castpanel-stats-on` / `castpanel-stats-off`. `receiverd.py` only enables it when both the persisted setting `videoStatsOverlay` is true and the command asks for `stats: true`; default is off.

### 2.6 Android app

The app is a single-activity Compose app. The meaningful layers under `android/app/src/main/java/app/castpanel/` are:

| Package | Responsibility |
| --- | --- |
| `net/` | `ReceiverDiscovery` (mDNS), `PairingClient` (`POST /pair`), `ControlClient` (WebSocket + REST), `WsProtocol` (JSON message builders), `AmbientClient`, `IptvClient`, `BluetoothClient`, `LedClient`. |
| `ui/` | `CastPanelState` (the app's observable state holder / coordinator), `CastPanelApp`, screens and reusable components. |
| `adfree/` | `AdFreeResolver`: resolves YouTube links on the phone via NewPipeExtractor, picks compatible streams, fetches SponsorBlock segments, and produces `ResolveModels`. |
| `session/` | Media-session/notification-shade transport: listens to media buttons and sends transport commands for the active Pi session (`AudioManager.dispatchMediaKeyEvent` route on devices where Media3 routing was ignored). |
| `capture/` | Experimental RTSP audio/video capture (screen/audio projection, packetizers, publisher). Not part of the documented stable flow. |
| `control/` | Loopback HTTP API on `127.0.0.1:8790` plus token store; used by the test harness. Not exposed on the LAN. |
| `data/` | DataStore-backed token / whitelist storage. |

The phone keeps the pairing token in DataStore. Receiver state shown on screen comes from Pi snapshots/acks; the UI does not treat a local tap as done until the Pi acknowledges it.

## 3. Network model and discovery

| Purpose | Transport | Port / address |
| --- | --- | --- |
| Receiver discovery | mDNS `_castpanel._tcp.local`, multicast 224.0.0.251 | UDP 5353 |
| Pairing, health, state, ambient/IPTV/Bluetooth/LED HTTP, WebSocket control | HTTP/1.1 + WebSocket | TCP 8787 (`port` in `settings.json`) |
| RTSP capture lane (experimental) | RTSP announce/record | TCP 8654 (`rtspPort`) |
| RTP capture media (experimental) | RTP | UDP 50002 (`rtpPort`) |
| mpv control (Pi-local only) | JSON IPC over Unix socket | `/run/castpanel/mpv.sock` |
| Phone test API (phone-local only) | HTTP loopback | `127.0.0.1:8790` |

If multicast is filtered by the access point, the Pi can reply directly to configured phone IPs via `announceUnicastTo` in `settings.json`; the phone also has a **Manual IP** option.

There is no TLS, no cloud relay and no remote access. The system is designed for a trusted home LAN. **Do not port-forward 8787 to the internet.**

## 4. Pairing and security model

```text
TV idle card shows a 6-digit code (fresh per boot; rotates every 120 s)
Phone  ──POST /pair {"code":"123456"}──►  receiverd
       ◄──── 200 {"token":"…"} ─────────
Phone stores token; Pi stores the same token in token.txt (0600)
Phone opens ws://<pi>:8787/control and sends {"type":"hello","token":"…"}
```

- Codes are generated with `secrets.randbelow(1000000)` (zero-padded to 6 digits). A new code is generated at boot and every `CODE_ROTATION_SECONDS = 120`; rotation also resets the attempt counter.
- Three wrong codes set a 60-second lockout (`LOCK_SECONDS = 60`). Pairing checks return HTTP 429/4xx (see `STATE.check_code`).
- The token is 32 random bytes hex, created once and reused across restarts/reboots. On unpair it is rotated and the paired flag is cleared.
- `token.txt` and `pair-code.txt` are chmod `0600`; the receiver runs as the unprivileged `cast` user.
- The root helper surface is a fixed sudoers whitelist of five exact commands (clean-memory, reboot, poweroff, `castpanel-bt start`, `castpanel-bt stop`). There is no general sudo access.
- The current code can pair additional phones (the card says so), and every authenticated WebSocket gets the same state broadcasts (multi-device sync).

Limits of this model: it is LAN-grade security, not internet-grade. HTTP/WS traffic is not encrypted. Anyone on the LAN who can see the TV code or token file can control the TV. Do not reuse the Pi account password anywhere else, and change the default `cast`/`cast` account if you used the sample credentials from old test scripts.

## 5. Control protocol

### 5.1 HTTP endpoints (port 8787)

All endpoints share the interpreter's `ThreadingHTTPServer`; responses are JSON unless an image is requested. Grouped by purpose:

| Group | Endpoints |
| --- | --- |
| Core | `GET /health`, `GET /state`, `GET /control` (WebSocket upgrade) |
| Pairing | `POST /pair` with `{"code":"..."}` |
| Transport / remote | `POST /remote` with `{"action": "...", ...}` (same dispatcher as WS `session.command`) |
| Screens | `GET /screen.jpg` (current TV frame preview, throttled) |
| Ambient | `GET/POST /ambient`, `GET /ambient/photos`, `GET /ambient/photo.jpg`, `GET /ambient/photo-full.jpg`, `POST /ambient/photo/delete` |
| Live TV / media | `/iptv`, `/iptv/status`, `/iptv/catalogue`, `/iptv/channel`, `/media`, `/scale`, `/cec` |
| Peripherals | `GET/POST /led`, `GET/POST /bluetooth` |

`GET /health` is intentionally cheap and safe to poll; it reports `ok`, service name, receiver name, paired flag, idle/casting state, ports, link state, current screen and phase.

### 5.2 WebSocket `/control`

Text JSON frames. After opening the socket the client must send:

```json
{"type": "hello", "token": "<token from /pair>"}
```

The Pi answers `welcome` on success. Supported client message types include:

| Type | Purpose |
| --- | --- |
| `ping` / `status` | Liveness and status request. |
| `state.get` (aliases `state.subscribe`, `get_state`) | Ask for a full state snapshot. |
| `session.start` | Start a playback session (lane/kind, media URL(s), title, optional codecs, quality rung, skip segments, etc.). |
| `session.stop` / `stop` | Stop the active watch/link session. |
| `session.command` (aliases `remote.command`, `remote`) | Transport and TV commands: `play_pause`, `pause`, `play`, `seek`, `seek_rel`, `speed`, `volume`, `mute`, `sid`, `aid`, `stats`, `sub_add`, `next`, `prev`, and CEC/nav keys. |
| `web.play` / `web.stop` / `iptv.stop` | Web-page fallback start/stop and Live TV stop requests. |
| `cast_state`, `metadata`, `artwork` | Phone capture-lane state (experimental), metadata updates and artwork for the now-playing card. |
| `system` | Pi system actions routed through the root helpers (clean memory, reboot, power off). |
| `unpair` | Revoke the current pairing (token rotated). |

The Pi pushes state without being polled: `welcome`, `command.ack` (for every remote command, with `action`, `ok`, optional error and fields), `state.snapshot` (authoritative playback state), `session.state`, `stopped`, `unpaired`, `pong` and artwork/metadata updates. `_WsRegistry` tracks all authenticated clients and broadcasts snapshots to each; dead clients are dropped.

### 5.3 Transport commands in detail

`_execute_remote_command` is the single dispatcher for WS `session.command` and `POST /remote`. It works through the one mpv via IPC (or `cec-ctl` for TV keys) and always returns an ack; it never raises to the socket layer. Examples:

| Action | Extra fields | Effect |
| --- | --- | --- |
| `play_pause` / `toggle` | — | Cycles mpv `pause`. |
| `pause` / `play` / `resume` | — | Explicit pause state. |
| `seek` / `seek_to` | `position` (seconds) | Absolute seek on seekable media. |
| `seek_rel` / `skip_forward` / `skip_back` | `delta` (seconds) | Relative seek. |
| `speed` | `speed` 0.25–4.0 | mpv `speed`. |
| `volume` | `value` 0–130 or `delta` | mpv `volume`. |
| `mute` | optional `value` | Toggles or sets mute. |
| `sid` | `sid` number, `off`, `-1` | Selects/disable subtitles. |
| `aid` | `aid` number, `auto`, `off` | Selects audio track. |
| `stats` | `stats` / `enabled` boolean | Persists `videoStatsOverlay`, toggles Lua overlay. |
| `sub_add` | `url` | Adds an external subtitle (`sub-add`). |
| `next` / `prev` | — | Next/previous Live TV source or ambient playlist item. |
| `nav` | `key` / `name` | CEC navigation keys (direction pad, select, back, home, menu, info). |
| `tv_on` / `tv_off` / volume keys | — | CEC TV power/volume. |

A successful command triggers a fresh status push before the ack returns. When no player is active, transport actions return `ok: false` with a specific error (`nothing_playing`, `not_seekable`, `mpv_unavailable`, …) rather than pretending to succeed.

## 6. Receiver state machine

`receiverd.py` keeps a phase (authoritative) and a legacy `screen` field for older clients.

```text
BOOT
 └─► IDLE ──► AMBIENT_STARTING ──► AMBIENT_ACTIVE ──┐
       │                                   ▲       │ (playback requested)
       │ (playback requested)             │       ▼
       └──────────────► PLAYBACK_STARTING ──► PLAYBACK_ACTIVE
                                   │               │
                                   ▼               ▼
                               RECOVERING ◄── STOPPING ──► (idle or ambient, depending on ambient_enabled)
                                   │
                                   ▼
                                 ERROR
```

- `IDLE` shows the branded idle card with the pairing code and name. The pairing code is an ASS overlay (`idle.ass`) re-rendered over the idle image; `sub-reload` updates it without reloading `idle.png`, which earlier caused a brief terminal/console flash on the DRM plane.
- `AMBIENT_*` plays the shuffled ambient photo playlist and writes a bottom info chip (date/time/weather) as an ASS overlay. Photo transitions use a short cross-fade.
- `PLAYBACK_*` is the single Watch/Live/capture session path. `receiverd.py` sends `loadfile` to the existing mpv and changes properties/overlays through IPC.
- `STOPPING` clears overlays and returns to ambient (if enabled and albums are active) or idle. Ambient enable/disable never interrupts an active playback; the desired flag is applied when playback ends.
- `RECOVERING` handles a dead/stalled mpv or stream: systemd restarts mpv (`Restart=always`) and receiverd re-applies the current screen/session.
- Transitions that touch mpv are serialised under a transition lock, so a late reply from an old session cannot overwrite a new one (a per-session generation counter guards the writer).

The phase and media snapshot are what `/health`, `/state`, `state.get` snapshots and WS broadcasts expose to the app.

## 7. Playback flows

### 7.1 YouTube / link (Watch)

1. The phone hands the link to `AdFreeResolver`. For YouTube, NewPipeExtractor runs on the phone, chooses video/audio streams (quality preference + Pi compatibility), optionally collects SponsorBlock segments, and builds a session payload.
2. The phone sends `session.start` over WS with the chosen media URL(s), title, codecs, and skip segments.
3. `receiverd.py` switches to playback, calls `start_link_player`, which loads the URL into the existing mpv with the right options (including `--alang` preference and any external audio). A watch monitor runs on the Pi: it saves position, performs SponsorBlock seeks, notices dead streams and recovers.
4. Transport changes come in as `session.command` messages; mpv properties are read back and pushed as state (`position`, `duration`, `paused`, `volume`, subtitle/audio track metadata).
5. If the phone sends a non-YouTube page, the Pi resolves it with `iptv.resolve_page`/`yt-dlp` and uses the same `start_link_player` path. `web.play`/`web.stop` support this fallback lane.

### 7.2 Live TV

1. The phone requests the catalogue from `/iptv/...` and renders search/filter results.
2. A channel start asks the Pi to play that channel. `receiverd.py` asks `iptv.py` for the channel's stream candidates, ranks HLS variants, and starts the play worker.
3. The worker tries sources in order (or the phone's manual chip), feeding mpv through local FIFOs/runtime files where needed for low-latency HLS. Failures move to the next source. If a manually chosen source fails, the session and its source chips stay available instead of dropping to idle.
4. `next`/`prev` with Live TV active switches to the next/previous source. `iptv.stop` ends the lane.

### 7.3 Ambient photos

1. The phone posts album links (Google Photos public albums or public Drive folders) to `/ambient`.
2. The Pi's ambient worker downloads the photos directly from the public link, builds `ambient_index.json` in `/var/lib/castpanel/ambient`, and applies safety caps. No Google credentials are stored or requested.
3. A shuffled playlist is loaded into mpv (with image display duration set to infinite, advanced by receiverd's timer), and an ASS overlay shows date/time and weather. If smart rotation is on, a short-lived helper with OpenCV scores faces in three orientations and flags/rotates sideways images.
4. The phone can rotate, show-now, delete (with undo, then resync-aware tombstone so the photo does not come back), or change active albums. Removed albums have their local files cleaned up.

## 8. Sending the status back to multiple phones

- `WsRegistry` stores authenticated client send callbacks. Every `_broadcast_snapshot()` serialises one snapshot and sends it to all clients; a client that throws is removed.
- A background status loop (and every remote command via `_remote_finish`) refreshes `/state`-equivalent data, including whether mpv is alive, current media info, position, subtitle/audio track lists and (when enabled) stats.
- Phones never need to hold their own copy of the truth; they reconnect, send `hello`, request `state.get` and receive the current snapshot.

## 9. Storage map

| Path | Contents | Notes |
| --- | --- | --- |
| `/home/cast/castpanel/settings.json` | `name`, `port`, `rtspPort`, `rtpPort`, `announceUnicastTo`, plus persisted `videoStatsOverlay`, `bluetoothEnabled`, `bluetoothLastAddress` | Editable while services are stopped; `_persist_pi_setting` writes atomically. |
| `/home/cast/castpanel/token.txt` | Pairing token | `0600`; rotate by unpairing. |
| `/home/cast/castpanel/state.json` | Attempts, lock-until, paired flag | Atomic write. |
| `/home/cast/castpanel/pair-code.txt` | Current 6-digit code | `0600`; convenience for headless debugging. |
| `/opt/castpanel/` | `castpanel-stats.lua` (root-owned 644) + generated screens/artwork | Directory must be writable by `cast`. |
| `/run/castpanel/` | `mpv.sock`, FIFOs, temporary ASS/preview files | tmpfs; owned by mpv unit `RuntimeDirectory`. |
| `/var/lib/castpanel/iptv.db`, `iptv-cache/` | Live TV SQLite + raw API cache | Auto-created. |
| `/var/lib/castpanel/media/` | Local video/audio files | User-managed. |
| `/var/lib/castpanel/ambient/` | Ambient photos + index | Falls back to `~/castpanel/ambient` if unwritable. |
| `/var/lib/castpanel/led.json` | LED settings | Falls back to `~/castpanel/led.json`. |
| `/home/cast/.config/mpv/scripts/castpanel-keys.lua` | Remote key bindings | Written by receiverd at startup. |

## 10. Performance notes for the Pi 3B+

These are the constraints that shaped the code:

- **1 GB RAM, shared GPU/CPU.** One Python process, one mpv, no Node/JVM/Electron on the Pi. Avoid per-request process spawns on hot paths; `vcgencmd` temperature/status is cached (≈10 s for temperature).
- **H.264 only in hardware.** V4L2 M2M decodes H.264 zero-copy to DRM_PRIME. VP9/AV1 are decoded on the CPU; `iptv.py` prefers H.264 and ≤ 30 fps when ranking HLS variants. The UI can show a codec warning for non-H.264 live streams.
- **Display cadence.** KMS mode is pinned to 1920×1080@60 for clean 30 fps cadence. If your TV reports 50 Hz only, adjust `--drm-mode` in the unit and expect different judder characteristics.
- **CPU contention.** mpv runs at `Nice=-5` and `CPUWeight=800`; ambient downloads and smart-rotation run at normal priority and are backgrounded/throttled.
- **Throttling.** `vcgencmd get_throttled` is parsed and surfaced to the phone; the reference hardware's under-voltage events (seen as `0x50005` plus `[drm] Resetting GPU.` in dmesg) come from the power supply/cable, not from CastPanel, and must be fixed at the hardware level.
- **Cold starts.** Live TV start uses no-buffer/lower-latency options and yt-dlp/web resolving is kept off the main poll loop. The cold-start of an extractor/web page is slower than a direct link; this is expected.
- **Screen generation.** Branded screens are produced once when missing/stale and cached in `/opt/castpanel`; overlays are updated with ASS text edits rather than reloading full-screen images.

## 11. Why not Chromecast / CastV2?

An early design note considered speaking the Google Cast protocol. It was not adopted: the Cast SDK and Play Services validate the receiver with Google-signed certificates and the Cast TLS stack, so a self-signed local receiver is rejected by real Cast senders (documented in the project's `S-CR0-EVIDENCE-2026-12-14.md`). CastPanel therefore uses its own small protocol (`_castpanel._tcp` mDNS, HTTP/WS on 8787, token pairing) and its own app, and does not claim Cast compatibility.

## 12. Related documents

- [SETUP-RASPBERRY-PI.md](SETUP-RASPBERRY-PI.md) — install and verify the receiver.
- [FEATURES.md](FEATURES.md) — feature-by-feature user view.
- [ANDROID-APP.md](ANDROID-APP.md) — phone build, permissions and screens.
- [DEVELOPMENT.md](DEVELOPMENT.md) — tests and deployment helpers.
- [third_party/NOTICE.md](../third_party/NOTICE.md) — pattern references and dependency licenses.
- Dated engineering notes under `docs/` (`improvements-2026-12-20/`, `playback-1080p-2026-12-21/`, `remote-youtube-fix-2026-12-17/`, `led-panel-2026-12-19/`) record the measurements and decisions behind specific changes.
