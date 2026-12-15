# CastPanel — Status Report (2026-12-14, night)

For: planner bot. Project root: `C:\Users\purpo\Documents\Anubis\project\castpanel`
Plan (do not edit): `project\docs\phone-to-pi-casting-2026-12-14\PLAN.md` (WH018/WH019/WH020 waves; stop at P0 EXIT gate, no Step 3/MCP).

## Goal
Android phone (`app.castpanel`) casts to Raspberry Pi 3B+ TV receiver:
- Audio lane: whitelisted apps only; whitelisted audio plays on TV (phone muted), non-whitelisted stays on phone only.
- Video lane (Lane C, primary): screen capture → H.264 → RTSP/RTP → Pi → mpv on TV.
- Notification-shade transport controls (play/pause/next) that actually work on other apps.

## Devices / infra
- Phone: motorola one fusion+, Android 11 (SDK 30), serial ZF6226X65K, wlan 192.168.0.101. BitChord `com.music.bitchord` uid 10000.
- Tablet: HA2A041R (Android 16) — currently disconnected.
- Pi: `cast@192.168.1.14` (wlan0), service `castpanel-receiver`, mpv 0.40. **Pi eth0 is L2-dead** (carrier 1, 100% packet loss to gw/phone, ARP FAILED) — hardware/switch issue, owner to reseat cable/switch port. All traffic currently via wlan; phone prefs host temporarily patched 192.168.0.109→192.168.1.14 (test-only, run-as sed).
- Builds: JDK 21 pinned via `org.gradle.java.home` (no per-command overrides).

## Hard rules (user-pinned)
- Do not modify `project\mediartsp` or BitChord. Do not copy BitChord code or SF Pro font (UI visual reference only).
- 3-tab nav, no sheet; 640dp cap; surface-alpha cards; neutral ready dot; rounded-square artwork placeholder; settings scrolls above nav insets.
- Audio service must NEVER `createVirtualDisplay()` (that is Lane B/video only). One projection token per session.
- Every status shown in UI must come from a Pi ack, not a local optimistic flag (WH015 §3 honesty).
- Licences: copy only Apache-2.0/MIT code with NOTICE + "Adapted from" headers (`third_party/NOTICE.md`); read-only reimplementation for GPL-ish refs. No GPL/AGPL copied.

