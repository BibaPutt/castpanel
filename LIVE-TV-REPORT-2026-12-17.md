# CastPanel Live TV / IPTV build — 2026-12-17

All phases were built in one pass. The Pi verified phases 1–4, 6 and 7
(extractor path) before it stopped answering. Phase 5 and the Android
Live TV UI compile and pass unit tests, but the APK was not installed
because the tablet asked for USB-debugging permission. Phase 8
measurements were cut short when the Pi hung.

## What was added

### Pi (`pi/iptv.py`, new; `pi/receiverd.py`, extended)
- **Catalogue:** SQLite at `/var/lib/castpanel/iptv.db`. Daily iptv-org
  rebuild with ETag/Last-Modified; cached JSON in
  `/var/lib/castpanel/iptv-cache/`. Offline refresh keeps old data.
  First build: **10,518 channels**, 182 countries, 29 categories,
  223 languages.
- **M3U reader (ideas from Prism TV, MIT, see `third_party/NOTICE.md`):**
  line-by-line parser; BOM/CRLF safe; `#EXTINF` title after the last
  comma; `group-title`; `#EXTGRP`; `#EXTVLCOPT` / `#KODIPROP`
  user-agent and referrer; Kodi `url|User-Agent=..&Referer=..` headers;
  plain URL lists. User playlists are added from a link and can be
  removed.
- **Filters:** OR inside a type, AND across types
  (`country`, `category`, `language`, `q`, `my`, `source`). NSFW hidden.
- **Live TV on the one mpv:** `/iptv` REST.
  - HLS master playlists are parsed on the Pi; variants are ranked for
    this Pi (fits ≤1080p, H.264 preferred, ≤30 fps).
  - Each channel stream becomes a candidate list (best variant, lower
    variants, master URL); on failure the next stream is tried
    (max 12 attempts, then a clear error and return to idle).
  - Watchdog: frozen picture / stuck buffer / stream end moves to the
    next URL or stream automatically.
  - Per-stream `User-Agent` and `Referer` headers; hardware decode
    `v4l2m2m-copy`; bounded 48 MiB live cache.
  - Codec warning for non-H.264 streams.
- **Local movies:** `/media` lists `/var/lib/castpanel/media`
  (subfolders, path-traversal safe). Playing probes codec with
  `ffprobe`, uses the one mpv, returns to idle at the end.
- **Website fallback:** direct media URLs (`.m3u8`, `.mp4`, `.webm`,
  `.ts`, `.mkv`, audio) play directly; other pages are resolved on the
  Pi with `yt-dlp` (H.264 up to 1080p, separate audio track when
  needed, fast start). DRM/login/unsupported pages return a plain
  message. No DRM bypass. Cog/WPE browser is **not installed**.
- **CEC TV remote:** `/cec` with volume up/down/mute and standby. The
  Pi sent CEC messages, but the Toshiba TV did not acknowledge them
  (`Tx, Not Acknowledged`), so the code falls back to TV player volume
  and says so in the reply.
- **Events:** WS `iptv.state`, `media.state`, `web.play`; WS
  `session.state` is reused for website playback.

### Android (`IptvClient.kt`, `LiveTvScreen.kt`, new; existing files edited)
- **Live TV tab** with three sections:
  - Channels: search, multi-select category/country/language chips,
    My TV, load more, play/stop, TV volume buttons, codec warning.
  - Movies: browse the TV media folder and play on TV.
  - Playlists: add/remove M3U links, update catalogue, TV remote,
    last update time.
- **YouTube quality picker:** Auto / 480p / 720p / 1080p on the playing
  link card; re-picks from cached candidates (or resolves again) and
  restarts the Pi player at the same position.
- **Website link fallback:** when the phone resolver fails on an
  http(s) link, the phone sends `web.play`; the Pi resolves and plays
  it, and errors come back as short plain messages.
- `ControlClient` handles `iptv.state` and `media.state`;
  `WsProtocol` has `webPlay`, `webStop`, `iptvStop`.

## Checks done
- `py -3 -m unittest tests.test_iptv` → 13 tests OK (M3U forms, HLS
  ranking, filters, My TV, M3U add/remove, offline refresh).
- `gradlew testDebugUnitTest assembleDebug` → BUILD SUCCESSFUL.
- Pi live check: `10 TV` played at 576p25 H.264, `hwdec=v4l2m2m-copy`,
  audio stream detected; health `phase=PLAYBACK_ACTIVE`.
- Pi dead-URL check: failed after 1 attempt, 9 s, clean return to
  ambient, no fake "playing".
- Pi movie check: `sample.mp4` played H.264, ended and returned to
  ambient.
- Pi web check: direct `.m3u8` played in 5.2 s; an unsupported page
  returned `incompatible: the TV could not find a video on this page`.
- Pi CEC: `volume_up` sent, TV did not ACK, player volume fallback
  reported.

## Not verified / blocked
- **Tablet install:** `adb` says device `unauthorized`. Accept the
  "Allow USB debugging" prompt on the tablet, then install
  `android/app/build/outputs/apk/debug/app-debug.apk`.
- **Pi hung:** after a live playback test plus diagnostics the Pi
  stopped answering HTTP/SSH (ping still answered at first, then SSH
  timed out). It is likely the known PSU brownout (`throttled=0x50005`).
  Power-cycle it and replace the 5 V supply. All Pi files (including
  `pi/iptv.py`) are already deployed.
- **CEC volume on the TV** needs CEC enabled on the Toshiba (or another
  HDMI cable/port) to be truly tested.
- **Website pages via yt-dlp** were only checked for a direct stream
  and for the unsupported-page error; a real extractor site was not
  played.
- **YouTube 1080p/480p switch** was not exercised on a real link.
- **Memory/CPU budget while Live TV runs** was not recorded.
