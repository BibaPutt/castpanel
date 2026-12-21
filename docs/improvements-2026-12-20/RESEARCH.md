# RESEARCH — CastPanel improvements 2026-12-20

Scope: research only (no source edits). Every claim carries a source URL. Items I could
not confirm against a primary source are marked **[UNVERIFIED]**. Stars as of 2026-12-20.

---

## 1. Raspberry Pi 3B+ + mpv: hwdec, jitter, pixel noise, OOM/swap, cgroups, audio

### 1.1 hwdec: `v4l2m2m` vs `v4l2m2m-copy`
- Reported that `--hwdec=v4l2m2m` (zero-copy DMABUF path) drops frames constantly on Pi
  (V4L2 stateful decoder, limited buffer count), while `--hwdec=v4l2m2m-copy` is smooth
  despite the extra CPU copy. Source: https://github.com/mpv-player/mpv/issues/11707
- The V4L2 encoder/decoder option syntax (`v4l2m2m-copy`) is documented in the mpv manual
  (hwdec section): https://mpv.io/manual/master/#options-hwdec
- Bitrate/`-vo=gpu` interaction: keep `--vo=gpu`; on Pi this goes through the vc4 GL
  stack. Pi firmware config `dtoverlay=vc4-kms-v3d` is the KMS/vc4 path:
  https://www.raspberrypi.com/documentation/computers/config_txt.html#video-options
- **Recommendation:** stay on `--hwdec=v4l2m2m-copy --vo=gpu`. Do not switch to plain
  `v4l2m2m`. Measure with `mpv --stats` / `frame-drop-count`.

### 1.2 Periodic frame jitter / dropped frames
- `--video-sync=audio` resamples/syncs video to audio clock; the other modes are
  `audio`, `display-resample`, `display-vdrop`, `display-adrop`, `desync`. Manual:
  https://mpv.io/manual/master/#options-video-sync
- On a low-power Pi, any decoder starvation shows up as dropped frames; the mpv V4L2
  issue above is the known source. Also container/bitrate matters: VBR 8–12 Mbps is
  within Pi 3B+ H.264 1080p30 decode headroom:
  https://www.raspberrypi.com/documentation/computers/processors.html#bcm2711 (note: 3B+
  is BCM2837B0, 1080p30 H.264 decode by hardware). Pi 3B+ product brief:
  https://datasheets.raspberrypi.com/rpi3/raspberry-pi-3-b-plus-product-brief.pdf
- **[UNVERIFIED]** exact "30fps encoder emits ~24fps" claim is an ON-device measurement
  from PLAN.md, not a public source.
- **Recommendation:** keep `--video-sync=audio`; verify `estimated-vf-fps`/`frame-drop-count`
  in mpv stats; do not enable `display-resample` interpolation on 3B+ (extra GPU load).

### 1.3 Full-screen coloured pixel noise
Candidate causes, each with a source:
- **Under-voltage**: firmware/HDMI glitches and instability; check `vcgencmd get_throttled`
  (0x0 = ok) and `dmesg`:
  https://www.raspberrypi.com/documentation/computers/raspberry-pi.html#get-throttled
  and forum report of under-voltage + vc4-kms-v3d causing HDMI no-signal:
  https://forums.raspberrypi.com/viewtopic.php?t=367734
- **CMA exhaustion** (contiguous memory allocator used by vc4/codecs) → allocation
  failures / corruption; set `cma-256` / reduce `gpu_mem`:
  https://forums.raspberrypi.com/viewtopic.php?p=1725242
  and config reference for `dtoverlay=vc4-kms-v3d,cma-256`:
  https://www.raspberrypi.com/documentation/computers/config_txt.html#video-options
- **Memory pressure with `gpu_mem=128` on 1 GB**: vc4 CMA and Linux share RAM. Community
  tuning example (cma-512 vs cma-256): https://forum.manjaro.org/t/hevc-decode-in-mpv/123221
- **Recommendation:** keep `dtoverlay=vc4-kms-v3d,cma-256`; cheap untested experiment is
  `cma-192` + `gpu_mem=96`; always gate on `vcgencmd get_throttled` = 0x0 and `dmesg`
  (`cma: cma_alloc failed`). Noise that is present even in boot text/console points to
  HDMI/under-voltage, not mpv.

