# CastPanel — Technical Progress Report for Reviewing AIs
Date: 2026-12-15 · Reviewers: two external technical AIs · Status: **one open blocker (below), everything else built and field-proven**

## 1. What is being built
Phone→Pi casting system for a Raspberry Pi 3B+ plugged into a TV ("Living Room Pi", `192.168.1.14`, wlan; eth0 L2 is dead, ignore it).
- **Android app** `castpanel/android/` (package `app.castpanel`), tablet **HA2A041R** only (never the realme `d60e77e0`).
- **Pi receiver** `castpanel/pi/receiverd.py` (single file, Python stdlib, systemd `castpanel-receiver`, WS control `:8787/control`, health `:8787/health`, RTSP `:50002`).
- Spec: `docs/phone-to-pi-casting-2026-12-14/PLAN.md` (do not edit PLAN.md/REPORT.md). Progress log: `castpanel/STATUS-REPORT-2026-12-14.md`.

Lanes:
- **Lane B (audio)**: phone mic/app audio → RTSP RTP → Pi mpv ALSA. ✅ works.
- **Lane C (screen video)**: phone MediaProjection H.264 → RTP/UDP → Pi mpv DRM. ✅ picture live; timing/lag under investigation (see §5 — possibly same root cause as blocker).
- **Lane AF-2 (link cast)**: paste/share a YouTube or direct link on phone → phone resolves direct stream URLs (NewPipeExtractor v0.27.1, JitPack) → Pi plays them with mpv (dumb player, no resolver on Pi). ✅ works end-to-end (owner field-tested), except the §4 blocker.
- **Lane CR (Pi as Chromecast)**: ❌ closed DENIED after spike (self-signed deviceauth always CLOSE ~10s; evidence `castpanel/S-CR0-EVIDENCE-2026-12-14.md`). Do not reopen.

## 2. Hard rules (owner + planner, verbatim substance)
- Do not modify `project\mediartsp` or BitChord. No BitChord code/SF Pro font; BitChord UI is visual reference only.
- Every status in UI must come from a Pi acknowledgement, never a local optimistic flag (WH015 §3). AF-2 ack: Pi replies `playing` only after mpv IPC `time-pos` proves load.
- Pi is a dumb player: no yt-dlp/resolver/encoder/transcode/ffmpeg child during a session. Phone resolver hands direct URLs only.
- Licence: copy only Apache-2.0/MIT projects with NOTICE + "Adapted from" (`castpanel/third_party/NOTICE.md`); NewPipeExtractor is GPL-3.0 (linked, noted). No GPL/AGPL code copied.
- No Step 3 / no MCP server until P0 EXIT green. Stop after P0 EXIT; do not gold-plate.

