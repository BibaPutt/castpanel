# CastPanel 1080p playback + artifacts + ambient photo fixes (2026-12-21)

Owner brief: 1080p30 must play smoothly on Pi 3B+ (720p already smooth), no frame
drops, no weird jitter/audio noise, no streaming dot/pixel artifacts (ref photos:
clean live TV vs cyan/blue dot-covered frame), and ambient photo management must
stop full-page refreshes / resurrecting deleted photos, with manual Resync + Undo.

## Environment (measured on Pi 192.168.1.17, 2026-12-21 ~22:00 IST)
- castpi, Debian 13, kernel 6.18.65, Pi 3B+, 855 MB RAM, 511 MB swap, `gpu_mem=128`,
  `dtoverlay=vc4-kms-v3d,cma-256`, `h264_freq_min=500`, governor `ondemand` 1.4 GHz.
- mpv 0.40.0 + FFmpeg 7.1.2-0+deb13u1 (runtime 7.1.6-0+deb13u1+rpt1), libplacebo 7.349.
- Display: HDMI-A-1 connected, KMS 1920x1080 **50 Hz** (`display-fps: 50`), CMA free
  ~107 MB / 256 MB, mpv RSS ~277 MB idle-ambient, receiverd RSS ~47 MB.
- **Power: `vcgencmd get_throttled` = 0x50005 / 0x50000; dmesg has repeated
  `hwmon hwmon1: Undervoltage detected!` (~every 2-4 min) and 20+ `[drm] Resetting GPU.`**
- receiverd has one unnamed Python thread spinning at ~8-11% CPU in state R.
- Ambient slideshow reloads 1920x1080 `.bg.jpg` every 8 s (mpv log spam + IPC broken
  pipe messages each reload).
- Android working tree already contains an unfinished ambient-delete/resync/undo
  attempt (uncommitted); AMBIENT photos sheet still polls every 10 s and has known
  race/undo bugs (see below).

