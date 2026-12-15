# CastPanel — Owner Log (instructions, preferences, task list)

Purpose: single place logging everything the owner said + tasks remaining, so
nothing is forgotten across sessions/compactions. Update this file whenever
the owner gives a new instruction. Owner statements verbatim where quoted.

## Owner rules (verbatim, build must obey)

- "Do not modify project\mediartsp or BitChord."
- "Do not copy BitChord code or SF Pro font; UI is a visual reference only."
- "neutral ready dot; rounded-square artwork placeholder; settings scrolls
  above nav insets; keep 3-tab nav, no sheet; fix JDK via
  org.gradle.java.home, no per-command overrides."
- "Keep as-is: 640dp cap, surface-alpha cards, deferred FGS/S3/S5/S6,
  synthetic backdrop."
- "I am unable to pause or play script or anything from the app you made liek
  tyhe buttosn nto workign i need to play music form the notification shade."
  (→ transport must work from notification shade/media buttons; fixed via
  Media3-ignored route → AudioManager.dispatchMediaKeyEvent.)
- "only few apps should work. Like, I can whitelist some app that should only
  work and rest should be neglected... audio of whitelisted thing, if casting,
  should be only played in the TV, not on the phone... for not whitelisted...
  should play on the phone and not on the TV."
- WH014: audio service NEVER `createVirtualDisplay()` (Lane B video only);
  one projection token/session; silence >2s while playing → stop session.
- WH015 §3: "Every status shown in UI must come from a Pi acknowledgement, not
  a local optimistic flag." (LiveGate rule: live = playConfirmed && packetSent.)
- WH017–WH020: "No Step 3, no MCP server... until P0 EXIT is green." +
  "Do not edit PLAN.md/REPORT.md, mediartsp, BitChord, or add SF Pro."
- Licence: copy ONLY Apache-2.0 (CastBridge, RootEncoder, UltraCast, scrcpy)
  + MIT (Sunus, AndroidScreenCaster, vitRemote, openchromecast) with NOTICE +
  "Adapted from"; centuryplay/AriaCast/KDE/jupiter/ScreenStream read-only
  reimplement; NO GPL/AGPL copied.
- "i dont have any video on the tablet they are ghsot vidoe delted video"
  (HA2 VLC thumbnails are ghost/deleted files — a pushed real file works).
- "cotnineu and dont sue the realme xt only work on thtablet and if vlc not
  workign then use yt i opened" (tablet HA2A041R only; realme d60e77e0 OFF
  LIMITS; if VLC fails use opened YouTube/Morphe).
- "try now and ocntineu the plan report and ht all the thigns and steal like
  an artist form the esiticign oepnsource repo dont build ur slef thigns and
  self test and dont stop until u make it full dont stop dotn ask quesitosn
  and contineu slef imprvign and contineue improvment the eprfomace go"
  (full speed; reuse existing OSS patterns, don't reinvent; self-test;
  don't stop until complete; don't ask questions; keep improving performance).
- "remeber not to get stuck on aa single task and isntead try multiple tiems
  using differntm ehtods reserh onlien esiting thigns and if not work move on
  and after doign all thigns then tackle the issue make ur self a md where u
  loog all the intrtrustionc i gave hwo i lek thigns and all and what i told
  and and ur task u goinf left and all those thigns so u dont foregt anything"
  (this file). ⇒ Work style: try multiple methods; research online; if a path
  fails, record evidence and MOVE ON; revisit hard issues after other work.
- "u not goign to stop iin middle rooght na ? and even ifu made all thigns for
  mthe plan and report then u will sttart self improvign thigsn right and also
  increase performace ok continue" ⇒ after PLAN/REPORT scope is done, keep
  going: self-improvement + performance pass, don't idle/stop.

## Planner hard rules (Lane CR / S-CR0, from PLAN §6.5/6.6/11/12, REPORT §5.4/5.5)

- "No Google device certificates, account tokens, or 'download a Chromecast
  cert' tricks. Self-signed cert only. If a sender rejects it, record it and
  move on."
- "Pi is a dumb player: no yt-dlp daemon, no resolver, no encoder, no
  transcode, no ffmpeg child during a session."
- "Phone work runs in a background FGS (dataSync), no Activity, no playback,
  no virtual display."
- "Short commands only; no long sleeps; timebox the spike to 4 hours max."
- Follow planner scope literally; do not edit PLAN.md/REPORT.md.
- Stop at P0 EXIT; no Step 3/MCP. New Lane CR: Pi appears as Chromecast-like
  target ("CastPanel TV") for Google Home/Morphe/ReVanced/Flikora/other apps,
  phone background-only, Pi dumb player. Lane AF share-link fallback.

## Working preferences (observed, keep doing)

- Short commands, quick iterations, self-test after every change.
- Reuse/steal patterns from existing OSS repos (with licence rules above)
  instead of inventing new mechanisms.
- Don't ask questions; decide and continue. Report honestly what passed/failed
  with evidence (logs/screenshots), never fake a pass.
