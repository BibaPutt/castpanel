# TASK — ANDROID worker

You are the ANDROID worker on CastPanel (`C:\Users\purpo\Documents\Anubis\project\castpanel`).
First read `docs/improvements-2026-12-20/PLAN.md` and `README.md`.
You own ONLY files under `android/` (do NOT edit `pi/`, `tests/`, or `docs/` except your
result files). Keep existing features working; no new heavy dependencies unless strictly needed.

Implement:
1. YouTube default quality: in `android/app/src/main/java/app/castpanel/adfree/ResolveModels.kt`,
   `AdFreeResolver.kt`, `LinkStreamPickerTest.kt` prefer 720p30 by default: <=720p
   H.264/AAC (muxed or separate), fps <=30, prefer 720p30 over 720p60/1080p, fall back to
   lower resolution when 720p missing, avoid unnecessarily high bitrate. Update unit tests.
2. YouTube Live: `AdFreeResolver.kt:73` and `ResolveModels.kt:125` reject live ("live streams
   are not supported yet"). Support live: detect StreamInfo.isLive / stream type, select
   available live formats (HLS preferred for mpv, else DASH/progressive), return a
   ResolveResult marked live with duration 0/unknown, pass through existing cast/watch flow.
   Check what fields the Pi expects over WS; keep backwards compatibility (add `live:true`
   if needed; document wire contract in `docs/improvements-2026-12-20/ANDROID-CONTRACT.md`).
   Clear error if no playable live format.
3. Shared Google redirect links: resolve Google redirect/share links (google.com/url?q=...,
   share.google/..., etc.) safely to final destination (follow redirects with timeout,
   validate host); if YouTube or another supported source pass resolved URL into existing
   pipeline; unsupported destination -> clear error. Do not treat every Google link as YouTube.
4. Photo deletion UI in `AmbientPhotosScreen.kt` (+ `AmbientClient.kt`): individual photo
   details page gets visible Delete button with confirmation dialog (Cancel/Delete);
   multi-select mode with checkboxes, visible selection count, batch Delete with confirmation
   showing count, success/failure feedback, gallery refresh after delete. Call Pi endpoint
   `POST /ambient/photo/delete` with JSON `{"link":..., "ids":[...]}` (backend worker is
   implementing it; show server error cleanly if missing). Never delete local Android files
   outside app storage.
5. Thumbnail quality: upper preview and blurred background use a high-resolution source
   (e.g. YouTube maxresdefault/hqdefault fallback chain or Pi-provided thumb URL) and a
   darker, smoother blur without upscaling low-res art. Show currently playing media's
   thumbnail; update on media change; clear previous thumb immediately; fallback if missing.
   Check `ArtworkBackdrop.kt`, `HomeScreen.kt`, `CastPanelState.kt`.
6. Casting dropdown redesign: clearer labels/grouping/plain language; rename "App Capture"
   to "Casting" where appropriate (Link casting, Audio casting, Screen/app casting,
   Audio+Video capture). Keep all lanes functional. Check `HomeScreen.kt`, `ReceiverSheet.kt`, strings.
7. Android remote navigation/playback: verify every remote button maps to correct Pi command
   (`ControlClient.kt`, `WsProtocol.kt`, `TvRemoteScreen.kt`, `HomeScreen.kt`); fix gaps
   (navigation keys, play/pause/seek). Multi-device sync: on WS connect request/fetch current
   authoritative state (e.g. WS `{"type":"state.get"}` or `GET /state`) and apply
   `state.snapshot`/broadcast updates so a second phone immediately shows current media and
   controls; don't stay on "Syncing with TV…" when idle/unsupported.
8. Capture interruption: handle MediaProjection/audio-capture denial gracefully in
   `VideoCaptureService.kt`/`AudioCaptureService.kt`/`BlockedDetector.kt` (clear message
   when an app blocks capture/DRM, no crash/stale live state).
9. Ambient idle error indicator: in `AmbientPhotosScreen.kt`/`CastPanelState.kt` only show
   errors that are real/current; clear on successful refresh/state update.

Verify: run `android\gradlew.bat assembleDebug lintDebug` (JDK 17+, local.properties exists).
Fix compile/lint errors. Write `docs/improvements-2026-12-20/ANDROID-RESULT.md` (files changed,
tests run, exact build output, open issues, wire contract). Then
`hcom send @castpanel-lead "DONE: android work finished. Report: docs/improvements-2026-12-20/ANDROID-RESULT.md"`
and stop. If blocked: `hcom send @castpanel-lead "BLOCKED: ..."` and continue other items.
Do not wait/poll for other agents.
