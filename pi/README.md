# `pi/` — CastPanel receiver

This directory is deployed to **`/home/cast/castpanel`** on the Raspberry Pi. It is the whole TV side of CastPanel: one Python process (`receiverd.py`) plus two systemd units and one long-lived `mpv`.

**Installation instructions, firmware settings, folders and troubleshooting are in [docs/SETUP-RASPBERRY-PI.md](../docs/SETUP-RASPBERRY-PI.md).** This file is just a map of what lives here.

## Files

| File | What it is |
| --- | --- |
| `receiverd.py` | The receiver (Python 3 stdlib only, ~389 KB). mDNS responder for `_castpanel._tcp`, HTTP on port 8787, WebSocket control at `/control`, pairing and token handling, the TV state machine, mpv IPC driver, ambient slideshow manager, Bluetooth audio, CEC remote, LED HTTP hooks, and on-demand screen generation. |
| `iptv.py` | Live TV + web resolver (stdlib only, ~61 KB). SQLite mirror of the iptv-org catalogue, user M3U playlists, HLS master parsing and "best for this Pi" variant ranking, generic page/embed resolver with `yt-dlp` fallback, and the local media directory helper. |
| `led.py` | Optional 3-channel RGB LED driver (GPIO 17/27/22, PWM 1 kHz; modes manual / ambient / sound). Loaded lazily by `receiverd.py` for `/led`. |
| `castpanel-mpv.service` | systemd unit for the **one long-lived mpv per boot**: 1920×1080@60 KMS/DRM output, V4L2 zero-copy H.264 decode, HDMI ALSA audio, OSD stats Lua script, IPC socket `/run/castpanel/mpv.sock`, `Restart=always`, `Nice=-5`. |
| `castpanel-receiver.service` | systemd unit that runs `receiverd.py` as user `cast` from `/home/cast/castpanel`. |
| `castpanel-stats.lua` | mpv Lua script for the optional TV stats overlay. Installed at `/opt/castpanel/castpanel-stats.lua`; idle-disabled until the phone enables it. |
| `boot-tuning.sh` | Optional root-run, idempotent boot trimmer (masks network-wait/cloud-init/swap-resize where safe; keeps Bluetooth enabled). |
| `settings.json` | Receiver template: `name`, `port` (8787), `rtspPort` (8654), `rtpPort` (50002), `announceUnicastTo` (optional list for unicast mDNS replies). `receiverd.py` also persists a few runtime settings here. |
| `nowplaying-preview.png` | TV now-playing design preview (1080p) used in the docs. |

## Files created at runtime

| Path | Created by | Notes |
| --- | --- | --- |
| `/home/cast/castpanel/token.txt` | `receiverd.py` | Shared pairing token, mode `0600`; survives reboots. Rotated on unpair. |
| `/home/cast/castpanel/state.json` | `receiverd.py` | Pairing attempts, lock-until timestamp and paired flag. |
| `/home/cast/castpanel/pair-code.txt` | `receiverd.py` | Current 6-digit code, mode `0600`; for headless debugging over SSH. Regenerated every boot / 120 s, and on code rotation. |
| `~/.config/mpv/scripts/castpanel-keys.lua` | `receiverd.py` | Key bindings used by the TV remote (play/pause/next/previous). |
| `/run/castpanel/mpv.sock` | mpv unit | JSON IPC socket that `receiverd.py` uses to drive the one player. |
| `/run/castpanel/live*.{ts,aac,mkf}`, overlays | `receiverd.py` | Runtime FIFOs and temporary ASS/preview files for the current screen/stream. |
| `/opt/castpanel/` | `receiverd.py` | Generated screens (`idle.png`, `idle.ass`, `connecting.mp4`, `nowplaying.*`, artwork) and the installed `castpanel-stats.lua`. Must be writable by `cast`. |
| `/var/lib/castpanel/iptv.db`, `iptv-cache/` | `iptv.py` | Live TV catalogue and API cache. |
| `/var/lib/castpanel/media/` | you | Local movies/music. |
| `/var/lib/castpanel/ambient/` | `receiverd.py` | Downloaded ambient photos and `ambient_index.json`; falls back to `~/castpanel/ambient` if not writable. |
| `/var/lib/castpanel/led.json` | `led.py` | Persisted LED settings; falls back to `~/castpanel/led.json`. |

## Install (short version)

From the repository root, after creating the folders in the [setup guide](../docs/SETUP-RASPBERRY-PI.md):

```bash
# 1. copy these files into /home/cast/castpanel on the Pi (see the guide for scp)
# 2. install units + OSD script
sudo install -o root -g root -m 644 /home/cast/castpanel/castpanel-mpv.service /etc/systemd/system/
sudo install -o root -g root -m 644 /home/cast/castpanel/castpanel-receiver.service /etc/systemd/system/
sudo install -o root -g root -m 644 /home/cast/castpanel/castpanel-stats.lua /opt/castpanel/castpanel-stats.lua
sudo systemctl daemon-reload
sudo systemctl enable --now castpanel-mpv.service castpanel-receiver.service
```

Required packages: see [setup step 2](../docs/SETUP-RASPBERRY-PI.md#2-install-packages). `receiverd.py` and `iptv.py` themselves import only the Python standard library (plus `cv2`/Pillow/ffmpeg/yt-dlp/cec-ctl/bluealsa when those features are used).

## Useful commands

```bash
# health and state
curl -s http://127.0.0.1:8787/health
curl -s http://127.0.0.1:8787/state

# services
systemctl status castpanel-mpv castpanel-receiver --no-pager
journalctl -u castpanel-receiver -f
journalctl -u castpanel-mpv -n 50 --no-pager

# power / temperature
vcgencmd get_throttled     # 0x0 is healthy
vcgencmd measure_temp

# current pairing code (if you cannot see the TV)
cat /home/cast/castpanel/pair-code.txt
```

For architecture, protocol and state details see [docs/ARCHITECTURE.md](../docs/ARCHITECTURE.md); for tests and deployment scripts see [docs/DEVELOPMENT.md](../docs/DEVELOPMENT.md).
