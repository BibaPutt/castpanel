# Raspberry Pi setup — from blank SD card to TV

This guide installs the CastPanel receiver on a **headless Raspberry Pi 3B+** wired to a TV over HDMI. You do not need a desktop, a keyboard or a mouse on the Pi; everything below is done over SSH from your computer.

**Reference setup** (the machine this project is tuned on):

| | |
| --- | --- |
| Board | Raspberry Pi 3B+, 1 GB RAM |
| OS | Raspberry Pi OS Lite / Debian 13 (Trixie), kernel 6.18, 64-bit |
| Player | mpv 0.40.0, FFmpeg 7.1.x |
| Display | HDMI TV, KMS output at 1920×1080@60 |
| Network | LAN (Ethernet or Wi-Fi), SSH enabled, phone on the same network |

> **Other Pi models are untested.** The systemd player unit and the 1080p tuning are written for the Pi 3B+'s V4L2 video decoder and 1 GB of RAM. A Pi 4/5 may boot the receiver, but do not expect the same playback behaviour without tuning.

**Contents:** [1. Flash the OS](#1-flash-the-os-and-connect-over-ssh) · [2. Install packages](#2-install-packages) · [3. Firmware config](#3-firmware-config) · [4. Copy CastPanel](#4-copy-castpanel-to-the-pi) · [5. Folders and settings](#5-create-folders-and-settings) · [6. Install the services](#6-install-the-systemd-units) · [7. Sudo helpers](#7-install-the-privileged-helpers-optional-but-recommended) · [8. Boot tuning](#8-boot-tuning-optional) · [9. Pair](#9-pair-your-phone) · [10. Verify](#10-verify-the-installation) · [11. Updating](#11-updating-the-receiver) · [Troubleshooting](#troubleshooting)

---

## 1. Flash the OS and connect over SSH

1. Install **Raspberry Pi Imager** on your computer and choose **Raspberry Pi OS Lite (64-bit)** — no desktop needed.
2. In Imager's customisation screen (or `raspi-config` later), set:
   - hostname: **`castpi`** (any name works; this guide uses `castpi`)
   - username: **`cast`** — the shipped scripts and service paths assume `/home/cast/castpanel`
   - password: **your own password** (do not keep `cast`/`cast` on a real network)
   - Wi-Fi credentials if you are not using Ethernet
   - **Enable SSH** (public-key or password)
3. Write the card, put it in the Pi, connect HDMI to the TV, connect Ethernet/Wi-Fi power, and plug in a **5 V / 2.5 A (or better) power supply**.
4. Wait about a minute, then find the Pi and log in:

```bash
ping castpi.local          # or find the Pi's IP in your router
ssh cast@castpi.local      # or ssh cast@<pi-ip>
```

> **Power is not optional.** The Pi 3B+ resets its GPU and can drop off the network when the supply sags. Use a short, thick cable and a proper PSU. If you have a keyboard, `vcgencmd get_throttled` on the Pi should print `throttled=0x0` when idle. More on this in [Troubleshooting](#troubleshooting).

---

## 2. Install packages

The receiver is written in plain Python 3 using only the standard library for its core (`receiverd.py`, `iptv.py`). The extra system packages below are for **mpv**, **ffmpeg/ffprobe**, screen/thumbnail generation, smart photo rotation, CEC and Bluetooth audio.

```bash
sudo apt update
sudo apt full-upgrade -y
sudo apt install -y \
  mpv ffmpeg python3 python3-pil python3-opencv python3-numpy sqlite3 \
  yt-dlp cec-utils bluez bluealsa alsa-utils v4l-utils
```

What each group is for:

| Package | Why CastPanel needs it |
| --- | --- |
| `mpv` | The one long-lived TV player (must be a version that supports `--vo=gpu --gpu-context=drm`, `v4l2m2m` and DRM_PRIME overlay; 0.40 is what the reference Pi runs). |
| `ffmpeg` | Generates the idle/connecting/now-playing screens, composes ambient overlays, probes streams (`ffprobe` is part of this package). |
| `python3-pil` (Pillow) | Image work in `receiverd.py`: screen generation, ambient thumbnails, photo handling. |
| `python3-opencv`, `python3-numpy` | Optional smart-rotation face detection for ambient photos. Without them, smart rotation stays unavailable; everything else still works. |
| `sqlite3` | CLI for inspecting the Live TV catalogue; Python's built-in `sqlite3` module does the real work. |
| `yt-dlp` | Fallback resolver for generic web pages/embeds that the built-in page scraper cannot handle. |
| `cec-utils` | `cec-ctl` for HDMI-CEC (TV remote navigation, TV power, CEC volume). Without it the TV Remote screen cannot send CEC keys. |
| `bluez`, `bluealsa` | Pair Bluetooth headphones and route Pi audio to them while video stays on HDMI. |
| `alsa-utils` | `aplay -l` to check the HDMI audio device name. |
| `v4l-utils` | `v4l2-ctl` to inspect the Pi's hardware H.264 decoder / V4L2 devices. |

No `pip install` is needed for the receiver itself. `paramiko` is only needed on the **computer** that runs the deploy/helper scripts under `tests/`.

---

## 3. Firmware config

Edit the firmware config on the Pi:

```bash
sudo nano /boot/firmware/config.txt
```

The reference Pi uses these values. On a fresh Raspberry Pi OS image the KMS overlay line may already exist; **replace** it rather than adding a duplicate:

```ini
[all]
gpu_mem=128
dtoverlay=vc4-kms-v3d,cma-256
h264_freq_min=500
```

Why they are here:

- `dtoverlay=vc4-kms-v3d,cma-256` — enables the KMS/DRM display driver with a 256 MB CMA pool, which the zero-copy V4L2 → DRM_PRIME video path needs for smooth 1080p.
- `gpu_mem=128` — leaves enough GPU memory for the display planes and overlay while keeping RAM for Linux (the Pi only has 1 GB).
- `h264_freq_min=500` — keeps the H.264 decoder clock from dropping too low between frames.
- **Do not add `dtoverlay=disable-bt`.** CastPanel uses the onboard Bluetooth radio for headphone audio. (The optional boot-tuning script re-enables it if it finds it disabled.)

Save, then reboot:

```bash
sudo reboot
```

After the reboot, confirm the overlay is active and your HDMI output exists:

```bash
vcgencmd get_throttled          # want 0x0
ls /dev/dri/                    # card0, renderD128 ... should exist
aplay -l                        # look for the vc4hdmi card
```

---

## 4. Copy CastPanel to the Pi

The receiver files must end up together in **`/home/cast/castpanel`** (the service's `WorkingDirectory`, and `receiverd.py` finds `iptv.py`, `led.py`, `settings.json` next to itself).

From your computer, in the repository root, copy the `pi/` files over SSH:

```bash
ssh cast@<pi-ip> 'mkdir -p /home/cast/castpanel'
scp pi/receiverd.py pi/iptv.py pi/led.py pi/settings.json \
    pi/castpanel-mpv.service pi/castpanel-receiver.service \
    pi/castpanel-stats.lua pi/boot-tuning.sh \
    cast@<pi-ip>:/home/cast/castpanel/
```

(If you prefer to clone on the Pi: clone the repository anywhere, then copy the contents of its `pi/` directory into `/home/cast/castpanel/`. Do not point the service at a `pi/` subfolder inside a larger checkout unless you update the unit paths.)

---

## 5. Create folders and settings

The receiver reads and writes a few fixed locations. Create them once and give them to the `cast` user:

```bash
sudo mkdir -p /opt/castpanel \
  /var/lib/castpanel/ambient \
  /var/lib/castpanel/iptv-cache \
  /var/lib/castpanel/media \
  /run/castpanel
sudo chown -R cast:cast /opt/castpanel /var/lib/castpanel
```

| Path | Owner | What lives there |
| --- | --- | --- |
| `/home/cast/castpanel/` | `cast` | Receiver scripts, `settings.json`, generated `token.txt`, `state.json`, `pair-code.txt`. `token.txt` and `pair-code.txt` are created mode `0600`. |
| `/opt/castpanel/` | `cast` | `castpanel-stats.lua` (installed root-owned, mode `644`) plus generated screens: `idle.png`, `idle.ass`, `connecting.mp4`, `nowplaying.*`, artwork. |
| `/var/lib/castpanel/ambient/` | `cast` | Downloaded ambient photos and `ambient_index.json` (falls back to `~/castpanel/ambient` if not writable). |
| `/var/lib/castpanel/iptv.db`, `iptv-cache/` | `cast` | Live TV SQLite catalogue and its cached API JSON. Created automatically on first refresh. |
| `/var/lib/castpanel/media/` | `cast` | Optional local movies/music. Drop files here. |
| `/run/castpanel/` | `cast` (via mpv unit) | tmpfs runtime: `mpv.sock` IPC socket, live FIFOs, temporary ASS overlays. Recreated every boot. |

### `settings.json`

The copy from `pi/settings.json` is a working template:

```json
{
  "name": "Living Room Pi",
  "port": 8787,
  "rtspPort": 8654,
  "rtpPort": 50002,
  "announceUnicastTo": []
}
```

- `name` — the receiver name shown in the phone app and on the TV.
- `port` — HTTP + WebSocket control port (default `8787`).
- `rtspPort` / `rtpPort` — ports reserved for the experimental RTSP capture lane; leave them unless they conflict.
- `announceUnicastTo` — optional list of phone IPs (e.g. `["192.168.1.50"]`) for mDNS replies if your network blocks multicast between clients. Empty means normal multicast mDNS.

Edit it on the Pi if you want a different name:

```bash
nano /home/cast/castpanel/settings.json
```

The receiver also persists runtime settings (`videoStatsOverlay`, `bluetoothEnabled`, `bluetoothLastAddress`) back into this file. Do not be surprised when new keys appear.

### Optional: local movies

```bash
# example: copy a file from your computer
scp movie.mp4 cast@<pi-ip>:/var/lib/castpanel/media/
```

Folders and common video/audio files under `/var/lib/castpanel/media` appear in the phone's local media browser.

---

## 6. Install the systemd units

Two services make up the receiver:

- **`castpanel-mpv.service`** — starts the one long-lived mpv on boot, on DRM/KMS at 1920×1080@60, with V4L2 zero-copy H.264 decoding, HDMI ALSA audio, the stats overlay script, and the IPC socket `/run/castpanel/mpv.sock`. It restarts on failure.
- **`castpanel-receiver.service`** — runs `receiverd.py` as user `cast`: mDNS, pairing, HTTP, WebSocket and state machine. It never spawns its own player.

Install both units and the OSD script:

```bash
cd /home/cast/castpanel
sudo install -o root -g root -m 644 castpanel-mpv.service /etc/systemd/system/castpanel-mpv.service
sudo install -o root -g root -m 644 castpanel-receiver.service /etc/systemd/system/castpanel-receiver.service
sudo install -o root -g root -m 644 castpanel-stats.lua /opt/castpanel/castpanel-stats.lua
sudo systemctl daemon-reload
sudo systemctl enable --now castpanel-mpv.service castpanel-receiver.service
```

The mpv unit declares `RuntimeDirectory=castpanel` itself, so `/run/castpanel` is recreated on every boot. Both units start after `basic.target`; they deliberately do not wait for `network-online.target`.

> **HDMI audio device name:** the unit uses `--audio-device=alsa/plughw:CARD=vc4hdmi,DEV=0`. That is the name on the reference Pi. If `aplay -l` on your TV shows a different card, update that flag in `/etc/systemd/system/castpanel-mpv.service`, then run `sudo systemctl daemon-reload && sudo systemctl restart castpanel-mpv`.

Check the units immediately:

```bash
systemctl status castpanel-mpv --no-pager
systemctl status castpanel-receiver --no-pager
```

Both should say `active (running)`. The TV should now be showing the CastPanel idle card with a 6-digit code.

---

## 7. Install the privileged helpers (optional but recommended)

These buttons in the phone app need a small root helper because `receiverd.py` runs as the unprivileged `cast` user:

| Phone action | Helper |
| --- | --- |
| Clean memory (drop unused page cache) | `/usr/local/sbin/castpanel-clean-memory` |
| Reboot TV (reboot the Pi) | `/usr/local/sbin/castpanel-reboot` |
| Power off TV (power off the Pi) | `/usr/local/sbin/castpanel-poweroff` |
| Bluetooth audio on/off | `/usr/local/sbin/castpanel-bt start\|stop` |

The `cast` user is allowed to run **only those exact commands** without a password through `/etc/sudoers.d/castpanel`. Without the helpers, playback and pairing still work; only those buttons fail.

### Option A — run the installer from your computer

Install `paramiko` on the computer if needed (`python -m pip install paramiko`), then from the repository root:

```bash
python tests/setup_pi_system_actions.py --host <pi-ip> --user cast --password '<your-pi-password>'
python tests/setup_pi_bluetooth_service.py --host <pi-ip> --user cast --password '<your-pi-password>'
```

Both scripts are idempotent and verify the sudoers file with `visudo -cf`. The Bluetooth script also disables `bluealsa-aplay.service` (so audio is routed by CastPanel, not by an automatic player).

### Option B — install manually on the Pi

Run these on the Pi as your normal `cast` user (the first `sudo` asks for your password):

```bash
sudo tee /usr/local/sbin/castpanel-clean-memory >/dev/null <<'SH'
#!/bin/sh
# Release only unused page cache; running apps/playback stay untouched.
sync
echo 3 > /proc/sys/vm/drop_caches
SH

sudo tee /usr/local/sbin/castpanel-reboot >/dev/null <<'SH'
#!/bin/sh
exec /usr/bin/systemctl reboot
SH

sudo tee /usr/local/sbin/castpanel-poweroff >/dev/null <<'SH'
#!/bin/sh
exec /usr/bin/systemctl poweroff
SH

sudo tee /usr/local/sbin/castpanel-bt >/dev/null <<'SH'
#!/bin/sh
# Start or stop the CastPanel Bluetooth audio stack (root only).
case "$1" in
  start)
    systemctl start bluetooth.service || exit 1
    systemctl start bluealsa.service || exit 1
    ;;
  stop)
    systemctl stop bluealsa.service >/dev/null 2>&1 || true
    systemctl stop bluetooth.service >/dev/null 2>&1 || true
    ;;
  *)
    echo "usage: castpanel-bt start|stop" >&2
    exit 2
    ;;
esac
SH

sudo chmod 755 /usr/local/sbin/castpanel-clean-memory \
  /usr/local/sbin/castpanel-reboot \
  /usr/local/sbin/castpanel-poweroff \
  /usr/local/sbin/castpanel-bt

sudo tee /etc/sudoers.d/castpanel >/dev/null <<'EOF'
cast ALL=(root) NOPASSWD: /usr/local/sbin/castpanel-clean-memory, /usr/local/sbin/castpanel-reboot, /usr/local/sbin/castpanel-poweroff, /usr/local/sbin/castpanel-bt start, /usr/local/sbin/castpanel-bt stop
EOF
sudo chmod 440 /etc/sudoers.d/castpanel
visudo -cf /etc/sudoers.d/castpanel
```

Verify from the `cast` account:

```bash
sudo -n -l
```

It should list exactly those five commands. Do not add wildcards or a general NOPASSWD rule.

Optional hardware extra: the repo also contains `pi/led.py` for a 3-channel RGB LED backlight driven from GPIO 17 (red), 27 (green) and 22 (blue) through low-side transistors. It needs `python3-rpi.gpio` or `lgpio` plus the wiring; without it the LED screen reports the driver as unavailable and nothing else is affected. Never drive an LED directly from a GPIO pin.

---

## 8. Boot tuning (optional)

`boot-tuning.sh` trims about 30–45 seconds of non-essential boot time on a headless appliance. It is idempotent and reversible:

```bash
sudo sh /home/cast/castpanel/boot-tuning.sh
sudo reboot
```

What it does:

- masks `NetworkManager-wait-online.service` (CastPanel does not wait for network-online);
- masks the `cloud-init*` units when netplan + NetworkManager are present;
- masks `rpi-resize-swap-file.service` only if the root filesystem is already larger than 4 GiB;
- keeps `bluetooth.service` enabled and removes `dtoverlay=disable-bt` if present.

CastPanel's units are `After=basic.target`, so this affects boot tail time, not when the TV card first appears.

---

## 9. Pair your phone

You need the Android app installed first — see [ANDROID-APP.md](ANDROID-APP.md) or build it with the [quick build](#build-the-phone-app-in-parallel) below.

1. Make sure the phone and Pi are on the same LAN and the phone has multicast/Wi-Fi access.
2. Open the CastPanel app. The **Receivers** screen lists Pis announcing `_castpanel._tcp` via mDNS. If the list is empty, check that `http://<pi-ip>:8787/health` opens in the phone's browser and see [Troubleshooting](#troubleshooting).
3. Read the 6-digit code on the TV idle card (large digits under the receiver name). The code is regenerated every 120 seconds (`CODE_ROTATION_SECONDS`), and once paired the card says *"Paired · this code also pairs a new phone"* — the same code can add another phone. A fresh code is made on every boot. If you cannot see the TV, `cat /home/cast/castpanel/pair-code.txt` on the Pi gives the current code.
4. Enter the code on the phone's **Receivers** screen and tap **Pair**. If discovery is blocked on your network, use the **Manual IP** option and type the Pi's address (for example `192.168.1.17`) instead. The phone sends the code to `POST /pair` on port 8787. On success the Pi returns a token; the phone stores it, and the Pi keeps it in `/home/cast/castpanel/token.txt` (mode `0600`). The receiver then appears at the top of the Receivers list.
5. Three wrong codes lock pairing for 60 seconds. Wait for the lockout, then use the current code.

After pairing, the phone's Home screen becomes the control panel. Start with a short YouTube link, a Live TV channel, or a slideshow.

### Build the phone app in parallel

```bash
cd android
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Details, SDK requirements and permissions are in **[ANDROID-APP.md](ANDROID-APP.md)**.

---

## 10. Verify the installation

Run these on the Pi unless noted:

```bash
# 1. Services are active and not crash-looping
systemctl show castpanel-mpv -p ActiveState -p SubState -p NRestarts
systemctl show castpanel-receiver -p ActiveState -p SubState -p NRestarts

# 2. The local HTTP API answers
curl -s http://127.0.0.1:8787/health
# -> {"ok": true, "service": "castpanel-receiverd", "name": "...", "paired": ..., "state": "idle", ...}

# 3. From the phone/computer on the LAN
curl -s http://<pi-ip>:8787/health

# 4. Logs
journalctl -u castpanel-receiver -n 50 --no-pager
journalctl -u castpanel-mpv -n 50 --no-pager

# 5. Power and temperature
vcgencmd get_throttled     # expect 0x0
vcgencmd measure_temp
```

On the TV you should see the idle card with the code. When something plays, it switches to the now-playing / video view:

![TV now-playing card](../pi/nowplaying-preview.png)

The **Settings → Diagnostics** area in the phone app shows the Pi's temperature, uptime, throttling status and stream information (when the app reports them). A more detailed walkthrough of each feature is in [FEATURES.md](FEATURES.md).

---

## 11. Updating the receiver

From the repository root on your computer, the deploy helper uploads `receiverd.py` and `iptv.py`, keeps timestamped `.bak-*` backups beside them, runs `py_compile`, and optionally restarts the receiver:

```bash
python tests/deploy_pi_receiver.py --host <pi-ip> --user cast --password '<your-pi-password>' --restart
```

If the mpv unit or `castpanel-stats.lua` changed, reinstall them too:

```bash
scp pi/castpanel-mpv.service pi/castpanel-stats.lua cast@<pi-ip>:/home/cast/castpanel/
ssh cast@<pi-ip>
sudo install -o root -g root -m 644 /home/cast/castpanel/castpanel-mpv.service /etc/systemd/system/castpanel-mpv.service
sudo install -o root -g root -m 644 /home/cast/castpanel/castpanel-stats.lua /opt/castpanel/castpanel-stats.lua
sudo systemctl daemon-reload
sudo systemctl restart castpanel-mpv castpanel-receiver
```

The helper scripts in this repository historically defaulted to the author's LAN address and password. Always pass `--host`, `--user` and `--password` for your own Pi.

---

## Troubleshooting

### The Pi is unreachable (ping/SSH/HTTP time out)

This is almost always power or Wi-Fi, not CastPanel. Check, in order:

1. **Power supply.** The Pi 3B+ needs a solid 5 V / 2.5 A. A phone charger or thin cable causes under-voltage; the kernel logs `Undervoltage detected!` and `[drm] Resetting GPU.`, and the Pi can freeze or drop off Wi-Fi. If it is already headless and frozen, power-cycle it with the proper PSU. When it comes back, run `vcgencmd get_throttled`: `0x0` is clean; `0x50005` (as seen on the reference Pi during tuning) means under-voltage has occurred.
2. **Wi-Fi association** — Ethernet is the stable option for a TV Pi. Check your router's client list for a new IP; `castpi.local` depends on mDNS/Avahi working on your network.
3. **Did the SD card or OS update break boot?** Connect a keyboard/HDMI and watch the boot messages.

### TV shows a black screen or the kernel console instead of the idle card

- `systemctl status castpanel-mpv` — is it active? `journalctl -u castpanel-mpv -n 80 --no-pager`.
- Check `/dev/dri/card0` exists and the overlay is loaded (`grep -v '^#' /boot/firmware/config.txt`).
- If mpv exits immediately, it is usually the audio device (`--audio-device=alsa/plughw:CARD=vc4hdmi,DEV=0`) or the selected DRM mode. Run `aplay -l` and update the device string in the unit.
- The mpv unit needs `video`, `audio` and `render` groups — they are already in `SupplementaryGroups=`; do not remove that line.
- After editing a unit: `sudo systemctl daemon-reload && sudo systemctl restart castpanel-mpv`.

### `/health` works on the Pi but the phone cannot discover it

- Confirm the phone is on the **same subnet** and that the Wi-Fi access point is not using "client isolation" / guest-network isolation.
- mDNS needs UDP multicast (224.0.0.251:5353). If your router blocks it, add the phone's IP to `announceUnicastTo` in `/home/cast/castpanel/settings.json` and restart `castpanel-receiver`.
- Test from the phone's browser: `http://<pi-ip>:8787/health`. If that fails, it is a network/IP problem, not discovery.

### Pairing says the code is wrong or locked

- The code rotates every 120 seconds and changes on every Pi boot. Use the code currently on the TV, or `cat /home/cast/castpanel/pair-code.txt`.
- Three wrong attempts lock pairing for 60 seconds. Wait, then try the new code.
- To revoke all phones, unpair from the app: the Pi rotates its token and clears the paired flag.

### Live TV is empty or channels do not play

- The first catalogue build downloads the iptv-org API and can take a while. The Pi needs outbound HTTPS; `journalctl -u castpanel-receiver -f` shows refresh progress.
- The catalogue refreshes daily and keeps the old database if the refresh fails.
- Some public IPTV streams are simply dead or geo-blocked; use the source chips to switch mirrors, or add your own M3U playlist.
- 1080p HLS works best when the stream is H.264 ≤ 30 fps, which is what `iptv.py` prefers when ranking variants. VP9/AV1 streams decode in software on a 3B+ and may stutter.

### No sound

- `aplay -l` → fix the `--audio-device` in `castpanel-mpv.service` if needed.
- Check the TV input and TV volume; CastPanel's volume command controls mpv, and CEC volume controls the TV (if CEC is wired and enabled).
- If Bluetooth audio was enabled and then turned off, make sure the phone's Bluetooth Audio switch is off / the Pi restarted the route back to HDMI; the helper `/usr/local/sbin/castpanel-bt` controls `bluetooth.service` and `bluealsa.service`.

### Ambient slideshow says the album link is not public

- Google Photos albums and Google Drive folders must be shared publicly ("anyone with the link"). Private links, sign-in-required links and OAuth are not supported.
- Drive links must point at a folder (or a photo file); Photos links must be a public album link.

### "Clean memory", "Reboot TV", "Power off TV" or Bluetooth controls fail

- The root helpers or sudoers drop-in are missing. Re-run step 7 and check `sudo -n -l` as the `cast` user.
- `visudo -cf /etc/sudoers.d/castpanel` must report `parsed OK`; if the sudoers file is malformed, **every** sudo command is affected — fix it immediately.

### Phone app update will not install (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`)

The installed APK was signed with a different debug keystore (this happens when building on another machine or with a different `ANDROID_USER_HOME`). Either build with the same keystore or uninstall the old app first — uninstalling wipes the app's stored pairing token, so you will pair again.