- Tablet HA2A041R (XT2571-1, Android 16) is the test device. NOT the realme.
- Large screenshots: tablet is 2944×1840 landscape; displayed image ×1.472
  maps to device coords. Cast icons: Morphe (1795,137)·(1317,1627 row);
  VLC top-right (2863,140).

## Project state (condensed)

- Android panel: `castpanel\android\` (`app.castpanel`). Pi 3B+ receiver:
  `castpanel\pi\receiverd.py` on 192.168.1.14 (service `castpanel-receiver`,
  health :8787, RTSP :8654). NEVER use/mediartsp or BitChord code.
- Done: receiverd video (H264Depacketizer, SDP sprop, VIDEO FIFO, one video
  mpv), Android build green, JVM tests 50/50, Pi register units V01/V02 pass,
  E03 transport field-PASS (media-key route), E13 whitelist PASS, E14 mute
  exact restore, audio E2E PASS, Lane C live picture on TV (qcom encoder
  fixes, token-bucket pacing 32Mbps, Pi SO_RCVBUF 4MB + seq-gap AU drop,
  MAX_WIDTH=1280, wall-clock PTS restamp), scrcpy patterns adopted
  (max-fps-to-encoder, KEY_PRIORITY=0, REPEAT_PREVIOUS_FRAME_AFTER=100000,
  KEY_LOW_LATENCY=1, 33ms emission gate), mpv `--fps=30` fatal bug fixed +
  writer watchdog, screen-off lock receiver added (field re-verify pending).
- Status report: `castpanel\STATUS-REPORT-2026-12-14.md`.

## S-CR0 spike outcome (2026-12-15 ~02:2x) — detail in S-CR0-EVIDENCE-2026-12-14.md

- Morphe YouTube on HA2: listed ✓, TCP/TLS self-signed ✓, then
  `tp.deviceauth` challenge; sender never sent LAUNCH in 3 variants
  (no reply / empty-sig reply / valid self-signature+cert DER) — CLOSE ~10s
  each time. ⇒ YouTube (Play services Cast SDK) REJECTS self-signed receiver:
  requires Google-signed device cert chain. Per planner: record + move on.
- VLC Android: cast icon appeared with advertiser; sheet wouldn't open via
  adb taps (×3); EOF handshakes correlate with attempts. No LOAD evidence.
- System Cast settings: "CastPanel TV / Chromecast" listed ✓; screen-cast
  dialog reached app-choice; no media session (screen cast ≠ Lane CR).
- Google Home: CastPanel TV absent (cloud graph only shows "Living Room TV"
  offline). Stock YT not retested (same SDK as Morphe). ReVanced YT +
  Flikora: NOT installed on HA2.
- Cross-subnet note: phone 192.168.0.111 vs Pi 192.168.1.14 — mDNS multicast
  doesn't cross; spike used a PC-side zeroconf advertiser (192.168.0.108)
  pointing at the Pi. Hand-rolled mDNS answers were ignored by Play services;
  library zeroconf worked. Real deployment (same LAN) wouldn't need this.
- ⇒ Lane CR YouTube path DEAD under planner rules. No sender showed LOAD, so
  no CR path gets built. Next: Lane AF share-link fallback (planner) +
  Lane C lag/perf pass. VLC LOAD test can be retried later (owner: tackle
  after other things) — needs a working VLC sheet tap (system picker route).

## Tasks remaining (do in this order, don't stall on one)

1. [ ] Lane AF build per PLAN §6.6/REPORT §5.5 (share-link fallback) once
   §6.5/6.6/11/12 re-read literally. Keep U01–U10/I01–I04/E01–E03 green.
2. [ ] Lane C video lag (only if B blocked per plan order): time-pos still
   0.80×wall, Pi cache 0/underrun, emission ~19–24/s. Order: parse SPS VUI
   fps → sender padding to signalled fps → Pi `--demuxer-lavf-o=framerate=`
   test → bitrate 6→3Mbps. Success: time-pos 1.00×/60s + owner confirms.
3. [ ] Screen-off lock field re-verify on HA2.
4. [ ] WH017 leftovers: E02/E05/E06b/E07/E08/E10/E11/E12.
5. [ ] VLC cast LOAD retry (different method: system media-route picker /
   QS cast tile into VLC session) — record honestly either way.
6. [ ] Cleanup after spike: kill Pi spike + PC advertiser, archive logs.
7. [ ] After PLAN/REPORT scope done: self-improvement + performance pass
   (owner standing instruction). Stop only at P0 EXIT decision point.

## Device/network facts

- HA2A041R tablet: XT2571-1, Android 16/SDK36, Morphe
  `app.morphe.android.youtube`, VLC, microG, stock YT, Google Home
  `com.google.android.apps.chromecast.app`, BitChord, castpanel. WLAN
  192.168.0.111/24 (SSID Bimbhnet_5G). Screenshots 2944×1840.
- d60e77e0 realme RMX1921: DO NOT USE (owner).
- Pi 192.168.1.14 (wlan0; eth0 L2 dead — do not test/rewire). SSH cast/cast.
  PC Wi-Fi 192.168.0.108 (same subnet as tablet — used as mDNS advertiser).
- Python (Windows): `C:/Users/purpo/AppData/Local/Programs/Python/Python313/python.exe`
  (paramiko; zeroconf 0.154.1 present). ADB:
  `C:/Users/purpo/Documents/Anubis/project/android-sdk/platform-tools/adb.exe`.

## 2026-12-15 owner field reports (link casting, verbatim)
- "it didnt skip the ad it should skip na" → SponsorBlock skip implemented (phone fetches segments, Pi seeks past them).
- "and no audio in the link i can here from tv ? and teh video is super asss slow as tortise fuck" → audio device pinned to HDMI ALSA (was outputting nowhere); slow-motion root-caused to mpv CPU image conversion, fixed via GPU zero-copy path (measured 1.000× realtime, Rick Astley 1080p E2E).
- "but very very vyer clear" → 1080p picture quality confirmed excellent by owner.
- "reprot me the progreess to give teo techincal ai and continue" → report written: `castpanel/PROGRESS-FOR-REVIEW-2026-12-15.md` (blocker since SOLVED therein), work continued same session.
- Note: `vcgencmd get_throttled=0xd0005` on Pi = under-voltage/throttling flags — owner advised to use a proper Pi PSU (5V 2.5A+, short thick cable).

## 2026-12-15 WH021 (TV transitions, one long-lived mpv)
- Owner requirement restated: TV never shows console/cursor/login/second mpv; ONE mpv per boot; switches only via IPC loadfile/audio-add/show-text; no lag/pixelation tricks (never drop P-frames, never lower bitrate mid-session, never frame-skip-to-catch-up).
- Pi went OFFLINE mid-WH021 (no route/ARP at 192.168.1.14, subnet scan clean) after ~1h of retries — NOT reachable remotely; needs physical power-cycle. All Pi-side deploy/measure steps are scripted and ready (Temp\wh021_deploy1.py, wh021_verify2.py, wh021_task4.py); nothing Pi-side was silently skipped.
- Locally completed meanwhile: single-mpv receiverd refactor + TS muxer (validated off-Pi: ffprobe/ffmpeg decode clean, A/V offset 0.000 s, wrap-safe), synthetic RTSP sender + local RTSP integration (180/180 AUs, 0 loss loopback), Android encoder contract fixes (drop-gate + 400ms drop removed, OPERATING_RATE + VBR, common wall-clock RTP epoch), APK rebuilt/installed on HA2A041R.
- `vcgencmd get_throttled` was 0xd0005 before the Pi dropped offline — per WH021 Task 6, runs during throttling are environment-blocked, never passed, until it reads 0x0.

## 2026-12-15 WH021 completion + WH022 (same day, later)
- Pi back after owner power-cycle; now dual-homed same subnet as PC+tablet: eth0 192.168.0.109 (wired), wlan0 192.168.0.107. Old 192.168.1.14 gone.
- WH021 deployed + rebooted (console tty3/loglevel=0, getty@tty1 disabled, single-mpv unit). Owner-reported "terminal flash" at cast start root-caused: mpv 0.40 rejects IPC loadfile options dict -> idle/live never loaded -> console plane showed. Fixed (no dict, set_property instead, honest IPC replies). Classic pairing screen RESTORED exactly (gradient card + ASS big code) per owner ("the pairing one was perfect") — WH021 OSD pairing removed.
- Verify: single mpv PID stable idle->playing->audio->idle; T06 kill-9 -> systemd restart -> classic idle re-applied. Post-reboot clean boot to pairing card.
- WH022 step 1 done: 10-min runs both links 0 loss/0 drops/1.000x (loopback 1.0014x, wlan 1.0008x, 6.2 Mbit/s) — b
ut ENVIRONMENT-BLOCKED: throttled worsened 0x50005->0xd0005 under load. PSU still insufficient; proper 5V/2.5A + thick short cable still needed before any "pass".
- WH022 applied: Pi drop-until-IDR + WS request_idr (1/s) -> phone sync frame; DSCP CS5/CS6 on phone RTP; rmem_max=8388608 persisted; media sockets bound to LAN IP; 1s [stats] counters (vIdr, pushMs). Kept 1s GOP (contract) over Luch infinite GOP - flagged. Encoder ladder/burst pacing deferred (no failure/loss evidence). Step-5 fast-path experiment NOT run (gate not met: path not the bottleneck).
- Owner repos from paste (omxiv/raspicast/youtubeExtractor/OMXPlayer): already dead per REPORT 5.3b; nothing vendored.
- Pending owner: PSU fix; 10-min tablet cast (true phone AU/s vs SPS, A/V offset, watch for "IDR requested by Pi" in logcat if loss); optional T01 boot film.
