# TASK — RESEARCH worker (read-only on code)

You are the RESEARCH worker on CastPanel (`C:\Users\purpo\Documents\Anubis\project\castpanel`).
First read `docs/improvements-2026-12-20/PLAN.md`. Do NOT modify source code.

Deliverable: `docs/improvements-2026-12-20/RESEARCH.md` with concrete, cited findings
(URLs, repo names, stars if known, licence, what to copy/adapt). Use the local research
tools from skill `anubis-toolbox`: research-stack (`apps\research\black-hood\research-tools\research-stack\run.cmd`),
hyperresearch, agent-reach, `gh search`/`gh api`, websearch/webfetch. Prefer real GitHub
issues/PRs and official docs over blogs. Every claim needs a source URL; mark unverified
guesses clearly.

Research these exact topics (find existing solutions, do not invent):
1. Raspberry Pi 3B+ + mpv: `--hwdec=v4l2m2m-copy` vs `v4l2m2m` on vo=gpu; periodic frame
   jitter / dropped frames; full-screen coloured pixel noise (under-voltage / HDMI / CMA /
   gpu_mem); mpv memory use and OOM on 1 GB Pi (demuxer cache, v4l2 buffers, gpu_mem/CMA,
   zram/swap); recommended systemd cgroup/priority (CPUWeight, nice, MemoryHigh) so
   playback is not starved; audio dropouts with ALSA/HDMI (plughw, buffer, RT priority).
2. YouTube: NewPipeExtractor v0.27.x live-stream support (DeliveryMethod HLS/DASH, isLive,
   StreamInfo), how NewPipe app plays live; picking 720p30 default (videoOnly/Progressive,
   fps<=30, fallback order); shared Google redirect links (google.com/url, share.google)
   resolution; Android MediaSession/MediaController for remote controls and
   MediaSessionManager active sessions; multi-device playback sync over WebSocket
   (server-authoritative state, revision/sequence numbers).
3. Google Photos public shared albums: pagination (batchexecute / page tokens) in
   open-source scrapers (lefuturiste/google-photos-album-crawler,
   austenstone/google-photos-scraper, others); distinguishing photos from videos reliably
   (MIME/type/duration fields); memory-safe streaming download.
4. Google Drive public shared folder listing/downloading without OAuth (gdown,
   google-drive-folder-downloader, etc.); listing folders > 50 items with pagination;
   detecting mimeType (photos only); random sampling of 250.
5. Android MediaProjection: why switching to Bitwarden/YouTube can stop/deny capture;
   FLAG_SECURE / audio capture policy (USAGE_MEDIA / allowAudioPlaybackCapture),
   Android 14+ one-time consent, foreground service; how open-source screen-cast apps
   (scrcpy, MediaProjection samples) handle app switches gracefully.
6. Android photo gallery delete patterns: confirm dialog, multi-select, batch delete,
   SAF vs app-private files.

Organize RESEARCH.md by topic, each ending with a short "Recommended change for CastPanel".
When done: `hcom send @castpanel-lead "DONE: research finished. docs/improvements-2026-12-20/RESEARCH.md"`
then stop. If blocked: `hcom send @castpanel-lead "BLOCKED: ..."` and continue other topics.
Do not wait/poll for other agents.
