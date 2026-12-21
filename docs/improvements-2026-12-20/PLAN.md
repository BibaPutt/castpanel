# CastPanel improvements — inspection + plan (2026-12-20)

Scope: owner's 18-section brief (P0 playback/pixel corruption, P0 Pi unresponsiveness,
P1 media session + multi-device sync + remote + YouTube Live + 720p + audio dropouts,
P2 Google Photos unlimited/photos-only + photo delete + Google Drive ambient album,
P2 thumbnails/casting UI, P3 capture interruptions/ambient error/Google redirect links).

## 1. Inspection (real Pi 192.168.1.17, user cast, 2026-12-20 ~21:35)

- OS/hardware: `castpi`, Debian 13, kernel 6.18.65, Pi 3B+, 855 MB RAM, 15 GB root
  (9.0 GB free), no swap, gpu_mem=128, `dtoverlay=vc4-kms-v3d,cma-256`, `h264_freq_min=500`,
  temp 40.8 C.
- Services: `castpanel-receiver.service` (python3 receiverd.py, root systemd unit, User=cast)
  and `castpanel-mpv.service` (one long-lived mpv, `--vo=gpu --drm-device=/dev/dri/card0
  --hwdec=v4l2m2m-copy --ao=alsa --audio-device=alsa/plughw:CARD=vc4hdmi,DEV=0 --cache=no
  --video-sync=audio --input-ipc-server=/run/castpanel/mpv.sock`). receiverd listens on
  8787 (HTTP + WS /control) and 8654 (RTSP).
- Playback paths (verified in `pi/receiverd.py` + `android/...`):
  - YouTube/URL: phone resolves with NewPipeExtractor (`AdFreeResolver.kt`), picks a rung
    (`ResolveModels.kt`), sends URL(s) over WS; Pi plays with the same mpv via
    `start_link_player` (ABR-lite `WATCH_RUNGS=["720p","1080p"]`, cache 64 MiB, watch lua
    stats overlay). Expiry -> `watch.reresolve` to phone.
  - Live TV: `iptv.py` catalogue + `_live_watcher`, HLS via mpv.
  - Audio/app/screen capture: Android RTSP publish -> Pi RTSP server (8654) -> mpv.
  - Ambient: `AMBIENT_MAX_PHOTOS=300`, `AMBIENT_MAX_BYTES=400MB`; Google Photos public
    share page HTML parsed (page 1 only, no pagination), downloaded into
    `~/.local/share/castpanel/ambient` (or /var/lib), indexed in `ambient_index.json`,
    played by mpv with ASS overlay; backdrop `.bg.jpg` derivatives.
- Android: single module `app.castpanel`, Compose; screens HomeScreen, ReceiverSheet,
  AmbientPhotosScreen, LiveTvScreen, TvRemoteScreen, LedPanelScreen, SettingsScreen;
  clients ControlClient (WS), AmbientClient, IptvClient, AdFreeResolver, capture services.

## 2. Confirmed problems (evidence)

1. **OOM killed mpv** — dmesg: `Out of memory: Killed process 449 (mpv) total-vm:2818892kB,
   anon-rss:575244kB`; no swap; `free -m` at connect: used 813 / available 41 MB. mpv was
   restarted by systemd 21:36:25; receiverd logged "mpv IPC down", "mpv restarted
   mid-session; ending session honestly". This matches intermittent Pi freeze / blank UI.
2. **Under-voltage + throttling right now** — `vcgencmd get_throttled` = `0x50005`
   (bit0 under-voltage now, bit2 throttled now, bits16/18 occurred). Temp is only 40.8 C,
   so it is power, not heat. Prior QA also saw 0x50005 / 0xd0005. This is a prime cause
   of HDMI coloured-pixel corruption and frame jitter; also ABR refuses to climb when
   throttled.
3. **Dropped frames climbing on live 720p** — mpv stats in journal: Dropped 5 -> 16 in
   ~5 s while A-V ~0.000. Jitter every 20-40 s reported by owner is consistent with
   decoder/display drops + power throttling.
4. **Single-phone broadcast** — `STATE.ws_sender` holds ONE sender; every push
   (`_ws_broadcast`, `_send_watch_status`, watch.reresolve, iptv state, cast state)
   goes only to the last connected phone. No authoritative state snapshot on connect.
   This explains phone B not seeing phone A's playback and stale/greyed controls.
5. **YouTube Live rejected in code** — `AdFreeResolver.kt:73` and `ResolveModels.kt:125`
   return "live streams are not supported yet"; `isLive=false` hardcoded.
