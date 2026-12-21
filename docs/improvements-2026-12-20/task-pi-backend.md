# TASK — PI BACKEND worker

You are the PI BACKEND worker on CastPanel (`C:\Users\purpo\Documents\Anubis\project\castpanel`).
First read `docs/improvements-2026-12-20/PLAN.md`.
You own `pi/receiverd.py`, `pi/iptv.py` (only if needed), and new/updated tests under
`tests/`. Do NOT edit `android/` or `pi/castpanel-mpv.service` (lead owns mpv service/boot
tuning). Small verifiable patches; back up on Pi before deploying; keep existing behavior.

Implement (priority order):
A. Multi-device sync + media session (P1): `STATE.ws_sender` is a single sender; replace
   with a thread-safe registry of connected WS clients. Broadcast every state push
   (watch.status, iptv.state, media.state, session.state, cast state, watch.reresolve, etc.)
   to ALL clients. Add authoritative state snapshot: `GET /state` (same auth/token rules as
   other endpoints) and/or WS `{"type":"state.get"}` -> `{"type":"state.snapshot", ...}`
   with current media source, kind (youtube/link/live/iptv/audio/cast/ambient/idle), title,
   thumbnail, playback state, position, duration, speed, available controls/capabilities,
   session id/revision, error/status. Monotonic `revision`/`seq` so stale updates cannot
   overwrite newer state; new phone gets snapshot immediately on connect. Keep single-phone
   behavior working.
B. Consistent media session for YouTube/link (P1): while a YouTube link plays, publish title,
   thumbnail (`STATE.link_thumb_url` or derive from video id if available), position,
   duration, paused, speed, capabilities (canPause/canSeek/canSpeed) at ~1 Hz and on change,
   including during URL changes/reconnects (clear old state on stop/idle). Fix stale
   state/session ids. Support live links (duration unknown, isLive flag, no seek).
C. Remote navigation/playback (P1): audit all WS/REST remote commands (play/pause/seek/seek
   forward/back/speed/volume/mute/next/prev/nav keys); ensure they reach mpv IPC and return
   acks. Fix silent failures/wrong properties. Remote must work across YouTube/audio/cast/
   ambient/IPTV. Verify against real Pi endpoints with a script where safe (never power
   off/reboot Pi).
D. Google Photos ambient (P2): remove 300-photo cap (`AMBIENT_MAX_PHOTOS`) and page-1-only
   limitation. Implement pagination/batched fetching of public shared album (check
   docs/improvements-2026-12-20/RESEARCH.md if present; otherwise use a verified approach).
   Download incrementally, keep RAM bounded, retries, interrupted-download handling/dedupe by
   photo id, never download videos: filter explicitly by MIME/type/extension/metadata BEFORE
   download. Keep storage sane (configurable cap, disk has ~9 GB free; log it).
E. Photo deletion API (P2): `POST /ambient/photo/delete` JSON `{"link":"...","ids":["..."]}`
   -> `{"ok":true,"deleted":n,"failed":[...]}`; validate path stays under AMBIENT_DIR
   (realpath + prefix), remove original + `.bg.jpg` + index entries, update
   `ambient_index.json`. Never delete Google Photos/Drive originals.
F. Google Drive ambient album (P2): accept Google Drive shared folder links. Recognize public
   folder links, list files with pagination (no OAuth; public "anyone with link" only),
   download photographs only (exclude videos/audio/documents/PDFs by mimeType/extension
   BEFORE download), integrate into existing ambient slideshow/index/state. Policy: <=250
   eligible photos -> download all; >250 -> unbiased random sample of 250, no duplicates,
   store metadata to avoid re-downloads. Handle deleted/permission-restricted files
   gracefully with per-album error. If auth truly required, clear message that public sharing
   is needed. Preserve Google Photos behavior.
G. Ambient idle error indicator (P3): stale/transient errors auto-clear on successful
   refresh/state; only real current failures shown.
H. Background resource safety (P0/P2): downloads/scanning/backups must not block the main
   event loop or starve playback: daemon threads, yield/sleep between items, no whole-album
   RAM loads, limited concurrency, memory checks/graceful MemoryError handling, retry/backoff.
   Do not restart the Pi.

Test locally: `py -m py_compile pi/receiverd.py`, `py -m unittest discover tests`; add unit
tests for new pure logic (video filter, drive selection policy, path validation, ws
registry/state). Deploy to Pi `192.168.1.17` user `cast` password `cast` using
`tests/deploy_pi_receiver.py` (pass `--host 192.168.1.17` or update default), timestamped
backups, verify `systemctl is-active castpanel-receiver castpanel-mpv`, `/health`, journal no
traceback, exercise new endpoints on `127.0.0.1:8787` on the Pi. Write
`docs/improvements-2026-12-20/PI-RESULT.md` (changes, endpoints/wire protocol, tests + exact
outputs, deployed hash, rollback). Then
`hcom send @castpanel-lead "DONE: pi backend finished. Report: docs/improvements-2026-12-20/PI-RESULT.md"`
and stop. If blocked: `hcom send @castpanel-lead "BLOCKED: ..."` and continue other items.
Do not wait/poll for other agents. Note: lead may restart castpanel-mpv for P0 tests;
coordinate via hcom if you need a service restart.