## 3. What is DONE and field-proven
1. Receiverd video depacketizer + Lane C 720p picture on TV (qcom encoder, token-bucket pacing).
2. Audio: whitelist gating (only whitelisted apps' audio heard, and only on TV), transport pause/play via `AudioManager.dispatchMediaKeyEvent`, E2E pass. Silence >2s while "playing" → stop (WH014).
3. AF-2 link cast: direct mp4 ✓, `youtu.be` resolve-on-phone → Pi plays ✓, works with phone locked ✓, share-intent (ACTION_SEND) ✓, pause/play/stop ✓, separate-audio (`--audio-file`) ✓.
4. Pi fixes deployed 2026-12-15 (this session, needs owner re-test §6):
   - link mpv: `--hwdec=v4l2m2m-copy` for h264 (was software decode, 312% CPU);
   - link mpv: `--ao=alsa --audio-device=alsa/plughw:CARD=vc4hdmi,DEV=0` (was `--ao=auto` → pipewire/pulse with no server → **silent**; Lane B comment in code documents this exact bug);
   - CRC: zombie-idle guard (`start_idle_mpv` no-ops while link active).
5. **Ad-skip implemented + Pi-side E2E pass** (owner request "skip the ads"): phone fetches SponsorBlock segments at resolve time (`sponsor.ajay.app/api/skipSegments`, categories sponsor/selfpromo/interaction/intro/outro/preview/music_offtopic/exclusive_access, `actionType=="skip"` only, best-effort ≤5s, never fails playback) → passes `media.skipSegments=[[s,e],…]` in WS `session.start` → Pi `_link_skip_watcher` polls IPC `time-pos` 2×/s and `seek <end> absolute`. Verified: journal `link skip segment 2.0-6.0 at 2.1`, time-pos jumped past segment. JVM tests added (60→62 tests, all pass; `testDebugUnitTest assembleDebug` green). APK built; **install on tablet pending** (tablet currently shows `unauthorized` in ADB — owner must tap Allow USB debugging).

## 4. THE OPEN BLOCKER: Pi video presentation runs at 0.3–0.6× realtime
Owner symptom (link casting): *"video is super slow as tortoise"*; picture quality itself is *"very very clear"* (1080p). No audio was also reported — fixed in §3.4 (awaiting audible re-test; device string is the Lane-B-proven one and IPC `audio-device` property + selected AAC track verified, but nobody has *heard* TV audio from a link session yet).

### 4.1 Measurements (all on the Pi, mpv IPC `time-pos` sampled 2×/s; "rate" = media-seconds per wall-second)
Local files (no network): `/tmp/spike-www/big1080.mp4` (1920×1080, 30fps, testsrc, no audio, 20s, ~15.6 Mbps), `/tmp/spike-www/t2.mp4` (640×360, 25fps, AAC mono audio present, 180s).
Real stream: Rick Astley itag137 (1080p25 H.264 High, ~3 Mbps) + itag140 AAC via `--audio-file`.

| # | Config | Rate | Notes |
|---|--------|------|-------|
| 1 | link mpv, software decode, Rick 1080p http | 0.36× | before hwdec; CPU 312% |
| 2 | link mpv, `--hwdec=v4l2m2m-copy`, Rick 1080p http + AAC | 0.29× | hwdec-current=v4l2m2m-copy, audio track selected, CPU ~220% |
| 3 | link mpv, hwdec-copy, big1080 http (loopback server) | 0.63× | CPU ~226% |
| 4 | manual mpv `--vo=drm --hwdec=v4l2m2m-copy` big1080 **local file** | 0.54× | |
| 5 | manual `--vo=drm --video-sync=display-vdrop` big1080 local | 0.27× | worse |
| 6 | manual `--vo=drm --hwdec=no` t2 360p local | 0.325× | software trivial at 360p, still slow |
| 7 | manual `--vo=drm --hwdec=v4l2m2m-copy` t2 local | 0.316× | ≈ #6 → decoder exonerated |
| 8 | manual `--vo=drm --ao=null` big1080 / t2 | 0.578× / 0.325× | audio clock exonerated |
| 9 | manual `--vo=null --ao=alsa` t2 (no display) | **0.998×** | decode+demux+audio all realtime |
| 10 | manual `--vo=drm --video-sync=display-resample` big1080 | 0.27× | worse |
| 11 | manual `--vo=drm --hwdec=v4l2m2m` (zero-copy) big1080 | **HANG** | mpv unresponsive to IPC+SIGTERM, needed SIGKILL. Avoid zero-copy on this stack. |
| 12 | decode-only throughput (`--vo=null --ao=null --frames=300` big1080) | hwdec 300f CPU 3.1s user; sw 19.7s user; wall both 12.5s | decode keeps up easily |

Conclusion so far: **the bottleneck is presentation in mpv `vo=drm` on this Pi/TV**, not decode, not network (local file = http), not audio clock. Presented fps: 360p25 → ~8 fps; 1080p30 → ~17 fps.
Log facts: `Assuming 60.000000 FPS for display sync`, `Container reported FPS: 30`, `VO: [drm] 1920x1080 yuv420p`; atomic-commit failure occurs only once at teardown (not per-frame). DRM defaults: `--drm-draw-plane=primary`, `--drm-format=xrgb8888` (i.e. CPU-side conversion to XRGB dumb buffer is the default path — but 360p is equally slow, which conversion cost alone doesn't explain).
EDID modes list shows only `1920x1080` lines (head -6); actual active mode/refresh not yet verified (`modetest`/`drm_info` not run).

### 4.2 Hypotheses (ranked) + next experiments queued
1. **vo=drm flip/vblank pacing pathology on vc4** (flip-event timestamps make mpv double-wait). → Try `--vo=gpu` (auto context; explicit `--gpu-context=drm-egl` was rejected by this build's option parser — check `mpv --version` and available contexts properly). Try `--drm-draw-plane=overlay` (direct plane, maybe NV12 dumb buffer, no XRGB convert). Try `--drm-format=yuyv`.
2. **Display mode is not 60 Hz** (TV may run 1080p50/30; "Assuming 60" is mpv's guess). → Check with `modetest -c` / `cat /sys/class/drm/card0-HDMI-A-1/mode` equivalents; force `--drm-mode=1920x1080@60` variants or match panel rate; retest rate.
3. **Same root cause may explain Lane C "lag"**: Task C model was "displayed rate = emission ÷ assumed-25fps (no timing info in field SPS)". If vo=drm also throttles, both effects stack. After fixing presentation, re-measure Lane C before touching the Pi `framerate=` hint (deliberately withheld).
4. If vo=drm is unfixable here: alternatives = `vo=gpu` (EGL), or X11 vo if a session exists, or gstplayer (GStreamer glimagesink/kmssink — but Pi-dumb-player rule: mpv command change is fine, swapping player is a bigger decision for owner/planner), or Kodi-style MMAL (unavailable).

### 4.3 Repro harness (all in `C:\Users\purpo\AppData\Local\Temp\` on the dev PC)
- `ws_link_test.py` — stdlib WS client for receiverd (token inside). `ws_e2e.py`, `ws_e2e_real.py`, `ws_e2e_series.py` — AF-2 E2E drivers.
- `probe_series.py` / `series2.py` — run **on the Pi**, sample IPC `time-pos` 2×/s, print RATE.
- `range_server.py` — Range-capable static server (run on Pi :8899 serving `/tmp/spike-www`); plain `http.server` breaks mpv seeking.
- **Manual-mpv experiments must stop receiverd first** (idle mpv owns DRM master): `echo cast | sudo -S systemctl stop castpanel-receiver`, run variant under `timeout 16 mpv … &`, sleep 2, `python3 /tmp/series2.py /tmp/manual.sock`, never bare `wait` (hung variant wedged the batch once — recovered by explicit-pid SIGKILL + service start).

## 5. Environment / access cheat-sheet
- Pi: `cast`/`cast` (SSH + `sudo -S` password same), service `castpanel-receiver`, code `/home/cast/castpanel/receiverd.py`, mpv link IPC `/tmp/castpanel-link.sock`, Lane B audio device `alsa/plughw:CARD=vc4hdmi,DEV=0`.
- Dev PC tools: Windows Python `C:\Users\purpo\AppData\Local\Programs\Python\Python313\python.exe` (paramiko, zeroconf, yt-dlp); adb `project\android-sdk\platform-tools\adb.exe`; **Git-Bash traps**: prefix gradle/adb with `MSYS_NO_PATHCONV=1`, unset broken `JAVA_HOME` (`env -u JAVA_HOME ./gradlew.bat …`; real JDK pinned via `org.gradle.java.home` in `castpanel/android/gradle.properties`).
- **Never `pkill -f <pattern>` / `taskkill` with the pattern inside your own command line** — it matches the calling shell/SSH command and kills itself. Kill by explicit pid from `ps`/`ss` listings.
- Tablet ADB currently `unauthorized` (owner action needed: unlock + Allow USB debugging). Phone loopback API `:8790` token is in app DataStore (`phone_api`, hex64; read via `run-as` if needed) — it wedges transiently after reinstall and self-heals on relaunch; not a product bug so far.
- Cross-subnet: tablet `192.168.0.111/24`, Pi `192.168.1.14/24` (NAT). Discovery: Pi mDNS + `announceUnicastTo=["192.168.0.111"]` in Pi `settings.json` (update if tablet IP changes).

## 6. Immediate next steps (in order)
1. Owner: unlock tablet + tap **Allow** (USB debugging) → reinstall APK (`adb -s HA2A041R install -r app-debug.apk`) → re-send any link: verify (a) realtime motion, (b) **audible TV audio**, (c) SponsorBlock skip on `b-lUGSJ9kiE` (segments 31.6–237.8 selfpromo etc.).
2. Continue §4.2 experiments (vo=gpu / overlay plane / yuyv / force mode) until a config presents ≥0.95× at 1080p; apply winning flags to `link_mpv_cmd` (and video/idle players if applicable), redeploy, re-run `ws_e2e_real.py` + series probe.
3. Re-measure Lane C rate after presentation fix; only then decide on Pi `framerate=30/1` hint; re-run screen-off lock test.
4. Update `STATUS-REPORT-2026-12-14.md` + `OWNER-LOG.md`; cleanup Pi `/tmp/spike-www/big1080.mp4` + test servers.

## 7. Questions for the reviewing AIs
1. mpv `vo=drm` presenting at ~⅓–½ rate on Pi3/vc4 with multiple sync modes — known bug/workaround? Is the XRGB primary-plane dumb-buffer path expected to be this slow at 360p too, or is something else (vblank timestamp handling, `drmWaitVBlank` sequence) suspect?
2. Recommended Pi3/mp4-http playback recipe (vo + hwdec combo) that is known realtime on vc4 — `vo=gpu`+EGL? `--hwdec=v4l2m2m-copy` vs MMAL? Any `mpv.conf` flags (`--video-sync`, `--drm-*`, `--framedrop`, `--correct-pts`) you'd try before abandoning vo=drm?
3. Is abandoning mpv for link playback (e.g. GStreamer `playbin` with kmssink/v4l2h264dec) within a "dumb player" constraint, or does that violate the spirit (no new player dependency on a 3B+)?

---
## ADDENDUM (same day): blocker SOLVED — root cause + fix + verification

Additional measurements (rows 13-21, appended to §4.1 method):
| # | Config | Rate | Notes |
|---|--------|------|-------|
| 13 | `--vo=drm --ao=null --video-sync=desync` 360p/1080p | 0.326× / 0.671× | sync exonerated |
| 14 | `--vo=gpu` (auto ctx) 1080p copy | 0.347-0.404× | |
| 15 | `--vo=gpu --video-sync=desync` 360p (zimg auto or =1) | **0.925-0.935×** | audio-sync also 0.925× |
| 16 | `--vo=drm --drm-draw-plane=overlay` | flips EINVAL, ~0× | dead path |
| 17 | `--vo=drm --drm-format=yuyv` | vo init fatal | unsupported |
| 18 | `--vo=drm --zimg-threads=1` | 0.20-0.23× | threading helps drm path |
| 19 | **raw DRM ioctl flip test** (kernel structs, mode confirmed 1920x1080@60, clock 148500) | **361 flip events / 6.02 s ≈ 60/s** | driver/KMS exonerated |
| 20 | thread profile during vo=drm 360p playback | vo thread 94% **inside libzimg** (gdb bt), 3 workers 57-79% spinning, total ~333% CPU, presented 8 fps | conversion-bound |
| 21 | **`--vo=gpu --hwdec=v4l2m2m` (zero-copy drmprime, overlay plane 98) 1080p local** | **0.979×** | vs gpu+copy 0.404× |

**Root cause**: with hwdec-copy (CPU frames) every VO path pays a full CPU YUV→display conversion in mpv's vo thread via libzimg (vo=drm: convert to XRGB8888 dumb buffer; vo=gpu: convert/upload copies). On the Pi 3B+ that conversion — plus mpv's spinning worker pool — caps presentation at 8-20 fps despite realtime decode (decode-only: 300f @1080p hwdec CPU 3.1s total). Zero-copy drmprime (`v4l2m2m` → EGL import → GPU plane) removes the CPU conversion entirely.

**Fix applied** (`receiverd.py`): link player `--vo=gpu --hwdec=v4l2m2m` for h264 (drm+`-copy` fallback chain; nocopy under vo=drm HANGS and is never used there), per-vo load budgets (gpu 8s + 1 retry on early death, drm 4s; EGL needs ~4.5s to first frame), DRM settle sleep after idle kill. Lane C video player: `-copy` → nocopy with copy fallback. Audio pin + SponsorBlock skip as in §3.4/§3.5 (skip re-verified post-change: journal `link skip segment 2.0-6.0 at 2.1`).

**Verification (receiverd WS E2E, real YouTube)**: Rick Astley itag137+140 → `playing` ack, `hwdec-current=v4l2m2m`, **RATE 1.000×** (4s IPC window), CPU 88%, AAC track selected on `alsa/plughw:CARD=vc4hdmi,DEV=0`. big1080 local: 1.000×. Open items for owner field test: (a) audible TV audio, (b) picture sanity — vo/gpu log shows repeated non-fatal `Failed to commit atomic request: EINVAL` on this vc4 stack (rate unaffected; watch for flicker), (c) Lane C lag re-measure (presentation fix may stack with the fps-timing model in STATUS-REPORT; Pi `framerate=` hint still withheld pending emission measurement).

**Infra flag**: `vcgencmd get_throttled=0xd0005` (under-voltage now + throttled now + history), 59.6°C, governor ondemand@1.4GHz idle. Not proven causal for §4 (vo=null realtime under same flags) — PSU is suspect hardware regardless; owner advised proper 5V/2.5A supply.

**Revised question for reviewers**: vo/gpu atomic-commit EINVAL spam on vc4/Pi3 with drmprime overlay plane — known harmless fallback path, or a sign frames sometimes present via a degraded route we should eliminate (e.g. `--drm-draw-plane`/`--gpu-context` tweaks, or mpv `--vo=gpu-next`)?