## Root-cause hypotheses (to verify)
1. GPU resets (`[drm] Resetting GPU.`) + under-voltage: VC4/V3D reset on Pi 3B is a
   known kernel bug (raspberrypi/linux#3221, #5780) triggered by 3D load; reset
   corrupts the rendered framebuffer -> dot/pixel noise, half-screen/diagonal black,
   brief freezes. Under-voltage makes it worse and throttles CPU.
2. 30 fps video on a 50 Hz HDMI mode = non-integer vsync cadence (1.67 vsync/frame)
   -> systematic micro-judder ("weird jitter") even with zero dropped frames.
   mpv `--drm-mode=1920x1080@60` exists; EDID likely exposes 1080p60. 25 fps live TV
   is ideal at 50 Hz, 30 fps YouTube ideal at 60 Hz.
3. `v4l2m2m-copy` at 1080p: decoder NV12 copy + colour-tile conversion + GL scale to
   1920x1080 is heavy on Pi3; research shows copy path is smooth but costly; zero-copy
   `v4l2m2m` needs correct GL interop (drmprime/dmabuf) and historically failed/black
   on this stack. `--gpu-dumb-mode=yes` / `--profile=fast` reduces GPU work.
4. 1080p codec: only H.264 has HW decode on Pi3. VP9/AV1 1080p from YouTube = software
   decode = guaranteed drops. Phone picker must hard-prefer H.264/avc1 at 1080p and
   never pick webm/VP9 when an avc1 stream exists.
5. Ambient photo UI: phone list reload races with 10 s polling and Pi responses,
   pending-delete undo job cancel drops delete, no request generation/tombstone
   persistence, undo re-appends at end, resync doesn't refresh the visible list.
6. receiverd spin thread + ambient JPEG churn waste CPU/power and add load spikes.

## Work items (keep updated)
- [ ] W1 Remote diagnostics: thread map, kmsprint modes, EDID, wifi/net, dmesg reset
      causes, live TV channel repro.
- [ ] W2 Research doc (web + local) for Pi3 1080p mpv options, GPU reset, V4L2 decoder,
      display mode, codec selection.
- [ ] W3 Real-Pi benchmark matrix on 1080p30 H.264 clip: current vs fast/dumb-mode vs
      60Hz vs software decode vs zero-copy (if usable) vs display-resample. Record
      dropped frames, CPU%, RSS, GPU resets, fps. Preserve 720p baseline.
- [ ] W4 Apply winning mpv/service/receiverd changes, with backups + rollback notes.
- [ ] W5 Streaming artifact: capture live TV + long playback logs/frames, test
      decoder/cache/stability changes, confirm resets/artifacts.
- [ ] W6 Android 1080p codec/rung fix (H.264 preference, avc1 check) + tests.
- [ ] W7 Ambient photo UI: incremental updates, stale-response guard, tombstones,
      finalized delete queue, manual Resync, Undo window with position restore.
- [ ] W8 Pi ambient backend: /ambient/photos revision, delete delete/resync confirm,
      verify endpoints on Pi.
- [ ] W9 Build Android (assembleDebug lintDebug) + unit tests; deploy Pi receiverd +
      service changes; verify services/health/journal.
- [ ] W10 Final report with measurements, files, rollback, limitations.

## Rollback
- Pi: timestamped `.bak-*` beside every modified file; `systemctl restart
  castpanel-receiver castpanel-mpv`; restore service unit backup + `daemon-reload`.
- Local: `git checkout -- <file>`; Android rebuild from git.

## 2026-12-21 late — live playback findings (LOCAL PC ONLY, NOT pushed)
Owner rule: Pi was streaming for viewers; no pushes/restarts/tests on Pi until it stops.
- Play/pause root cause: `_execute_remote_command` had `want = action in ("play","resume")`
  for play/pause/resume — inverted. "pause" set mpv pause=False, "play" set pause=True.
  Fixed to `want = action == "pause"` (toggle path unchanged). Android `watchTogglePlay`
  now sends `toggle` (robust to stale watch.status).
- TvRemoteScreen Play/Pause/Stop/Skip posted `/cec` and `_cec_action` only sent CEC
  user-control keys to the TV (ignored while Pi is the source). `_cec_action` now routes
  `CEC_PLAYER_CMDS` to the Pi player when kind is youtube/link/iptv/cast/audio, falls
  back to CEC when idle.
- Mid-stream freeze cause (measured while streaming): `[drm] Resetting GPU.` every
  ~5-20 s during video playback (48 resets / 10 min, 0 during ambient), `get_throttled`
  0x50005 (under-voltage), mpv ~77% CPU, frame-drop-count ~1/s, and mpv terminal status
  spam ~700 journal lines/min. Local mitigations: `--terminal=no` in
  `castpanel-mpv.service`; `castpanel-stats.lua` skips no-op OSD updates and slows
  timers (stats 1 s, watch tick 0.5 s) to cut V3D overlay redraws.
- Still open for a Pi-idle test window: eliminate V3D work in the render path
  (`--vo=drm` software scaling, `--gpu-dumb-mode=yes`, or 720p KMS mode) and check
  whether resets/freezes disappear; physical under-voltage is a PSU issue.

## 2026-12-22 1080p30 optimization (local, then pushed)
- Android picker: H.264/mp4 candidates now beat every VP9/AV1 webm even at a
  lower height (Pi 3B+ only hardware-decodes H.264); auto link start raised
  from 720p to the 1080p30 ceiling. Unit tests added for avc-vs-vp9 and
  1080p30-vs-1080p60. APK rebuilt.
- Pi web resolver (yt-dlp path): chose low-res muxed over 1080p video-only;
  now compares score (H.264, <=30fps, height) and audio-adds only when the
  video-only stream wins. Unit tests added.
- receiverd: unknown/direct codec now gets `hwdec=v4l2m2m-copy` (mpv falls
  back for VP9/AV1) instead of software-decoding direct 1080p H.264.
- receiverd ABR: 1080p no longer steps down just because `get_throttled` is
  permanently non-zero; steps down on sustained VO frame drops (>4/s) or
  decoder drops/rebuffer. Climb no longer requires a clean PSU flag.
- mpv unit: `--profile=fast` (cheap bilinear scaling/dither off),
  `--audio-buffer=0.5`, demuxer limits, `--script=/opt/castpanel/castpanel-stats.lua`
  (actually loads the OSD/watch overlay script), Nice=-5, CPUWeight=800.
- Still unverified on hardware: 30fps on the 50 Hz KMS mode (60 Hz mode switch
  needs a Pi test window; `--drm-mode` is startup-only for vo=gpu/drm) and
  zero-copy overlay presentation remains broken on vc4/KMS.

## 2026-12-22 late — no-buffer start + zero-copy/60 Hz (LOCAL ONLY, not pushed)
- Watch mode "no buffering": removed the opening cache-pause hold entirely.
  `cache-pause-initial=no` always; first-frame stall resumes at 1 s
  (`watchRebufferWait` default 1, was 10/30); sliding readahead window
  `watchCacheSecs` default 30 (was 60), 64 MiB cap kept. Lua overlay no
  longer has a full-screen buffering card; only the corner stall chip remains.
- Zero-copy path (research: mpv issues #5405/#8545, #13055): the old
  "never presents" test lacked full-KMS flags. Service now uses
  `--gpu-context=drm --gpu-hwdec-interop=drmprime-overlay
  --drm-draw-plane=overlay --drm-drmprime-video-plane=primary --hwdec=v4l2m2m
  --gpu-dumb-mode=yes` (H.264 V4L2 m2m -> DRM_PRIME -> HVS primary plane, no
  V3D copy/scale). receiverd sets `hwdec=v4l2m2m` on link, live, and media
  lanes (ambient photo stays `no`).
- Display mode: `--drm-mode=1920x1080@60` so 30 fps is exact 2:1 cadence
  (50 Hz was 1.67). Risk: if the TV EDID lacks 1080p60 (or only has 59.94),
  mpv fails to start; rollback removes `--drm-mode` to use preferred mode.
  Live 25 fps will have 3:2 cadence at 60 Hz (accepted tradeoff).
- Not tested on Pi (owner freeze until "push"); power under-voltage is still
  hardware. Verify after push: mpv starts (no restart loop), picture via
  overlay, `frame-drop-count` flat at 1080p30, no full-screen Buffering card,
  `display-fps: 60`.

## 2026-12-22 live manual failure UX (pushed)
- Manual stream failure used to call `to_idle` and drop `link_active`, so the
  phone lost the source chips and every retry kicked the TV to idle/ambient.
- `_live_fail_soft` now keeps the live session (`link_active=True`,
  `kind=live`, `phase=ERROR`, sources/auto/index preserved), stops only the
  mpv file, and sends `iptv.state=error` with the message + source list.
- Manual watcher death and exhausted `_live_recover` use `_live_fail_soft`
  instead of `to_idle`; source select/next/prev bump `session_gen` (cancels
  old load/watchdog), clear the error, and retry immediately. Auto toggle
  on a failed session restarts fallback from stream 0.
- Android treats error states with a live session as active, shows the error
  message above the Auto switch/source chips so the user can switch out of a
  bad stream without restarting the channel. Watcher token prevents duplicate
  watchdogs after a switch.

## 2026-12-22 video options: stats overlay, captions, audio tracks, English default
- TV debug stats overlay is now OFF by default. `videoStatsOverlay` in
  `settings.json` (Pi) / `video_stats_overlay` SharedPreferences (phone) gates
  `_stats_cmd`; toggle from Settings > Diagnostics ("TV video debug overlay")
  or long-press the Home "CastPanel" wordmark. Phone syncs the value on every
  control connect via `session.command stats`.
- mpv `track-list` is exposed in `watch.status`: `subtitles`, `audio`, `sid`,
  `aid`, `stats` (internal `nowplaying/idle/ambient.ass` excluded; labels use
  language names, e.g. "Hindi", "English"). Remote commands `sid` (incl. off),
  `aid`, and `stats` update mpv live.
- Watch transport bar has Captions and Audio dropdowns (Off + every track the
  stream offers). Captions default off (`sid no`), audio defaults to an English
  track when one exists: `alang=en,eng,english` in the mpv service + link/live
  props, plus `_apply_default_english_audio` after time-pos on link and on
  live commit. YouTube resolver prefers an English separate audio stream.
- Pi tests 39 OK (`tests.remote_cec_test tests.test_iptv`), Android
  `testDebugUnitTest assembleDebug` OK.