6. **Quality preference** — picker prefers muxed MP4 and can pick 1080p; Pi ABR can climb
   to 1080p. Owner wants default 720p30, lower fallback, no high-bitrate climb by default.
7. **Google Photos cap + videos** — `AMBIENT_MAX_PHOTOS=300`, page 1 only
   ("batchexecute pagination not followed"), prune LRU; video detection relies on
   width/height being non-numeric (`_ambient_is_media`) — needs explicit MIME/type filter.
8. **No photo delete** — ambient API has rotate/thumbnail/bytes but no delete endpoint;
   Android AmbientPhotosScreen has no delete UI.
9. **No Google Drive source** — ambient links only Google Photos HTML parser.
10. **Ambient error chip** — `ambient_last_error` / per-album error is set from transient
    fetch/refresh failures and not cleared on success; UI shows it as red text.
11. **Android MediaSession controls** — app does not register/own a media session for the
    Pi link; controls depend on `watchStatus` (null -> "Syncing with TV…") and local
    source-app MediaController, so they grey out / stay syncing.
12. **Capture interruption** — VideoCaptureService/AudioCaptureService share one
    MediaProjection; switching apps (Bitwarden/YouTube) triggers stop/error paths.

## 3. Workstreams (parallel, file ownership to avoid collisions)

- **WS-0 Research (agent: research)** — upstream/GitHub/official docs: mpv v4l2m2m-copy on
  Pi 3B+ jitter/OOM/under-voltage/colour corruption, mpv flags + zram/swap/cgroup priority,
  NewPipeExtractor live + 720p30 selection, Android MediaSession + multi-device sync,
  Google Photos pagination/video filter, Google Drive public folder scraping without OAuth,
  MediaProjection app-switch interruptions. Writes `docs/improvements-2026-12-20/RESEARCH.md`.
  Read-only on code.
- **WS-1 Android (agent: web)** — all `android/` changes: 720p30 default picker, YouTube
  Live resolve/play, Google redirect link resolution, photo delete UI (single + batch with
  confirm), high-res thumbnail + darker blur backdrop + current-media thumb, dropdown
  redesign/rename App Capture -> Casting, remote nav/playback fixes, multi-device state
  subscription (fetch state on connect, apply broadcasts), capture interruption handling,
  ambient error display only for real errors. Builds `assembleDebug lintDebug`.
- **WS-2 Pi backend (agent: pipeline)** — all `pi/receiverd.py` (+ `pi/iptv.py` if needed,
  tests): multi-client WS registry + authoritative state snapshot + sequence numbers,
  consistent media session state (title/thumb/position/duration/speed/capabilities/live),
  remote command execution verification, Google Photos unlimited pagination/photos-only/
  dedupe/retry/resume, Google Drive shared folder ambient source with random 250 policy,
  photo delete endpoints (inside AMBIENT_DIR only), ambient error auto-clear, async/low-
  priority downloads during playback. Deploy with backup + health check.
- **WS-3 Pi playback/stability (LEAD, me)** — P0: power/under-voltage diagnostics,
  mpv memory/OOM (swap/zram, cgroup limits, mpv cache/GPU/CMA, flags), jitter/dropped
  frames measurements, CPU priority for mpv, background-task priority; `pi/castpanel-mpv.service`,
  `pi/boot-tuning.sh`, Pi systemd/boot config; coordinate integration + final QA.
- **WS-4 QA (later)** — real-device/API verification after WS-1/2/3 land.

## 4. Testing / rollback

- Every Pi file change: timestamped `.bak-*` beside original; every local change in git.
- Python: `py -m py_compile pi/receiverd.py`, `py -m unittest discover tests`.
- Android: `gradlew assembleDebug lintDebug`, install on device when owner tests.
- Pi: `python3 -m py_compile`, `systemctl is-active`, `/health`, journal traceback scan,
  `vcgencmd get_throttled`, `free -m`, mpv `stats` via IPC.
- Rollback: restore `.bak-*` and `systemctl restart castpanel-receiver castpanel-mpv`;
  `git checkout -- <file>` locally.

## 5. Open items / questions for owner

- PSU/cable: `0x50005` right now — needs a solid 5 V / 3 A supply + short thick cable;
  software cannot fix under-voltage. Confirm if you can swap PSU/cable.
- Google Drive public folders without OAuth: will use only public "anyone with link"
  folder pages; if a folder needs sign-in we will show a clear message (no credentials
  stored). Confirm OK.
- Photo delete: deletes only copies on the Pi (`~/.local/share/castpanel/ambient`), never
  Google Photos/Drive originals. Confirm OK.