## DONE — Android app (`android/`, package app.castpanel)
- Full app built (installs + runs on moto): pairing, cast start/stop, audio lane with rate negotiation (native first, retry 48000; actual `record.sampleRate` drives encoder/SDP), video Lane C encoder.
- **Transport controls FIXED (owner's original complaint "buttons not working")**: BitChord Media3 session silently ignores direct `transportControls` and `dispatchMediaButtonEvent`, but flips on system media keys. `TransportRemote.apply` now: Path 1 `AudioManager.dispatchMediaKeyEvent` down/up → verify ≤3s by re-reading play state; Path 2 direct controls → verify ≤3s; next/prev verified by title/position change; honest "This app did not accept the command" on failure. Field-verified: pause/play/next/toggle all flip real playback. Notification-shade MediaStyle actions present (verified via dumpsys; shade tap itself not shell-injectable).
- **Per-app whitelist DONE**: SharedPreferences `castpanel_settings`; absent key ⇒ BitChord-only default; stored empty ⇒ refuse to cast. Whitelist app detected playing (via MediaSession listener UID map + `<queries>` manifest fix for Android 11 visibility) → cast audio to TV + phone STREAM_MUSIC muted (exact-index save/restore incl. crash path); non-whitelisted → phone keeps playing, TV silent/blocked (BlockedDetector). Field PASS both sides (BitChord-only RMS ≈7000 at Pi; Chrome-only whitelist with BitChord playing → peak 0, cast stopped cleanly). Honest limit (Android platform): cannot mute a single app, only STREAM_MUSIC-wide toggle.
- **Video encoder unblocked on qcom**: picker tries all AVC encoders hardware-first; fixes were `MediaCodec.CONFIGURE_FLAG_ENCODE`, `LEVEL_41=4096` (bit flag, not 41), aligned dims, configure→createInputSurface→start order. Effective spec drives VirtualDisplay size; encoder follows rotation via 30-AU poll + restart (RTSP session kept); landscape cap MAX_WIDTH=1280.
- **Sender pacing**: token bucket 32 Mbps / 64KB burst, credit reset to 0 after sleep (deficit bug had collapsed rate to ~0 → Pi RTP timeout). Wall-clock PTS re-stamp (`sendPtsUs = firstPtsUs + (wallUs - firstWallUs)`) + `KEY_LOW_LATENCY=1`.
- **Scrcpy research adopted 2026-12-14** (Genymobile scrcpy `SurfaceEncoder`, Apache-2.0, NOTICE updated): `max-fps-to-encoder = fps`, `KEY_PRIORITY=0`, `KEY_REPEAT_PREVIOUS_FRAME_AFTER=100ms`, plus sender emission-rate gate (drop non-IDR AU if <33ms since last send) because encoders emit per-vsync ~60/s while Pi demuxer presents at SPS fps → surplus queued → lag.
- Screen-off lock receiver added (`ACTION_SCREEN_OFF` ends video cast with honest error; projection onStop does NOT fire on lock on Android 11 — cast previously streamed black through lock). **Field re-verify still pending.**
- Manifest `<queries>` (MAIN/LAUNCHER + bitchord) — Android 11 visibility had broken whitelist UID lookup.

## DONE — Pi receiver (`pi/receiverd.py`, deployed to 192.168.1.14, backups .bak-wh017…bak-wh020d)
- Audio: RTSP/RTP → ADTS AAC → FIFO → mpv (alsa vc4hdmi). Field PASS (requested=actual 48000 Hz).
- Video: `H264Depacketizer` (single/FU-A/STAP-A → Annex-B on marker; mid-AU RTP seq gap taints/drops whole AU, `dropped_au` counter), SDP with sprop + in-band SPS/PPS before IDR, one video mpv owns TV during session (idle mpv stopped/restored), per-track SETUP/PLAY, health exposes `videoFrames/videoActive/media`.
- Recv path fixed: `SO_RCVBUF` 4MB on video UDP + decoupled writer thread (`queue.Queue(maxsize=1024)`) — before: `RcvbufErrors` +333/s, ~45% AU completion, macroblock smear; after: RcvbufErrors delta 0 over 10s.
- Honesty: on RTP-timeout session end, receiver closes RTSP TCP so phone keepalive fails → reconnect/re-PLAY instead of false LIVE forever. Near-black V09 guard made LOG-ONLY (false-fired on static/dark UI).
- **mpv crash bug found+fixed 2026-12-14**: adding `--fps=30` to mpv argv made mpv exit fatally at startup ("option not found" on mpv 0.40 Debian) → zombie process, session counters alive, TV black. Option removed; writer-thread **watchdog added** (polls video mpv, respawns if dead mid-session). Also fixed a `//` comment typo that briefly broke receiverd compile (caught, redeployed).
- Paths deviation to note: runtime files use `/tmp/castpanel-*` (WH020 specified `/run/castpanel/`). `primary_ip()` prefers wlan0; `announceUnicastTo` optional in settings.json.

## Tests / evidence
- JVM unit tests 50/50 PASS (8 existing suites + H264PacketizerTest, VideoEncoderSpecTest, WhitelistResolverTest, BlockedDetectorTest, TransportPolicyTest).
- Pi register units PASS (I02/U01/U07/U09/U10/V01 SDP/V02 depacketizer) run in /tmp/cp sandbox on Pi. I02 excludes VideoCaptureService.kt (only legal createVirtualDisplay user).
- Field E2E PASS: audio cast (peak 21929), mute exact restore (speaker 4→0→4), transport flips, whitelist both directions, video live picture on TV (screenshots `pi-video-shot*.png` in Temp, mpv IPC screenshot-to-file).
- Live at report time: phone `video.casting=true live=true packetsSent=5196 droppedFrames=164(counter) 1280x624`; Pi health `state=casting videoFrames=5186 videoActive=true media=v`.

## OPEN ISSUE #1 — video lag/jitter (main current problem)
Owner: "clear but lagging behind too much, few jitters/frame drops."
Measured (Pi mpv IPC, 2026-12-14):
- time-pos rate = **0.80× wall clock** (lag grows ~0.19s per second) — persists after all fixes below.
- Pi demuxer cache = 0 bytes / underrun=true → **Pi holds no backlog; delay is upstream (phone encoder) + fps mismatch**, raw input ≈208–560 KB/s.
- Phone emission ≈19–24 AU/s (packetsSent deltas); implied demuxer assumed fps ≈ emission/0.80 ≈ 24–30. Leading hypothesis: SPS VUI signals ~24fps (source rate) while emission differs; plus qcom encoder VBV constant delay (seconds at 6 Mbps).
- Tried already: wall-clock PTS restamp, LOW_LATENCY, scrcpy max-fps cap + priority + repeat-frame-after, 33ms emission gate, dup-frame skip REMOVED (no rate change — qcom does not emit repeat AUs with continuous input), sender token-bucket pacing, Pi seq-gap AU drop, 1280 cap.
- Next experiments (ordered): (1) parse SPS VUI timing from csd to confirm signalled fps; (2) sender-side padding — resend last AU to lock emission exactly to SPS fps; (3) Pi `--demuxer-lavf-o=framerate=<measured>` override test; (4) lower spec bitrate 6M→3M to shrink VBV delay. Success metric: time-pos rate 1.00× over 60s + owner-subjective lag.

## OPEN ISSUE #2 — pending verifications
- Screen-off lock receiver field test (lock phone mid/video cast → session ends, idle restored).
- WH017 leftovers: E02 phone 600s lock soak, E04/E05 reboot/E06b appops/E07/E08/E10/E11 reruns, E12 2h soak relaunch, WH019 T9 tone_check via fifo tap.

## NEW USER REQUIREMENT (added 2026-12-14, not yet built)
Owner wants the Pi to **appear like a Chromecast device** so casting can start from Google Home, **Morph**, **ReVanced YouTube**, and other apps — with playback happening without the phone actively playing/foreground (phone free/background).
Feasibility (honest):
- Discovery: Pi can advertise `_googlecast._tcp` mDNS (name/TXT) so it may list in Google Home/cast menus — cheap to test.
- Full Google Cast receiver is hard: Cast V2 needs TLS certs Google's CA accepts; official apps/YouTube often reject DIY receivers. Cannot promise YouTube/ReVanced playback until live-tested.
- Direct-link apps (Morph-type players/IPTV): app sends http/m3u8 URL → Pi mpv plays URL directly. Feasible and phone-free. Works.
- DLNA renderer on Pi: appears in many Android player apps' cast menus, same direct-URL model. Feasible.
- ReVanced YouTube: uses Google Cast SDK (MicroG); needs Cast media protocol on Pi + resolving videoId→stream URL on Pi (e.g. yt-dlp) — fragile, may break.
Proposed phases: (1) discovery-only mDNS test from Pi, check lists in Google Home/ReVanced/Morph; (2) DLNA + minimal Cast-protocol receiver playing direct URLs on Pi; (3) per-app live tests (Morph, ReVanced) and honest capability report. Existing CastPanel app path (screen mirror + audio whitelist) stays as fallback; this is additive.

## Blocked
- Pi eth0 L2 DEAD (see Devices) — E20 Ethernet criterion blocked until owner reseats cable/switch port.
- Tablet disconnected — E06a cast-chip path unavailable (use appops E06b).

## Suggested next steps for planner
1. Decide priority: finish lag fix (Open Issue #1) vs start Chromecast-appearance phases above.
2. If Chromecast path: approve phase-1 discovery test; confirm exact target apps (Morph variant? ReVanced YouTube only, or also official YouTube/Google Home?).
3. Owner actions: reseat Pi ethernet cable/switch port; reconnect tablet; screen-off lock field test assist.

---

## ADDENDUM 2026-12-15 03:10 — Lane CR closed, Lane AF-2 built + field-PASS, Task C mechanism found

### Lane CR (Chromecast-appearance): CLOSED per planner rule
- Proper-format deviceauth retest (ground-truth AuthResponse, sig over `nonce||CERT_DER`) also DENIED: Morphe/microG sender CONNECT+GET_STATUS then CLOSE ~10s, never LAUNCH. Self-signed chain is rejected by design. Evidence: `S-CR0-EVIDENCE-2026-12-14.md` addendum. Spike killed/cleaned; no CR-2/CR-3 build (no sender ever demonstrated LOAD).

### Lane AF-2 (share-link / paste-link casting): BUILT + FIELD-PASS on HA2A041R + Pi
- Pi `receiverd.py`: `session.start/stop/command` WS lane; dumb mpv link player (`--audio-file=` for separate audio, gpu→drm vo, 1.5s alive-poll before ack, watcher restores idle, RTSP PLAY pre-empts link, `end_cast_session` stops link); health `linkActive/linkTitle`. Bug found+fixed E2E: `MPV_BIN` undefined → literal `"mpv"`.
- Android `adfree/` package: NewPipeExtractor **v0.27.1 pinned via JitPack** (GPL-3.0; NOTICE updated; app GPL-3.0 per PLAN). `OkHttpDownloader`, `AdFreeResolver` (20s timeout, live/age/DRM → honest Failed, no retry loop), pure `LinkStreamPicker` (muxed MP4 ≤1080p > H.264 video-only + AAC audio > HLS > DASH). `WsProtocol.sessionStartLink` (PLAN §7.3 shape), `ControlClient.onSessionState`, `CastPanelState.castLink/stopLink` (8s Pi-ack gate, §3 honesty), HomeScreen Link lane (paste field + Send/Stop pills + ReceiverChip Playing-link state), loopback API `POST /link` + `/status.link`, manifest `ACTION_SEND text/plain` + `singleTop`, MainActivity/CastPanelApp share wiring.
- JVM tests **60/60** (50 prior + 10 new: picker×6, extractUrl/isYouTubeLink/parseHeight, WsProtocol link×2). Build green, APK installed on HA2A041R only.
- Field E2E PASS: (A) direct mp4 link → Pi ack `playing`, EOF → idle restored; (B) `youtu.be/dQw4w9WgXcQ` resolved on-phone → Pi ack playing with real title, sustained 30s+; (C) phone POWER-lock during (B): Pi `linkActive=true` continued (Pi-side playback); (D) share-intent path proven headless (`share link received` in /logs). Visual check of paste-field/share-prefill UI still pending (see Blocked).
- Infra fix during E2E: phone pairing had been forgotten (empty prefs) and Pi `announceUnicastTo` pointed at stale 192.168.0.101 → updated to HA2's 192.168.0.111 in Pi `settings.json` + service restarted. Re-pair used a temporary PC-side mDNS advertiser (`Temp\castpanel_adv.py`, _castpanel._tcp → Pi) + API `/pair`; advertiser killed after pairing. NOTE: cross-subnet discovery still depends on that unicast list matching the phone's DHCP lease.

### OPEN ISSUE #1 (video lag) — mechanism PROVEN headless, fix partially applied
- Field SPS parsed (`/tmp/t.h264` from Pi): profile 244, level 31(?), **VUI present but NO timing info** → lavf assumes **25 fps** for raw H.264.
- Headless Pi experiment (throttled fifo feed, mpv IPC time-pos): at 10 fps feed, prod opts → rate 0.400 (=10/25 ✓); with `--demuxer-lavf-o=framerate=20/1` → 0.500 (=10/20 ✓). Model confirmed: **displayed rate = emission_fps / assumed_fps**; field 0.80× ⇒ emission ~20/s vs assumed 25.
- Applied (android, needs field verify): `KEY_REPEAT_PREVIOUS_FRAME_AFTER` 100ms → one frame interval (33ms @30fps) in `VideoCaptureService.formatFor` so encoder pads emission to steady 30/s on slow surfaces. APK rebuilt+installed.
- NOT yet applied: Pi `framerate=30/1` hint — only safe after field-verifying steady ≥29/s emission (hint 30 at 20/s emission would worsen lag to 0.67×). Next field session: measure `packetsSent` rate 10s post-fix; if steady, add Pi hint + re-measure time-pos (target 1.00×/60s); if emission still ~20, set Pi hint to measured emission (realtime, choppier) and/or try bitrate 6M→3M.

### Blocked (new)
- **HA2A041R is pattern-locked** (locked during AF-2 lock test; pattern unknown to agent). Visual UI checks (paste field, share prefill, Stop-link pill) + Lane C field verify + screen-off receiver test all wait for owner to unlock the tablet once. API/headless paths above were verified without unlock.

### AF-2 protocol hardening (2026-12-15, post-field)
- Headless WS protocol test (stdlib client against receiverd) caught a dishonest ack: `session.start` for a 404 URL returned `playing` (mpv process alive but no stream loaded; range-less python http.server also kills mpv external-audio demuxing — test-infra artifact, googlevideo supports Range).
- Fix in `start_link_player`: ack `playing` only after mpv IPC `time-pos` reports a loaded stream (4s poll, per-vo), else `error link_unplayable` + idle restored.
- Re-test ALL PASS: separate-audio start → playing (IPC-verified), pause → paused, play → playing, stop → idle, bad URL → error link_unplayable. Deployed to Pi; health idle/linkActive=false after cleanup (range test server + probe scripts removed from Pi).

### AF-2 link defects FIXED (2026-12-15, owner field reports: tortoise-slow video, no TV audio, ads not skipped)
Owner quotes: "it didnt skip the ad it should skip na" / "and no audio in the link i can here from tv ? and teh video is super asss slow as tortise fuck" / "but very very vyer clear" (1080p picture itself is excellent).
- **Root cause (presentation, not decode/network/audio clock)**: full experiment matrix in `PROGRESS-FOR-REVIEW-2026-12-15.md`. Raw DRM page-flips stream at 60/s (kernel ioctl test, mode is genuinely 1920x1080@60) — driver exonerated. mpv `vo` thread burns ~1 core inside **libzimg** doing CPU YUV→XRGB conversion (+3 worker threads spinning), presenting 8 fps @360p / 17-20 fps @1080p. Decode-only throughput was always realtime (`--vo=null --ao=alsa` = 0.998×).
- **Fix (link + Lane C players)**: `--vo=gpu --hwdec=v4l2m2m` (zero-copy drmprime, no CPU conversion). vo=drm+nocopy HANGS mpv (SIGKILL needed) → nocopy is gpu-only; drm/copy kept as fallback. Verified end-to-end on Pi: Rick Astley 1080p25 + separate AAC via WS → **RATE 1.000×** (was 0.29×), CPU 88% (was 219-312%), `hwdec-current=v4l2m2m`, audio track selected on pinned ALSA HDMI device. big1080 local also 1.000×.
- **No audio fix**: link mpv pinned `--ao=alsa --audio-device=alsa/plughw:CARD=vc4hdmi,DEV=0` (same WH016 A2 bug as Lane B: `--ao=auto` → pipewire/pulse, no server → silence). Audible confirmation pending owner re-test.
- **Ad skip**: phone fetches SponsorBlock segments at resolve (best-effort, never fails playback) → `media.skipSegments` → Pi `_link_skip_watcher` seeks past (journal-verified `link skip segment 2.0-6.0 at 2.1`). Categories: sponsor/selfpromo/interaction/intro/outro/preview/music_offtopic/exclusive_access, actionType=skip only.
- **Startup honesty**: gpu/EGL needs ~4.5s to first frame → per-vo load budgets (gpu 8s + one retry on early death, drm 4s), DRM settle sleep; phone link-ack timeout 8s→12s (ack still Pi-gated on IPC time-pos).
- **Lane C**: player switched v4l2m2m-copy → v4l2m2m zero-copy (gpu-only; copy fallback if died-at-startup). Presentation was likely a second stacked cause of Lane C lag on top of the fps-timing model above; field re-measure still pending (Pi `framerate=` hint decision unchanged: measure emission first).
- **PSU warning flag**: `vcgencmd get_throttled` = `0xd0005` (under-voltage NOW + throttle NOW + history bits) during tests; temp 59.6°C. Not proven as the presentation cause (vo=null ran realtime under same flags), but owner should use a proper 5V/2.5A+ supply — risk to long-session stability.
- APK rebuilt (ack timeout) + installed on HA2A041R. **Owner re-test pending**: re-send comedy link → expect realtime motion, TV audio, ad segments skipped; also confirms gpu/EGL picture (log shows repeated non-fatal atomic-commit EINVAL from vo/gpu on this vc4 stack — watch for flicker/black).
- Test artifacts cleaned (range server killed, big1080.mp4 removed; t2/t.mp4 kept in Pi /tmp/spike-www).

### WH021 — one long-lived mpv + TV transitions (2026-12-15, IN PROGRESS — Pi offline)
Full report: `castpanel/WH021-REPORT-2026-12-15.md`. Summary:
- **Pi OFFLINE** (192.168.1.14 unanswered, subnet scan clean; needs owner power-cycle). Deploy/reboot/measurement scripts written and ready; no Pi-side result claimed.
- **Done locally**: `receiverd.py` rewritten to WH021 architecture (single mpv via new `castpanel-mpv.service` Restart=always unit; IPC transitions boot/connecting/live/audio/stop; `/run/castpanel/{mpv.sock,live.ts,live.aac}`; TS muxer PAT/PMT/PES 90kHz PCR≤100ms; pairing code via show-text; gen-guarded FIFO writers, no respawn-on-write-failure; Task-4 loss counters in depacketizers + /health). Off-Pi validation: TS decode-clean with A/V start offset 0.000 s incl. 90k-wrap epoch; local RTSP integration 180/180 AUs, 0 loss.
- **Android (Task 5.4 contract; ordering deviationforced by Pi outage, spec-compliance fixes only)**: removed manual "<33ms non-IDR" emission gate + 400ms lag-drop (§6.2.12/§9: never drop P-frames; >500ms encoder lag now requests sync frame and still sends all AUs); added KEY_OPERATING_RATE + KEY_BITRATE_MODE VBR; video+audio RTP stamps unified on elapsedRealtime epoch (§6.2.14 one clock). Build+JVM tests green; APK installed HA2A041R.
- **Pending (Pi return)**: Task 1 deploy+reboot+T01 film (owner), T02 PID-stable transitions + screenshots, T03 pairing OSD, T04 connecting<300ms, T05 seek/volume/stop, T06 kill-9 recovery; Task 4 runs (a) loopback + (b) PC→Pi-wlan (phone-encoder AU/s needs owner cast session); Task 5.1 AF buffer measure on Pi.
- **Power**: last reading 0xd0005 → all validation runs environment-blocked until 0x0 (WH021 Task 6).

### WH021 COMPLETE + WH022 step 1-4 applied (2026-12-15 later)
Full detail: `castpanel/WH021-REPORT-2026-12-15.md` (completion addendum + WH022 section).
- Pi back, dual-homed same subnet (eth0 .109 wired / wlan0 .107). WH021 deployed+rebooted; **classic pairing screen restored verbatim** (owner call); terminal-flash root cause fixed (mpv IPC loadfile options dict rejected by mpv 0.40 - idle/live silently never loaded; now dict-free + honest replies; cmdline loglevel=0). T02 PID-stable, T06 kill-9 recovery, clean boot.
- WH022 measurements: loopback (a) + PC->wlan0 (b), 600 s @ 6.2 Mbit/s: loss 0.000%, drops 0/10 min, time-pos 1.0014x/1.0008x - **environment-blocked** (`get_throttled` 0x50005->0xd0005; PSU owner action). Step-5 fast-path experiment gate not met.
- Applied: drop-until-IDR + WS `request_idr`->phone sync-frame; DSCP CS5/CS6; rmem_max persisted; LAN-iface socket bind; 1 s `[stats]` counters. Deferred with reasons: infinite GOP (kept contract 1 s), encoder ladder, burst-16 pacing, 5 ms AAC (infeasible). Phone glass-to-glass numbers still need owner's 10-min tablet cast.
