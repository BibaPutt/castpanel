# Third-party notices — CastPanel

CastPanel's own code in `android/` and `pi/` is original work written for
this project. The external projects below were used as **pattern
references** (read-only study of their public protocol behaviour) during
WH018–WH020. No source files were copied from any of them; where a file in
this tree implements an idea, its header says "Pattern reference" and names
the project. BitChord (user's own app) was a visual/UX reference only — no
code and no fonts were taken from it.

## Pattern references (no code copied)

| Project | Licence | What was studied |
| --- | --- | --- |
| CastBridge | Apache-2.0 | MediaSession transport control patterns (WH019) |
| Sunus | MIT | Audio capture / whitelist patterns (WH019) |
| RootEncoder (pedroSG94) | Apache-2.0 | RFC 3984 H.264 packetization structure (WH020) — see `capture/H264Packetizer.kt` header |
| scrcpy / Genymobile (SurfaceEncoder) | Apache-2.0 | Encoder format keys for surface-input fps capping (`max-fps-to-encoder`, KEY_PRIORITY, KEY_REPEAT_PREVIOUS_FRAME_AFTER=100ms) — adapted in `capture/VideoCaptureService.kt` formatFor (field fix for A/V lag, 2026-12-14) |
| UltraCast | Apache-2.0 | RTSP publish session shape (WH020) |
| AndroidScreenCaster | MIT | MediaProjection surface-capture flow (WH020) |
| vitRemote | MIT | Remote transport retry behaviour (WH020) |
| centuryplay / AriaCast / KDE Connect | various (read-only) | Receiver discovery / pairing UX |
| jupiter / ScreenStream / droidremote / ScreenCast | various (read-only) | Lane C capture/envelope |
| Prism TV (vichu259/prism-tv) | MIT | Live TV patterns (ideas only, no code copied): streaming M3U line parser rules (`#EXTINF` title after last comma, `group-title`, `#EXTGRP`), HLS -> next-URL fallback order, bounded retry counts, friendly HTTP/decoder error text, playlist freshness cache. Implemented in `pi/iptv.py`, `pi/receiverd.py` (`_live_worker`, `_live_recover`, `_codec_warning`) and the Android Live TV tab |

## Runtime dependencies (linked, not vendored)

- AndroidX / Jetpack Compose / Material 3 — Apache-2.0
- Kotlin coroutines — Apache-2.0
- NanoHTTPD — BSD-3-Clause
- OkHttp — Apache-2.0
- NewPipeExtractor v0.27.1 (TeamNewPipe) — GPL-3.0, linked via JitPack
  (`com.github.TeamNewPipe:NewPipeExtractor`), not vendored into this tree.
  Used by Lane AF-2 (`android/.../adfree/`) to resolve YouTube links on the
  phone; `OkHttpDownloader.kt` is adapted from the NewPipe app's sample
  downloader. Source: https://github.com/TeamNewPipe/NewPipeExtractor
  CastPanel's Android app is GPL-3.0 (PLAN.md), matching this dependency.
- mpv (Pi receiver) — GPL-2.0-or-later, run as external process; CastPanel
  talks to it over IPC/fifo only and does not link or modify it.

## Runtime services (not bundled, no code copied)

- **WatchWave** and its player servers, **Flickola / VidRift**, **StreamRip**, **Harbour** —
  third-party sites the Movies & TV browser loads in a WebView and whose
  public player endpoints the app queries for the title being viewed. No code
  or media is bundled with CastPanel; availability and behaviour are theirs.
- **iptv-org** — public IPTV catalogue data (CC0 for the list; streams belong
  to their broadcasters) mirrored by `pi/iptv.py` at runtime.
- **Google Photos / Google Drive** — public album and folder links used for the
  ambient slideshow; photos stay the property of their owners.
- **SponsorBlock** — public skip-segment data consulted best-effort for YouTube links.

## Licence compliance statement (WH019/WH020)

No GPL/AGPL source was copied into this tree (NewPipeExtractor above is a
linked Gradle dependency, and the app's own GPL-3.0 licence covers the
combination). Apache-2.0 / MIT references above are pattern studies; this
file serves as the NOTICE for them.