### 1.4 mpv memory / OOM on 1 GB
- Demuxer cache defaults (current mpv): `demuxer-max-bytes` 150 MiB,
  `demuxer-max-back-bytes` 50 MiB, `demuxer-readahead-secs` 1 s.
  Manual: https://mpv.io/manual/master/#options-demuxer-max-bytes and
  https://mpv.io/manual/master/#options-demuxer-max-back-bytes
  (defaults confirmed in https://github.com/mpv-player/mpv/issues/10466 and
  https://github.com/mpv-player/mpv/issues/6726).
- `--cache=no` disables the network cache; `demuxer-max-bytes` still applies to the
  demuxer packet queue: https://mpv.io/manual/master/#options-cache
- Windows/low-RAM anecdote that even with `cache=no` the back-buffer retains played
  data unless `demuxer-max-back-bytes` is lowered:
  https://github.com/mpv-player/mpv/issues/5359
- **Recommendation:** add `--demuxer-max-bytes=32MiB --demuxer-max-back-bytes=8MiB`
  (keep `--cache=no`). On a 1 GB box that caps mpv's cache far below defaults.
- **zram/swap**: zram sized ~50% of RAM is a common rule; swapping RT audio/video threads
  causes stalls. Source: https://vinilabs.cc/blog/zram-sized-larger-than-ram/ and kernel
  docs https://docs.kernel.org/admin-guide/blockdev/zram.html
  - **[UNVERIFIED]** that zram caused CastPanel OOMs specifically.
  - **Recommendation:** if swap is ever added, prefer zram (~50% = ~400–500 MB) with
    `vm.swappiness=10`, and add a swapfile only as OOM backstop; never rely on swap for
    playback. `systemd` has `systemd-zram-setup@zram0.service` on Debian 13:
    https://manpages.debian.org/trixie/systemd-zram-generator/systemd.zram-generator.conf.5.en.html

### 1.5 systemd cgroup / priority so playback is not starved
- Unit directives: `Nice=` (process niceness, negative = higher priority, requires
  privileges), `CPUWeight=` (cgroup v2 relative CPU share 1–10000, default 100),
  `MemoryHigh=` (soft memory throttling+reclaim), `MemoryMax=` (hard cap),
  `IOSchedulingClass=`/`IOSchedulingPriority=`. Sources:
  https://www.freedesktop.org/software/systemd/man/latest/systemd.exec.html#Nice=
  https://www.freedesktop.org/software/systemd/man/latest/systemd.resource-control.html#CPUWeight=
  https://www.freedesktop.org/software/systemd/man/latest/systemd.resource-control.html#MemoryHigh=
- **Recommendation:** for `castpanel-mpv.service` (and `castpanel-receiver.service`
  if it is the playback owner):
  ```ini
  [Service]
  Nice=-5
  CPUWeight=800
  IOSchedulingClass=realtime
  MemoryHigh=256M
  MemoryMax=384M
  ```
  Leave receiverd at default `CPUWeight=100`. Use `MemoryHigh` (throttle) rather than
  `MemoryMax` for mpv so a transient spike doesn't SIGKILL mid-video. Verify kernel has
  cgroup v2 (`/sys/fs/cgroup/cgroup.controllers`) — default on Debian 13.

### 1.6 Audio dropouts with ALSA/HDMI
- Pi forum thread on `plughw` buffer/period sizing and underruns:
  https://github.com/raspberrypi/linux/issues/1252
- ALSA `default` -> `dmix`/`plug` adds resampling; direct `plughw:CARD=vc4hdmi,DEV=0`
  is the HDMI sink on vc4 KMS. ALSA device naming: https://www.alsa-project.org/wiki/DeviceNames
- mpv audio options: `--ao=alsa --audio-buffer=<secs>` (default 0.2 s) and
  `--audio-device=alsa/plughw:CARD=vc4hdmi,DEV=0`:
  https://mpv.io/manual/master/#options-audio-buffer
  https://mpv.io/manual/master/#options-audio-device
- RT scheduling: mpv sets audio thread priority itself; giving the service `Nice=-5`
  plus `CPUWeight` above is the standard systemd way to avoid RCU/preempt noise.
  Source for scheduling policy flags: https://man7.org/linux/man-pages/man7/sched.7.html
- **Recommendation:** `--ao=alsa --audio-buffer=0.5 --audio-device=alsa/plughw:CARD=vc4hdmi,DEV=0`
  (confirm card name with `aplay -L`). If underruns persist, raise buffer to 1.0 s; do not
  use `default`/PulseAudio on the Pi.

### Recommended change for CastPanel (topic 1)
1. Keep `--hwdec=v4l2m2m-copy --vo=gpu --cache=no --video-sync=audio`.
2. Add `--demuxer-max-bytes=32MiB --demuxer-max-back-bytes=8MiB`.
3. Add `--audio-buffer=0.5` and pin `--audio-device=alsa/plughw:CARD=vc4hdmi,DEV=0`.
4. systemd drop-in: `Nice=-5`, `CPUWeight=800`, `MemoryHigh=256M`, `MemoryMax=384M`
   for mpv; optional zram swap at ~50% RAM.
5. Firmware: confirm `get_throttled=0x0`; try `cma-192`/`gpu_mem=96` only if noise
   reproduces and `dmesg` shows CMA alloc failures.
6. Observability: log `estimated-vf-fps`, `frame-drop-count`, `audio-out-params` from
   mpv IPC or `--stats`; log `vcgencmd get_throttled` at stream start.

---

## 2. YouTube

### 2.1 NewPipeExtractor v0.27.x live-stream support
Repo: https://github.com/TeamNewPipe/NewPipeExtractor (GPL-3.0, ~2.1k★).
- Live detection in `YoutubeStreamExtractor` v0.27.1: `PLAYABILITY_STATUS` containing
  `liveStreamability` sets `StreamType.LIVE_STREAM`; `liveBroadcastDetails`
  (`startTimestamp`/`endTimestamp`) parsed from `playerMicroFormatRenderer`;
  `isPostLiveDvr` switches to `StreamType.POST_LIVE_STREAM`.
  Source: https://github.com/TeamNewPipe/NewPipeExtractor/blob/v0.27.1/extractor/src/main/java/org/schabi/newpipe/extractor/services/youtube/extractors/YoutubeStreamExtractor.java
- HLS URL is requested from an Apple client first because "on livestreams, the HLS
  manifest ..." works where non-Apple clients don't expose HLS for regular videos
  (`getHlsUrl()`). Same file.
- Delivery method: live and post-live streams use `DeliveryMethod.DASH`; the DASH
  manifest creator cannot generate manifests for *running* live streams, so streams are
  returned as DASH **URL** streams (`setIsUrl(streamType != POST_LIVE_STREAM)`) — i.e.
  you get direct URLs from the DASH manifest instead of a generated manifest. Same file.
- `StreamInfo` / `DeliveryMethod` docs: `StreamInfo.getVideoStreams()`,
  `getVideoOnlyStreams()`, `getHlsUrl()`; `DeliveryMethod.PROGRESSIVE | HLS | DASH`:
  https://teamnewpipe.github.io/NewPipeExtractor/javadoc/org/schabi/newpipe/extractor/stream/StreamInfo.html
  https://teamnewpipe.github.io/NewPipeExtractor/javadoc/org/schabi/newpipe/extractor/stream/DeliveryMethod.html
- How the NewPipe app plays live: it treats `StreamType.LIVE_STREAM` as "no seek",
  picks the DASH/HLS URL and renders with ExoPlayer; source:
  https://github.com/TeamNewPipe/NewPipe/blob/dev/app/src/main/java/org/schabi/newpipe/player/playback/MediaSourceManager.java
  (and `Player.initVideoSource`). GPL-3.0, ~36k★.
- **Caution:** NewPipeExtractor versions are tied to YouTube's changing `player` JSON;
  pin 0.27.x exactly and expect to bump. Release notes: https://github.com/TeamNewPipe/NewPipeExtractor/releases

### 2.2 Picking 720p30 default
- `VideoStream` exposes `getWidth()`, `getHeight()`, `getFps()`, `isVideoOnly()`:
  https://teamnewpipe.github.io/NewPipeExtractor/javadoc/org/schabi/newpipe/extractor/stream/VideoStream.html
- Issue about filtering streams / fps handling:
  https://github.com/TeamNewPipe/NewPipeExtractor/issues/1218
- **Recommended selection order** (adapt in `AdFreeResolver`/`ResolveModels`):
  1. videoOnly, height ≤ 720, fps ≤ 30 → pick highest height then **closest to 30 fps**
     (prefer 30 over 25/24), prefer progressive if height equal.
  2. if none, progressive height ≤ 720 fps ≤ 30.
  3. fallback: videoOnly height ≤ 720 (any fps), then smallest height > 720.
  4. avc1/H.264 codec preferred over vp9/av1 — Pi 3B+ decodes H.264 only in hardware:
     https://www.raspberrypi.com/documentation/computers/processors.html
  5. audio: m4a (AAC) `getAudioStreams()` lowest bitrate ≥ 64k.
  - **[UNVERIFIED]** NewPipeExtractor doesn't expose codec in `VideoStream` in 0.27;
    the codec is visible in the `MediaFormat` (`getCodec()` deprecated) — confirm field
    name against the javadoc page before coding.
- For live: choose the DASH video representation height ≤ 720 fps ≤ 30 (or HLS variant
  if `getHlsUrl()` is non-empty), because live adaptive streams are frequently 60fps
  and Pi 3B+ cannot decode 1080p60.

### 2.3 Shared google redirect links (`google.com/url`, `share.google`)
- `share.google/...` short links can resolve to a Google search page instead of the
  target, so follow redirects server-side and validate the final host is
  `youtube.com`/`youtu.be`:
  https://stoaix.com/developers/share-google-short-link-opens-google-search-not-maps-place
- `google.com/url?q=...` is a redirect wrapper; the target is in the `q` query param:
  https://support.google.com/websearch/answer/1347934 (general redirect URL behavior)
- YouTube URL forms to accept (`watch?v=`, `youtu.be/`, `youtube.com/shorts/`,
  `youtube.com/live/`, `m.youtube.com`): https://developers.google.com/youtube/v3/guides/implementation/videos
- **Recommendation:** resolve with HTTP HEAD/GET (follow redirects, max 5, short
  timeout, cache result) and then parse the canonical ID; accept only
  `youtube.com|youtu.be|youtube-nocookie.com`. Reject `share.google` results that land
  on `google.com/search`. Extract ID from `v=`, `/shorts/`, `/live/`, `/embed/`.

### 2.4 Android MediaSession / MediaController + MediaSessionManager
- `MediaSessionManager.getActiveSessions(ComponentName)` and
  `addOnActiveSessionsChangedListener(...)`; `MediaController` gives transport controls
  (`play/pause/skip/seek`) and metadata:
  https://developer.android.com/reference/android/media/session/MediaSessionManager
  https://developer.android.com/reference/android/media/session/MediaController
- Notification Listener permission is required to see other apps' sessions:
  `BIND_NOTIFICATION_LISTENER_SERVICE` / `enabled_notification_listeners`:
  https://developer.android.com/reference/android/service/notification/NotificationListenerService
- `MediaSession.setPlaybackState` / `setMetadata` is the publisher side:
  https://developer.android.com/reference/android/media/session/MediaSession
- **Recommendation:** CastPanel's sender service should publish its own `MediaSession`
  (title = current content, Play/Pause/Next/Prev actions) so lockscreen/Bluetooth
  controls work; a "Now Playing" picker can use `MediaSessionManager` to mirror the
  active YouTube session state into the ESP/remote UI. Avoid relying on `MediaSession`
  for casting — use it only for transport.

### 2.5 Multi-device playback sync over WebSocket
- Reference design with server-authoritative room state, a monotonically increasing
  `seq`/revision and host broadcasting `transport{playing, positionMs, trackId, queue}`:
  https://github.com/alsoGAMER/listen-together/blob/main/docs/ARCHITECTURE.md
  (repo: https://github.com/alsoGAMER/listen-together) — design doc is the useful part,
  licence: check repo (MIT-style **[UNVERIFIED]**).
- Protocol-level pattern for authoritative state (sequence numbers, full state +
  deltas, reconnect replay) is standard; RFC 6455 (WebSocket):
  https://www.rfc-editor.org/rfc/rfc6455
- **Recommendation:** `receiverd` (8787) remains the single authority for playback
  state: keep a `rev` counter incremented on every state change; broadcast
  `{type:"state", rev, playing, url, positionMs, durMs, volume, ts}` to all `/control`
  WS clients; clients send commands (`play/pause/seek`), never set state directly. On
  client reconnect send full snapshot; on command send ack with new `rev`. Only the
  host phone resolves YouTube URLs and pushes `load{url, title}`.

### Recommended change for CastPanel (topic 2)
- Pin NewPipeExtractor 0.27.x; for `LIVE_STREAM`/`POST_LIVE_STREAM` use the DASH URLs
  directly (`isUrl` streams) and never seek; surface `StreamType` to UI.
- Filter streams to H.264 + height ≤ 720 + fps ≤ 30 with the fallback order above.
- Resolve `share.google`/`google.com/url` server-side with redirect-following + strict
  host allowlist.
- Publish a `MediaSession` on the sender; expose `rev`-stamped authoritative WS state
  from receiverd.
- Sources: all URLs above.

---

## 3. Google Photos public shared albums

### 3.1 Pagination and scraping
- `lefuturiste/google-photos-album-crawler` (PHP, MIT, ~8★): fetches the share-page
  HTML, extracts the embedded JSON (`AF_initDataCallback`-style), parses album name
  and image list. README warns big albums are slow and to parse off the main thread.
  Sources: https://github.com/lefuturiste/google-photos-album-crawler and its README
  https://raw.githubusercontent.com/lefuturiste/google-photos-album-crawler/master/README.md
- `perkeep/gphotos-cdp` (Go, Apache-2.0, ~690★): drives headless Chrome via CDP because
  the HTML/JSON approach breaks on large albums; handles infinite-scroll pagination.
  Source: https://github.com/perkeep/gphotos-cdp
- `gphotos-scraper`/`gpa-scraper` (MIT, ~1★): small Python scrapers around the shared
  JSON payload. Source: https://github.com/GenieFramework-org?q=gphotos-scraper
  (search: https://github.com/search?q=google+photos+scraper&type=repositories)
- Google's official Photos Library API has **no public-album-by-URL** endpoint; it
  works only with OAuth on the user's own library:
  https://developers.google.com/photos/library/guides/overview
- **Constraint:** Google Photos page 1 embeds roughly the first batch of items and later
  pages are fetched via XHR/`batchexecute`; scraping HTML alone is fragile.
  **[UNVERIFIED]** exact current page size (~300) — verify against a real album HTML
  before coding.
- **Recommendation:** two-step robust approach:
  1. Parse the page's embedded JSON (`AF_initDataCallback`/`ds:1` blob) for the first
     page and the album title/count.
  2. Do not rely on `?page=N`; instead capture the album's token-bearing XHR in CDP
     (or replay the observed request) for further pages — same as gphotos-cdp.
  Treat the private endpoint as unstable; put parsing behind a versioned adapter with
  a fixture test from a real public album.

### 3.2 Photos vs videos and streaming
- Official `MediaItem` schema shows `mediaMetadata` (width, height, photo/video
  sub-objects) and `mimeType`; the photo object has `cameraMake/Model`, the video object
  has `fps` and the item carries `duration` (`HH:MM:SS` string in API docs):
  https://developers.google.com/photos/library/reference/rest/v1/mediaItems
- In shared-album scraped payloads, distinguish by mime type (`video/mp4`, `video/...`)
  and/or presence of a video duration/dedup key; **[UNVERIFIED]** exact JSON field
  names in the current share payload — must be confirmed with a live sample.
- Streaming: never load full album into memory; request `=s1600` style size params at
  blob URL end (e.g. `=w1024-h1024`) to get resized JPEG instead of original:
  documented behavior of `lh3.googleusercontent.com` tokens — **[UNVERIFIED]** official
  docs do not document this; community usage
  https://github.com/perkeep/gphotos-cdp/blob/master/README.md
- **Recommendation:** stream each item's bytes to disk with a bounded buffer and
  `httpx`/`requests` `stream=True`; detect video by `mimeType`/extension or payload
  duration field; skip videos for the ambient photo set; cap concurrent downloads to 2.

### Recommended change for CastPanel (topic 3)
- Replace any full-HTML regex with CDP-backed pagination (or embedded JSON for page 1
  + token replay for the rest); detect videos via mime/duration and exclude them from
  photo rotation; stream downloads; add fixture tests; pin to a known-good HTML fixture.

---

## 4. Google Drive public shared folder without OAuth

### 4.1 Tools
- `gdown` (MIT, ~5.5k★): `gdown.download_folder(url, use_cookies=False, remaining_ok=...)`;
  PR that removed the 50-file cap: https://github.com/wkentaro/gdown/pull/453 (merged).
  PR summary: `_DRIVE_ivd` JS variable is capped at 50 items; the `/embeddedfolderview`
  endpoint returns HTML with **all** files, so listing no longer needs pagination.
  Repo: https://github.com/wkentaro/gdown
- `segnolin/google-drive-folder-downloader` (MIT, ~150★): Node/JS alternative:
  https://github.com/segnolin/google-drive-folder-downloader
- Drive folder web endpoint used by gdown:
  `https://drive.google.com/embeddedfolderview?id=<FOLDER_ID>#list`, and regular view
  `https://drive.google.com/drive/folders/<FOLDER_ID>`:
  https://github.com/wkentaro/gdown/blob/main/gdown/download_folder.py
- Public folder sharing semantics (anyone-with-link, no OAuth): Google Drive sharing
  docs https://support.google.com/drive/answer/2494822
- mimeType detection: each entry carries a Drive mime type; folders are
  `application/vnd.google-apps.folder`, Google Docs/Sheets/Slides are
  `application/vnd.google-apps.*`. Reference:
  https://developers.google.com/drive/api/guides/mime-types
  Image entries are normal `image/jpeg`, `image/png`, `image/heic`, `image/webp`; video
  are `video/mp4`, etc. Filter to `image/*` and/or a known extension allowlist.
- **[UNVERIFIED]** whether the `/embeddedfolderview` HTML exposes the mime type as a
  data attribute for every row — parse by icon/extension + optional `data-id` and then
  verify with a HEAD/content-type before download; test on a real public folder > 250
  items.

### 4.2 Random sampling of 250
- Sampling isn't a Drive feature; it's ours. Python `random.sample(items, 250)`:
  https://docs.python.org/3/library/random.html#random.sample
- For very large folders, listing all entries is required first (embeddedfolderview
  returns the full list, so memory is O(n) HTML — stream-parse with `lxml`/`html.parser`
  and extract ids incrementally if n is large).
- **Recommendation:** list via `/embeddedfolderview` (or pin gdown >= the version that
  merged PR 453), filter to image mime/extension, then `random.sample` (or reservoir
  sampling if streaming) to 250, and download with `requests`/`gdown.download` using the
  `uc?export=download&id=<id>` URL, handling the 100 MB virus-scan confirm token if any
  (`gdown` handles this: https://github.com/wkentaro/gdown).

### Recommended change for CastPanel (topic 4)
- Use `/embeddedfolderview?id=<id>#list` to list all files (no 50-cap), parse ids +
  names, filter `image/*` by extension/mime allowlist, reservoir-sample 250, download
  streamed. If using gdown, require the post-PR-453 version and pass
  `remaining_ok` removal into account (API breaking change).

---

## 5. Android MediaProjection: app switches, FLAG_SECURE, audio, Android 14 consent

### 5.1 Why switching to Bitwarden/YouTube stops or blacks out capture
- **FLAG_SECURE windows are redacted (black) in MediaProjection captures**; password
  managers (Bitwarden) and DRM/secure video surfaces set it. It is per-window; the rest
  of the screen still captures. Sources:
  https://developer.android.com/reference/android/view/WindowManager.LayoutParams#FLAG_SECURE
  https://developer.android.com/security/fraud-prevention/activities#flag_secure
  https://blog.ostorlab.co/understanding-android-flag-secure-screen-security.html
- **Secure surfaces / protected buffers** (DRM video, e.g. YouTube premium playback)
  can appear black/blank: https://developer.android.com/reference/android/view/Display#FLAG_SECURE
- **Android 14 (API 34) app screen sharing**: the user may choose to share only a single
  app window; when that app leaves foreground or the user switches, the shared content
  is empty/blank (only chosen app's content): https://developer.android.com/about/versions/14/features/app-screen-sharing
- **One-time consent per session**: apps targeting Android 14 must request user consent
  for **each** capture session; the result `Intent` cannot be reused; creating a second
  `VirtualDisplay` from a single-use token / unconsented token throws `SecurityException`;
  foreground service must be of type `mediaProjection` and started before
  `getMediaProjection()`: https://developer.android.com/about/versions/14/behavior-changes-14#media-projection
  https://developer.android.com/media/grow/media-projection
- **Status-bar chip auto-stops** / user can stop sharing from Quick Settings which calls
  `MediaProjection.Callback.onStop()`; files/streams started from the projection then
  receive no frames. Official: https://developer.android.com/guide/topics/media/platform/av-capture#mediaprojection-token
- **Loss of capture is silent** if callback not registered: `onStop` not handled means
  you keep encoding a black screen. Same doc.
- **scrcpy does not use MediaProjection** — it runs a server via adb and captures a
  `Surface` associated with the display through `SurfaceEncoder` (SurfaceControl /
  Presentation), so it is immune to consent prompts and (for non-secure windows) keeps
  working across app switches. Source:
  https://github.com/Genymobile/scrcpy/blob/master/doc/develop.md
  (repo https://github.com/Genymobile/scrcpy, Apache-2.0, ~130k★)
- **Recommendation (within the no-root constraint):** register
  `MediaProjection.Callback`; on `onStop` immediately stop the encoder and tell the
  user to re-grant; pin `MediaProjectionConfig.createConfigForDefaultDisplay()` to get
  full-display capture and avoid the single-app picker; handle `onCapturedContentResize`
  / `onCapturedContentVisibilityChanged` (API 34) by re-scaling the encoder and
  overlaying "capture paused / protected content" when visibility=false:
  https://developer.android.com/about/versions/14/features/app-screen-sharing
  Expect black frames inside Bitwarden/DRM video; that is not fixable by the app
  (Play policy requires respecting FLAG_SECURE:
  https://support.google.com/googleplay/android-developer/answer/14638385). If adb
  access is acceptable for the Pi mirror product, scrcpy's Surface-based capture avoids
  the whole permission/blank-app problem.

### 5.2 Audio capture policy
- `AudioPlaybackCaptureConfiguration` captures only players with usage
  `USAGE_MEDIA | USAGE_GAME | USAGE_UNKNOWN` **and** `ALLOW_CAPTURE_BY_ALL` **and**
  manifest `android:allowAudioPlaybackCapture != "false"` (targetSdk ≥ Q default allow)
  **and** same user profile:
  https://developer.android.com/reference/android/media/AudioPlaybackCaptureConfiguration
- Apps can opt out by setting `ALLOW_CAPTURE_BY_SYSTEM` or `ALLOW_CAPTURE_BY_NONE`, or
  `allowAudioPlaybackCapture="false"`; the most restrictive policy wins. Table:
  https://developer.android.com/media/platform/av-capture
  https://developer.android.com/reference/android/media/AudioAttributes#ALLOW_CAPTURE_BY_ALL
- YouTube's effective policy is not documented publicly; **[UNVERIFIED]** whether the
  current YouTube app opts out, but black video for DRM and audio policy are the two
  usual reasons "YouTube can't be captured".
- **Recommendation:** build `AudioRecord` with
  `AudioPlaybackCaptureConfiguration.Builder(projection).addMatchingUsage(USAGE_MEDIA)
  .addMatchingUsage(USAGE_GAME).addMatchingUsage(USAGE_UNKNOWN)`; if RMS stays ~0,
  surface "this app blocks audio capture" rather than silently streaming silence.
  Check `AudioManager.isAudioPlaybackCaptureSupported` (API 29+):
  https://developer.android.com/reference/android/media/AudioManager#isAudioPlaybackCaptureSupported()

### 5.3 Foreground service + lifecycle
- Android 14+: `foregroundServiceType="mediaProjection"` is mandatory and the service
  must be started before calling `getMediaProjection()`; permission
  `FOREGROUND_SERVICE_MEDIA_PROJECTION`:
  https://developer.android.com/about/versions/14/behavior-changes-14#media-projection
- Projection tokens are single-use; after `onStop` call `mediaProjection.stop()` and
  release `VirtualDisplay` / `ImageReader` / `VirtualDisplay`; then re-request:
  https://developer.android.com/media/grow/media-projection
- **Recommendation:** state machine `IDLE → CONSENT → CAPTURING → STOPPED(by user)`;
  on `onStop` transition to STOPPED and show a re-consent button; on user app-switch do
  not tear down (Android keeps the display), only handle visibility callback.

### Recommended change for CastPanel (topic 5)
- Register `MediaProjection.Callback`; handle `onStop` and API 34 content callbacks.
- Force default-display projection via `createConfigForDefaultDisplay()`.
- Detect zero-audio capture and inform user; don't stream silence.
- Keep FGS type `mediaProjection`; re-request consent per session on Android 14+.
- Document that Bitwarden/DRM video will be black; optionally support scrcpy/adb path
  outside the MediaProjection flow.

---

## 6. Android photo gallery delete patterns

### 6.1 MediaStore deletion rules
- Since Android 10 (Scoped Storage), an app can delete **only media it created/owns**
  without user interaction; deleting other apps' media requires
  `MediaStore.createDeleteRequest(resolver, uris)` → system consent dialog per request
  (API 30+). Sources:
  https://developer.android.com/training/data-storage/shared/media#delete-media
  https://developer.android.com/reference/android/provider/MediaStore#createDeleteRequest(android.content.ContentResolver,%20java.util.Collection%3Candroid.net.Uri%3E)
  https://nift4.org/2026/01/28/android-mediastore-primer
- `RecoverableSecurityException` (API 29) is the pre-API-30 fallback per-item consent:
  https://developer.android.com/reference/android/app/RecoverableSecurityException
  https://developer.android.com/training/data-storage/shared/media#request-permission-to-delete-media
- `MediaStore.createTrashRequest` (API 30+) moves to the system trash (30-day restore):
  https://developer.android.com/reference/android/provider/MediaStore#createTrashRequest(android.content.ContentResolver,%20java.util.Collection%3Candroid.net.Uri%3E,%20boolean)
- SAF (`ACTION_OPEN_DOCUMENT_TREE`) grants persistent tree access; `DocumentsContract.deleteDocument`
  works for files inside that tree:
  https://developer.android.com/training/data-storage/shared/documents-files#delete
- App-private files (`getExternalFilesDir`/`filesDir`) can be deleted directly with
  `File.delete()`: https://developer.android.com/training/data-storage/app-specific

### 6.2 UX patterns
- Multi-select + confirm dialog before delete is the standard system pattern; Android
  exposes `AlertDialog`/`MaterialAlertDialog`:
  https://developer.android.com/develop/ui/compose/components/dialog
  https://m3.material.io/components/dialogs/overview
- System UI already shows a strong confirmation for `createDeleteRequest`, so an extra
  in-app confirm can be a lightweight "Remove N items?" before launching it; for
  app-private files a MaterialAlertDialog with destructive styling (error color for
  confirm button): https://m3.material.io/components/dialogs/guidelines
- **Recommendation:**
  - Never call `ContentResolver.delete` on non-owned MediaStore items without
    `createDeleteRequest`; catch `SecurityException` and fall back to request.
  - Long-press starts multi-select (toolbar shows count + Delete + Cancel); Delete shows
    Material confirm dialog "Delete N items?" with `Cancel` (default) and `Delete`
    (error-colored); then launch `createDeleteRequest` (or `createTrashRequest` for
    reversible delete) and `startIntentSenderForResult`.
  - On `RESULT_OK` remove items from adapter and show snackbar "N deleted"; on cancel do
    nothing.
  - App-generated files (e.g. downloaded ambient photos) live in app-specific storage and
    can use plain confirm + delete.

### Recommended change for CastPanel (topic 6)
- Implement multi-select toolbar + confirm dialog; route through
  `MediaStore.createDeleteRequest` (or trash) for user media and direct delete for
  app-private files; handle the result asynchronously and keep UI state consistent.

---

## Quick reference: repos and licences
| Repo | Licence | Stars | Use |
|---|---|---|---|
| TeamNewPipe/NewPipeExtractor | GPL-3.0 | ~2.1k | YouTube stream/live extraction (0.27.x) |
| TeamNewPipe/NewPipe | GPL-3.0 | ~36k | Live playback reference |
| wkentaro/gdown | MIT | ~5.5k | Drive public folder list+download (PR 453 removes 50-cap) |
| segnolin/google-drive-folder-downloader | MIT | ~150 | JS alternative |
| lefuturiste/google-photos-album-crawler | MIT | ~8 | Photos album HTML/JSON parse |
| perkeep/gphotos-cdp | Apache-2.0 | ~690 | CDP pagination for large albums |
| Genymobile/scrcpy | Apache-2.0 | ~130k | Surface-based capture (no MediaProjection) |
| alsoGAMER/listen-together | check repo | small | WS sync architecture reference |

## Open items to verify on-device / live (marked UNVERIFIED above)
1. Google Photos current page size and XHR token request shape.
2. Photos share payload field names for video/duration and exact Drive embeddedfolderview
   mime attributes.
3. YouTube current capture policy and whether DRM playback blocks audio.
4. mpv `AdFreeResolver` codec field availability in NewPipeExtractor 0.27.x.
5. zram/swap impact on the actual Pi 3B+ unit (measure `get_throttled`, dmesg, drop counts).
