#!/usr/bin/env python3
"""CastPanel receiverd for Raspberry Pi OS Lite (PLAN.md §8, M1 scope).

One Python process, stdlib only (Pi 3B+ has 1 GB RAM):
  - mDNS responder for _castpanel._tcp (UDP 5353) so the phone discovers us
  - HTTP on :8787  POST /pair {code} -> {token}; GET /health
  - WebSocket control on :8787 /control (hello/token auth, ping/pong, stop)
  - ONE long-lived mpv (systemd unit castpanel-mpv) owning the TV HDMI,
    driven over IPC /run/castpanel/mpv.sock (WH021 transitions)
Pairing: a fresh 6-digit code per boot, shown on the TV idle card;
3 wrong codes lock pairing for 60 s. The token is generated once and
persisted next to this script, so it survives restarts/reboots.
"""

import base64
import hashlib
import json
import math
import os
import queue
import secrets
import signal
import shutil
import socket
import stat
import struct
import subprocess
import sys
import threading
import time
import zlib
import datetime
import random
import re
import urllib.error
import urllib.request
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import iptv  # pi/iptv.py: Live TV catalogue, HLS and web resolver

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
SETTINGS_PATH = os.path.join(BASE_DIR, "settings.json")
TOKEN_PATH = os.path.join(BASE_DIR, "token.txt")
STATE_PATH = os.path.join(BASE_DIR, "state.json")
# WH021: ONE long-lived mpv per boot (systemd unit castpanel-mpv.service,
# Restart=always), driven only over IPC. Runtime dir is tmpfs
# /run/castpanel; receiverd never spawns/kills mpv (the session-start
# kill/respawn was the terminal-flash bug, PLAN section 4.5).
RUNTIME_DIR = "/run/castpanel"
MPV_IPC_PATH = os.path.join(RUNTIME_DIR, "mpv.sock")
LIVE_TS_FIFO = os.path.join(RUNTIME_DIR, "live.ts")
LIVE_AAC_FIFO = os.path.join(RUNTIME_DIR, "live.aac")
LIVE_MKV_FIFO = os.path.join(RUNTIME_DIR, "live.mkv")
# Branded screens (Task 3), generated at boot if missing/stale.
SCREENS_DIR = "/opt/castpanel"
IDLE_PNG_PATH = os.path.join(SCREENS_DIR, "idle.png")
IDLE_ASS_PATH = os.path.join(SCREENS_DIR, "idle.ass")
CONNECTING_MP4_PATH = os.path.join(SCREENS_DIR, "connecting.mp4")
NOWPLAYING_PNG_PATH = os.path.join(SCREENS_DIR, "nowplaying.png")
NOWPLAYING_JPG_PATH = os.path.join(SCREENS_DIR, "nowplaying.jpg")
NOWPLAYING_ASS_PATH = os.path.join(RUNTIME_DIR, "nowplaying.ass")
SCREENS_META_PATH = os.path.join(SCREENS_DIR, "screens.meta.json")
REMOTE_KEYS_PATH = "/tmp/castpanel-remote.keys"
CODE_ROTATION_SECONDS = 120

# WH026 ambient idle: Google Photos public albums downloaded by the Pi
# itself (no uploads, no phone loop, no credentials). /var/lib is the
# spec location; fall back to the home dir if it cannot be created
# (deploy creates it via sudo; receiverd otherwise runs unprivileged).
def _ambient_dir():
    for cand in ("/var/lib/castpanel/ambient",
                 os.path.expanduser("~/castpanel/ambient")):
        try:
            os.makedirs(cand, exist_ok=True)
            if os.access(cand, os.W_OK):
                return cand
        except OSError:
            continue
    return os.path.expanduser("~/castpanel/ambient")


AMBIENT_DIR = _ambient_dir()
AMBIENT_INDEX_PATH = os.path.join(AMBIENT_DIR, "ambient_index.json")
AMBIENT_ASS_PATH = os.path.join(RUNTIME_DIR, "ambient.ass")
PREVIEW_JPG_PATH = os.path.join(RUNTIME_DIR, "preview.jpg")
AMBIENT_WEATHER_CITY = "Nerul"  # local-weather label on the TV overlay
def _env_int(name, default):
    try:
        return int(os.environ.get(name, "") or default)
    except (TypeError, ValueError):
        return default


AMBIENT_MAX_PHOTOS = max(1, _env_int("CASTPANEL_AMBIENT_MAX_PHOTOS", 8000))
AMBIENT_MAX_BYTES = max(64 * 1024 * 1024,
                        _env_int("CASTPANEL_AMBIENT_MAX_BYTES",
                                 3 * 1024 * 1024 * 1024))
AMBIENT_LINK_ERROR = "Make the album link public in Google Photos"
AMBIENT_RETRY_SECONDS = 10.0

# Authoritative TV state (P0 state machine). Keep the legacy `screen` field
# for existing clients/tests; `phase` is the single decision state.
PHASE_BOOT = "BOOT"
PHASE_IDLE = "IDLE"
PHASE_AMBIENT_STARTING = "AMBIENT_STARTING"
PHASE_AMBIENT_ACTIVE = "AMBIENT_ACTIVE"
PHASE_PLAYBACK_STARTING = "PLAYBACK_STARTING"
PHASE_PLAYBACK_ACTIVE = "PLAYBACK_ACTIVE"
PHASE_STOPPING = "STOPPING"
PHASE_RECOVERING = "RECOVERING"
PHASE_ERROR = "ERROR"
PHASES = {"BOOT", "IDLE", "AMBIENT_STARTING", "AMBIENT_ACTIVE",
         "PLAYBACK_STARTING", "PLAYBACK_ACTIVE", "STOPPING",
         "RECOVERING", "ERROR"}

# Bluetooth headphone audio (Phase 2): the Pi owns pairing + A2DP output.
# mpv keeps video on HDMI and switches only its audio device to bluealsa.
BT_TV_DEVICE = "alsa/plughw:CARD=vc4hdmi,DEV=0"
BT_AO_PREFIX = "alsa/bluealsa:DEV="
BT_SCAN_SECONDS = 12
BT_DEVICE_INFO_TTL = 60.0
BT_REFRESH_MIN_SEC = 2.0

SERVICE_TYPE = "_castpanel._tcp.local"
MDNS_GROUP = "224.0.0.251"
MDNS_PORT = 5353
LOCK_SECONDS = 60
MAX_ATTEMPTS = 3

WIDTH, HEIGHT = 1280, 720


def log(*args):
    print("[receiverd]", *args, flush=True)


def load_json(path, default):
    try:
        with open(path, "r", encoding="utf-8") as fh:
            return json.load(fh)
    except (OSError, ValueError):
        return default


def save_json(path, data):
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as fh:
        json.dump(data, fh)
    os.replace(tmp, path)


class WsRegistry:
    """Thread-safe registry of authenticated /control WebSocket clients.

    Every state push goes to every connected phone (multi-device sync).
    A sender that raises is dropped: its socket is gone. The registry
    never holds the HTTP handler, only its thread-safe _send_json bound
    method, so a dead client cannot keep a request thread alive.
    """

    def __init__(self):
        self._lock = threading.Lock()
        self._clients = {}
        self._next_id = 0

    def add(self, sender):
        with self._lock:
            self._next_id += 1
            cid = self._next_id
            self._clients[cid] = sender
        return cid

    def remove(self, cid):
        if cid is None:
            return
        with self._lock:
            self._clients.pop(cid, None)

    def count(self):
        with self._lock:
            return len(self._clients)

    def senders(self):
        with self._lock:
            return list(self._clients.items())

    def broadcast(self, payload):
        dead = []
        for cid, sender in self.senders():
            try:
                sender(payload)
            except Exception:
                dead.append(cid)
        for cid in dead:
            self.remove(cid)
        return len(dead)


class _WsLease:
    """Local guard: unregisters the WS client when serve_ws returns."""

    def __init__(self, registry, cid):
        self.registry = registry
        self.cid = cid

    def __del__(self):
        try:
            self.registry.remove(self.cid)
        except Exception:
            pass


class ReceiverState:
    """Pairing code, token, lockout — persisted where it must survive."""

    def __init__(self, settings):
        self.settings = settings
        self.name = settings.get("name") or "CastPanel Pi"
        self.port = int(settings.get("port", 8787))
        self.rtsp_port = int(settings.get("rtspPort", 8654))
        self.rtp_port = int(settings.get("rtpPort", 50002))
        self.token = self._load_or_make_token()
        state = load_json(STATE_PATH, {})
        self.pair_code = "%06d" % secrets.randbelow(1000000)
        self.attempts = int(state.get("attempts", 0))
        self.lock_until = float(state.get("lock_until", 0))
        self.paired = bool(state.get("paired", False))
        self._save()
        self._write_code_file()
        log("pairing code for this boot:", self.pair_code)
        # M2 runtime state (not persisted)
        self.casting = False
        self.cast_meta = {}
        self.ws_sender = None  # legacy: last authenticated sender (unused)
        self.ws_clients = WsRegistry()
        self.revision = 0
        self.session_id = ""
        self.session_sample_rate = 48000
        # Optional routed-setup discovery: phone IPs to unicast-announce to
        # (settings.json "announceUnicastTo"). Empty = multicast only.
        self.announce_unicast_to = [str(x) for x in settings.get("announceUnicastTo", [])]
        self.audio_frames = 0
        self.audio_pipe_logged = False
        self.last_frame_ts = 0.0
        self.rtsp_owner = None
        self.rtp_stop_evt = None
        self.rtsp_conn = None  # live RTSP TCP conn of the owning handler
        # Lane C runtime state (WH020)
        self.video_frames = 0
        self.video_active = False
        self.video_sps_b64 = ""
        self.video_pps_b64 = ""
        self.session_media = "a"
        self.session_tracks = set()   # RTSP track ids in the live session
        self.tracks_looping = set()   # tracks with a running RTP loop
        self.session_started_at = 0.0  # time.time() of begin_rtsp_session
        self.writer_synthetic = False  # live writer is audio-card synthetic
        self.audio_level = 0.0        # EMA of AAC frame energy (now-playing EQ)
        self.art_path = None          # decoded artwork jpeg (now-playing card)
        self.card_jpeg = None         # encoded card frame for live.mkv video track
        # WH026 ambient idle state (persisted in AMBIENT_INDEX_PATH)
        self.ambient_enabled = False
        self.ambient_links = []
        self.ambient_names = {}       # url -> owner-given album name
        self.ambient_active = []     # urls selected to play; [] = all albums
        self.ambient_smart_rotate = False  # face-detection auto-rotate
        self.ambient_temp_photo_token = 0
        self.ambient_order = None    # shuffled playlist paths this session
        self.ambient_albums = {}      # url -> {title, album_id, error, fetched, total_on_page, items:[{id,file,date_ms}]}
        self.ambient_last_sync = None
        self.ambient_last_error = None
        self.ambient_refreshing = False
        self.ambient_progress = {"done": 0, "total": 0}
        self.pi_temp_c = None
        self.pi_temp_at = 0.0
        self.weather_text = None
        self.weather_at = 0.0
        self.weather_fail_at = 0.0
        self.pi_stats_cache = None    # (wall_time, dict) 1 s cache
        self.pi_cpu_last = None       # (total_jiffies, idle_jiffies)
        self.pi_net_last = None       # (wall_time, rx_bytes, tx_bytes)
        self.pi_model = False         # False=unread, else str|None
        self.meta_wall = 0.0          # time.time() of the last metadata msg
        self.audio_delay_ms = 350     # audio presentation delay vs video (A/V sync):
                                      # video reaches the screen a full encode +
                                      # decode + TS-buffer pipeline later than audio
                                      # capture, so audio is held back to land with
                                      # the picture instead of leading it.
        # Lane AF-2 (link casting): phone-resolved direct stream URL.
        self.link_active = False
        self.link_pending = False   # link start in flight (ambient must not race)
        self.link_title = ""
        self.link_kind = "link"   # link | live | movie | web
        self.link_skip = []  # [(start,end)] SponsorBlock-style segments
        self.link_source = ""      # original page/video URL (kind hint)
        self.link_thumb_url = ""   # media session artwork (YouTube hqdefault)
        self.link_is_live = False  # live: duration unknown, no seek
        # Live TV / local movies / web fallback (Phases 1-7)
        self.live_channel_id = ""
        self.live_error = None
        self.live_error_message = ""
        self.live_codec_warning = ""
        self.live_streams = []
        self.live_stream_idx = 0
        self.live_urls_left = []
        self.live_attempts = 0
        self.live_source_name = ""
        self.live_source_count = 0
        self.live_auto = True  # False after a manual source/quality pick
        self.live_watch_token = 0  # supersede an older live watchdog
        self.media_path = ""
        self.media_title = ""
        # WH024 watch mode: ABR-lite ladder + resume bookkeeping.
        self.watch_rung = ""          # 480p|720p|1080p ("" = not watch)
        self.watch_target_bps = 0     # picked stream bitrate (ABR yardstick)
        self.watch_position = 0.0     # last time-pos seen by the watcher
        self.watch_started = False    # playback reached for this load
        self.watch_climbed_1080 = False
        self.watch_last_switch = 0.0
        self.watch_reresolve_attempts = 0
        self.watch_throttled = None   # last get_throttled parse (0 = clean)
        self.watch_throttled_at = 0.0
        # Owner option: debug stats overlay on TV video (default off; the
        # app settings switch and hidden long-press toggle it).
        self.video_stats = bool(settings.get("videoStatsOverlay", False))
        self.link_duration = 0.0      # duration of the current link load
        # WH021 single-mpv runtime state + Task-4 measurement counters.
        self.screen = "boot"  # legacy compatibility: boot|idle|ambient|connecting|playing|audio|link
        self.phase = PHASE_BOOT  # authoritative state machine state
        self.ambient_retry_at = 0.0
        self.ambient_idle_retry_at = 0.0
        self.ambient_last_fail = None
        self.session_gen = 0  # bumped per session start/stop (writer guard)
        self.live_queue = None
        self.live_started = False
        self.rtp_stats = {"vPackets": 0, "vLost": 0, "vGapEvents": 0,
                          "vDroppedAu": 0, "aPackets": 0, "aLost": 0,
                          "vIdr": 0, "pushMs": 0}
        self.mpv_pid = 0
        self.mpv_up = False
        # Bluetooth audio state (persisted: bluetoothEnabled, bluetoothLastAddress)
        self.bt_enabled = bool(settings.get("bluetoothEnabled", False))
        self.bt_last_mac = str(settings.get("bluetoothLastAddress", "") or "").upper()
        self.bt_busy = None
        self.bt_error = None
        self.bt_scanning = False
        self.bt_devices = []
        self.bt_connected_mac = None
        self.bt_battery = None
        self.bt_route = "tv"
        self.bt_audio_device = BT_TV_DEVICE
        self.bt_adapter = {"present": False, "powered": False, "name": "", "address": ""}

    def _write_code_file(self):
        # Convenience copy for headless debugging over SSH (the TV shows it too).
        with open(os.path.join(BASE_DIR, "pair-code.txt"), "w", encoding="utf-8") as fh:
            fh.write(self.pair_code + "\n")
        os.chmod(os.path.join(BASE_DIR, "pair-code.txt"), 0o600)

    def rotate_code(self):
        """M2: fresh pair code every CODE_ROTATION_SECONDS (attempts reset)."""
        self.pair_code = "%06d" % secrets.randbelow(1000000)
        self.attempts = 0
        self._save()
        self._write_code_file()
        log("pairing code rotated")
        if not self.casting and not self.link_active:
            show_pairing_text()  # WH021: text only, never reload idle.png

    def unpair(self):
        """M2: phone-initiated unpair — rotate token, clear paired state."""
        self.token = secrets.token_hex(32)
        with open(TOKEN_PATH, "w", encoding="utf-8") as fh:
            fh.write(self.token + "\n")
        os.chmod(TOKEN_PATH, 0o600)
        self.paired = False
        self.attempts = 0
        self._save()
        log("unpaired by phone (token rotated)")

    def _load_or_make_token(self):
        try:
            with open(TOKEN_PATH, "r", encoding="utf-8") as fh:
                token = fh.read().strip()
            if token:
                return token
        except OSError:
            pass
        token = secrets.token_hex(32)
        with open(TOKEN_PATH, "w", encoding="utf-8") as fh:
            fh.write(token + "\n")
        os.chmod(TOKEN_PATH, 0o600)
        log("generated new pairing token (persisted)")
        return token

    def _save(self):
        save_json(STATE_PATH, {
            "attempts": self.attempts,
            "lock_until": self.lock_until,
            "paired": self.paired,
        })

    def locked_for(self):
        remaining = self.lock_until - time.time()
        return max(0, int(remaining + 0.999)) if remaining > 0 else 0

    def check_code(self, code):
        """Returns (http_status, payload_dict)."""
        locked = self.locked_for()
        if locked:
            return 429, {"error": "locked", "retryAfterSec": locked}
        if code == self.pair_code:
            self.attempts = 0
            self.paired = True
            self._save()
            log("paired with a phone (code accepted)")
            on_paired_change()
            return 200, {"token": self.token}
        self.attempts += 1
        if self.attempts >= MAX_ATTEMPTS:
            self.attempts = 0
            self.lock_until = time.time() + LOCK_SECONDS
            self._save()
            log("pairing locked for %ss after %d wrong codes" % (LOCK_SECONDS, MAX_ATTEMPTS))
            return 429, {"error": "locked", "retryAfterSec": LOCK_SECONDS}
        self._save()
        left = MAX_ATTEMPTS - self.attempts
        log("wrong pairing code (%d attempt(s) left)" % left)
        return 401, {"error": "wrong_code", "attemptsLeft": left}

    def check_token(self, token):
        return bool(token) and secrets.compare_digest(token, self.token)


STATE = None  # set in main()
IPTV = None  # iptv.Catalogue, created in main()
MEDIA_ROOT = None  # local movies folder, created in main()
CAST_LOCK = threading.Lock()
# WH021: mpv is owned by its own systemd unit. receiverd sends IPC
# transitions only and watches IPC health (crash -> unit respawn ->
# health loop re-applies idle, T06).
MPV_TRANSITION_LOCK = threading.Lock()


# ---------------------------------------------------------------- WH021: branded screens + ONE-mpv transitions

_SCREEN_FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"


def _ffmpeg(*args):
    try:
        r = subprocess.run(["ffmpeg", "-nostdin", "-y"] + list(args),
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                           timeout=60)
        return r.returncode == 0
    except Exception as exc:
        log("ffmpeg failed:", exc)
        return False


# --- classic idle/pairing card (owner-restored: this exact screen
# --- is the pre-WH021 pairing screen the owner approved; do not
# --- redesign it. Gradient background + ASS overlay with the code.)

def _png_bytes(width, height, rows):
    def chunk(tag, data):
        out = tag + data
        return struct.pack(">I", len(data)) + out + struct.pack(">I", zlib.crc32(out) & 0xFFFFFFFF)

    raw = b"".join(b"\x00" + row for row in rows)
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr)
            + chunk(b"IDAT", zlib.compress(raw, 6)) + chunk(b"IEND", b""))


def render_idle_png(path):
    """Rich dark backdrop (BitChord-style): diagonal gradient, three
    soft colour blobs (wine, blue, amber) and a gentle vignette.
    Rendered at half size; mpv upscales it fullscreen (soft art
    anyway) which keeps first-boot generation to a couple of seconds
    in pure Python on the Pi 3B+."""
    width, height = WIDTH // 2, HEIGHT // 2
    blobs = [(150, 95, 200, (122, 30, 43)), (500, 250, 215, (30, 58, 95)),
             (330, 335, 240, (96, 64, 28))]
    cx, cy = width / 2.0, height / 2.0
    rows = []
    for y in range(height):
        row = bytearray()
        t = y / (height - 1)
        for x in range(width):
            g = (x / width) * 0.55 + t * 0.45
            r, gg, b = int(12 + 13 * g), int(12 + 14 * g), int(16 + 24 * g)
            for bx, by, radius, (br, bgc, bb) in blobs:
                dx = (x - bx) / radius
                dy = (y - by) / radius
                d2 = dx * dx + dy * dy
                if d2 < 1.0:
                    w = (1.0 - d2) ** 2 * 0.55
                    r = int(r + (br - r) * w)
                    gg = int(gg + (bgc - gg) * w)
                    b = int(b + (bb - b) * w)
            dx = (x - cx) / (width / 2.0)
            dy = (y - cy) / (height / 2.0)
            v = max(0.60, 1.0 - 0.40 * (dx * dx + dy * dy))
            row += bytes((int(r * v), int(gg * v), int(b * v)))
        rows.append(bytes(row))
    with open(path, "wb") as fh:
        fh.write(_png_bytes(width, height, rows))
    log("rendered idle card background:", path)


def render_idle_ass(path, state):
    # Structured pairing card (BitChord-clean): CASTPANEL corner label,
    # receiver name, accent rule, big spaced code, status line, and a
    # bottom hint with the Pi's IP. The code stays on screen all boot
    # (a second phone may pair later); the status line reflects
    # whether any phone has paired yet.
    sub = ("Paired \u00b7 this code also pairs a new phone" if state.paired
           else "Enter this code in CastPanel to pair")
    digits = " ".join(list(str(state.pair_code)))

    def esc(s):
        return (str(s).replace("\\", " ").replace("{", "")
                .replace("}", "").replace("\n", " "))

    hint = "%s \u00b7 Open CastPanel \u2192 Receivers \u2192 Pair new receiver" % primary_ip()
    content = """[Script Info]
ScriptType: v4.00+
PlayResX: 1280
PlayResY: 720
ScaledBorderAndShadow: yes

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Top,DejaVu Sans,26,&H00D8B49F,&H000000FF,&H00000000,&H64000000,-1,0,0,0,100,100,6,0,1,1,0,7,48,48,36,1
Style: Name,DejaVu Sans,52,&H00FFFFFF,&H000000FF,&H00000000,&H64000000,-1,0,0,0,100,100,4,0,1,2,0,5,0,0,0,1
Style: Big,DejaVu Sans,118,&H00FFFFFF,&H000000FF,&H00000000,&H64000000,-1,0,0,0,100,100,2,0,1,2,0,5,0,0,0,1
Style: Sub,DejaVu Sans,28,&H00AAAAAA,&H000000FF,&H00000000,&H64000000,0,0,0,0,100,100,0,0,1,1,0,5,0,0,0,1
Style: Hint,DejaVu Sans,22,&H00777777,&H000000FF,&H00000000,&H64000000,0,0,0,0,100,100,0,0,1,1,0,5,0,0,0,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: 0,0:00:00.00,9:59:59.00,Top,,0,0,0,,{\\pos(48,36)}CASTPANEL
Dialogue: 0,0:00:00.00,9:59:59.00,Name,,0,0,0,,{\\pos(640,196)}%s
Dialogue: 0,0:00:00.00,9:59:59.00,Big,,0,0,0,,{\\pos(640,330)}%s
Dialogue: 0,0:00:00.00,9:59:59.00,Sub,,0,0,0,,{\\pos(640,440)}%s
Dialogue: 0,0:00:00.00,9:59:59.00,Hint,,0,0,0,,{\\pos(640,664)}%s
""" % (esc(state.name), esc(digits), esc(sub), esc(hint))
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(content)


def ensure_screens():
    """Branded TV screens, generated at boot if missing/stale (WH021
    Task 3). ffmpeg runs ONLY here at boot — never during a session.
    idle.png is the owner's classic pairing-card background (pure-
    Python gradient, render_idle_png); the pairing code lives in the
    idle.ass subtitle overlay (render_idle_ass), NOT baked into the
    png — code rotation only rewrites the .ass + sub-reload."""
    try:
        os.makedirs(SCREENS_DIR, exist_ok=True)
    except OSError as exc:
        log("screens dir create failed:", exc)
        return
    meta = load_json(SCREENS_META_PATH, {})
    want = {"name": STATE.name, "ip": primary_ip(), "v": "owner-classic-3"}
    have = all(os.path.exists(p) for p in
               (IDLE_PNG_PATH, CONNECTING_MP4_PATH, NOWPLAYING_PNG_PATH))
    if have and meta.get("name") == want["name"] and meta.get("ip") == want["ip"] and meta.get("v") == want["v"]:
        return
    log("generating TV screens (name=%r ip=%s)" % (want["name"], want["ip"]))
    name = str(want["name"]).replace("'", "").replace(":", "")[:48]
    ip = want["ip"]
    font = _SCREEN_FONT
    bg = "color=c=0x0d0d12:s=1920x1080"
    try:
        render_idle_png(IDLE_PNG_PATH)
    except Exception as exc:
        log("idle.png generation FAILED:", exc)
    # Flowing dark gradient (gradients lavfi source) under the same
    # centred label; older ffmpeg builds lack the source -> flat
    # colour fallback, identical layout.
    conn_vf = ("drawtext=fontfile=%s:text='CASTPANEL':x=48:y=36:fontsize=28:fontcolor=0x9fb4d8,"
               "drawtext=fontfile=%s:text='Connecting':x=(w-text_w)/2:y=(h-text_h)/2-20:fontsize=72:fontcolor=white,"
               "drawtext=fontfile=%s:text='to your phone':x=(w-text_w)/2:y=(h-text_h)/2+58:fontsize=36:fontcolor=0x9fb4d8" % (font, font, font))
    ok = _ffmpeg("-f", "lavfi", "-i",
                 "gradients=s=1280x720:r=15:d=3:c0=0x0d0d12:c1=0x16222e:c2=0x2a1620:c3=0x101820:nb_colors=4:speed=0.008",
                 "-t", "3", "-vf", conn_vf,
                 "-c:v", "libx264", "-preset", "veryfast", "-crf", "23",
                 "-pix_fmt", "yuv420p", CONNECTING_MP4_PATH)
    if not ok:
        ok = _ffmpeg("-f", "lavfi", "-i", "color=c=0x0d0d12:s=1280x720:r=15",
                     "-t", "2", "-vf", conn_vf,
                     "-c:v", "libx264", "-preset", "veryfast", "-crf", "23",
                     "-pix_fmt", "yuv420p", CONNECTING_MP4_PATH)
    if not ok:
        log("connecting.mp4 generation FAILED")
    ok = _ffmpeg("-f", "lavfi", "-i", bg, "-frames:v", "1",
                 "-vf",
                 "drawtext=fontfile=%s:text='CASTPANEL':x=64:y=48:fontsize=44:fontcolor=0x8a93a6,"
                 "drawtext=fontfile=%s:text='Now Playing':x=(w-text_w)/2:y=430:fontsize=84:fontcolor=white,"
                 "drawtext=fontfile=%s:text='%s':x=(w-text_w)/2:y=580:fontsize=48:fontcolor=0x9fb4d8"
                 % (font, font, font, name),
                 NOWPLAYING_PNG_PATH)
    if not ok:
        log("nowplaying.png generation FAILED")
    save_json(SCREENS_META_PATH, want)


def ensure_runtime_dirs():
    try:
        os.makedirs(RUNTIME_DIR, exist_ok=True)
    except OSError as exc:
        log("runtime dir create failed:", exc)
    for fifo in (LIVE_TS_FIFO, LIVE_AAC_FIFO, LIVE_MKV_FIFO):
        # Create-if-missing only (never unlink live FIFOs: a writer may
        # hold them; /run is tmpfs so stale FIFOs cannot survive boot).
        try:
            if os.path.exists(fifo) and not stat.S_ISFIFO(os.lstat(fifo).st_mode):
                os.unlink(fifo)
            if not os.path.exists(fifo):
                os.mkfifo(fifo)
        except OSError as exc:
            log("fifo create failed (%s):" % fifo, exc)


MPV_CONNECT_LOCK = threading.Lock()


def _mpv_connect(sock, path):
    """Serialize UNIX IPC connects; mpv's tiny listen backlog can reject
    overlapping property polls with EAGAIN while a stream is switching."""
    deadline = time.monotonic() + 2.0
    while True:
        try:
            with MPV_CONNECT_LOCK:
                sock.connect(path)
            return
        except OSError as exc:
            if exc.errno not in (11, 35) or time.monotonic() >= deadline:
                raise
            time.sleep(0.025)


def mpv_ipc(path, command, reply=False):
    """Send one mpv IPC JSON command; optionally read a reply line."""
    sock = None
    try:
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        sock.settimeout(2)
        _mpv_connect(sock, path)
        sock.sendall((json.dumps({"command": command}) + "\n").encode("utf-8"))
        if reply:
            data = sock.recv(65536)
            return data.decode("utf-8", "replace")
        return True
    except Exception:
        return False  # IPC must never kill RTSP/WS threads (mpv may be restarting)
    finally:
        if sock is not None:
            try:
                sock.close()
            except Exception:
                pass


# --- mpv IPC against THE one mpv (receiverd never spawns/kills it) ---

def _mpv_cmd(*command):
    return mpv_ipc(MPV_IPC_PATH, list(command))


def _probe_video_height(url):
    """Best-effort height probe via ffprobe; returns 0 on failure."""
    import subprocess
    try:
        out = subprocess.run(
            ["ffprobe", "-v", "error", "-select_streams", "v:0",
             "-show_entries", "stream=height", "-of", "csv=p=0", str(url)],
            capture_output=True, text=True, timeout=6)
        for tok in (out.stdout or "").split():
            if tok.isdigit():
                return int(tok)
    except Exception:
        pass
    return 0


def _mpv_get(prop):
    # Read lines until the reply (request_id present): during loads
    # mpv interleaves event lines on the socket; a single-recv
    # json.loads of the whole buffer then fails and time-pos reads
    # as missing for the full deadline (link_unplayable bug, owner
    # field report 2026-12-15: video actually playing, ack timed out).
    sock = None
    try:
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        sock.settimeout(3)
        _mpv_connect(sock, MPV_IPC_PATH)
        sock.sendall((json.dumps({"command": ["get_property", prop]}) + "\n").encode("utf-8"))
        buf = b""
        for _ in range(16):
            chunk = sock.recv(65536)
            if not chunk:
                break
            buf += chunk
            for line in buf.split(b"\n"):
                line = line.strip()
                if not line:
                    continue
                try:
                    obj = json.loads(line.decode("utf-8", "replace"))
                except Exception:
                    continue
                if "request_id" in obj:
                    return obj.get("data")
        return None
    except Exception:
        return None
    finally:
        if sock is not None:
            try:
                sock.close()
            except Exception:
                pass


def mpv_loadfile(path, options=None):
    # WH021 fix (field-proven 2026-12-15): mpv 0.40 REJECTS the IPC
    # loadfile options dict ("argument index has incompatible type")
    # and send-only ok=True hid it — live.ts never loaded, TV stayed
    # on the idle card / dropped to console. Loadfiles therefore
    # carry NO dict (set_property before loading instead), and this
    # helper reads the reply so ok= is honest.
    cmd = ["loadfile", path, "replace"]
    if options:
        cmd.append(options)
    # Read lines until the reply (request_id present): during rapid
    # transitions mpv interleaves event lines on the same socket and
    # a single recv can land on an event (false REJECTED seen
    # 2026-12-15 while the loadfile actually succeeded).
    err = None
    sock = None
    try:
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        sock.settimeout(3)
        _mpv_connect(sock, MPV_IPC_PATH)
        sock.sendall((json.dumps({"command": cmd}) + "\n").encode("utf-8"))
        buf = b""
        for _ in range(16):
            chunk = sock.recv(65536)
            if not chunk:
                break
            buf += chunk
            done = False
            for line in buf.split(b"\n"):
                line = line.strip()
                if not line:
                    continue
                try:
                    obj = json.loads(line.decode("utf-8", "replace"))
                except Exception:
                    continue
                if "request_id" in obj:
                    err = obj.get("error", "?")
                    done = True
                    break
            if done:
                break
    except Exception as exc:
        log("mpv loadfile %s IPC failed:" % path, exc)
        return False
    finally:
        if sock is not None:
            try:
                sock.close()
            except Exception:
                pass
    if err is None:
        log("mpv loadfile %s: no IPC reply" % path)
        return False
    if err != "success":
        log("mpv loadfile %s REJECTED: %s" % (path, err))
        return False
    return True


def show_osd_text(text, duration_ms=5000):
    return _mpv_cmd("show-text", text, int(duration_ms))


def show_pairing_text():
    """Pairing code on the classic idle card (owner-restored): rewrite
    idle.ass (CASTPANEL / name / BIG code / status line) and
    sub-reload it in the one mpv. WH021's OSD show-text version looked
    wrong next to the old screen and the idle loadfile that carried
    it dropped the plane to the kernel console (terminal flash at
    cast start — owner-reported). The .ass overlay IS the pairing
    screen; never replace it with OSD text again."""
    if STATE is None:
        return
    try:
        render_idle_ass(IDLE_ASS_PATH, STATE)
    except Exception as exc:
        log("idle.ass render failed:", exc)
        return
    if STATE.screen == "idle":
        _mpv_cmd("sub-reload")


def _set_loop(loop):
    _mpv_cmd("set_property", "loop-file", "inf" if loop else "no")


def _stats_cmd(on):
    # Debug stats overlay (castpanel-stats.lua): only when the owner turned
    # it on (default off, hidden long-press / Settings switch in the app).
    want = bool(on) and bool(getattr(STATE, "video_stats", False))
    _mpv_cmd("script-binding", "castpanel-stats-on" if want else "castpanel-stats-off")


def _persist_pi_setting(key, value):
    try:
        data = load_json(SETTINGS_PATH, {})
        if not isinstance(data, dict):
            data = {}
        data[key] = value
        save_json(SETTINGS_PATH, data)
        if STATE is not None:
            STATE.settings[key] = value
    except Exception as exc:
        log("persist setting %s failed: %s" % (key, exc))


def _pin_mirror_profile(max_bytes="8MiB", back_bytes="2MiB"):
    # WH025 mirror lane: low-latency profile, NEVER the Watch window.
    # One mpv: set_property persists across loadfiles, so EVERY mirror
    # entry pins the full list (a Watch session's cache=yes / secs=60 /
    # 150MiB otherwise leaks into the next mirror — measured holding
    # into idle after WH025 measure). cache=no + readahead 0 + small
    # demuxer caps bound the jitter buffer; the FIFO writer paces
    # realtime so occupancy stays near-empty. Watch flags pinned in
    # start_link_player are untouched by this (no WH024 change).
    _mpv_cmd("set_property", "cache", "no")
    _mpv_cmd("set_property", "cache-secs", "40")
    _mpv_cmd("set_property", "cache-pause", "no")
    _mpv_cmd("set_property", "cache-pause-initial", "no")
    _mpv_cmd("set_property", "cache-pause-wait", "0")
    _mpv_cmd("set_property", "cache-on-disk", "no")
    _mpv_cmd("set_property", "demuxer-readahead-secs", "0")
    _mpv_cmd("set_property", "demuxer-max-bytes", max_bytes)
    _mpv_cmd("set_property", "demuxer-max-back-bytes", back_bytes)


# TV screen preview for the phone (GET /screen.jpg). mpv writes one
# JPEG on demand; throttled so repeated phone polls never stress the Pi.
_PREVIEW_LOCK = threading.Lock()
_preview_cache = {"at": 0.0, "data": None}


def _screen_preview_jpeg():
    """JPEG preview of what the TV is showing, or None.
    mpv screenshot-to-file returns a black video plane on this Pi's DRM
    setup, so ambient serves a 640x360 copy of the current photo and the
    audio lane serves its rendered now-playing card."""
    with _PREVIEW_LOCK:
        now = time.time()
        cached = _preview_cache.get("data")
        if cached and now - _preview_cache.get("at", 0.0) < 1.5:
            return cached
        data = None
        if STATE.screen == "ambient" and not STATE.casting and not STATE.link_active:
            path = _mpv_get("path")
            if path and os.path.exists(path):
                try:
                    import io
                    from PIL import Image
                    with Image.open(path) as im:
                        im = im.convert("RGB")
                        im.thumbnail((640, 360))
                        buf = io.BytesIO()
                        im.save(buf, "JPEG", quality=72)
                        data = buf.getvalue()
                except Exception:
                    try:
                        if os.path.getsize(path) <= 4_000_000:
                            with open(path, "rb") as fh:
                                data = fh.read()
                    except OSError:
                        data = None
        elif STATE.screen == "audio" and os.path.exists(NOWPLAYING_JPG_PATH):
            try:
                with open(NOWPLAYING_JPG_PATH, "rb") as fh:
                    data = fh.read()
            except OSError:
                data = None
        if data:
            _preview_cache["at"] = now
            _preview_cache["data"] = data
        return data


def to_idle(reason):
    """Loadfile the idle card/ambient in the SAME mpv (no restart, no flash).
    Replacing the file also drops any audio-add'ed FIFO tracks.
    This is the only function that chooses the idle screen. It is guarded by
    MPV_TRANSITION_LOCK and obeys the desired ambient flag at execution time."""
    with MPV_TRANSITION_LOCK:
        STATE.link_pending = False
        if (STATE.ambient_enabled and not STATE.casting
                and not STATE.link_active and not STATE.link_pending):
            STATE.phase = PHASE_AMBIENT_STARTING
            if _ambient_try_playlist():
                STATE.ambient_retry_at = 0.0
                STATE.ambient_last_fail = None
                log("mpv -> ambient (%s)" % reason)
                _broadcast_snapshot()
                return
            STATE.ambient_last_fail = time.time()
            STATE.ambient_retry_at = time.monotonic()
            STATE.phase = PHASE_RECOVERING
        else:
            STATE.phase = PHASE_IDLE
        _ambient_props_off()
        _mpv_cmd("set_property", "pause", False)
        _mpv_cmd("set_property", "speed", 1)
        _set_loop(True)
        try:
            render_idle_ass(IDLE_ASS_PATH, STATE)
        except Exception:
            pass
        # No loadfile options dict: mpv rejected {image-display-duration}
        # ("argument index has incompatible type") leaving the vo plane
        # unowned -> kernel console (terminal) visible on TV. The unit
        # already passes --image-display-duration=inf.
        _clear_audio_files()
        _mpv_cmd("set_property", "demuxer-lavf-o", "")
        _mpv_cmd("set_property", "demuxer-lavf-format", "")
        ok = mpv_loadfile(IDLE_PNG_PATH)
        if ok:
            _mpv_cmd("sub-add", IDLE_ASS_PATH, "select")
        # WH024: never let watch-mode cache props leak into transitions.
        _mpv_cmd("set_property", "cache-pause", "no")
        _mpv_cmd("set_property", "cache-pause-initial", "no")
        _pin_mirror_profile("16MiB", "16MiB")
        _watch_lua_end()
        _stats_cmd(False)
        STATE.screen = "idle"
        if STATE.phase != PHASE_RECOVERING:
            STATE.phase = PHASE_IDLE
        log("mpv -> idle (%s) ok=%s phase=%s" % (reason, ok, STATE.phase))
    _broadcast_snapshot()


def _ambient_retry_if_idle():
    """Retry ambient without reloading the idle card (prevents flicker and
    lets a late photo download or recovered IPC restore the slideshow)."""
    if STATE.casting or STATE.link_active or STATE.link_pending \
            or STATE.screen != "idle":
        return False
    if not STATE.ambient_enabled:
        return False
    with MPV_TRANSITION_LOCK:
        if (STATE.casting or STATE.link_active or STATE.link_pending
                or STATE.screen != "idle"
                or not STATE.ambient_enabled):
            return False
        STATE.phase = PHASE_AMBIENT_STARTING
        if _ambient_try_playlist():
            STATE.ambient_retry_at = 0.0
            STATE.ambient_last_fail = None
            log("mpv -> ambient (retry)")
            return True
        STATE.ambient_last_fail = time.time()
        STATE.ambient_retry_at = time.monotonic()
        STATE.phase = PHASE_RECOVERING
        return False


# ---------------------------------------------------------------- ambient idle (WH026)
# Google Photos public share pages embed everything in an
# AF_initDataCallback({key:'ds:1', ..., data:[...], sideChannel:...})
# block. Research (2026-12-16, reimplemented from the documented
# shape in lefuturiste/google-photos-album-crawler (MIT),
# austenstone/google-photos-scraper, and the defensive JS parser in
# helloseyedjafari/google-photos-homey-widget): the album array is
# data: [.., items, .., [albumId, albumTitle, ..], ..] and a photo
# item is ["<mediaId>", ["<lh3 base url>", width, height, ..],
# <capture ts ms>, ..]. Videos carry non-numeric width/height and
# are skipped by the media-node test. Validated live against public
# albums (38- and 71-photo pages parsed cleanly, https://lh3 URLs
# served =w1920-h1080 JPEGs). No OAuth, no cookies, no credentials.
_AMBIENT_UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
               "AppleWebKit/537.36 (KHTML, like Gecko) "
               "Chrome/126.0 Safari/537.36")


def _ambient_match_bracket(s, open_idx):
    depth = 0
    in_str = False
    quote = ""
    i = open_idx
    while i < len(s):
        ch = s[i]
        if in_str:
            if ch == "\\":
                i += 2
                continue
            if ch == quote:
                in_str = False
            i += 1
            continue
        if ch in "\"'":
            in_str = True
            quote = ch
        elif ch in "[{":
            depth += 1
        elif ch in "]}":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


def _ambient_data_arrays(html):
    arrays = []
    idx = 0
    while True:
        idx = html.find("data:", idx)
        if idx == -1:
            break
        start = html.find("[", idx + 5)
        if start == -1:
            break
        if html[idx + 5:start].strip() != "":
            idx += 5
            continue
        end = _ambient_match_bracket(html, start)
        if end == -1:
            idx += 5
            continue
        try:
            arrays.append(json.loads(html[start:end + 1]))
        except ValueError:
            pass
        idx = end + 1
    return arrays


def _ambient_is_video(node):
    """Explicit video/metadata guard: never download a video as a photo.
    Google Photos share payloads carry video duration in node[9]
    (key 76647426); videos also lack integer photo width/height."""
    if not isinstance(node, list):
        return False
    if len(node) > 9 and isinstance(node[9], dict):
        if "76647426" in node[9]:
            return True
        mime = str(node[9].get("mimeType") or node[9].get("mime") or "").lower()
        if mime.startswith("video/") or mime.startswith("audio/"):
            return True
    if len(node) > 1 and isinstance(node[1], list) and len(node[1]) >= 3:
        if not (isinstance(node[1][1], (int, float))
                and isinstance(node[1][2], (int, float))):
            return True
    url = str(node[1][0]) if (isinstance(node, list) and len(node) > 1
                             and isinstance(node[1], list) and node[1]
                             and isinstance(node[1][0], str)) else ""
    if re.search(r"\.(mp4|mov|m4v|webm|mkv|avi|3gp)(\?|$)", url, re.I):
        return True
    return False


def _ambient_is_media(node):
    return (isinstance(node, list) and len(node) >= 2
            and isinstance(node[0], str)
            and isinstance(node[1], list) and len(node[1]) >= 3
            and isinstance(node[1][0], str)
            and "googleusercontent.com" in node[1][0]
            and not _ambient_is_video(node))


def _ambient_collect(node, out, max_nodes=200000):
    """Iterative (no recursion limit) collect of media nodes."""
    stack = [node]
    seen = 0
    while stack:
        cur = stack.pop()
        if not isinstance(cur, list):
            continue
        seen += 1
        if seen > max_nodes:
            log("ambient: collect node cap %d hit" % max_nodes)
            break
        if _ambient_is_media(cur):
            out.append(cur)
            continue
        for child in reversed(cur):
            if isinstance(child, list):
                stack.append(child)


def _ambient_parse_album(html):
    """-> (title, album_id, [media nodes]) picking the richest data array."""
    best = ("", "", [])
    for arr in _ambient_data_arrays(html):
        if not (isinstance(arr, list) and len(arr) > 3):
            continue
        title = ""
        album_id = ""
        meta = arr[3]
        if isinstance(meta, list) and len(meta) > 1:
            if isinstance(meta[1], str):
                title = meta[1].strip()
            album_id = str(meta[0] or "")
        media = []
        items = arr[1] if len(arr) > 1 and isinstance(arr[1], list) else []
        for it in items:
            if _ambient_is_media(it):
                media.append(it)
        if not media:
            _ambient_collect(arr, media)
        if len(media) > len(best[2]):
            best = (title, album_id, media)
    return best


def _ambient_fetch_page(url):
    req = urllib.request.Request(url, headers={
        "User-Agent": _AMBIENT_UA, "Accept-Language": "en-US,en;q=0.9"})
    with urllib.request.urlopen(req, timeout=30) as resp:
        body = resp.read().decode("utf-8", "replace")
        return body, getattr(resp, "geturl", lambda: url)()


def _ambient_find_continuation(text, current=None):
    clean = text.replace('\\/', '/').replace('\\"', '"')
    tokens = re.findall(r'"([A-Za-z0-9\-_]{60,})"', clean)
    valid = [t for t in tokens if not t.startswith("AF1Q")]
    for tok in reversed(valid):
        if tok != current:
            return tok
    return None


def _ambient_batchexecute(album_id, token, auth_key):
    rpc_url = "https://photos.google.com/_/PhotosUi/data/batchexecute"
    rpc_args = json.dumps([album_id, token, None, auth_key, None])
    f_req = json.dumps([[["snAcKc", rpc_args, None, "generic"]]])
    data = urllib.parse.urlencode({"f.req": f_req}).encode("ascii")
    req = urllib.request.Request(rpc_url, data=data, headers={
        "User-Agent": _AMBIENT_UA, "Content-Type": "application/x-www-form-urlencoded"})
    with urllib.request.urlopen(req, timeout=30) as resp:
        return resp.read().decode("utf-8", "replace")


def _ambient_sized_url(base_url):
    if "drive.google.com" in base_url:
        # Already a Drive thumbnail endpoint; size is carried in the query.
        if "sz=" not in base_url:
            base_url += "&sz=w1920"
        return base_url
    return base_url.split("=")[0] + "=w1920-h1080"


_DRIVE_FILE_RE = re.compile(r"drive\.google\.com/file/d/([A-Za-z0-9_-]{20,})")
_DRIVE_FOLDER_RE = re.compile(r"folders/([A-Za-z0-9_-]{10,})")
_DRIVE_ID_RE = re.compile(r"[?&](?:amp;)?id=([A-Za-z0-9_-]{10,})")
_DRIVE_HREF_RE = re.compile(
    r"(?:file/d/|open\?id=|uc\?[^\"'\s<>]*?[?&]?(?:amp;)?id=)"
    r"([A-Za-z0-9_-]{20,})")
_DRIVE_IMAGE_EXTS = (".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp",
                     ".heic", ".heif", ".tif", ".tiff", ".avif")
_DRIVE_NON_IMAGE_EXTS = (".mp4", ".mov", ".m4v", ".avi", ".mkv", ".webm",
                         ".3gp", ".mpg", ".mpeg", ".ts", ".mp3", ".m4a",
                         ".aac", ".wav", ".flac", ".ogg", ".opus", ".pdf",
                         ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx",
                         ".txt", ".zip", ".rar", ".7z", ".apk", ".exe")
_DRIVE_PUBLIC_ERROR = ("Google Drive folder is not public; share it as "
                       "Anyone with the link")


def _ambient_is_drive_link(url):
    return "drive.google.com" in (url or "")


def _drive_is_image_name(name):
    """True=image ext, False=known non-image ext, None=unknown."""
    low = str(name or "").strip().lower()
    if not low:
        return None
    base = low.split("?", 1)[0]
    if base.endswith(_DRIVE_IMAGE_EXTS):
        return True
    if base.endswith(_DRIVE_NON_IMAGE_EXTS):
        return False
    return None


def _drive_entry_name(html, start, end):
    import html as _html
    chunk = html[max(0, start - 700):min(len(html), end + 900)]
    m = re.search(r'flip-entry-title[^>]*>(.*?)</', chunk, re.S | re.I)
    if not m:
        m = re.search(r'title="([^"]{1,200})"', chunk, re.I)
    if not m:
        m = re.search(r'>([^<>]{1,200}\.[A-Za-z0-9]{2,5})<', chunk)
    if not m:
        return ""
    text = _html.unescape(re.sub(r"<[^>]+>", "", m.group(1)))
    return " ".join(text.split())[:200]


def _ambient_drive_list_images(html):
    """Parse embeddedfolderview HTML -> [(id, name)] for photo files.
    Filters by filename extension BEFORE any download; unnamed entries are
    kept for a pre-download HEAD Content-Type check. No OAuth/cookies."""
    out = []
    seen = set()
    for m in _DRIVE_HREF_RE.finditer(html or ""):
        iid = m.group(1)
        if iid in seen:
            continue
        name = _drive_entry_name(html, m.start(), m.end())
        kind = _drive_is_image_name(name)
        if kind is False:
            log("ambient: drive skipping non-image %s (%s)" % (name[:60], iid[:12]))
            continue
        seen.add(iid)
        out.append((iid, name))
    return out


def _ambient_drive_pick(file_ids, folder_key, limit=250):
    """Unbiased deterministic sample (no duplicates). Same folder -> same
    250 photos across refreshes, so stored items are not re-downloaded."""
    ids = list(dict.fromkeys(str(x) for x in (file_ids or []) if x))
    if len(ids) <= limit:
        return ids
    rnd = random.Random("castpanel-drive:%s" % (folder_key or ""))
    return rnd.sample(ids, limit)


def _ambient_drive_media(url):
    """Public Drive folder/file -> synthetic media nodes (no OAuth).
    Lists the public embeddedfolderview page (all entries), filters to
    photos before download, and applies the <=250 / random-250 policy."""
    file_ids = []
    m = _DRIVE_FILE_RE.search(url)
    if m:
        file_ids.append(m.group(1))
        folder_key = m.group(1)
    else:
        fm = _DRIVE_FOLDER_RE.search(url) or _DRIVE_ID_RE.search(url)
        if not fm:
            raise ValueError("not a Drive folder link")
        folder_key = fm.group(1)
        view = ("https://drive.google.com/embeddedfolderview?id="
                + folder_key + "#list")
        html, final = _ambient_fetch_page(view)
        if ("ServiceLogin" in html or "accounts.google.com/ServiceLogin" in html
                or "Sign in" in html and "flip-entry" not in html):
            raise ValueError(_DRIVE_PUBLIC_ERROR)
        entries = _ambient_drive_list_images(html)
        if not entries and "flip-entry" in html:
            raise ValueError("No photo files found in this Drive folder")
        file_ids = [iid for iid, _name in entries]
    if not file_ids:
        raise ValueError(_DRIVE_PUBLIC_ERROR)
    picked = _ambient_drive_pick(file_ids, folder_key, 250)
    log("ambient: drive %s listed %d photo candidates, selected %d"
        % (folder_key[:12], len(set(file_ids)), len(picked)))
    nodes = []
    for iid in picked:
        nodes.append([iid, [
            "https://drive.google.com/thumbnail?id=" + iid, 0, 0], 0])
    return nodes


def _sanitize_album_dir(title, album_id):
    name = "".join(c if (c.isalnum() or c in " -_") else " "
                   for c in (title or ""))
    name = " ".join(name.split()).strip()[:60]
    return name or ("album-" + (album_id or "shared")[:16])


def _ambient_load_state():
    data = load_json(AMBIENT_INDEX_PATH, {})
    STATE.ambient_enabled = bool(data.get("enabled", False))
    STATE.ambient_links = [str(x) for x in data.get("links", [])
                           if isinstance(x, str) and x.startswith("http")]
    albums = data.get("albums", {})
    STATE.ambient_albums = albums if isinstance(albums, dict) else {}
    STATE.ambient_last_sync = data.get("last_sync")
    STATE.ambient_last_error = data.get("last_error")
    names = data.get("names", {})
    STATE.ambient_names = ({str(k): str(v) for k, v in names.items()}
                           if isinstance(names, dict) else {})
    active = data.get("active")
    if isinstance(active, str):
        active = [active] if active else []
    if not isinstance(active, list):
        active = []
    STATE.ambient_active = [u for u in active
                            if isinstance(u, str)
                            and u in STATE.ambient_links]
    STATE.ambient_smart_rotate = bool(data.get("smart_rotate"))


AMBIENT_SAVE_LOCK = threading.Lock()


def _ambient_save_state():
    with AMBIENT_SAVE_LOCK:
        save_json(AMBIENT_INDEX_PATH, {
            "enabled": STATE.ambient_enabled, "links": STATE.ambient_links,
            "names": STATE.ambient_names, "active": STATE.ambient_active,
            "smart_rotate": STATE.ambient_smart_rotate,
            "albums": STATE.ambient_albums,
            "last_sync": STATE.ambient_last_sync,
            "last_error": STATE.ambient_last_error})


def _ambient_backdrop_path(orig_path):
    """Blur-fill 1920x1080 derivative sitting next to the original."""
    if orig_path.endswith(".jpg"):
        return orig_path[:-4] + ".bg.jpg"
    return orig_path + ".bg.jpg"


def _ambient_photos():
    """[(display_abspath, meta)] for every indexed item whose file
    exists, newest capture first. The display path is the blur-fill
    backdrop derivative when one has been generated, else the
    original. meta: {id, date_ms, album, link, orig, w, h}."""
    out = []
    seen = set()
    for link in STATE.ambient_links:
        alb = STATE.ambient_albums.get(link) or {}
        for it in alb.get("items", []):
            rel = it.get("file") or ""
            path = os.path.join(AMBIENT_DIR, rel)
            if not rel or path in seen or not os.path.isfile(path):
                continue
            seen.add(path)
            bg = _ambient_backdrop_path(path)
            out.append((bg if os.path.isfile(bg) else path,
                        {"id": it.get("id"),
                         "date_ms": it.get("date_ms"),
                         "album": (STATE.ambient_names.get(link)
                                   or alb.get("title") or ""),
                         "link": link, "orig": path,
                         "w": it.get("w"), "h": it.get("h")}))
    out.sort(key=lambda x: x[1]["date_ms"] or 0, reverse=True)
    return out


def _ambient_album_photos(link):
    """Small album-scoped list for the phone's manual rotation page."""
    if link not in STATE.ambient_links:
        return {"photos": []}
    album = STATE.ambient_albums.get(link) or {}
    rows = []
    for item in album.get("items", []):
        rel = item.get("file") or ""
        path = os.path.realpath(os.path.join(AMBIENT_DIR, rel))
        if (not rel or not path.startswith(os.path.realpath(AMBIENT_DIR)
                                           + os.sep)
                or not os.path.isfile(path)):
            continue
        rows.append({"id": str(item.get("id") or ""),
                     "dateMs": item.get("date_ms"),
                     "width": item.get("w"), "height": item.get("h")})
    rows.sort(key=lambda row: row.get("dateMs") or 0, reverse=True)
    return {"photos": rows}


def _ambient_rotate_photo(link, photo_id, degrees=90):
    """Rotate an original by a quarter-turn amount and persist it."""
    degrees = int(degrees or 90) % 360
    if degrees not in (90, 180, 270):
        return {"ok": False, "error": "bad_rotation"}
    if link not in STATE.ambient_links:
        return {"ok": False, "error": "photo_not_found"}
    album = STATE.ambient_albums.get(link) or {}
    item = next((it for it in album.get("items", [])
                 if str(it.get("id") or "") == photo_id), None)
    rel = item.get("file") if item else ""
    root = os.path.realpath(AMBIENT_DIR)
    path = os.path.realpath(os.path.join(root, rel or ""))
    if (not item or not rel or not path.startswith(root + os.sep)
            or not os.path.isfile(path)):
        return {"ok": False, "error": "photo_not_found"}
    tmp = path + ".manual-rotate.tmp.jpg"
    try:
        vf = {90: "transpose=1", 180: "transpose=1,transpose=1",
              270: "transpose=2"}[degrees]
        if not _ffmpeg("-y", "-i", path, "-vf", vf, "-q:v",
                       "3", "-frames:v", "1", tmp):
            return {"ok": False, "error": "rotate_failed"}
        os.replace(tmp, path)
        try:
            os.unlink(path + ".thumb.jpg")
        except OSError:
            pass
        dims = _img_dims(path)
        if dims:
            item["w"], item["h"] = dims
        item["rot_checked"] = True
        try:
            os.unlink(_ambient_backdrop_path(path))
        except OSError:
            pass
        _ambient_save_state()
        if STATE.screen == "ambient" and not STATE.casting \
                and not STATE.link_active:
            to_idle("ambient photo rotated")
        return {"ok": True}
    except Exception as exc:
        log("ambient: manual rotate failed:", exc)
        return {"ok": False, "error": "rotate_failed"}
    finally:
        try:
            os.unlink(tmp)
        except OSError:
            pass


def _ambient_delete_photo(link, photo_id):
    """Delete one indexed photo (original, thumbnail, backdrop) and forget it."""
    if link not in STATE.ambient_links:
        return {"ok": False, "error": "photo_not_found"}
    album = STATE.ambient_albums.get(link) or {}
    item = next((it for it in album.get("items", [])
                 if str(it.get("id") or "") == photo_id), None)
    rel = item.get("file") if item else ""
    root = os.path.realpath(AMBIENT_DIR)
    path = os.path.realpath(os.path.join(root, rel or ""))
    if (not item or not rel or not path.startswith(root + os.sep)
            or not os.path.isfile(path)):
        return {"ok": False, "error": "photo_not_found"}
    for extra in ("", ".thumb.jpg"):
        try:
            os.unlink(path + extra)
        except OSError:
            pass
    try:
        os.unlink(_ambient_backdrop_path(path))
    except OSError:
        pass
    album["items"] = [it for it in album.get("items", [])
                      if str(it.get("id") or "") != photo_id]
    _ambient_save_state()
    if STATE.screen == "ambient" and not STATE.casting and not STATE.link_active:
        to_idle("ambient photo deleted")
    return {"ok": True}


def _ambient_delete_photos(link, ids):
    """Batch delete Pi-local copies for one album (never Google originals).
    Validates every path stays under AMBIENT_DIR (realpath + prefix) and
    removes original + .bg.jpg + .thumb.jpg + temp parts + index entries."""
    link = str(link or "")
    if link not in STATE.ambient_links:
        return {"ok": False, "error": "unknown_album", "deleted": 0,
                "failed": list(ids or [])}
    if not isinstance(ids, (list, tuple)):
        ids = [ids]
    ids = [str(x) for x in ids if str(x or "").strip()]
    ids = list(dict.fromkeys(ids))
    if not ids:
        return {"ok": False, "error": "no_ids", "deleted": 0, "failed": []}
    album = STATE.ambient_albums.get(link) or {}
    root = os.path.realpath(AMBIENT_DIR)
    deleted = []
    failed = []
    remaining = list(album.get("items", []))
    for photo_id in ids:
        item = next((it for it in remaining
                     if str(it.get("id") or "") == photo_id), None)
        if item is None:
            failed.append(photo_id)
            continue
        rel = item.get("file") or ""
        path = os.path.realpath(os.path.join(root, rel or ""))
        if (not rel or not path.startswith(root + os.sep)
                or not os.path.isfile(path)):
            failed.append(photo_id)
            continue
        targets = [path, _ambient_backdrop_path(path),
                   path + ".thumb.jpg", path + ".part",
                   path + ".bg.jpg.tmp.jpg"]
        for target in targets:
            try:
                if os.path.isfile(target) and os.path.realpath(target).startswith(
                        root + os.sep):
                    os.unlink(target)
            except OSError:
                pass
        remaining = [it for it in remaining
                     if str(it.get("id") or "") != photo_id]
        deleted.append(photo_id)
    album["items"] = remaining
    STATE.ambient_albums[link] = album
    try:
        _ambient_save_state()
    except Exception as exc:
        log("ambient delete: save failed: %s" % exc)
    if (deleted and STATE.screen == "ambient" and not STATE.casting
            and not STATE.link_active):
        to_idle("ambient photos deleted")
    log("ambient delete: %d removed, %d failed (%s)"
        % (len(deleted), len(failed), link[:60]))
    return {"ok": len(deleted) > 0 or not failed, "deleted": len(deleted),
            "failed": failed, "deletedIds": deleted}


def _ambient_photo_thumbnail(link, photo_id):
    if link not in STATE.ambient_links:
        return None
    album = STATE.ambient_albums.get(link) or {}
    item = next((it for it in album.get("items", [])
                 if str(it.get("id") or "") == photo_id), None)
    rel = item.get("file") if item else ""
    root = os.path.realpath(AMBIENT_DIR)
    path = os.path.realpath(os.path.join(root, rel or ""))
    if (not item or not rel or not path.startswith(root + os.sep)
            or not os.path.isfile(path)):
        return None
    # Reuse the existing slideshow derivative to avoid scaling 5K originals
    # for each grid tile on the Pi 3.
    source = _ambient_backdrop_path(path)
    if not os.path.isfile(source):
        source = path
    thumb = path + ".thumb.jpg"
    if not os.path.isfile(thumb) and not _ffmpeg(
            "-y", "-i", source, "-vf", "scale=480:-2", "-threads", "1", "-q:v", "7",
            "-frames:v", "1", thumb):
        return None
    try:
        with open(thumb, "rb") as fh:
            return fh.read()
    except OSError:
        return None


def _ambient_photo_bytes(link, photo_id):
    if link not in STATE.ambient_links:
        return None
    album = STATE.ambient_albums.get(link) or {}
    item = next((it for it in album.get("items", [])
                 if str(it.get("id") or "") == photo_id), None)
    rel = item.get("file") if item else ""
    root = os.path.realpath(AMBIENT_DIR)
    path = os.path.realpath(os.path.join(root, rel or ""))
    if (not item or not rel or not path.startswith(root + os.sep)
            or not os.path.isfile(path)):
        return None
    try:
        with open(path, "rb") as fh:
            return fh.read(25 * 1024 * 1024 + 1)
    except OSError:
        return None


def _ambient_photo_path(link, photo_id):
    if link not in STATE.ambient_links:
        return None
    album = STATE.ambient_albums.get(link) or {}
    item = next((it for it in album.get("items", [])
                 if str(it.get("id") or "") == photo_id), None)
    rel = item.get("file") if item else ""
    root = os.path.realpath(AMBIENT_DIR)
    path = os.path.realpath(os.path.join(root, rel or ""))
    return path if item and rel and path.startswith(root + os.sep) \
        and os.path.isfile(path) else None


def _ambient_show_photo(link, photo_id, duration):
    path = _ambient_photo_path(link, photo_id)
    if not path:
        return False, "photo_not_found"
    if STATE.casting or STATE.link_active:
        return False, "tv_busy"
    duration = max(5, min(300, int(duration or 30)))
    with MPV_TRANSITION_LOCK:
        # A cast may have started after the first busy check. Recheck while
        # holding the same lock used by playback transitions.
        if STATE.casting or STATE.link_active:
            return False, "tv_busy"
        _mpv_cmd("set_property", "pause", False)
        _mpv_cmd("set_property", "speed", 1)
        _mpv_cmd("set_property", "loop-file", "inf")
        _mpv_cmd("set_property", "hwdec", "no")
        _mpv_cmd("set_property", "sid", "no")
        if not mpv_loadfile(path):
            return False, "display_failed"
        STATE.ambient_temp_photo_token += 1
        token = STATE.ambient_temp_photo_token
        STATE.screen = "ambient_photo"
        STATE.phase = PHASE_AMBIENT_ACTIVE

    def restore():
        time.sleep(duration)
        if (STATE.ambient_temp_photo_token == token
                and STATE.screen == "ambient_photo"
                and not STATE.casting and not STATE.link_active):
            to_idle("temporary photo finished")

    threading.Thread(target=restore, daemon=True,
                     name="ambient-photo-expiry").start()
    log("ambient temporary photo shown for %ds: %s" %
        (duration, os.path.basename(path)))
    return True, ""


def _img_dims(path):
    try:
        out = subprocess.run(
            ["ffprobe", "-v", "quiet", "-select_streams", "v:0",
             "-show_entries", "stream=width,height", "-of", "csv=p=0",
             path], capture_output=True, text=True, timeout=10).stdout
        w, h = out.strip().split(",")[:2]
        return int(w), int(h)
    except Exception:
        return None


SMARTROT_SOURCE = r"""
import sys
import cv2


def _score(gray, cascade):
    h, w = gray.shape[:2]
    area = float(h * w) or 1.0
    maxw = int(min(h, w) * 0.45)
    faces = cascade.detectMultiScale(gray, scaleFactor=1.05,
                                     minNeighbors=5, minSize=(30, 30),
                                     maxSize=(maxw, maxw))
    return sum(float(fw) * float(fh)
               for _x, _y, fw, fh in faces) / area


def _cascade():
    import os
    for d in ("/usr/share/opencv4/haarcascades/",
              "/usr/share/opencv/haarcascades/",
              "/usr/local/share/opencv4/haarcascades/"):
        p = d + "haarcascade_frontalface_default.xml"
        if os.path.exists(p):
            return cv2.CascadeClassifier(p)
    return None


def main():
    img = cv2.imread(sys.argv[1])
    if img is None:
        print(0)
        return
    h, w = img.shape[:2]
    scale = min(1.0, 960.0 / max(h, w))
    if scale < 1.0:
        img = cv2.resize(img, (int(w * scale), int(h * scale)))
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    cascade = _cascade()
    if cascade is None or cascade.empty():
        print(0)
        return
    s0 = _score(gray, cascade)
    s_cw = _score(cv2.rotate(gray, cv2.ROTATE_90_CLOCKWISE), cascade)
    s_ccw = _score(cv2.rotate(gray, cv2.ROTATE_90_COUNTERCLOCKWISE),
                   cascade)
    if s_cw >= 0.02 and s_cw > 2.5 * s0 and s_cw >= 1.8 * s_ccw:
        print(1)
    elif s_ccw >= 0.02 and s_ccw > 2.5 * s0 and s_ccw >= 1.8 * s_cw:
        print(2)
    else:
        print(0)


main()
"""


def _ambient_smartrot_path():
    return os.path.join(os.path.dirname(os.path.abspath(__file__)),
                        "smartrot.py")


def _ambient_smart_available():
    """True when the python3+cv2 face-detection helper can run.
    Probed once and cached on STATE for the process lifetime."""
    cached = getattr(STATE, "_smartrot_available", None)
    if cached is not None:
        return cached
    ok = False
    try:
        helper = _ambient_smartrot_path()
        with open(helper, "w") as fh:
            fh.write(SMARTROT_SOURCE)
        probe = subprocess.run(
            ["python3", "-c", "import cv2; print(cv2.__version__)"],
            capture_output=True, text=True, timeout=30)
        ok = probe.returncode == 0
    except Exception as exc:
        log("ambient: smart-rotate probe failed:", exc)
    STATE._smartrot_available = ok
    log("ambient: smart-rotate face detection %s"
        % ("available" if ok else "UNAVAILABLE (python3+cv2 missing)"))
    return ok


def _ambient_smart_detect(path):
    """Face-direction test: 1 = needs 90 CW, 2 = needs 90 CCW,
    0 = upright or no confident face. None when helper unavailable."""
    if not _ambient_smart_available():
        return None
    try:
        proc = subprocess.run(
            ["python3", _ambient_smartrot_path(), path],
            capture_output=True, text=True, timeout=60)
        if proc.returncode != 0:
            STATE._smartrot_available = False
            log("ambient: smart-rotate helper crashed rc=%d"
                % proc.returncode)
            return None
        out = (proc.stdout or "").strip().splitlines()
        direction = int(out[-1]) if out else 0
        return direction if direction in (1, 2) else 0
    except Exception as exc:
        log("ambient: smart-rotate detect failed:", exc)
        return None


def _ambient_fix_rotation(path, node_w=None, node_h=None):
    """Smart auto-rotate (owner toggle): Google's sized derivatives
    carry no EXIF orientation, so sideways photos are detected by
    finding which 90-degree orientation makes a face upright."""
    if not STATE.ambient_smart_rotate:
        return False
    direction = _ambient_smart_detect(path)
    if direction not in (1, 2):
        return False
    tmp = path + ".rot.tmp.jpg"
    if _ffmpeg("-i", path, "-vf", "transpose=dir=%d" % direction,
               "-q:v", "3", "-frames:v", "1", tmp):
        os.replace(tmp, path)
        try:
            os.unlink(_ambient_backdrop_path(path))
        except OSError:
            pass
        log("ambient: smart-rotated %s dir=%d" % (os.path.basename(path),
                                                  direction))
        return True
    return False

def _ambient_ensure_backdrop(path):
    """Generate the blur-fill 1920x1080 TV frame for one photo: the
    picture blown up, Gaussian-blurred and darkened as the backdrop,
    the sharp picture fitted whole on top — no black bars, the
    music-card treatment. No-op when it already exists."""
    bg = _ambient_backdrop_path(path)
    if os.path.isfile(bg):
        return False
    graph = ("[0:v]split=2[bgs][fgs];"
             "[bgs]scale=1920:1080:force_original_aspect_ratio=increase,"
             "crop=1920:1080,gblur=sigma=30,eq=brightness=-0.42:"
             "saturation=0.85[bg];"
             "[fgs]scale=1920:1080:force_original_aspect_ratio=decrease[fg];"
             "[bg][fg]overlay=(W-w)/2:(H-h)/2,format=yuv420p[out]")
    tmp = bg + ".tmp.jpg"
    if _ffmpeg("-i", path, "-filter_complex", graph, "-map", "[out]",
               "-q:v", "4", "-frames:v", "1", tmp):
        os.replace(tmp, bg)
        return True
    try:
        os.unlink(tmp)
    except OSError:
        pass
    return False


def _ambient_backdrop_pass():
    """One-time-per-boot sweep: auto-rotate any sideways originals
    and generate blur-fill backdrops for photos that lack them.
    Runs on its own thread so refresh/slideshow never wait on it."""
    if getattr(STATE, "ambient_pass_running", False):
        return
    STATE.ambient_pass_running = True
    try:
        seen = set()
        targets = []
        for link in list(STATE.ambient_links):
            alb = STATE.ambient_albums.get(link) or {}
            for it in alb.get("items", []):
                rel = it.get("file") or ""
                path = os.path.join(AMBIENT_DIR, rel)
                if rel and path not in seen and os.path.isfile(path):
                    seen.add(path)
                    targets.append((path, it))
        made = fixed = scanned = 0
        for path, it in targets:
            if (STATE.ambient_smart_rotate and not it.get("rot_checked")
                    and _ambient_smart_available()):
                if _ambient_fix_rotation(path, it.get("w"), it.get("h")):
                    fixed += 1
                it["rot_checked"] = True
                scanned += 1
            if _ambient_ensure_backdrop(path):
                made += 1
                if made % 25 == 0:
                    log("ambient backdrop pass: %d/%d done"
                        % (made, len(targets)))
        log("ambient backdrop pass done: %d generated, %d rotated "
            "(%d photos)" % (made, fixed, len(targets)))
        if fixed or scanned:
            _ambient_save_state()
        if STATE.screen == "ambient":
            to_idle("ambient backdrops ready")
    except Exception as exc:
        log("ambient backdrop pass failed:", exc)
    finally:
        STATE.ambient_pass_running = False


def _ambient_backdrop_pass_async():
    threading.Thread(target=_ambient_backdrop_pass, daemon=True,
                     name="ambient-backdrop").start()


def _ambient_play_photos():
    """Photos for the slideshow: only the selected albums when the
    owner ticked any (checkboxes in the app), else every album."""
    photos = _ambient_photos()
    if STATE.ambient_active:
        sel = [p for p in photos if p[1]["link"] in STATE.ambient_active]
        if sel:
            return sel
    return photos


def _ambient_download(url, dest, tries=3):
    """Stream one photo to disk with bounded RAM, retries/backoff, .part
    cleanup and a pre-write free-space guard."""
    tmp = dest + ".part"
    last = None
    for attempt in range(max(1, int(tries or 1))):
        total = 0
        try:
            free = shutil.disk_usage(os.path.dirname(dest) or ".").free
            if free < 32 * 1024 * 1024:
                raise OSError("low_disk_space")
            req = urllib.request.Request(url, headers={"User-Agent": _AMBIENT_UA})
            with urllib.request.urlopen(req, timeout=30) as resp, \
                    open(tmp, "wb") as fh:
                ctype = (resp.headers.get("Content-Type") or "").lower()
                if ctype and (ctype.startswith("video/")
                              or ctype.startswith("audio/")
                              or ctype.startswith("text/html")):
                    raise ValueError("not_an_image:%s" % ctype[:40])
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > 25 * 1024 * 1024:
                        raise ValueError("photo_exceeds_25MB")
                    fh.write(chunk)
            os.replace(tmp, dest)
            return total
        except Exception as exc:
            last = exc
            try:
                os.unlink(tmp)
            except OSError:
                pass
            if attempt + 1 < max(1, int(tries or 1)):
                time.sleep(min(4.0, 0.8 * (attempt + 1)))
    raise last if last is not None else OSError("download_failed")


def _ambient_cleanup_parts():
    """Remove stale interrupted .part/.tmp files older than 10 minutes."""
    cutoff = time.time() - 600
    try:
        for root, _dirs, files in os.walk(AMBIENT_DIR):
            for name in files:
                if not (name.endswith(".part") or ".tmp." in name
                        or name.endswith(".tmp")):
                    continue
                path = os.path.join(root, name)
                try:
                    if os.path.getmtime(path) < cutoff:
                        os.unlink(path)
                except OSError:
                    pass
    except OSError:
        pass


def _ambient_prune():
    """LRU by capture date: drop oldest files until within caps."""
    while True:
        photos = _ambient_photos()
        total_bytes = sum(os.path.getsize(p) for p, _ in photos)
        if len(photos) <= AMBIENT_MAX_PHOTOS and total_bytes <= AMBIENT_MAX_BYTES:
            return
        if not photos:
            return
        path, meta = photos[-1]  # oldest (list is newest-first)
        orig = meta.get("orig") or path
        try:
            os.unlink(orig)
        except OSError:
            return
        try:
            os.unlink(_ambient_backdrop_path(orig))
        except OSError:
            pass
        alb = STATE.ambient_albums.get(meta["link"]) or {}
        alb["items"] = [it for it in alb.get("items", [])
                         if os.path.join(AMBIENT_DIR, it.get("file") or "") != orig]
        log("ambient prune: removed %s (caps %d photos / %d MB)"
            % (path, AMBIENT_MAX_PHOTOS, AMBIENT_MAX_BYTES // (1024 * 1024)))


def _ambient_refresh_inner():
    _ambient_cleanup_parts()
    candidates = []  # (date_ms, link, album_dir, node)
    for link in list(STATE.ambient_links):
        alb = STATE.ambient_albums.setdefault(link, {"items": []})
        is_drive = _ambient_is_drive_link(link)
        try:
            if is_drive:
                media = _ambient_drive_media(link)
                title, album_id, final_url, html = "", "drive", link, ""
            else:
                html, final_url = _ambient_fetch_page(link)
                title, album_id, media = _ambient_parse_album(html)
        except urllib.error.HTTPError as exc:
            alb["error"] = AMBIENT_LINK_ERROR
            alb["error_at"] = time.time()
            log("ambient: %s -> HTTP %s (%s)" % (link[:60], exc.code, AMBIENT_LINK_ERROR))
            continue
        except Exception as exc:
            alb["error"] = str(exc)[:160]
            alb["error_at"] = time.time()
            log("ambient: fetch %s failed: %s" % (link[:60], exc))
            continue
        if not media:
            alb["error"] = AMBIENT_LINK_ERROR
            alb["error_at"] = time.time()
            log("ambient: %s parsed 0 photos (%s)" % (link[:60], AMBIENT_LINK_ERROR))
            continue
        if title:
            alb["title"] = title
        elif not alb.get("title"):
            alb["title"] = "Shared album"
        if album_id:
            alb["album_id"] = album_id
        alb["error"] = None
        alb["error_at"] = 0
        if is_drive:
            alb["photos_on_page"] = len(media)
            alb["skipped"] = 0
        # Explicit metadata filter: drop videos/non-photos before download.
        if not is_drive:
            filtered = []
            skipped = 0
            for node in media:
                if _ambient_is_video(node):
                    skipped += 1
                    log("ambient: skipping video %s" % str(node[0])[:24])
                    continue
                filtered.append(node)
            media = filtered
            alb["photos_on_page"] = len(media)
            alb["skipped"] = skipped
            if not media:
                alb["error"] = AMBIENT_LINK_ERROR
                alb["error_at"] = time.time()
                log("ambient: %s had no photos after video filter" % link[:60])
                continue
        # Follow Google Photos batchexecute pagination so large albums
        # (beyond the ~100-300 photos in the first embedded chunk) are
        # fully indexed. Best-effort: any failure keeps page-1 results.
        parsed_url = urllib.parse.urlparse(final_url)
        path_parts = parsed_url.path.split("/")
        if (not album_id and len(path_parts) > 2
                and path_parts[1] == "share"):
            album_id = path_parts[2]
        auth_key = (urllib.parse.parse_qs(parsed_url.query).get("key") or [""])[0]
        all_media = list(media)
        seen_ids = {str(n[0]) for n in all_media}
        token = None if is_drive else _ambient_find_continuation(html, None)
        if album_id and token:
            while token:
                try:
                    resp_text = _ambient_batchexecute(album_id, token, auth_key)
                except Exception as exc:
                    log("ambient: pagination %s failed: %s" % (link[:60], exc))
                    break
                new_nodes = []
                try:
                    data = json.loads(resp_text.lstrip(")]}'\n "))
                except ValueError:
                    data = None
                if isinstance(data, (list, dict)):
                    _ambient_collect(data, new_nodes)
                added = 0
                for node in new_nodes:
                    if not _ambient_is_media(node):
                        continue
                    if str(node[0]) in seen_ids:
                        continue
                    seen_ids.add(str(node[0]))
                    all_media.append(node)
                    added += 1
                new_token = _ambient_find_continuation(resp_text, token)
                if (not new_token or new_token == token or added == 0):
                    break
                token = new_token
        media = all_media
        alb["fetched"] = time.time()
        alb["total_on_page"] = len(media)
        album_dir = _sanitize_album_dir(alb.get("title"), album_id)
        known = {str(it.get("id")): it for it in alb.get("items", [])}
        for node in media:
            iid = str(node[0])
            ts = node[2] if len(node) > 2 and isinstance(node[2], (int, float)) else None
            if iid in known:
                if ts is not None:
                    known[iid]["date_ms"] = int(ts)
                if (isinstance(node[1], list) and len(node[1]) > 2
                        and isinstance(node[1][1], int)
                        and isinstance(node[1][2], int)):
                    known[iid]["w"], known[iid]["h"] = node[1][1], node[1][2]
                continue
            candidates.append((int(ts) if ts else 0, link, album_dir, node))
        log("ambient: %s (%r) %d photos indexed"
            % (link[:60], alb.get("title"), len(media)))
    # Newest first so the storage cap keeps the most recent shots.
    candidates.sort(key=lambda c: c[0], reverse=True)
    STATE.ambient_progress = {"done": 0, "total": len(candidates)}
    have = _ambient_photos()
    have_bytes = sum(os.path.getsize(p) for p, _ in have)
    have_count = len(have)
    saved_since = 0
    for _ts, link, album_dir, node in candidates:
        STATE.ambient_progress["done"] += 1
        if have_count >= AMBIENT_MAX_PHOTOS or have_bytes >= AMBIENT_MAX_BYTES:
            log("ambient: storage cap reached (%d photos, %d bytes); "
                "%d more indexed later"
                % (have_count, have_bytes,
                   STATE.ambient_progress["total"] - STATE.ambient_progress["done"]))
            break
        try:
            if shutil.disk_usage(AMBIENT_DIR).free < 64 * 1024 * 1024:
                log("ambient: low disk space; stopping downloads")
                break
        except OSError:
            pass
        iid = str(node[0])
        rel = "%s/%s.jpg" % (album_dir, iid)
        dest = os.path.join(AMBIENT_DIR, rel)
        url = _ambient_sized_url(node[1][0])
        if _ambient_is_video(node):
            log("ambient: skipping video %s before download" % iid[:24])
            continue
        n = 0
        reused = False
        if os.path.isfile(dest) and os.path.getsize(dest) > 0:
            # Interrupted earlier refresh already fetched this photo.
            reused = True
            n = os.path.getsize(dest)
        if not reused:
            # Photo-only guard: never store non-image content (videos, docs).
            try:
                req = urllib.request.Request(url, method="HEAD",
                                           headers={"User-Agent": _AMBIENT_UA})
                with urllib.request.urlopen(req, timeout=15) as resp:
                    ctype = (resp.headers.get("Content-Type") or "").lower()
                if ctype and not ctype.startswith("image/"):
                    log("ambient: skipping non-image %s (%s)" % (iid, ctype))
                    continue
            except Exception:
                pass
            try:
                os.makedirs(os.path.dirname(dest), exist_ok=True)
                n = _ambient_download(url, dest)
            except Exception as exc:
                log("ambient: download %s failed: %s" % (iid, exc))
                time.sleep(0.05)
                continue
        # Reject anything that is not a real still image (video posters,
        # animated content, documents). JPEG/PNG/GIF/WebP magic bytes only.
        try:
            with open(dest, "rb") as fh:
                head = fh.read(12)
            is_img = (head[:2] == bytes([0xFF, 0xD8])
                      or head[:8] == bytes([0x89,0x50,0x4E,0x47,0x0D,0x0A,0x1A,0x0A])
                      or head[:6] in (b"GIF87a", b"GIF89a")
                      or (head[:4] == b"RIFF" and head[8:12] == b"WEBP"))
            if not is_img:
                try:
                    os.unlink(dest)
                except OSError:
                    pass
                log("ambient: skipping non-image bytes %s" % iid[:24])
                continue
        except Exception:
            time.sleep(0.05)
            continue
        ts = node[2] if len(node) > 2 and isinstance(node[2], (int, float)) else None
        nw = node[1][1] if isinstance(node[1], list) and len(node[1]) > 2 else None
        nh = node[1][2] if isinstance(node[1], list) and len(node[1]) > 2 else None
        _ambient_fix_rotation(dest, nw, nh)
        _ambient_ensure_backdrop(dest)
        _item = {"id": iid, "file": rel,
                 "date_ms": int(ts) if ts else None,
                 "w": nw if isinstance(nw, int) else None,
                 "h": nh if isinstance(nh, int) else None}
        if STATE.ambient_smart_rotate and _ambient_smart_available():
            _item["rot_checked"] = True
        STATE.ambient_albums[link].setdefault("items", []).append(_item)
        have_count += 1
        have_bytes += n
        saved_since += 1
        if saved_since >= 10:
            saved_since = 0
            try:
                _ambient_save_state()
            except Exception:
                pass
        # Yield to playback/control threads between photo processing.
        time.sleep(0.02)
    _ambient_prune()
    STATE.ambient_last_sync = time.time()
    STATE.ambient_last_error = None
    STATE.ambient_last_fail = None
    photos = _ambient_photos()
    try:
        free_mb = shutil.disk_usage(AMBIENT_DIR).free // (1024 * 1024)
    except OSError:
        free_mb = -1
    log("ambient refresh done: %d photos, %d bytes, disk free %d MB "
        "(caps %d photos / %d MB)"
        % (len(photos), sum(os.path.getsize(p) for p, _ in photos), free_mb,
           AMBIENT_MAX_PHOTOS, AMBIENT_MAX_BYTES // (1024 * 1024)))


def _ambient_refresh(reason):
    if STATE.ambient_refreshing:
        return
    STATE.ambient_refreshing = True
    try:
        log("ambient refresh start (%s): %d link(s)"
            % (reason, len(STATE.ambient_links)))
        _ambient_refresh_inner()
    except MemoryError:
        STATE.ambient_last_error = "low_memory"
        log("ambient refresh failed: low memory")
    except Exception as exc:
        STATE.ambient_last_error = str(exc)[:200]
        log("ambient refresh failed:", exc)
    finally:
        STATE.ambient_refreshing = False
        try:
            _ambient_save_state()
        except Exception:
            pass
        if (STATE.screen == "ambient" and not STATE.casting
                and not STATE.link_active):
            to_idle("ambient refreshed (%s)" % reason)


def _ambient_kick(reason):
    if STATE.ambient_refreshing:
        return False
    threading.Thread(target=_ambient_refresh, args=(reason,),
                     daemon=True, name="ambient-refresh").start()
    return True


def _ass_rect(x, y, w, h, alpha_hex, color="000000"):
    """ASS drawing rectangle (top-left anchored)."""
    return (
        "{\\an7\\pos(%d,%d)\\p1\\1c&H%s&\\1a&H%s&\\bord0\\shad0}"
        "m 0 0 l %d 0 l %d %d l 0 %d{\\p0}"
        % (x, y, color, alpha_hex, w, w, h, h)
    )


def render_ambient_ass(path, state, meta=None, index=None, total=None,
                       weather=None):
    """1920x1080 slideshow overlay: brand mark top-left, pairing-code
    chip top-right (always visible so a new phone can pair), photo
    date/album/counter bottom-left, weather bottom-right when known.
    Rewritten atomically by the OSD loop only when a displayed value
    changes."""
    def esc(s):
        return (str(s).replace("\\", " ").replace("{", "")
                .replace("}", "").replace("\n", " "))

    events = []
    # Top-left wordmark.
    events.append(
        "Dialogue: 0,0:00:00.00,9:59:59.00,Brand,,0,0,0,,"
        "{\\pos(84,46)\\an7\\fs24\\b1\\fsp3\\1c&HFFFFFF&}CASTPANEL")
    # Top-right pairing block (no box background): Pi IP above the
    # pairing label, then the code, right-aligned.
    events.append(
        "Dialogue: 0,0:00:00.00,9:59:59.00,Chip,,0,0,0,,"
        "{\\an9\\pos(1872,36)\\fs16\\1c&HBBBBBB&}%s" % esc(primary_ip()))
    events.append(
        "Dialogue: 0,0:00:00.00,9:59:59.00,Chip,,0,0,0,,"
        "{\\an9\\pos(1872,66)\\fs15\\fsp2\\1c&HD8B49F&}PAIR WITH PHONE")
    digits = " ".join(list(str(state.pair_code)))
    events.append(
        "Dialogue: 0,0:00:00.00,9:59:59.00,Chip,,0,0,0,,"
        "{\\an9\\pos(1872,92)\\fs34\\b1\\fsp1\\1c&HFFFFFF&}%s" % esc(digits))
    # Bottom-left photo info.
    date = ""
    if meta and meta.get("date_ms"):
        date = datetime.datetime.fromtimestamp(
            meta["date_ms"] / 1000.0).strftime("%d %b %Y")
    album = esc((meta or {}).get("album") or "")
    counter = ("%d / %d" % (index, total)) if index and total else ""
    sub = " \u00b7 ".join(x for x in (album, counter) if x)
    if date:
        events.append(
            "Dialogue: 0,0:00:00.00,9:59:59.00,Info,,0,0,0,,"
            "{\\pos(84,936)\\an7\\fs42\\b1\\1c&HFFFFFF&}%s" % esc(date))
    if sub:
        events.append(
            "Dialogue: 0,0:00:00.00,9:59:59.00,Info,,0,0,0,,"
            "{\\pos(84,996)\\an7\\fs26\\1c&HE4E9F2&\\fsp1}%s" % sub)
    # Bottom-right corner: weather only (no local-time fallback).
    if weather:
        events.append(
            "Dialogue: 0,0:00:00.00,9:59:59.00,Temp,,0,0,0,,"
            "{\\pos(1836,948)\\an9\\fs18\\fsp2\\1c&HD8B49F&}WEATHER")
        events.append(
            "Dialogue: 0,0:00:00.00,9:59:59.00,Temp,,0,0,0,,"
            "{\\pos(1836,980)\\an9\\fs32\\b1\\1c&HFFFFFF&}%s" % esc(weather))
    content = """[Script Info]
ScriptType: v4.00+
PlayResX: 1920
PlayResY: 1080
ScaledBorderAndShadow: yes
WrapStyle: 2

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Code,DejaVu Sans,26,&H00FFFFFF,&H000000FF,&HAA000000,&H64000000,-1,0,0,0,100,100,0,0,1,2,2,9,36,36,20,1
Style: Info,DejaVu Sans,42,&H00FFFFFF,&H000000FF,&H00000000,&H64000000,-1,0,0,0,100,100,0,0,1,0,0,7,36,36,30,1
Style: Temp,DejaVu Sans,32,&H00FFFFFF,&H000000FF,&H00000000,&H64000000,-1,0,0,0,100,100,0,0,1,0,0,3,36,36,34,1
Style: Brand,DejaVu Sans,24,&H00FFFFFF,&H000000FF,&H00000000,&H64000000,-1,0,0,0,100,100,0,0,1,0,0,7,36,36,30,1
Style: Chip,DejaVu Sans,18,&H00FFFFFF,&H000000FF,&H00000000,&H64000000,-1,0,0,0,100,100,0,0,1,2,2,9,36,36,30,1
Style: Scrim,DejaVu Sans,20,&H00000000,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
%s""" % "\n".join(events)
    _tmp = path + ".tmp"
    with open(_tmp, "w", encoding="utf-8") as fh:
        fh.write(content)
    os.replace(_tmp, path)


def _ambient_props_off():
    """Undo every ambient-only mpv property (called on every path
    back to connecting/live/idle-card so slideshow settings never
    leak into mirror or Watch playback)."""
    _mpv_cmd("set_property", "loop-playlist", "no")
    _mpv_cmd("set_property", "image-display-duration", "inf")
    _mpv_cmd("set_property", "osd-align-y", "top")
    _mpv_cmd("set_property", "osd-duration", 5000)
    _mpv_cmd("set_property", "vf", [])
    _mpv_cmd("set_property", "osd-msg1", "")
    _mpv_cmd("set_property", "video-zoom", 0)


def _ambient_try_playlist():
    """WH026 idle: load the downloaded photos as an mpv image
    playlist (8 s each, looped). Runs under MPV_TRANSITION_LOCK
    from to_idle; False -> caller falls back to the pairing card.
    Verifies the real playlist count before declaring success."""
    if (not STATE.ambient_enabled or STATE.casting or STATE.link_active
            or STATE.link_pending):
        STATE.ambient_order = None
        return False
    if not getattr(STATE, "mpv_up", False):
        STATE.ambient_order = None
        return False
    photos = _ambient_play_photos()
    if not photos:
        STATE.ambient_order = None
        return False
    STATE.phase = PHASE_AMBIENT_STARTING
    # Shuffle the play order on every start (even with one album), so
    # each restart or slide-show restart gives a different sequence.
    # The shuffled order is cached so the OSD counter matches mpv.
    import random as _random
    if len(photos) > 1:
        photos = photos[:]
        _random.SystemRandom().shuffle(photos)
    STATE.ambient_order = [p for p, _m in photos]
    _mpv_cmd("set_property", "pause", False)
    _mpv_cmd("set_property", "speed", 1)
    _set_loop(False)
    _mpv_cmd("set_property", "loop-playlist", "inf")
    _mpv_cmd("set_property", "image-display-duration", 8)
    _mpv_cmd("set_property", "osd-align-x", "left")
    _mpv_cmd("set_property", "osd-align-y", "bottom")
    _mpv_cmd("set_property", "osd-margin-y", 12)
    _mpv_cmd("set_property", "osd-duration", 0)
    _clear_audio_files()
    _mpv_cmd("set_property", "demuxer-lavf-o", "")
    _mpv_cmd("set_property", "demuxer-lavf-format", "")
    _mpv_cmd("set_property", "cache-pause", "no")
    _mpv_cmd("set_property", "cache-pause-initial", "no")
    _pin_mirror_profile("16MiB", "16MiB")
    # Still images render one frame at t=0, so time-based fade filters
    # hold alpha 0 and show black. Clear any leftover vf instead.
    _mpv_cmd("set_property", "vf", [])
    first = photos[0][0]
    # Field (2026-12-16): right after the set_property burst the IPC
    # socket intermittently backpressures (EAGAIN on send) and the
    # loadfile never lands. Replace-loadfile is idempotent, so retry
    # until mpv's path property confirms our file is current.
    loaded = False
    for _attempt in range(6):
        mpv_loadfile(first)
        if _mpv_get("path") == first:
            loaded = True
            break
        time.sleep(0.4)
    if not loaded:
        log("ambient: loadfile did not take (path=%r)" % _mpv_get("path"))
        STATE.ambient_order = None
        STATE.phase = PHASE_RECOVERING
        return False
    # Same backpressure can eat appends: top up until mpv confirms every
    # photo is in the playlist. Do not trust sends alone (field: 170/254).
    count = 0
    for _attempt in range(10):
        count = _mpv_get("playlist-count") or 0
        if count >= len(photos):
            break
        for path, _meta in photos[count:]:
            _mpv_cmd("loadfile", path, "append")
        time.sleep(0.25)
    if count < len(photos):
        # One clean rebuild: drops any partial/duplicate playlist state.
        log("ambient: playlist incomplete %d/%d; rebuilding"
            % (count, len(photos)))
        if mpv_loadfile(first):
            time.sleep(0.4)
            for path, _meta in photos[1:]:
                _mpv_cmd("loadfile", path, "append")
            time.sleep(0.5)
        count = _mpv_get("playlist-count") or 0
    if count < len(photos):
        log("ambient: playlist verification failed %d/%d"
            % (count, len(photos)))
        STATE.ambient_order = None
        STATE.phase = PHASE_RECOVERING
        return False
    # Desired state may have changed while IPC was loading (toggle OFF or
    # RTSP PLAY started). The lock owner reconciles; do not report success.
    if (not STATE.ambient_enabled or STATE.casting or STATE.link_active
            or STATE.link_pending):
        STATE.ambient_order = None
        STATE.phase = PHASE_RECOVERING
        return False
    try:
        _mpv_cmd("set_property", "osd-msg1", "")
        render_ambient_ass(AMBIENT_ASS_PATH, STATE,
                           weather=_ambient_weather())
        _mpv_cmd("sub-add", AMBIENT_ASS_PATH, "select")
    except Exception as exc:
        log("ambient: ASS overlay failed:", exc)
    _watch_lua_end()
    _stats_cmd(False)
    STATE.screen = "ambient"
    STATE.phase = PHASE_AMBIENT_ACTIVE
    log("ambient playlist: %d photos (verified %d), 8s each, loop-playlist=inf"
        % (len(photos), count))
    return True


def _ambient_meta_for_path(path):
    for p, meta in _ambient_photos():
        if p == path or meta.get("orig") == path:
            return meta
    return {}


def _ambient_weather():
    """Local temperature from wttr.in for AMBIENT_WEATHER_CITY,
    refreshed hourly and cached on STATE. Returns e.g.
    '28\u00b0C \u00b7 Nerul', the last good value, or None.
    Failed lookups back off for 10 min so an offline Pi never blocks
    the 0.5 s overlay loop on a 5 s timeout."""
    now = time.time()
    if STATE.weather_text and now - STATE.weather_at < 3600:
        return STATE.weather_text
    if STATE.weather_fail_at and now - STATE.weather_fail_at < 60:
        return STATE.weather_text
    try:
        url = "https://wttr.in/" + AMBIENT_WEATHER_CITY + "?format=j1"
        req = urllib.request.Request(url, headers={"User-Agent": "curl/8"})
        with urllib.request.urlopen(req, timeout=5) as resp:
            payload = json.loads(resp.read().decode("utf-8", "replace"))
        temp = payload["current_condition"][0]["temp_C"]
        STATE.weather_text = "%s\u00b0C \u00b7 %s" % (
            int(temp), AMBIENT_WEATHER_CITY)
        STATE.weather_at = now
        STATE.weather_fail_at = 0.0
    except Exception:
        STATE.weather_fail_at = now
    return STATE.weather_text


def _ambient_osd_loop():
    """While the slideshow is on screen: keep the structured ASS
    overlay current — re-render on photo change, pairing-code
    rotation, pair-state change, or an hourly weather refresh.
    (The old osd-msg1 plain-text line is gone; ASS carries it.)"""
    last_key = None
    idle_since = None
    while True:
        time.sleep(0.5)
        try:
            if STATE.screen != "ambient":
                last_key = None
                idle_since = None
                STATE.ambient_order = None
                # Recover automatically when ambient is desired, photos exist,
                # and no playback owns the TV. Bounded retry; no flicker.
                if (STATE.ambient_enabled and STATE.screen == "idle"
                        and not STATE.casting and not STATE.link_active
                        and not STATE.link_pending
                        and time.monotonic() - getattr(STATE, "ambient_retry_at", 0.0)
                        >= AMBIENT_RETRY_SECONDS):
                    _ambient_retry_if_idle()
                continue
            if (STATE.link_pending or STATE.link_active or STATE.casting):
                last_key = None
                idle_since = None
                continue
            path = _mpv_get("path")
            if not path:
                # Field (2026-12-25): TV off -> HDMI disconnect drops mpv to
                # idle; turning the TV back on leaves screen="ambient" with
                # an empty mpv (preview 503 forever). Reload the slideshow
                # once the display is connected again, throttled so a TV that
                # is still off does not spin.
                now_m = time.monotonic()
                if idle_since is None:
                    idle_since = now_m
                if (now_m - idle_since >= 2.0
                        and _display_connected()
                        and _mpv_get("idle-active") is True
                        and STATE.ambient_enabled
                        and not STATE.link_pending
                        and not STATE.link_active
                        and not STATE.casting
                        and now_m - getattr(STATE, "ambient_idle_retry_at", 0.0)
                        >= AMBIENT_RETRY_SECONDS):
                    STATE.ambient_idle_retry_at = now_m
                    idle_since = None
                    log("ambient playback lost (mpv idle); reloading slideshow")
                    to_idle("ambient playback lost")
                    last_key = None
                    continue
                last_key = None
                continue
            idle_since = None
            # Only paint the slideshow ASS over an actual slideshow photo.
            # A stream/idle card path here means a link start is mid-flight:
            # sub-adding the pairing-code ASS over video was field bug
            # 2026-12-24 ("TV only shows the pairing code").
            if not path or not str(path).startswith(AMBIENT_DIR):
                last_key = None
                continue
            meta = _ambient_meta_for_path(path)
            if not meta:
                last_key = None
                continue
            weather = _ambient_weather()
            index = total = None
            if path:
                order = getattr(STATE, "ambient_order", None)
                if order:
                    total = len(order)
                    if path in order:
                        index = order.index(path) + 1
                    elif meta.get("orig") in order:
                        index = order.index(meta["orig"]) + 1
                else:
                    photos = _ambient_play_photos()
                    total = len(photos)
                    for i, (p, _m) in enumerate(photos):
                        if p == path or _m.get("orig") == path:
                            index = i + 1
                            break
            key = (path, STATE.pair_code, STATE.paired, weather,
                   meta.get("album"), meta.get("date_ms"), index, total)
            if key == last_key:
                continue
            if (STATE.link_pending or STATE.link_active or STATE.casting
                    or STATE.screen != "ambient"):
                last_key = None
                continue
            last_key = key
            render_ambient_ass(AMBIENT_ASS_PATH, STATE, meta, index,
                               total, weather)
            tracks = _mpv_get("track-list") or []
            has_sub = any(isinstance(t, dict) and t.get("type") == "sub"
                          and t.get("selected") for t in tracks)
            if has_sub:
                _mpv_cmd("sub-reload")
            else:
                _mpv_cmd("sub-add", AMBIENT_ASS_PATH, "select")
        except Exception:
            pass


def _pi_temp_c():
    """SoC temperature via vcgencmd, cached 10 s (None off-Pi)."""
    now = time.time()
    if STATE.pi_temp_c is not None and now - STATE.pi_temp_at < 10:
        return STATE.pi_temp_c
    STATE.pi_temp_at = now
    try:
        out = subprocess.run(["vcgencmd", "measure_temp"],
                             capture_output=True, text=True, timeout=3).stdout
        m = re.search(r"temp=([0-9.]+)", out or "")
        STATE.pi_temp_c = float(m.group(1)) if m else None
    except Exception:
        STATE.pi_temp_c = None
    return STATE.pi_temp_c


def _pi_stats():
    """Whole-Pi snapshot for the app's Pi stats section: CPU %, load,
    memory/swap, root-disk storage, network totals + rates (non-lo),
    uptime, SoC temp, PSU throttling, model. procfs reads, 1 s cache;
    each field degrades to None individually when unavailable."""
    now = time.time()
    if STATE.pi_stats_cache and now - STATE.pi_stats_cache[0] < 1.0:
        return STATE.pi_stats_cache[1]
    out = {"cpuPercent": None, "cpuTempC": _pi_temp_c(),
           "load1": None, "load5": None, "load15": None,
           "cores": os.cpu_count(),
           "memTotalKb": None, "memAvailableKb": None,
           "memUsedPercent": None, "swapTotalKb": None, "swapFreeKb": None,
           "diskTotalBytes": None, "diskUsedBytes": None,
           "diskFreeBytes": None, "diskUsedPercent": None,
           "netRxBytes": None, "netTxBytes": None,
           "netRxBps": None, "netTxBps": None,
           "uptimeSec": None, "throttled": None, "model": None}
    try:  # CPU % from /proc/stat jiffy deltas since the previous call
        with open("/proc/stat") as fh:
            parts = fh.readline().split()[1:]
        vals = [int(x) for x in parts[:8]]
        total = sum(vals)
        idle = vals[3] + vals[4]
        if STATE.pi_cpu_last:
            dt = total - STATE.pi_cpu_last[0]
            di = idle - STATE.pi_cpu_last[1]
            if dt > 0:
                out["cpuPercent"] = round(100.0 * (1.0 - di / dt), 1)
        STATE.pi_cpu_last = (total, idle)
    except Exception:
        pass
    try:
        with open("/proc/loadavg") as fh:
            p = fh.read().split()
        out["load1"], out["load5"], out["load15"] = (
            float(p[0]), float(p[1]), float(p[2]))
    except Exception:
        pass
    try:
        mem = {}
        with open("/proc/meminfo") as fh:
            for line in fh:
                k, _, rest = line.partition(":")
                mem[k.strip()] = int(rest.split()[0])
        out["memTotalKb"] = mem.get("MemTotal")
        out["memAvailableKb"] = mem.get("MemAvailable")
        if out["memTotalKb"] and out["memAvailableKb"] is not None:
            used = out["memTotalKb"] - out["memAvailableKb"]
            out["memUsedPercent"] = round(
                100.0 * used / out["memTotalKb"], 1)
        out["swapTotalKb"] = mem.get("SwapTotal")
        out["swapFreeKb"] = mem.get("SwapFree")
    except Exception:
        pass
    try:
        du = shutil.disk_usage("/")
        out["diskTotalBytes"], out["diskUsedBytes"] = du.total, du.used
        out["diskFreeBytes"] = du.free
        if du.total:
            out["diskUsedPercent"] = round(100.0 * du.used / du.total, 1)
    except Exception:
        pass
    try:
        rx = tx = 0
        with open("/proc/net/dev") as fh:
            for line in fh:
                name, _, rest = line.partition(":")
                if name.strip() in ("lo", ""):
                    continue
                f = rest.split()
                if len(f) < 9:  # /proc/net/dev header lines have no ':'
                    continue
                rx += int(f[0])
                tx += int(f[8])
        out["netRxBytes"], out["netTxBytes"] = rx, tx
        if STATE.pi_net_last:
            pn, prx, ptx = STATE.pi_net_last
            dt = now - pn
            if dt >= 0.5:
                out["netRxBps"] = round(max(0, rx - prx) / dt)
                out["netTxBps"] = round(max(0, tx - ptx) / dt)
        STATE.pi_net_last = (now, rx, tx)
    except Exception:
        pass
    try:
        with open("/proc/uptime") as fh:
            out["uptimeSec"] = round(float(fh.read().split()[0]))
    except Exception:
        pass
    try:
        out["throttled"] = _watch_throttled_value()
    except Exception:
        pass
    try:
        if STATE.pi_model is False:
            with open("/proc/device-tree/model", "rb") as fh:
                STATE.pi_model = (fh.read().decode("utf-8", "replace")
                                  .strip("\x00").strip() or None)
        out["model"] = STATE.pi_model
    except Exception:
        pass
    STATE.pi_stats_cache = (now, out)
    return out


def _ambient_status():
    photos = _ambient_photos()
    links = []
    for link in STATE.ambient_links:
        alb = STATE.ambient_albums.get(link) or {}
        count = sum(1 for _p, m in photos if m["link"] == link)
        err = alb.get("error")
        # Stale per-link error: a newer successful refresh cleared it and
        # fetched the album since the failure.
        fetched = float(alb.get("fetched") or 0)
        err_at = float(alb.get("error_at") or 0)
        if err and err_at and fetched > err_at:
            err = None
        links.append({"url": link, "title": alb.get("title"),
                      "name": STATE.ambient_names.get(link),
                      "active": link in STATE.ambient_active,
                      "count": count,
                      "totalOnPage": alb.get("total_on_page"),
                      "photos": alb.get("photos_on_page"),
                      "skipped": alb.get("skipped"),
                      "source": "drive" if _ambient_is_drive_link(link)
                      else "google_photos",
                      "error": err})
    last_fail = STATE.ambient_last_fail
    if (last_fail and STATE.ambient_last_sync
            and float(STATE.ambient_last_sync) >= float(last_fail)):
        last_fail = None
        STATE.ambient_last_fail = None
    last_error = STATE.ambient_last_error
    if (last_error and STATE.ambient_last_sync and not STATE.ambient_refreshing
            and last_error in ("low_memory",)):
        last_error = None
    return {
        "enabled": STATE.ambient_enabled,
        "active": STATE.ambient_active,
        "smartRotate": STATE.ambient_smart_rotate,
        "links": links,
        "photos": len(photos),
        "bytes": sum(os.path.getsize(p) for p, _ in photos),
        "maxPhotos": AMBIENT_MAX_PHOTOS,
        "maxBytes": AMBIENT_MAX_BYTES,
        "lastSync": STATE.ambient_last_sync,
        "lastError": last_error,
        "refreshing": STATE.ambient_refreshing,
        "progress": STATE.ambient_progress,
        "phase": STATE.phase,
        "screen": STATE.screen,
        "lastFail": last_fail,
        "dir": AMBIENT_DIR,
    }


def to_connecting(reason):
    with MPV_TRANSITION_LOCK:
        STATE.phase = PHASE_PLAYBACK_STARTING
        _ambient_props_off()
        _mpv_cmd("set_property", "pause", False)
        _mpv_cmd("set_property", "speed", 1)
        _set_loop(True)
        _clear_audio_files()
        _mpv_cmd("set_property", "demuxer-lavf-o", "")
        _mpv_cmd("set_property", "demuxer-lavf-format", "")
        _pin_mirror_profile("16MiB", "16MiB")
        ok = mpv_loadfile(CONNECTING_MP4_PATH)
        STATE.screen = "connecting"
        log("mpv -> connecting (%s) ok=%s" % (reason, ok))
    show_osd_text("Connecting...", 5000)


def to_live_video():
    """First muxer bytes -> live.ts. The connecting->live gap is the
    demuxer probe on PAT/PMT+first PES (<300 ms target; Task 4)."""
    with MPV_TRANSITION_LOCK:
        STATE.phase = PHASE_PLAYBACK_STARTING
        _ambient_props_off()
        _mpv_cmd("set_property", "pause", False)
        _mpv_cmd("set_property", "speed", 1)
        _set_loop(False)
        _mpv_cmd("set_property", "demuxer-lavf-format", "mpegts")
        _mpv_cmd("set_property", "demuxer-lavf-o",
                 "probesize=32768,analyzeduration=100000")
        _clear_audio_files()
        # WH025: full mirror pin (Watch props never leak into mirror).
        _pin_mirror_profile("8MiB", "2MiB")
        ok = mpv_loadfile(LIVE_TS_FIFO)
        _stats_cmd(False)
        STATE.screen = "playing"
        STATE.phase = PHASE_PLAYBACK_ACTIVE if ok else PHASE_RECOVERING
        log("mpv -> live.ts ok=%s phase=%s" % (ok, STATE.phase))
    meta = STATE.cast_meta or {}
    who = meta.get("app") or meta.get("title") or "phone"
    show_osd_text("Casting from %s" % who, 5000)


def _np_ms_text(ms):
    ms = max(0, int(ms or 0))
    s = ms // 1000
    return "%d:%02d" % (s // 60, s % 60)


def _np_position_ms():
    meta = STATE.cast_meta or {}
    pos = int(meta.get("positionMs") or 0)
    if meta.get("playing") and STATE.meta_wall:
        pos += int((time.time() - STATE.meta_wall) * 1000)
    dur = int(meta.get("durationMs") or 0)
    return (min(pos, dur) if dur else pos), dur


def _np_rect(x, y, w, h, color):
    return ("{\\p1\\1c&H%s&}m %d %d l %d %d l %d %d l %d %d{\\p0}"
            % (color, x, y + h, x + w, y + h, x + w, y, x, y))


def render_nowplaying_ass():
    """Dynamic overlay for the audio screen: progress timeline + EQ bars
    from the live audio level. Rewritten atomically; the tick loop
    removes the old sub track and re-adds this file (mpv has no
    subtitle reload)."""
    pos, dur = _np_position_ms()
    frac = (pos / dur) if dur > 0 else 0.0
    lvl = STATE.audio_level
    t = time.time()
    ev = []
    for i in range(7):
        h = int(26 + lvl * 210 * (0.55 + 0.45 * abs(math.sin(t * 2.6 + i * 1.13))))
        ev.append(_np_rect(1290 + i * 78, 860 - h, 46, h,
                           "2E9BE6" if i % 2 else "8AD4FF"))
    bw = 1600
    ev.append(_np_rect(160, 946, bw, 10, "3A4356"))
    if frac > 0:
        ev.append(_np_rect(160, 946, max(10, int(bw * frac)), 10, "66C2FF"))
        ev.append(_np_rect(160 + int(bw * frac) - 9, 939, 18, 24, "FFFFFF"))
    ev.append("{\\1c&HC9D4E8&\\fs=30\\pos(160,905)}%s" % _np_ms_text(pos))
    if dur:
        ev.append("{\\1c&H8A93A6&\\fs=30\\pos(1760,905)\\an9}%s" % _np_ms_text(dur))
    if not (STATE.cast_meta or {}).get("playing"):
        ev.append("{\\1c&H66C2FF&\\fs=34\\pos(1760,150)\\an9}PAUSED")
    _meta = STATE.cast_meta or {}
    _app = (_meta.get("app") or "").replace("{", "").replace("}", "")
    if _app:
        ev.append("{\\1c&HD8B49F&\\fs=26\\pos(1840,80)\\an9}CASTING FROM %s"
                  % _app.upper())
    _album = (_meta.get("album") or "").replace("{", "").replace("}", "")
    if _album and _album != (_meta.get("title") or ""):
        ev.append("{\\1c&H8A93A6&\\fs=28\\pos(160,862)}%s" % _album)
    head = ("[Script Info]\nScriptType: v4.00+\nPlayResX: 1920\nPlayResY: 1080\n"
            "WrapStyle: 2\nScaledBorderAndShadow: yes\n\n"
            "[V4+ Styles]\n"
            "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour,"
            " OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut,"
            " ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow,"
            " Alignment, MarginL, MarginR, MarginV, Encoding\n"
            "Style: NP,DejaVu Sans,30,&H00C9D4E8,&H000000FF,&H00000000,&H64000000,"
            "-1,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1\n\n"
            "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR,"
            " MarginV, Effect, Text\n")
    lines = "".join("Dialogue: 0,0:00:00.00,0:59:59.00,NP,,0,0,0,,%s\n" % e for e in ev)
    tmp = NOWPLAYING_ASS_PATH + ".tmp"
    try:
        with open(tmp, "w") as fh:
            fh.write(head + lines)
        os.replace(tmp, NOWPLAYING_ASS_PATH)
    except OSError as exc:
        log("nowplaying.ass write failed:", exc)


def _np_write_text(name, text):
    path = os.path.join(SCREENS_DIR, name)
    try:
        with open(path, "w") as fh:
            fh.write((text or "")[:80])
        return path
    except OSError:
        return None


def _art_dominant(path):
    """Dominant artwork colour (own RGB555 histogram over a 112x112
    thumbnail; near-black/near-white buckets ignored when others exist).
    Returns (r, g, b) 0-255 or None. TV colours follow the sleeve, like
    the tablet app's artwork-driven theming (technique reimplemented,
    no code copied). Uses Pillow (already required by the bootstrap card)
    instead of spawning an extra ffmpeg pass per track change."""
    try:
        from PIL import Image
        raw = Image.open(path).convert("RGB").resize((112, 112)).tobytes()
    except Exception:
        return None
    if len(raw) < 112 * 112 * 3:
        return None
    counts = {}
    for i in range(0, len(raw) - 2, 3):
        key = (raw[i] >> 3, raw[i + 1] >> 3, raw[i + 2] >> 3)
        counts[key] = counts.get(key, 0) + 1
    if not counts:
        return None
    def usable(k):
        return not (k[0] <= 2 and k[1] <= 2 and k[2] <= 2) and not (k[0] >= 29 and k[1] >= 29 and k[2] >= 29)
    pool = [k for k in counts if usable(k)] or list(counts)
    best = max(pool, key=lambda k: counts[k])
    return tuple((v << 3) | 4 for v in best)


def _np_versioned_copy():
    """Copy the freshly rendered card to a unique filename. mpv does not
    reliably re-open the SAME image path on loadfile-replace (field:
    track change rendered a new png but the TV kept the old sleeve) —
    a fresh path forces a real reload."""
    src = (NOWPLAYING_JPG_PATH if os.path.exists(NOWPLAYING_JPG_PATH)
           else NOWPLAYING_PNG_PATH)
    ext = os.path.splitext(src)[1] or ".jpg"
    dest = os.path.join(SCREENS_DIR, "nowplaying-v%d%s" % (int(time.time() * 1000), ext))
    try:
        shutil.copyfile(src, dest)
    except OSError as exc:
        log("nowplaying versioned copy failed:", exc)
        return None
    try:
        old = sorted((os.path.join(SCREENS_DIR, f) for f in os.listdir(SCREENS_DIR)
                      if f.startswith("nowplaying-v")),
                     key=os.path.getmtime)
        for stale in old[:-2]:
            os.unlink(stale)
    except OSError:
        pass
    return dest


def _thumb_mask_path():
    """Rounded-corner alpha mask (640x640), generated once and cached.
    320px signed-distance edge with a 2px ramp, lanczos-upscaled —
    smooth anti-aliased corners (a hard mask scaled bicubic looked
    blurry/fringed, owner field report). Radius 40px at 640."""
    path = os.path.join(SCREENS_DIR, "thumbmask.png")
    if os.path.exists(path):
        return path
    sdf = ("clip((0.5-(sqrt(pow(max(abs(X-159.5)-140,0),2)"
           "+pow(max(abs(Y-159.5)-140,0),2))"
           "+min(max(abs(X-159.5)-140,abs(Y-159.5)-140),0)-20)/2)*255,0,255)")
    ok = _ffmpeg("-f", "lavfi", "-i", "color=c=white:s=320x320",
                 "-vf", "format=gray,geq=lum='" + sdf + "',scale=640:640:flags=lanczos",
                 "-frames:v", "1", path)
    return path if ok else None


def _ellipsize(s, limit):
    """Truncate to limit chars, ending with '...' (owner: long
    titles/names must show ... in the end, not a hard mid-word cut)."""
    s = (s or "").strip()
    if len(s) > limit:
        return s[:max(0, limit - 3)].rstrip() + "..."
    return s


def render_nowplaying_card():
    """Static card mirroring the tablet app: artwork-derived blurred
    backdrop, big artwork left, label/title/artist right. No timeline,
    no numbers, no animated strips — regenerated once per track.
    Returns True on success; caller falls back to the shipped png."""
    meta = STATE.cast_meta or {}
    font = _SCREEN_FONT
    title = _ellipsize(meta.get("title") or "Unknown title", 26)
    artist = _ellipsize(meta.get("artist") or "", 36)
    album = _ellipsize(meta.get("album") or "", 40)
    if album in (title, artist):
        album = ""
    label = _ellipsize(meta.get("app") or "Now Playing", 48)
    dom = None
    label_color = "white@0.7"
    if STATE.art_path and os.path.exists(STATE.art_path):
        dom = _art_dominant(STATE.art_path)
        if dom:
            # accent = sleeve colour lifted toward white for legibility
            label_color = "0x%02x%02x%02x" % tuple(int(c + (255 - c) * 0.55) for c in dom)
    parts = []
    f_title = _np_write_text(".np_title.txt", title)
    if not f_title:
        return False
    # Tablet (BitChord) layout, static by design: small source label,
    # big title, artist under it. No timeline, no numbers, no strips —
    # a still card never blinks; track changes re-render once.
    f_label = _np_write_text(".np_label.txt", label)
    if f_label:
        parts.append("drawtext=fontfile=%s:textfile=%s:x=980:y=348:fontsize=30:fontcolor=%s" % (font, f_label, label_color))
    parts.append("drawtext=fontfile=%s:textfile=%s:x=980:y=398:fontsize=62:fontcolor=white" % (font, f_title))
    if artist:
        f_artist = _np_write_text(".np_artist.txt", artist)
        if f_artist:
            parts.append("drawtext=fontfile=%s:textfile=%s:x=980:y=492:fontsize=40:fontcolor=white@0.65" % (font, f_artist))
    if album:
        f_album = _np_write_text(".np_album.txt", album)
        if f_album:
            parts.append("drawtext=fontfile=%s:textfile=%s:x=980:y=552:fontsize=34:fontcolor=white@0.45" % (font, f_album))
    if dom:
        parts.append("drawbox=x=982:y=332:w=72:h=6:color=0x%02x%02x%02x"
                     % dom)
    filt = ",".join(parts)
    if STATE.art_path and os.path.exists(STATE.art_path):
        # Background = the artwork itself, blown up soft and darkened —
        # the tablet app's look: the whole screen takes the art's mood.
        # Background: the sleeve heavily Gaussian-blurred and darkened
        # (subtle colour wash, like the tablet player). Thumbnail:
        # rounded corners from a cached SDF alpha mask (smooth AA edge).
        chain = "[bg]"
        if dom:
            chain += ("drawbox=x=0:y=0:w=1920:h=1080:color=0x%02x%02x%02x@0.12[bgt];[bgt]"
                      % dom)
        mask_path = _thumb_mask_path()
        art_chain = ("[a2]scale=640:640:force_original_aspect_ratio=increase,"
                     "crop=640:640,format=rgba[art];")
        thumb_src = "[art]"
        if mask_path:
            art_chain += "[1:v]format=gray[mask];[art][mask]alphamerge[art2];"
            thumb_src = "[art2]"
        graph = ("[0:v]split=2[a1][a2];"
                 "[a1]scale=640:360:force_original_aspect_ratio=increase,crop=640:360,"
                 "gblur=sigma=30,scale=1920:1080,eq=brightness=-0.45:saturation=0.85[bg];"
                 + art_chain
                 + chain + thumb_src + "overlay=170:220[v];[v]" + filt)
        args = ["-i", STATE.art_path]
        if mask_path:
            args += ["-i", mask_path]
        args += ["-filter_complex", graph, "-frames:v", "1", "-q:v", "4",
                 NOWPLAYING_JPG_PATH]
        ok = _ffmpeg(*args)
    else:
        letter = (title[:1].upper() or "?")
        extra = []
        f_letter = _np_write_text(".np_letter.txt", letter)
        if f_letter:
            extra.append("drawtext=fontfile=%s:textfile=%s:x=300:y=310:fontsize=340:fontcolor=white@0.45" % (font, f_letter))
        filt2 = ",".join(extra + [filt])
        ok = _ffmpeg("-f", "lavfi", "-i", "color=c=0x0d0d12:s=1920x1080",
                     "-vf", filt2, "-frames:v", "1", "-q:v", "4",
                     NOWPLAYING_JPG_PATH)
    if ok:
        log("nowplaying card rendered (title=%r art=%s)" % (title, bool(STATE.art_path)))
        return _np_versioned_copy() or NOWPLAYING_JPG_PATH
    return False


def _np_refresh_sub():
    """Rewrite nowplaying.ass and reload the SAME subtitle track.
    mpv 0.40 supports sub-reload; remove/add every tick caused visible
    overlay churn and extra track work on the Pi."""
    render_nowplaying_ass()
    tracks = _mpv_get("track-list") or []
    has_sub = any(isinstance(t, dict) and t.get("type") == "sub"
                  and t.get("selected") for t in tracks)
    if has_sub:
        _mpv_cmd("sub-reload")
    else:
        _mpv_cmd("sub-add", NOWPLAYING_ASS_PATH, "select")


def _nowplaying_tick_loop(gen):
    fails = 0
    while STATE.session_gen == gen and STATE.screen == "audio":
        try:
            _np_refresh_sub()
            fails = 0
        except Exception as exc:
            fails += 1
            if fails == 1:
                log("nowplaying ASS tick failed:", exc)
        time.sleep(0.5)


def _audio_selected():
    tl = _mpv_get("track-list")
    if not isinstance(tl, list):
        return False
    return any(isinstance(t, dict) and t.get("type") == "audio"
               and t.get("selected") for t in tl)


def _clear_audio_files():
    """Detach the persistent FIFO audio-files attach (idle /
    connecting / live.ts / link screens must never inherit it)."""
    _mpv_cmd("set_property", "audio-files", [])


def _wait_audio_selected(timeout_s=2.0):
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        if _audio_selected():
            return True
        time.sleep(0.15)
    return False


def _audio_add_retry(path):
    """mpv audio-add of the AAC FIFO with verify+retry. Field root
    cause (2026-12-15): an audio-add issued right after loadfile is
    accepted and `aid` briefly reports the new id, but the pending
    stream open is cancelled as the load settles — track vanishes,
    aid=False, writer never rendezvous (no 'live writer open' log),
    TV silent while frames flowed. Ground truth is track-list: a
    SELECTED audio track. Re-add until that holds (manual add on
    the settled player works instantly)."""
    for _ in range(20):
        _mpv_cmd("audio-add", path, "select")
        time.sleep(0.4)
        if _audio_selected():
            return True
        time.sleep(0.1)
    log("audio-add retry exhausted (%s); no selected audio track" % path)
    return False


def _card_jpeg_bytes(png_path):
    """JPEG bytes of the 1080p card for the H.264 still pipeline.
    render_nowplaying_card now writes JPEG directly, so the common path
    is a plain read (one ffmpeg pass saved per track change)."""
    if png_path.lower().endswith((".jpg", ".jpeg")):
        try:
            with open(png_path, "rb") as fh:
                return fh.read()
        except OSError as exc:
            log("card jpeg read failed:", exc)
            return None
    try:
        if _ffmpeg("-i", png_path, "-q:v", "4", "-frames:v", "1", NOWPLAYING_JPG_PATH):
            with open(NOWPLAYING_JPG_PATH, "rb") as fh:
                return fh.read()
    except OSError as exc:
        log("card jpeg failed:", exc)
    return None


def _apply_art_b64(art_b64):
    """Decode phone artwork JPEG base64 into screens/art.jpg.
    Returns True only when the bytes changed (new sleeve)."""
    if not art_b64 or len(art_b64) >= 400000:
        return False
    try:
        raw = base64.b64decode(art_b64)
        if raw[:2] != b"\xff\xd8":
            return False
        tmp = os.path.join(SCREENS_DIR, ".art.jpg.tmp")
        with open(tmp, "wb") as fh:
            fh.write(raw)
        STATE.art_path = os.path.join(SCREENS_DIR, "art.jpg")
        os.replace(tmp, STATE.art_path)
        new_hash = hashlib.md5(raw).hexdigest()
        changed = (new_hash != getattr(STATE, "art_hash", None))
        STATE.art_hash = new_hash
        return changed
    except Exception as exc:
        log("artwork decode failed:", exc)
        return False


def _card_h264_au(jpeg_bytes):
    """JPEG card -> one H.264 Annex-B access unit (SPS/PPS+IDR)
    for the TS video track. ffmpeg libx264 ultrafast still;
    ~2.6 s on the throttled Pi — audio never waits on this
    (runs on the metadata/render thread, writer untouched)."""
    if not jpeg_bytes:
        return None
    try:
        import subprocess
        proc = subprocess.run(
            ["ffmpeg", "-v", "error", "-i", "pipe:0", "-frames:v", "1",
             "-c:v", "libx264", "-preset", "ultrafast",
             "-tune", "stillimage", "-pix_fmt", "yuv420p",
             "-f", "h264", "pipe:1"],
            input=jpeg_bytes, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, timeout=15)
        au = proc.stdout or b""
        if au[:4] == b"\x00\x00\x00\x01" or au[:3] == b"\x00\x00\x01":
            return au
        log("card h264 encode produced no AU (rc=%s, %d bytes)"
            % (proc.returncode, len(au)))
        return None
    except Exception as exc:
        log("card h264 encode failed:", exc)
        return None


def _split_aus(data):
    """Split an Annex-B H.264 stream into access units at AUD
    NALs (x264 emits one AUD per frame). Falls back to the whole
    buffer as a single AU when no AUDs are found."""
    if not data:
        return []
    marker = bytes((0, 0, 0, 1, 9))
    bounds = []
    i = 0
    while True:
        j = data.find(marker, i)
        if j < 0:
            break
        bounds.append(j)
        i = j + 5
    if len(bounds) < 2:
        return [data]
    aus = []
    for k, start in enumerate(bounds):
        end = bounds[k + 1] if k + 1 < len(bounds) else len(data)
        aus.append(data[start:end])
    return aus


def _card_h264_segment(jpeg_bytes, fps, count):
    """JPEG card -> list of H.264 AUs: [IDR, P, P, ...] (the same
    still at fps for count frames). Keepalive repeats the tiny
    P frames instead of full IDRs: mpv stalls/jump-cuts on sparse
    full-IDR video (self-tests 2026-12-15: ffmpeg all-IDR 1 fps
    froze the player clock at 0, P-frame sparse played smooth),
    and IDR decode bursts on the throttled Pi gate A/V sync."""
    if not jpeg_bytes:
        return None
    tmp_path = None
    try:
        import subprocess
        import tempfile
        # File input (not pipe): image2pipe does not loop a
        # piped still (yields exactly 1 frame); a real file loops.
        fd, tmp_path = tempfile.mkstemp(suffix=".jpg")
        with os.fdopen(fd, "wb") as fh:
            fh.write(jpeg_bytes)
        proc = subprocess.run(
            ["ffmpeg", "-v", "error", "-loop", "1", "-framerate",
             str(fps), "-i", tmp_path, "-frames:v", str(count),
             "-c:v", "libx264", "-preset", "veryfast", "-bf", "0",
             "-pix_fmt", "yuv420p",
             "-x264-params", "aud=1",
             "-f", "h264", "pipe:1"],
            input=jpeg_bytes, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, timeout=30)
        aus = _split_aus(proc.stdout or b"")
        log("card h264 segment: %d AUs from %d bytes"
            % (len(aus), len(proc.stdout or b"")))
        try:
            os.unlink(tmp_path)
        except Exception:
            pass
        if aus:
            return aus
        log("card h264 segment produced no AU (rc=%s, %d bytes)"
            % (proc.returncode, len(proc.stdout or b"")))
        return None
    except Exception as exc:
        log("card h264 segment encode failed:", exc)
        try:
            if tmp_path:
                os.unlink(tmp_path)
        except Exception:
            pass
        return None


def to_audio_png(gen=None):
    """Audio-only: ONE continuous MPEG-TS stream (AAC + H.264
    still card frames). mpv loadfiles live.ts once per session
    and never reloads on track change — audio is a separate
    channel that plays uninterrupted behind visual swaps (owner
    requirement). The FIFO writer thread starts BEFORE this
    (begin_rtsp_session) so mpv's read-open unblocks immediately."""
    with MPV_TRANSITION_LOCK:
        if gen is not None and (not STATE.casting or STATE.session_gen != gen):
            return
        STATE.phase = PHASE_PLAYBACK_STARTING
        _mpv_cmd("set_property", "pause", False)
        _mpv_cmd("set_property", "speed", 1)
        _set_loop(True)
        _ambient_props_off()  # WH026: slideshow props never leak into audio lane
        card_path = NOWPLAYING_PNG_PATH
        try:
            card_path = render_nowplaying_card() or NOWPLAYING_PNG_PATH
        except Exception as exc:
            log("nowplaying card render failed (static fallback):", exc)
        if gen is not None and (not STATE.casting or STATE.session_gen != gen):
            return
        _clear_audio_files()
        # Live-edge playback: cache OFF + tiny probe. Leftover
        # cache properties from link sessions persist on the one
        # mpv (cache-secs=60 etc.); with them mpv buffered minutes
        # of this FIFO before starting — card minutes late, audio
        # stale from cache start (journal: '(Buffering) AV 00:00').
        # cache-pause too: a link session leaves cache-pause=yes +
        # cache-secs=3600000 on the long-lived mpv -> playback
        # never starts on the FIFO (tracks=[] forever, black TV),
        # while bare mpv CLI on the same pipe plays instantly.
        # demuxer-max-bytes=0 MEANS ZERO on this mpv build: packet
        # queues strangle -> instant EOF, tracks=[], black TV.
        # 16MiB proven field values (audio start + continuity);
        # 2MiB starved the audio start gate 2026-12-15 — keep 16MiB
        # on THIS lane (card video is 1 fps; audio continuity wins).
        _pin_mirror_profile("16777216", "16777216")
        # MPEG-TS transport (the screen-cast path, field-proven
        # instant start in mpv): tiny probe + lavf mpegts. The
        # Matroska/V_MJPEG experiment never started reliably in
        # mpv (6 self-tests: '(Buffering) AV 00:00:00', jump-to-5s,
        # black TV) — abandoned 2026-12-15.
        _mpv_cmd("set_property", "demuxer-lavf-o",
                 "probesize=32768,analyzeduration=100000")
        _mpv_cmd("set_property", "demuxer-lavf-format", "mpegts")
        STATE.card_au = None
        ok = mpv_loadfile(LIVE_TS_FIFO)
        _stats_cmd(False)
        STATE.screen = "audio"
        STATE.phase = PHASE_PLAYBACK_ACTIVE if ok else PHASE_RECOVERING
        log("mpv -> live.ts audio+card stream ok=%s phase=%s" % (ok, STATE.phase))
    # Encode the initial card AFTER releasing the transition lock and
    # loadfile: audio starts as soon as the writer drains queued RTP
    # frames; a 5 s ffmpeg encode must never block a TEARDOWN/toggle.
    if gen is not None and (not STATE.casting or STATE.session_gen != gen):
        return
    try:
        au = _card_h264_segment(_card_jpeg_bytes(card_path), 1, 8)
    except Exception as exc:
        au = None
        log("initial card encode failed:", exc)
    if au and (gen is None or STATE.session_gen == gen):
        _queue_live("img", au, 0)


def _pid_is_mpv(pid):
    try:
        with open("/proc/%d/comm" % int(pid), "r") as fh:
            return fh.read().strip() == "mpv"
    except Exception:
        return False


def mpv_health_loop():
    """WH021 T06: watch IPC health. Boot -> idle. Death -> the
    castpanel-mpv systemd unit restarts the process -> re-apply idle
    and end any session honestly (phone sees the RTSP conn close; it
    never shows a fake LIVE against a dead player).

    Wedge watchdog (field 2026-12-24): a live-but-hung mpv (IPC socket
    accepts then resets, 746 threads, cgroup pids.max hit) stayed on the
    TV pairing code forever and every cast failed as link_unplayable.
    3 failed health polls in a row -> SIGKILL our own mpv process; the
    castpanel-mpv unit (Restart=always) starts a fresh one and the
    transition below ends any session honestly."""
    was_up = False
    fail_streak = 0
    last_kill_at = 0.0
    while True:
        time.sleep(2)
        up = _mpv_get("mpv-version") is not None
        now_m = time.monotonic()
        if up:
            fail_streak = 0
        else:
            fail_streak += 1
            try:
                pid = int(STATE.mpv_pid or 0)
            except Exception:
                pid = 0
            if (fail_streak >= 3 and pid > 0 and _pid_is_mpv(pid)
                    and now_m - last_kill_at >= 30):
                last_kill_at = now_m
                log("mpv watchdog: IPC dead %d polls; killing wedged mpv pid=%d"
                    % (fail_streak, pid))
                try:
                    os.kill(pid, signal.SIGKILL)
                except OSError as exc:
                    log("mpv watchdog kill failed:", exc)
        if up and not was_up:
            pid = _mpv_get("pid")
            STATE.mpv_up = True
            if isinstance(pid, (int, float)):
                STATE.mpv_pid = int(pid)
            log("mpv IPC up (pid=%s)" % STATE.mpv_pid)
            # The mpv unit's RuntimeDirectory owns /run/castpanel and
            # exists by the time its IPC socket answers — (re)create
            # FIFOs here so a receiver-first boot race cannot strand us.
            ensure_runtime_dirs()
            if STATE.screen == "boot":
                to_idle("boot")
            elif STATE.casting or STATE.link_active:
                log("mpv restarted mid-session; ending session honestly")
                end_cast_session("mpv crash restart")
            else:
                to_idle("mpv crash restart")
        elif not up and was_up:
            STATE.mpv_up = False
            if not STATE.casting and not STATE.link_active:
                STATE.phase = PHASE_RECOVERING
            log("mpv IPC down (process died; castpanel-mpv unit restarts it)")
        was_up = up


def _link_time_pos():
    v = _mpv_get("time-pos")
    return float(v) if isinstance(v, (int, float)) else None


# WH024 watch mode (VOD/YouTube): mpv-native sliding-window cache +
# ABR-lite. The Pi never downloads the whole file and never spawns a
# second player: one mpv, cache props per load, phone re-picks the
# rung. Knobs live in settings.json (watchCacheSecs,
# watchRebufferWait, watchMaxBytesMiB, abrEnabled) with safe defaults.
WATCH_RUNGS = ["720p", "1080p"]
WATCH_RUNG_BPS = {"480p": 1200000, "720p": 3000000, "1080p": 6000000}


def _watch_knob(name, default):
    try:
        return STATE.settings.get(name, default)
    except Exception:
        return default


def _watch_notice(text):
    try:
        _mpv_cmd("script-message-to", "castpanel-stats", "watch-notice", text)
    except Exception:
        pass


def _watch_lua_end():
    try:
        _mpv_cmd("script-message-to", "castpanel-stats", "watch-end")
    except Exception:
        pass


def _watch_throttled_value():
    """Parsed `vcgencmd get_throttled` (0 == clean PSU). None = unknown."""
    now = time.time()
    if STATE.watch_throttled_at and now - STATE.watch_throttled_at < 10:
        return STATE.watch_throttled
    val = None
    try:
        out = subprocess.run(["vcgencmd", "get_throttled"],
                             capture_output=True, text=True,
                             timeout=5).stdout
        val = int(out.split("=", 1)[1].strip(), 16)
    except Exception:
        val = None
    STATE.watch_throttled = val
    STATE.watch_throttled_at = now
    return val


def _watch_request_reresolve(rung, reason, position):
    """Ask the phone to re-pick `rung` and restart THIS mpv at `position`
    (WH024 resume). The reload is a rung switch, never a cold start:
    Lua gets watch-begin 0 (no full-screen bar) + a corner notice."""
    old = STATE.watch_rung or rung
    STATE.watch_last_switch = time.time()
    STATE.watch_rung = rung
    if reason == "expiry":
        txt = "Resuming\u2026"
    elif reason == "throttle":
        txt = "%s (Pi power cap)" % rung
    else:
        txt = "%s \u2192 %s" % (old, rung)
    try:
        _mpv_cmd("script-message-to", "castpanel-stats", "watch-begin", "0")
    except Exception:
        pass
    _watch_notice(txt)
    log("watch ABR: %s -> %s at %.1fs (%s)" % (reason, rung, position, txt))
    _ws_broadcast({"type": "watch.reresolve", "rung": rung,
                   "reason": reason,
                   "position": round(float(position or 0), 2)})


def _youtube_video_id(url):
    """Extract a video id from youtube/youtu.be URLs (for thumbnails)."""
    try:
        u = urllib.parse.urlsplit(url or "")
        host = (u.hostname or "").lower()
        if "youtu.be" in host:
            vid = u.path.strip("/").split("/")[0]
            return vid if re.match(r"^[A-Za-z0-9_-]{6,}$", vid or "") else ""
        if "youtube" in host:
            qs = urllib.parse.parse_qs(u.query)
            vals = qs.get("v") or []
            if vals and re.match(r"^[A-Za-z0-9_-]{6,}$", vals[0]):
                return vals[0]
            m = re.match(r"/(?:shorts|live|embed)/([A-Za-z0-9_-]{6,})",
                         u.path or "")
            if m:
                return m.group(1)
    except Exception:
        pass
    return ""


def _link_thumbnail(url, explicit=""):
    if explicit:
        return str(explicit)
    vid = _youtube_video_id(url)
    if vid:
        return "https://i.ytimg.com/vi/%s/hqdefault.jpg" % vid
    return ""


def _display_connected():
    """True when a DRM connector (HDMI) is connected to a display.

    With the TV off / HDMI unplugged mpv cannot initialize its DRM
    video output and never starts the link (no time-pos), so the old
    code sat 75 s in the buffer wait before failing. Fail fast with an
    honest error instead. No /sys/class/drm (dev machine) -> don't block."""
    try:
        base = "/sys/class/drm"
        names = os.listdir(base)
    except Exception:
        return True
    cards = [n for n in names if n.startswith("card") and "-" in n]
    if not cards:
        return True
    for n in cards:
        try:
            with open(os.path.join(base, n, "status")) as fh:
                if fh.read().strip() == "connected":
                    return True
        except Exception:
            continue
    return False


def start_link_player(url, audio_url, title, vcodec="", skip_segments=None,
                      rung="", bitrate_bps=0, start_pos=0.0, reresolve=False,
                      fast=False, thumb="", is_live=False, referrer="",
                      user_agent="", extra_headers=None):
    """Lane AF-2 via the ONE mpv (WH021): per-file hwdec/cache, loadfile
    replace, ack `playing` only after a real time-pos (WH015 section 3
    honesty). Returns (ok, err)."""
    if not _display_connected():
        # Bump gen (callers require pre + 1) so the error ack is delivered.
        with CAST_LOCK:
            STATE.session_gen += 1
        log("link start refused: no HDMI display connected (TV off / cable?)")
        return False, ("incompatible: the TV screen has no signal "
                       "(TV is off or HDMI is disconnected)")
    segs = []
    for item in list(skip_segments or [])[:64]:
        try:
            s, e = float(item[0]), float(item[1])
        except Exception:
            continue
        if 0 <= s < e:
            segs.append((s, e))
    segs.sort()
    # Unknown codec (direct mp4/web page) still gets the H.264 decoder:
    # mpv falls back to software for VP9/AV1 instead of software-decoding
    # a 1080p H.264 file. rpi-ffmpeg exposes DRM_PRIME frames, so
    # v4l2m2m (no -copy) presents straight from the HVS primary plane
    # (service unit sets gpu-hwdec-interop=drmprime-overlay with swapped
    # draw/video planes).
    h264 = (vcodec or "").lower() in ("", "h264", "avc", "avc1")
    with CAST_LOCK:
        STATE.session_gen += 1
        gen = STATE.session_gen
        STATE.session_id = secrets.token_hex(6)
        STATE.link_skip = segs
        STATE.link_source = str(url or "")
        STATE.link_thumb_url = _link_thumbnail(url, thumb)
        STATE.link_is_live = bool(is_live)
        # WH024 watch state for this load (resume/climb bookkeeping).
        STATE.link_kind = "link"
        STATE.watch_rung = rung if rung in WATCH_RUNGS else ""
        STATE.watch_target_bps = (int(bitrate_bps or 0)
                                  or WATCH_RUNG_BPS.get(STATE.watch_rung,
                                                        3000000))
        STATE.watch_position = float(start_pos or 0)
        STATE.watch_started = False
        if not reresolve:
            STATE.watch_climbed_1080 = False
            STATE.watch_reresolve_attempts = 0
        STATE.watch_last_switch = time.time()
        STATE.link_duration = 0.0
        STATE.phase = PHASE_PLAYBACK_STARTING
        STATE.link_pending = True
        STATE.screen = "link"
        # Serialize with to_idle/_ambient_try_playlist: the ambient loop
        # used to load the photo playlist AFTER our loadfile and painted
        # the pairing ASS over the stream (field 2026-12-24).
        MPV_TRANSITION_LOCK.acquire()
        try:
            # zero-copy V4L2 -> DRM_PRIME -> HVS primary plane (mpv issue #5405/#8545)
            _mpv_cmd("set_property", "hwdec", "v4l2m2m" if h264 else "no")
            _apply_zoom(IPTV.get_global_zoom())
            _mpv_cmd("set_property", "pause", False)  # no opening cache hold; start as soon as playable
            _mpv_cmd("set_property", "speed", 1)
            _set_loop(False)
            _ambient_props_off()  # WH026: slideshow props never leak into Watch
            # WH021 Task 5.1: real demuxer cache pulled ahead of playback
            # (target 10-30 s buffered before first frame under load);
            # first-frame latency is logged for that measurement.
            # No loadfile options dict (mpv 0.40 rejects it over IPC —
            # see mpv_loadfile); set the same props before loading and
            # audio-add the separate track after.
            # WH024 watch mode: ONE mpv-native sliding window (no manual
            # prebuffer, no full download, no opening hold). Cache is
            # RAM-bounded (64 MiB default, knob watchMaxBytesMiB); 30 s
            # readahead (knob watchCacheSecs) is a sliding window, not a
            # start delay. cache-pause-initial is always off; a mid-stream
            # stall resumes with watchRebufferWait (1 s default).
            # Mirror lanes reset every one of these props.
            _watch_secs = int(_watch_knob("watchCacheSecs", 30))
            # 64 MiB default (was 150): the 1 GB Pi must keep headroom for
            # the single mpv + system; settings.json can still override.
            _watch_mib = int(_watch_knob("watchMaxBytesMiB", 64))
            _mpv_cmd("set_property", "cache", "yes")
            _mpv_cmd("set_property", "cache-secs", str(_watch_secs))
            _mpv_cmd("set_property", "demuxer-max-bytes", "%dMiB" % _watch_mib)
            _mpv_cmd("set_property", "demuxer-max-back-bytes", "16MiB")
            _mpv_cmd("set_property", "demuxer-readahead-secs", str(_watch_secs))
            _mpv_cmd("set_property", "cache-on-disk", "no")
            _mpv_cmd("set_property", "cache-pause", "yes")
            _mpv_cmd("set_property", "cache-pause-initial", "no")
            _mpv_cmd("set_property", "cache-pause-wait",
                     "1" if fast else
                     str(int(_watch_knob("watchRebufferWait", 1))))
            t0 = time.monotonic()
            _clear_audio_files()
            _mpv_cmd("set_property", "demuxer-lavf-format", "")
            _mpv_cmd("set_property", "alang", "en,eng,english")
            # Some CDNs hotlink-block headerless requests (Flickola/VidRift HLS
            # 404s without a Referer and 403s non-browser UAs). The phone sends
            # the headers it saw the link need in session.start.media.
            hdr_fields = []
            if referrer:
                hdr_fields.append("Referer: " + str(referrer))
            if user_agent:
                hdr_fields.append("User-Agent: " + str(user_agent))
            # Extra headers from the phone (e.g. the VidRift embed-host gate
            # wants Origin + Sec-Fetch-* + client hints on Orion manifests).
            # Referer/User-Agent come from the dedicated fields above.
            if isinstance(extra_headers, dict):
                for hk, hv in list(extra_headers.items())[:24]:
                    hk = str(hk).strip()
                    hv = str(hv).replace("\r", "").replace("\n", "").strip()
                    if not hk or not hv or any(c in hk for c in " :"):
                        continue
                    if hk.lower() in ("referer", "user-agent"):
                        continue
                    hdr_fields.append("%s: %s" % (hk, hv))
            _mpv_cmd("set_property", "http-header-fields", hdr_fields)
            ok_link = mpv_loadfile(url)
            # NOTE: separate audio is audio-added only AFTER time-pos
            # proves the demuxer is up (immediate audio-add fails with
            # "error running command" while opening, field 2026-12-15).
            STATE.screen = "link"
            try:
                _mpv_cmd("script-message-to", "castpanel-stats", "watch-begin",
                         "0")
            except Exception:
                pass
        finally:
            MPV_TRANSITION_LOCK.release()
    # WH024 watch mode: mpv's native cache IS the sliding window now.
    # No full-screen opening bar (cache-pause-initial=no): playback starts
    # as soon as enough is buffered to play. Steady-state stalls only get
    # the corner spinner (or nothing before first playback); no manual
    # prebuffer poll, no OSD text. The ack below still waits for REAL
    # playback (paused-for-cache released), WH015 SS3 honesty; a resume
    # load deliberately breaks out after 8 s so playback resumes onto the
    # corner spinner instead of a frozen phone UI. The resume seek fires
    # as soon as the demuxer reports a position (seeking while buffering
    # is legal in mpv).
    buf_deadline = t0 + (25 if reresolve else 75)
    seek_done = start_pos <= 5
    buffer_released = False
    ipc_dead_at = None
    ipc_dead_fail = False
    while time.monotonic() < buf_deadline:
        if STATE.session_gen != gen:
            return False, "link_unplayable"
        # Fast fail: a wedged/dead mpv never produces time-pos. Waiting the
        # full 75+20 s only left the phone spinning on "connecting" (field
        # 2026-12-24). 8 s of dead IPC -> honest link_unplayable so the
        # phone can retry while the watchdog replaces mpv.
        if _mpv_get("mpv-version") is None:
            if ipc_dead_at is None:
                ipc_dead_at = time.monotonic()
            elif time.monotonic() - ipc_dead_at >= 8:
                ipc_dead_fail = True
                break
        else:
            ipc_dead_at = None
        pos = _link_time_pos()
        if pos is not None and not seek_done:
            _mpv_cmd("seek", start_pos, "absolute")
            seek_done = True
            log("link resume seek -> %.1fs" % start_pos)
        if pos is not None and _mpv_get("paused-for-cache") is False:
            buffer_released = True
            break
        if reresolve and pos is not None and time.monotonic() - t0 > 8:
            break  # resume accepted onto the spinner; watcher confirms
        time.sleep(0.25)
    if ipc_dead_fail:
        log("link start aborted: mpv IPC dead ~8s during buffer wait")
        with CAST_LOCK:
            if STATE.session_gen == gen:
                STATE.link_pending = False
                STATE.link_active = False
                STATE.link_skip = []
                STATE.link_title = ""
                STATE.watch_started = False
                STATE.session_id = ""
                to_idle("link start: mpv IPC dead")
        return False, "link_unplayable"
    log("link buffer wait done pos=%s ahead=%ss released=%s after %.1fs"
        % (_link_time_pos(), _mpv_get("demuxer-cache-duration"),
           buffer_released, time.monotonic() - t0))
    deadline = max(t0 + 20, time.monotonic() + 20)
    loaded = False
    audio_added = not audio_url
    audio_tries = 0
    ipc_dead_at = None
    while time.monotonic() < deadline:
        if STATE.session_gen != gen:
            return False, "link_unplayable"  # superseded/stopped mid-load
        if _mpv_get("mpv-version") is None:
            if ipc_dead_at is None:
                ipc_dead_at = time.monotonic()
            elif time.monotonic() - ipc_dead_at >= 8:
                break
        else:
            ipc_dead_at = None
        if (_link_time_pos() is not None
                and (buffer_released or reresolve
                     or _mpv_get("paused-for-cache") is False)):
            loaded = True
            if audio_added:
                break
            audio_tries += 1
            r = mpv_ipc(MPV_IPC_PATH, ["audio-add", audio_url, "select"], reply=True)
            ok_a = False
            if r:
                for _line in r.splitlines():
                    try:
                        _o = json.loads(_line)
                    except Exception:
                        continue
                    if _o.get("error") == "success":
                        ok_a = True
            if ok_a:
                audio_added = True
                log("link separate audio attached (try %d)" % audio_tries)
                break
            if audio_tries >= 4:
                log("link separate audio-add failed after %d tries (video continues muted)"
                    % audio_tries)
                break
            time.sleep(0.75)
            continue
        time.sleep(0.25)
    with CAST_LOCK:
        if STATE.session_gen != gen:
            return False, "link_unplayable"
        if loaded and _link_time_pos() is not None:
            STATE.link_active = True
            STATE.link_pending = False
            STATE.link_title = title or url
            STATE.watch_started = True
            STATE.phase = PHASE_PLAYBACK_ACTIVE
            log("link playing after %.1fs: %s"
                % (time.monotonic() - t0, STATE.link_title))
            threading.Thread(target=_link_watcher, args=(gen,),
                             daemon=True, name="link-watch").start()
        else:
            STATE.link_pending = False
            STATE.link_active = False
            STATE.link_skip = []
            STATE.link_title = ""
            STATE.watch_started = False
            STATE.session_id = ""
            to_idle("link load failed")
            log("link load failed (no time-pos in 20s): %s" % url)
            return False, "link_unplayable"
    if STATE.session_gen == gen:
        try:
            _apply_default_english_audio()
            _mpv_cmd("set_property", "sid", "no")
        except Exception:
            pass
    _send_watch_status()
    _broadcast_snapshot()
    return True, ""


_LANG_NAMES = {
    "en": "English", "eng": "English",
    "hi": "Hindi", "hin": "Hindi",
    "mr": "Marathi", "mar": "Marathi",
    "ta": "Tamil", "tam": "Tamil",
    "te": "Telugu", "tel": "Telugu",
    "bn": "Bengali", "ben": "Bengali",
    "gu": "Gujarati", "guj": "Gujarati",
    "pa": "Punjabi", "pan": "Punjabi",
    "ur": "Urdu", "urd": "Urdu",
    "kn": "Kannada", "kan": "Kannada",
    "ml": "Malayalam", "mal": "Malayalam",
    "or": "Odia", "ori": "Odia",
    "as": "Assamese", "asm": "Assamese",
    "sa": "Sanskrit", "san": "Sanskrit",
    "es": "Spanish", "spa": "Spanish",
    "fr": "French", "fre": "French", "fra": "French",
    "de": "German", "ger": "German", "deu": "German",
    "it": "Italian", "ita": "Italian",
    "pt": "Portuguese", "por": "Portuguese",
    "ru": "Russian", "rus": "Russian",
    "ar": "Arabic", "ara": "Arabic",
    "ja": "Japanese", "jpn": "Japanese",
    "ko": "Korean", "kor": "Korean",
    "zh": "Chinese", "zho": "Chinese", "chi": "Chinese",
    "id": "Indonesian", "ind": "Indonesian",
    "ms": "Malay", "may": "Malay", "msa": "Malay",
    "tr": "Turkish", "tur": "Turkish",
    "nl": "Dutch", "dut": "Dutch", "nld": "Dutch",
    "pl": "Polish", "pol": "Polish",
    "th": "Thai", "tha": "Thai",
    "vi": "Vietnamese", "vie": "Vietnamese",
    "fa": "Persian", "fas": "Persian", "per": "Persian",
    "he": "Hebrew", "heb": "Hebrew",
    "sw": "Swahili", "swa": "Swahili",
}


def _lang_code(lang):
    return str(lang or "").strip().lower().replace("_", "-").split("-")[0]


def _lang_name(lang):
    code = _lang_code(lang)
    if not code:
        return ""
    return _LANG_NAMES.get(code) or code.upper()


def _track_label(t):
    title = str(t.get("title") or "").strip()
    lang = str(t.get("lang") or "").strip()
    lang_name = _lang_name(lang)
    if not title:
        title = lang_name or "Track %s" % (t.get("id") or "?")
    elif lang_name and lang_name.lower() not in title.lower():
        title = "%s (%s)" % (title, lang_name)
    if t.get("forced"):
        title += " (forced)"
    return title


def _media_track_payload():
    """All subtitle + audio tracks the current mpv file exposes, with
    friendly labels (language name when the track has no title)."""
    tracks = _mpv_get("track-list")
    subs, audios = [], []
    internal_subs = ("nowplaying.ass", "idle.ass", "ambient.ass")
    if isinstance(tracks, list):
        for t in tracks:
            if not isinstance(t, dict):
                continue
            typ = t.get("type")
            if typ not in ("sub", "audio"):
                continue
            try:
                tid = int(t.get("id"))
            except (TypeError, ValueError):
                continue
            if tid <= 0:
                continue
            ext = bool(t.get("external"))
            ext_file = os.path.basename(str(t.get("external-filename") or ""))
            if typ == "sub" and ext_file.lower() in internal_subs:
                continue
            item = {
                "id": tid,
                "label": _track_label(t),
                "title": str(t.get("title") or ""),
                "lang": str(t.get("lang") or ""),
                "codec": str(t.get("codec") or ""),
                "default": bool(t.get("default")),
                "forced": bool(t.get("forced")),
                "selected": bool(t.get("selected")),
                "external": ext,
            }
            if typ == "audio":
                item["channels"] = int(t.get("channels") or 0)
                audios.append(item)
            else:
                subs.append(item)
    sid_sel = next((t["id"] for t in subs if t.get("selected")), None)
    aid_sel = next((t["id"] for t in audios if t.get("selected")), None)
    return {"sid": sid_sel, "aid": aid_sel,
            "subtitles": subs, "audio": audios}


def _is_english_track(t):
    lang = _lang_code(t.get("lang"))
    title = str(t.get("title") or "").lower()
    return lang in ("en", "eng") or "english" in title


def _apply_default_english_audio():
    """Default to an English audio track when the stream offers one;
    otherwise mpv's own alang/auto choice stays."""
    try:
        tr = _media_track_payload()
        audio = tr.get("audio") or []
        if not audio:
            return None
        pick = None
        for t in audio:
            if _is_english_track(t):
                pick = t
                if t.get("default"):
                    break
        if pick is None:
            return None
        if tr.get("aid") == pick["id"]:
            return pick["id"]
        _mpv_cmd("set_property", "aid", pick["id"])
        log("default English audio -> track %s (%s)"
            % (pick["id"], pick.get("label") or pick.get("title") or ""))
        return pick["id"]
    except Exception as exc:
        log("default English audio failed:", exc)
        return None


def _send_watch_status():
    """WH025: Pi->phone watch status push (1 Hz from the watcher +
    on-change after transport commands). Broadcast to every phone.
    Never raises."""
    try:
        if STATE is None or not STATE.link_active:
            return
        pos = _link_time_pos()
        tracks = _media_track_payload()
        sid_n = tracks.get("sid")
        aid_n = tracks.get("aid")
        caps = _media_capabilities()
        _ws_broadcast({
            "type": "watch.status",
            "sessionId": getattr(STATE, "session_id", "") or "",
            "kind": _current_kind(),
            "position": round(float(pos), 3) if pos is not None else None,
            "duration": round(float(STATE.link_duration or 0), 3),
            "paused": _mpv_get("pause") is True,
            "speed": float(_mpv_get("speed") or 1),
            "sid": sid_n,
            "aid": aid_n,
            "subtitles": tracks.get("subtitles") or [],
            "audio": tracks.get("audio") or [],
            "stats": bool(getattr(STATE, "video_stats", False)),
            "title": STATE.link_title or "",
            "thumb": getattr(STATE, "link_thumb_url", "") or "",
            "isLive": bool(getattr(STATE, "link_is_live", False)),
            "capabilities": caps,
            "canPause": caps["canPause"], "canSeek": caps["canSeek"],
            "canSpeed": caps["canSpeed"], "canVolume": caps["canVolume"],
            "canMute": caps["canMute"], "canNext": caps["canNext"],
            "canPrev": caps["canPrev"],
        })
    except Exception:
        pass


def _link_watcher(gen):
    """WH024 watch monitor: SponsorBlock seeks, position saving, dead-
    stream resume (EOF before the natural end -> phone re-resolves at
    the saved position), and ABR-lite (1 s metrics, one-rung steps,
    60 s switch budget; climbs need >=45 s ahead for >=15 s, fetch
    >=1.5x the next rung, ~0 decoder drops and a clean PSU)."""
    def _idle_exit(pos, dur):
        with CAST_LOCK:
            if STATE.session_gen == gen and STATE.link_active:
                STATE.link_active = False
                STATE.link_skip = []
                title = STATE.link_title
                STATE.link_title = ""
                STATE.watch_started = False
                STATE.session_id = ""
                to_idle("link EOF")
                log("link ended naturally: %s" % title)
                _ws_broadcast({"type": "session.state", "state": "idle",
                               "position": round(float(pos or 0), 2),
                               "duration": round(float(dur or 0), 2)})
                _broadcast_snapshot()

    abr_on = bool(_watch_knob("abrEnabled", True))
    m_pos = None
    m_ahead = None
    m_drops = None
    m_vodrops = None
    m_t = 0.0
    ahead_good = 0
    rebuf_good = 0
    death_at = 0.0
    fill_bps = None  # last measured fill rate (network capability)
    seen_pos = False  # file-gone death only once playback was seen
    status_tick = 0
    while STATE.session_gen == gen and STATE.link_active:
        pos = _link_time_pos()
        dur = _mpv_get("duration")
        if dur:
            try:
                STATE.link_duration = float(dur)
            except Exception:
                pass
        if pos is not None:
            STATE.watch_position = float(pos)
            seen_pos = True
        # WH025: 1 Hz status push for the Pi-routed transport bar.
        status_tick += 1
        if status_tick % 2 == 0:
            _send_watch_status()
        # Death = explicit EOF flag, or the file vanished entirely
        # (hard demux failure e.g. expired URL: mpv unloads the file
        # and eof-reached becomes unavailable -- NOT a natural end.
        # Found by the WH024 S2 expiry soak: watcher spun forever.)
        file_gone = (pos is None and STATE.watch_started and seen_pos
                     and _mpv_get("core-idle") is True)
        if _mpv_get("eof-reached") is True or file_gone:
            eff_pos = float(pos) if pos is not None else float(
                STATE.watch_position or 0)
            reached_end = (STATE.link_duration > 0
                           and eff_pos >= STATE.link_duration - 8)
            if (STATE.watch_started and not reached_end
                    and STATE.watch_reresolve_attempts < 3):
                # Stream died mid-play (expired URL etc.): a page link the
                # Pi resolved itself is re-resolved locally; phone-resolved
                # streams ask the phone for a fresh URL at the saved
                # position. Stay in the loop until it answers (its load
                # bumps session_gen, which exits us) or attempts run out.
                web_page = (STATE.link_kind == "web"
                            and (STATE.link_source or "").startswith(
                                ("http://", "https://"))
                            and not _is_direct_media_url(STATE.link_source))
                if time.time() - death_at >= 20:
                    death_at = time.time()
                    STATE.watch_reresolve_attempts += 1
                    if web_page:
                        log("web stream died at %.1fs -> Pi reresolve (attempt %d)"
                            % (eff_pos, STATE.watch_reresolve_attempts))
                        try:
                            _mpv_cmd("script-message-to", "castpanel-stats",
                                     "watch-begin", "0")
                        except Exception:
                            pass
                        _watch_notice("Resuming\u2026")
                        threading.Thread(
                            target=_web_reresolve_job,
                            args=(STATE.link_source, eff_pos,
                                  STATE.link_title, gen),
                            daemon=True, name="web-reresolve").start()
                    else:
                        log("link stream died at %.1fs (attempt %d) -> reresolve"
                            % (eff_pos, STATE.watch_reresolve_attempts))
                        _watch_request_reresolve(
                            STATE.watch_rung or "720p", "expiry", eff_pos)
                time.sleep(0.5)
                continue
            _idle_exit(pos, STATE.link_duration)
            return
        # SponsorBlock (unchanged field behaviour).
        segs = STATE.link_skip
        if segs and pos is not None:
            for s, e in segs:
                if s <= pos < e - 0.25:
                    log("link skip segment %.1f-%.1f at %.1f" % (s, e, pos))
                    _mpv_cmd("seek", e, "absolute")
                    break
        # First real playback of this load: armed with the short
        # steady-state cushion (1 s default, knob watchRebufferWait).
        if not STATE.watch_started and pos is not None:
            if _mpv_get("paused-for-cache") is False:
                STATE.watch_started = True
                _mpv_cmd("set_property", "cache-pause-wait",
                         str(int(_watch_knob("watchRebufferWait", 1))))
                log("link playback started (rebuffer cushion armed)")
        # ABR-lite metrics, 1 s cadence. Soft picture > freeze: steps
        # trade height for continuity, never frame-drops (WH021).
        now = time.time()
        if abr_on and STATE.watch_started and now - m_t >= 1.0 \
                and STATE.watch_rung in WATCH_RUNGS:
            dt = now - m_t if m_t else 0.0
            m_t = now
            ahead = _mpv_get("demuxer-cache-duration")
            ahead_f = float(ahead) if isinstance(ahead, (int, float)) else None
            # Decoder drops gate the climb; VO presentation drops are
            # the 1080p reality check. A throttled Pi3 at 1080p drops
            # frames in the renderer long before the decoder struggles,
            # so step down on sustained VO drops too instead of trusting
            # the permanent under-voltage flag.
            drops = _mpv_get("decoder-frame-drop-count")
            if not isinstance(drops, (int, float)):
                drops = None
            drop_rate = None
            if drops is not None and m_drops is not None and dt > 0:
                drop_rate = max(0.0, (float(drops) - m_drops) / dt)
            vo_drops = _mpv_get("frame-drop-count")
            if not isinstance(vo_drops, (int, float)):
                vo_drops = None
            vo_drop_rate = None
            if vo_drops is not None and m_vodrops is not None and dt > 0:
                vo_drop_rate = max(0.0, (float(vo_drops) - m_vodrops) / dt)
            fetch_bps = None
            if (m_pos is not None and m_ahead is not None
                    and ahead_f is not None and pos is not None and dt > 0
                    and STATE.watch_target_bps > 0):
                fetched_sec = (float(pos) - m_pos) + (ahead_f - m_ahead)
                if fetched_sec >= 0:
                    fetch_bps = fetched_sec * STATE.watch_target_bps / dt
                    # Steady state fetches at exactly the stream bitrate;
                    # only while the window is FILLING does fetch_bps
                    # measure network capability. Remember the BEST
                    # fill rate as the climb yardstick (S4 proof: a
                    # steady-state-only gate can never pass, and a
                    # late jitter sample must not poison the fill).
                    if ahead_f > m_ahead + 0.2 and (
                            fill_bps is None or fetch_bps > fill_bps):
                        fill_bps = fetch_bps
            m_pos = float(pos) if pos is not None else m_pos
            m_ahead = ahead_f if ahead_f is not None else m_ahead
            m_drops = drops
            m_vodrops = vo_drops
            if dt > 0:
                rung = STATE.watch_rung
                ridx = WATCH_RUNGS.index(rung)
                switch_ok = (now - STATE.watch_last_switch) >= 60
                rebuf_good = (rebuf_good + 1
                              if _mpv_get("paused-for-cache") is True else 0)
                if switch_ok and ridx > 0 and (
                        rebuf_good >= 2
                        or (drop_rate is not None and drop_rate > 2.0)
                        or (vo_drop_rate is not None and vo_drop_rate > 4.0)):
                    _watch_request_reresolve(
                        WATCH_RUNGS[ridx - 1], "stepdown",
                        float(pos or STATE.watch_position or 0))
                    rebuf_good = 0
                    ahead_good = 0
                nxt_bps = WATCH_RUNG_BPS[WATCH_RUNGS[min(ridx + 1, len(WATCH_RUNGS) - 1)]]
                clean = (ahead_f is not None and ahead_f >= 45
                         and (drop_rate is None or drop_rate < 0.5)
                         and (vo_drop_rate is None or vo_drop_rate < 2.0)
                         and (fill_bps is None
                              or fill_bps >= 1.5 * nxt_bps))
                ahead_good = ahead_good + 1 if clean else 0
                if ahead_good >= 15 and switch_ok and ridx < len(WATCH_RUNGS) - 1:
                    nxt = WATCH_RUNGS[ridx + 1]
                    if nxt != "1080p" or not STATE.watch_climbed_1080:
                        if nxt == "1080p":
                            STATE.watch_climbed_1080 = True
                        _watch_request_reresolve(
                            nxt, "climb",
                            float(pos or STATE.watch_position or 0))
                        ahead_good = 0
        time.sleep(0.5)


def stop_link_player():
    """Stop AF-2 / Live TV / local movie in the SAME mpv -> idle.
    Caller must NOT hold CAST_LOCK (non-reentrant); end_cast_session
    inlines this."""
    with CAST_LOCK:
        was_kind = getattr(STATE, "link_kind", "link")
        was_live = was_kind == "live"
        was_movie = was_kind == "movie"
        STATE.session_gen += 1
        STATE.session_id = ""
        STATE.link_active = False
        STATE.link_skip = []
        STATE.link_title = ""
        STATE.link_source = ""
        STATE.link_thumb_url = ""
        STATE.link_is_live = False
        STATE.watch_started = False
        STATE.watch_position = 0.0
        STATE.link_kind = ""
        if was_live:
            STATE.live_error = None
            STATE.live_error_message = ""
            STATE.live_codec_warning = ""
        if was_movie:
            STATE.media_path = ""
        to_idle("link stop" if was_kind == "link" else "%s stop" % was_kind)
    if was_live:
        _send_iptv_state("idle")
    elif was_movie:
        _send_media_state("idle")


# ---------------------------------------------------------------- Live TV / movies / web / CEC (Phases 1-7)

LIVE_TRY_SECONDS = 9.0
LIVE_STALL_SECONDS = 25.0
LIVE_MAX_ATTEMPTS = 12
VIDEO_EXTS = (".mp4", ".mkv", ".webm", ".avi", ".mov", ".m4v", ".ts", ".mpg", ".mpeg")
AUDIO_EXTS = (".mp3", ".aac", ".m4a", ".flac", ".ogg", ".wav", ".opus")
CEC_DEV = "/dev/cec0"


REVISION_LOCK = threading.Lock()


def _next_revision():
    """Monotonic state revision shared by every push/snapshot."""
    if STATE is None:
        return 0
    with REVISION_LOCK:
        STATE.revision = int(getattr(STATE, "revision", 0)) + 1
        return STATE.revision


def _ws_broadcast(payload, bump=True):
    """Send one payload to EVERY connected phone (multi-device sync)."""
    if STATE is None:
        return 0
    if isinstance(payload, dict) and bump and "revision" not in payload:
        payload = dict(payload)
        payload["revision"] = _next_revision()
        payload["seq"] = payload["revision"]
    try:
        return STATE.ws_clients.broadcast(payload)
    except Exception:
        return 0


def _current_kind():
    """Authoritative media kind for the state snapshot."""
    if STATE is None:
        return "idle"
    if STATE.casting:
        return "audio" if STATE.session_media == "a" else "cast"
    if STATE.link_active:
        kind = STATE.link_kind or "link"
        if kind == "live":
            return "iptv"
        if kind == "movie":
            return "link"
        if kind == "web":
            return "link"
        src = (STATE.link_source or "").lower()
        return "youtube" if ("youtube.com" in src or "youtu.be" in src) \
            else "link"
    if STATE.screen in ("ambient", "ambient_photo") or (
            STATE.ambient_enabled
            and STATE.phase in (PHASE_AMBIENT_STARTING, PHASE_AMBIENT_ACTIVE)):
        return "ambient"
    return "idle"


def _media_capabilities():
    """Controls that can actually do something in the current kind."""
    kind = _current_kind()
    caps = {"canPause": False, "canSeek": False, "canSpeed": False,
            "canVolume": True, "canMute": True, "canNext": False,
            "canPrev": False, "canStop": kind != "idle"}
    if kind in ("youtube", "link"):
        caps.update(canPause=True, canSpeed=True, canNext=False,
                    canPrev=False)
        caps["canSeek"] = (not STATE.link_is_live
                           and float(STATE.link_duration or 0) > 0)
    elif kind == "iptv":
        caps.update(canPause=True, canNext=True, canPrev=True)
    elif kind in ("cast", "audio"):
        caps.update(canPause=True)
    elif kind == "ambient":
        caps.update(canPause=True, canNext=True, canPrev=True)
    elif kind == "idle":
        caps.update(canVolume=False, canMute=False)
    return caps


def _build_state_snapshot(rev=None):
    """One authoritative snapshot (REST /state and WS state.get)."""
    if STATE is None:
        return {"type": "state.snapshot", "revision": 0, "seq": 0,
                "kind": "idle", "playback": {"state": "idle"}}
    if rev is None:
        rev = int(getattr(STATE, "revision", 0))
    kind = _current_kind()
    caps = _media_capabilities()
    position = None
    duration = 0.0
    paused = False
    speed = 1.0
    state = "idle"
    title = ""
    thumb = ""
    source = ""
    error = None
    status = ""
    is_live = False
    media = {}
    if kind in ("youtube", "link", "iptv"):
        pos = _link_time_pos()
        try:
            position = round(float(pos), 3) if pos is not None else None
        except (TypeError, ValueError):
            position = None
        try:
            duration = round(float(STATE.link_duration or 0), 3)
        except (TypeError, ValueError):
            duration = 0.0
        paused = _mpv_get("pause") is True
        try:
            speed = float(_mpv_get("speed") or 1)
        except (TypeError, ValueError):
            speed = 1.0
        title = STATE.link_title or ""
        thumb = getattr(STATE, "link_thumb_url", "") or ""
        is_live = bool(getattr(STATE, "link_is_live", False)) \
            or kind == "iptv"
        if is_live:
            duration = 0.0
        source = (STATE.link_source if kind != "iptv"
                  else (STATE.live_source_name or "iptv"))
        state = ("paused" if paused else
                 ("error" if (kind == "iptv" and STATE.live_error
                              and STATE.phase == PHASE_ERROR) else
                  ("playing" if STATE.phase == PHASE_PLAYBACK_ACTIVE
                   else "starting")))
        error = STATE.live_error if kind == "iptv" else None
        status = STATE.live_codec_warning if kind == "iptv" else ""
        media = {"channelId": STATE.live_channel_id if kind == "iptv" else "",
                 "sourceIndex": (getattr(STATE, "live_stream_idx", 0)
                                 if kind == "iptv" else 0),
                 "sourceCount": (len(getattr(STATE, "live_streams", []) or [])
                                 if kind == "iptv" else 0),
                 "rung": getattr(STATE, "watch_rung", "") if kind != "iptv" else ""}
    elif kind in ("cast", "audio"):
        meta = STATE.cast_meta or {}
        title = str(meta.get("title") or "")
        artist = str(meta.get("artist") or "")
        if artist:
            title = ("%s - %s" % (title, artist)).strip(" -")
        source = str(meta.get("app") or ("rtsp-audio" if kind == "audio"
                                         else "rtsp"))
        try:
            base_pos = float(meta.get("positionMs") or 0) / 1000.0
        except (TypeError, ValueError):
            base_pos = 0.0
        try:
            duration = round(max(0.0, float(meta.get("durationMs") or 0) / 1000.0), 3)
        except (TypeError, ValueError):
            duration = 0.0
        # Multi-phone sync: paused is BOTH the TV's own pause (set by any
        # phone's toggle command) and the source phone's app being paused.
        mpv_paused = _mpv_get("pause") is True
        playing_meta = bool(meta.get("playing"))
        paused = mpv_paused or not playing_meta
        pos_s = base_pos
        if playing_meta and not mpv_paused and STATE.meta_wall:
            try:
                pos_s += max(0.0, time.time() - float(STATE.meta_wall))
            except (TypeError, ValueError):
                pass
        if duration > 0:
            pos_s = min(pos_s, duration)
        position = round(max(0.0, pos_s), 3)
        state = "playing" if STATE.casting and not paused else (
            "paused" if STATE.casting else "starting")
        media = {"album": meta.get("album") or "",
                 "artist": meta.get("artist") or "",
                 "app": meta.get("app") or "",
                 "bitrate": meta.get("bitrate") or 0}
    elif kind == "ambient":
        title = "Ambient photos"
        source = "ambient"
        state = "playing" if STATE.phase == PHASE_AMBIENT_ACTIVE else "starting"
        position = None
        duration = 0.0
        media = {"photos": len(_ambient_photos()),
                 "enabled": bool(STATE.ambient_enabled),
                 "refreshing": bool(STATE.ambient_refreshing)}
        error = STATE.ambient_last_error
    session_id = getattr(STATE, "session_id", "") or ""
    playback = {"state": state, "position": position, "duration": duration,
                "speed": speed, "paused": paused, "isLive": is_live}
    return {
        "type": "state.snapshot", "revision": rev, "seq": rev,
        "sessionId": session_id, "kind": kind, "source": source,
        "title": title, "thumbnail": thumb, "thumb": thumb,
        "playback": playback, "position": position, "duration": duration,
        "speed": speed, "paused": paused, "isLive": is_live,
        "capabilities": caps, "error": error, "status": status,
        "media": media, "screen": STATE.screen, "phase": STATE.phase,
        "updatedAt": round(time.time(), 3),
    }


def _broadcast_snapshot():
    """Bump revision and push the authoritative snapshot to all phones."""
    if STATE is None:
        return None
    snap = _build_state_snapshot(_next_revision())
    _ws_broadcast(snap, bump=False)
    return snap


def _remote_ack(action, ok=True, **extra):
    res = {"type": "command.ack", "action": action, "ok": bool(ok),
           "revision": int(getattr(STATE, "revision", 0)),
           "sessionId": getattr(STATE, "session_id", "") or ""}
    res.update(extra)
    return res


def _remote_finish(action, ok=True, **extra):
    """Push fresh status/snapshot after a successful remote command."""
    if STATE is not None:
        try:
            _send_watch_status()
        except Exception:
            pass
        snap = _broadcast_snapshot()
        if snap is not None:
            extra.setdefault("revision", snap.get("revision"))
            extra.setdefault("state", snap.get("playback", {}).get("state"))
    return _remote_ack(action, ok, **extra)


def _execute_remote_command(action, msg=None):
    """One dispatcher for every phone remote/nav/transport command (WS
    session.command + REST /remote). Returns an ack dict; never raises.
    Works for YouTube/link/audio/cast/ambient/IPTV through the ONE mpv
    (IPC) and cec-ctl for TV navigation keys."""
    msg = msg if isinstance(msg, dict) else {}
    action = str(action or "").strip()
    if STATE is None:
        return {"type": "command.ack", "action": action, "ok": False,
                "error": "not_ready"}
    kind = _current_kind()
    try:
        if action in ("state", "get_state", "snapshot", "status"):
            snap = _build_state_snapshot()
            snap["action"] = action
            snap["ok"] = True
            return snap
        if action == "stop":
            if STATE.casting:
                end_cast_session("remote stop")
            elif STATE.link_active or STATE.link_kind:
                stop_link_player()
            return _remote_finish("stop", True, stateName="idle")
        if action in ("pause", "play", "resume", "play_pause", "toggle"):
            if kind == "idle":
                return _remote_ack(action, False, error="nothing_playing")
            if action in ("play_pause", "toggle"):
                cur_paused = _mpv_get("pause") is True
                # Mirror/music cast: a paused source app also counts as
                # paused, so Play never "toggles" into pausing the TV again.
                if kind in ("cast", "audio") and not bool(
                        (STATE.cast_meta or {}).get("playing")):
                    cur_paused = True
                want = not cur_paused
            else:
                want = action == "pause"
            ok = _mpv_cmd("set_property", "pause", bool(want))
            if not ok:
                return _remote_ack(action, False, error="mpv_unavailable")
            return _remote_finish(action, True,
                                  paused=bool(want),
                                  title=STATE.link_title or "")
        if action in ("seek", "seek_to"):
            caps = _media_capabilities()
            if not caps["canSeek"] or kind in ("iptv", "cast", "audio",
                                               "ambient", "idle"):
                return _remote_ack(action, False, error="not_seekable")
            try:
                pos = float(msg.get("position", msg.get("value", 0)) or 0)
            except (TypeError, ValueError):
                return _remote_ack(action, False, error="bad_position")
            if pos < 0:
                return _remote_ack(action, False, error="bad_position")
            ok = _mpv_cmd("seek", pos, "absolute+exact")
            if not ok:
                return _remote_ack(action, False, error="mpv_unavailable")
            time.sleep(0.12)
            return _remote_finish(action, True, position=round(pos, 3))
        if action in ("seek_rel", "seek_forward", "seek_back",
                      "seek_backward", "skip_forward", "skip_back"):
            if not _media_capabilities()["canSeek"]:
                return _remote_ack(action, False, error="not_seekable")
            try:
                delta = abs(float(msg.get("delta",
                                         msg.get("seconds", 10)) or 10))
            except (TypeError, ValueError):
                delta = 10.0
            if action in ("seek_back", "seek_backward", "skip_back"):
                delta = -delta
            ok = _mpv_cmd("seek", delta, "relative")
            if not ok:
                return _remote_ack(action, False, error="mpv_unavailable")
            time.sleep(0.12)
            return _remote_finish(action, True, delta=round(delta, 2))
        if action == "speed":
            if kind == "idle":
                return _remote_ack(action, False, error="nothing_playing")
            try:
                speed = float(msg.get("speed", msg.get("value", 1)) or 1)
            except (TypeError, ValueError):
                return _remote_ack(action, False, error="bad_speed")
            if not (0.25 <= speed <= 4.0):
                return _remote_ack(action, False, error="bad_speed")
            ok = _mpv_cmd("set_property", "speed", speed)
            if not ok:
                return _remote_ack(action, False, error="mpv_unavailable")
            return _remote_finish(action, True, speed=speed)
        if action == "volume":
            if kind == "idle":
                return _remote_ack(action, False, error="nothing_playing")
            try:
                if msg.get("value") is not None:
                    val = max(0.0, min(130.0, float(msg.get("value"))))
                    ok = _mpv_cmd("set_property", "volume", val)
                else:
                    delta = float(msg.get("delta", 5) or 5)
                    ok = _mpv_cmd("add", "volume", delta)
            except (TypeError, ValueError):
                return _remote_ack(action, False, error="bad_volume")
            if not ok:
                return _remote_ack(action, False, error="mpv_unavailable")
            vol = _mpv_get("volume")
            return _remote_finish(action, True,
                                  volume=round(float(vol), 1)
                                  if isinstance(vol, (int, float)) else None)
        if action == "mute":
            if kind == "idle":
                return _remote_ack(action, False, error="nothing_playing")
            if "value" in msg or "mute" in msg:
                want = bool(msg.get("value", msg.get("mute")))
                ok = _mpv_cmd("set_property", "mute", want)
            else:
                ok = _mpv_cmd("cycle", "mute")
            if not ok:
                return _remote_ack(action, False, error="mpv_unavailable")
            muted = _mpv_get("mute")
            return _remote_finish(action, True,
                                  muted=muted if isinstance(muted, bool) else None)
        if action == "sid":
            sid_v = msg.get("sid")
            try:
                val = ("no" if sid_v in (None, "off", -1, False)
                       else int(sid_v))
            except (TypeError, ValueError):
                return _remote_ack(action, False, error="bad_sid")
            ok = _mpv_cmd("set_property", "sid", val)
            if not ok:
                return _remote_ack(action, False, error="mpv_unavailable")
            return _remote_finish(action, True, sid=(None if val == "no" else val))
        if action == "aid":
            aid_v = msg.get("aid")
            try:
                if aid_v in (None, "auto"):
                    val = "auto"
                elif aid_v in ("off", -1, False):
                    val = "no"
                else:
                    val = int(aid_v)
            except (TypeError, ValueError):
                return _remote_ack(action, False, error="bad_aid")
            ok = _mpv_cmd("set_property", "aid", val)
            if not ok:
                return _remote_ack(action, False, error="mpv_unavailable")
            return _remote_finish(action, True,
                                  aid=(None if val in ("no", "auto") else val))
        if action == "stats":
            flag = msg.get("stats", msg.get("enabled", msg.get("on", True)))
            if isinstance(flag, str):
                want = flag.strip().lower() not in ("0", "false", "no", "off", "")
            else:
                want = bool(flag)
            STATE.video_stats = want
            _persist_pi_setting("videoStatsOverlay", want)
            _stats_cmd(want)
            return _remote_finish(action, True, stats=want)
        if action == "sub_add":
            sub_url = str(msg.get("url", ""))
            if not sub_url.startswith(("http://", "https://")):
                return _remote_ack(action, False, error="bad_url")
            ok = _mpv_cmd("sub-add", sub_url, "auto")
            if not ok:
                return _remote_ack(action, False, error="mpv_unavailable")
            return _remote_finish(action, True)
        if action in ("next", "prev", "previous"):
            forward = action == "next"
            if kind == "iptv":
                res = _switch_live_source(1 if forward else -1)
                return _remote_finish(action, bool(res.get("ok")),
                                      error=res.get("error"))
            if kind == "ambient" or STATE.screen in ("ambient",
                                                     "ambient_photo"):
                ok = _mpv_cmd("playlist-next" if forward else "playlist-prev")
                if not ok:
                    return _remote_ack(action, False,
                                       error="mpv_unavailable")
                return _remote_finish(action, True)
            return _remote_ack(action, False, error="no_playlist")
        if action in ("volume_up", "volume_down"):
            return _remote_finish(action, True, cec=_cec_action(action))
        nav = action
        if action == "nav":
            nav = str(msg.get("key") or msg.get("name") or "").strip()
        nav_alias = {"back": "exit", "home": "root_menu",
                     "menu": "setup_menu", "info": "display_information",
                     "select_key": "select"}
        nav = nav_alias.get(nav, nav)
        if nav in CEC_UI_CMDS or nav in ("tv_on", "power_on", "tv_off",
                                         "power_off"):
            res = _cec_action(nav)
            return _remote_finish(action, bool(res.get("ok")),
                                  cec=res, tv=res)
        return _remote_ack(action, False, error="unknown_command")
    except Exception as exc:
        log("remote command %r failed: %s" % (action, exc))
        return _remote_ack(action, False, error="remote_failed",
                           detail=str(exc)[:120])


def _live_source_options():
    streams = list(getattr(STATE, "live_streams", []) or [])
    out = []
    seen = set()
    for i, st in enumerate(streams):
        q = str(st.get("quality") or "").strip()
        labels = st.get("labels") or []
        if not q and isinstance(labels, list):
            for lab in labels:
                t = str(lab or "").strip()
                if t.lower().endswith("p") and any(ch.isdigit() for ch in t):
                    q = t
                    break
        label = q or ("Stream %d" % (i + 1))
        if label in seen:
            label = "%s (%d)" % (label, i + 1)
        seen.add(label)
        out.append({"index": i, "label": label, "quality": q})
    return out


def _send_iptv_state(state, title="", error="", message="", quality="",
                     codec="", codecWarning="", attempt=0,
                     source=None, sourceIndex=None, sourceCount=None):
    if source is None:
        source = getattr(STATE, "live_source_name", "") or ""
    if sourceIndex is None:
        sourceIndex = getattr(STATE, "live_stream_idx", 0)
    if sourceCount is None:
        sourceCount = len(getattr(STATE, "live_streams", []) or [])
    _ws_broadcast({
        "type": "iptv.state", "state": state, "kind": "live",
        "channelId": getattr(STATE, "live_channel_id", "") if state != "idle" else "",
        "title": title or (STATE.link_title if state != "idle" else ""),
        "error": error or None, "message": message or "",
        "quality": quality or "", "codec": codec or "",
        "codecWarning": codecWarning or "", "attempt": int(attempt or 0),
        "source": source or "", "sourceIndex": int(sourceIndex or 0),
        "sourceCount": int(sourceCount or 0),
        "auto": bool(getattr(STATE, "live_auto", True)),
        "sources": (_live_source_options() if state != "idle" else []),
    })


def _send_media_state(state, title="", error="", message="",
                      codecWarning=""):
    _ws_broadcast({
        "type": "media.state", "state": state, "kind": "movie",
        "title": title or (STATE.link_title if state != "idle" else ""),
        "path": getattr(STATE, "media_path", "") if state != "idle" else "",
        "error": error or None, "message": message or "",
        "codecWarning": codecWarning or "",
    })


def _now_playing_summary():
    kind = STATE.link_kind if STATE.link_active else ""
    if kind not in ("live", "movie"):
        return {"active": False, "kind": "", "id": "", "title": "",
                "state": "idle", "error": None, "codecWarning": "",
                "mediaPath": ""}
    st = "error" if (kind == "live" and STATE.live_error) else (
        "playing" if STATE.phase == PHASE_PLAYBACK_ACTIVE else "starting")
    return {
        "active": True, "kind": kind,
        "id": STATE.live_channel_id if kind == "live" else "",
        "title": STATE.link_title,
        "state": st,
        "error": STATE.live_error if kind == "live" else None,
        "message": (getattr(STATE, "live_error_message", "") or ""
                    if kind == "live" else ""),
        "codecWarning": (STATE.live_codec_warning if kind == "live" else ""),
        "mediaPath": STATE.media_path if kind == "movie" else "",
        "source": (getattr(STATE, "live_source_name", "") if kind == "live" else ""),
        "sourceIndex": (getattr(STATE, "live_stream_idx", 0) if kind == "live" else 0),
        "sourceCount": (len(getattr(STATE, "live_streams", []) or []) if kind == "live" else 0),
        "auto": bool(getattr(STATE, "live_auto", True)) if kind == "live" else False,
        "sources": (_live_source_options() if kind == "live" else []),
    }


def _iptv_auto_loop():
    """Daily iptv-org refresh: first boot fills the DB, then once per day.
    Offline or failed refresh keeps the old data and retries in 30 min."""
    time.sleep(3)
    while True:
        delay = 3600
        try:
            st = IPTV.status()
            if st["channelCount"] == 0 or IPTV.age_seconds() > iptv.CATALOGUE_TTL:
                log("iptv refresh start (channels=%d age=%.0fs)"
                    % (st["channelCount"], IPTV.age_seconds()))
                res = IPTV.refresh(force=(st["channelCount"] == 0))
                if res.get("ok"):
                    log("iptv refresh ok: changed=%s" % res.get("changed"))
                else:
                    log("iptv refresh failed (keeping old data):", res.get("error"))
                    delay = 1800
        except Exception as exc:
            log("iptv auto loop error:", exc)
            delay = 1800
        time.sleep(delay)


def _set_http_headers(att):
    fields = ["User-Agent: " + (att.get("user_agent") or iptv.UA_STREAM)]
    if att.get("referrer"):
        fields.append("Referer: " + att["referrer"])
    _mpv_cmd("set_property", "http-header-fields", fields)


def _zoom_video_zoom(percent):
    """Percent scale -> mpv video-zoom (log2 factor). 0% = 1.0 (off)."""
    try:
        pct = max(-20, min(100, int(round(float(percent)))))
    except (TypeError, ValueError):
        pct = 0
    return round(math.log2(1.0 + pct / 100.0), 4)


def _apply_zoom(percent):
    _mpv_cmd("set_property", "video-zoom", _zoom_video_zoom(percent))


def _scale_state(cid=""):
    kind = STATE.link_kind if STATE.link_active else ""
    live_id = STATE.live_channel_id if kind == "live" else ""
    eff = IPTV.effective_zoom(live_id, live=True) if live_id else IPTV.get_global_zoom()
    return {
        "ok": True,
        "globalZoom": IPTV.get_global_zoom(),
        "channelZoom": IPTV.get_channel_zoom(live_id or cid),
        "hasChannelOverride": IPTV.has_channel_zoom(live_id or cid),
        "effectiveZoom": eff,
        "activeKind": kind,
        "activeId": live_id,
    }


def _scale_post(data):
    action = str(data.get("action") or "set").strip()
    target = str(data.get("target") or "global").strip().lower()
    if target not in ("global", "channel"):
        return {"ok": False, "error": "bad_target"}
    cid = str(data.get("id") or "").strip()
    if action == "reset":
        res = IPTV.set_zoom(target, 0, cid)
    elif action == "adjust":
        delta = int(data.get("delta") or 0)
        base = (IPTV.get_channel_zoom(cid) if target == "channel"
                else IPTV.get_global_zoom())
        res = IPTV.set_zoom(target, base + delta, cid)
    else:
        res = IPTV.set_zoom(target, data.get("percent"), cid)
    if not res.get("ok"):
        return res
    applied = False
    kind = STATE.link_kind if STATE.link_active else ""
    if target == "global":
        if kind in ("link", "movie", "web"):
            _apply_zoom(IPTV.get_global_zoom())
            applied = True
        elif kind == "live" and STATE.live_channel_id \
                and not IPTV.has_channel_zoom(STATE.live_channel_id):
            _apply_zoom(IPTV.get_global_zoom())
            applied = True
    elif kind == "live" and (not cid or cid == STATE.live_channel_id):
        _apply_zoom(IPTV.effective_zoom(STATE.live_channel_id, live=True))
        applied = True
    st = _scale_state()
    st["applied"] = applied
    return st


def _live_props():
    """Player properties for Live TV: small low-latency cache, fast zap,
    hardware H.264 decode. Never inherits Watch / ambient props."""
    _ambient_props_off()
    _clear_audio_files()
    _mpv_cmd("set_property", "pause", False)
    _mpv_cmd("set_property", "speed", 1)
    _set_loop(False)
    _mpv_cmd("set_property", "demuxer-lavf-o", "")
    _mpv_cmd("set_property", "demuxer-lavf-format", "")
    _mpv_cmd("set_property", "cache", "yes")
    _mpv_cmd("set_property", "cache-secs",
             str(int(_watch_knob("liveCacheSecs", 20))))
    _mpv_cmd("set_property", "demuxer-readahead-secs",
             str(int(_watch_knob("liveReadAheadSecs", 15))))
    _mpv_cmd("set_property", "demuxer-max-bytes",
             "%dMiB" % int(_watch_knob("liveMaxBytesMiB", 48)))
    _mpv_cmd("set_property", "demuxer-max-back-bytes", "8MiB")
    _mpv_cmd("set_property", "cache-on-disk", "no")
    _mpv_cmd("set_property", "cache-pause", "no")
    _mpv_cmd("set_property", "cache-pause-initial", "no")
    _mpv_cmd("set_property", "cache-pause-wait", "2")
    _mpv_cmd("set_property", "hwdec", "v4l2m2m")
    _mpv_cmd("set_property", "vid", "auto")
    _mpv_cmd("set_property", "alang", "en,eng,english")
    _mpv_cmd("set_property", "aid", "auto")
    _mpv_cmd("set_property", "sid", "no")
    _watch_lua_end()
    _stats_cmd(False)


def _expand_live_stream(st):
    """One catalogue stream -> ordered playable URLs. HLS masters are
    parsed: best variant for this Pi first, then lower variants, then
    the master URL itself (mpv picks its own). Non-HLS = one URL."""
    url = st.get("url") or ""
    ua = st.get("user_agent") or ""
    ref = st.get("referrer") or ""
    quality = st.get("quality") or ""
    out = []
    seen = set()
    if iptv.is_hls_url(url):
        try:
            variants = iptv.hls_variants(url, ua, ref, timeout=6)
        except Exception:
            variants = []
        for v in variants[:4]:
            if v.get("height"):
                label = "%dp" % v["height"]
            else:
                label = (quality + " variant").strip()
            if v["url"] not in seen:
                seen.add(v["url"])
                out.append({"url": v["url"], "user_agent": ua,
                            "referrer": ref, "label": label})
    if url and url not in seen:
        out.append({"url": url, "user_agent": ua, "referrer": ref,
                    "label": quality or "stream"})
    return out


def _live_try_attempt(att, gen):
    """Load one URL into the ONE mpv and wait for a real picture time."""
    if STATE.session_gen != gen:
        return False, "superseded"
    target = att["url"]
    _set_http_headers(att)
    t0 = time.monotonic()
    ok = mpv_loadfile(target)
    if not ok:
        return False, "load_rejected"
    matched = False
    matched_at = 0.0
    deadline = t0 + LIVE_TRY_SECONDS
    while time.monotonic() < deadline:
        if STATE.session_gen != gen:
            return False, "superseded"
        path = _mpv_get("path")
        pos = _link_time_pos()
        idle = _mpv_get("idle-active") is True
        eof = _mpv_get("eof-reached") is True
        now = time.monotonic()
        if (isinstance(path, str) and path
                and (path == target or path.startswith(target))):
            if not matched:
                matched = True
                matched_at = now
            # Require a live picture on the NEW file (not the old time-pos).
            if not idle and not eof and pos is not None and (
                    now - matched_at >= 0.6
                    or (pos is not None and pos > 0.05 and not idle)):
                codec = _mpv_get("video-codec") or ""
                if any(tag in str(codec).lower() for tag in ("hevc", "h265")):
                    # Pi 3B+ has no HEVC hardware decoder. Never commit a
                    # software-decoded HEVC source that can saturate all 4
                    # cores; _live_worker continues through H.264 variants.
                    return False, "unsupported_hevc"
                return True, str(codec)
        elif not matched and idle and now - t0 > 1.5:
            return False, "not_loaded"
        elif matched and (idle or eof) and now - matched_at > 0.8:
            return False, "stream_ended"
        time.sleep(0.2)
    return False, "timeout"


def _codec_warning(codec):
    c = (codec or "").lower()
    if not c:
        return ""
    if "h264" in c or "avc" in c:
        return ""
    if "hevc" in c or "h265" in c:
        return "This stream uses HEVC (H.265). The Pi is tested for H.264 only."
    return "This stream uses %s. The Pi can play H.264 smoothly; other codecs may stutter." % codec


def _switch_live_source(delta):
    """Move to the previous or next source (manual pick: Auto turns off)."""
    if not getattr(STATE, "link_active", False) or getattr(STATE, "link_kind", "") != "live":
        return {"ok": False, "error": "not_live"}
    streams = list(getattr(STATE, "live_streams", []) or [])
    if not streams:
        return {"ok": False, "error": "no_streams"}
    cur = int(getattr(STATE, "live_stream_idx", 0) or 0)
    new = cur + int(delta)
    if new < 0 or new >= len(streams):
        return {"ok": False, "error": "out_of_range"}
    name = STATE.link_title
    with CAST_LOCK:
        STATE.session_gen += 1
        gen = STATE.session_gen
        STATE.live_auto = False
        STATE.live_stream_idx = new
        STATE.live_urls_left = []
        STATE.live_attempts = 0
        STATE.live_error = None
        STATE.live_error_message = ""
        STATE.link_active = True
        STATE.link_kind = "live"
        STATE.screen = "live"
        STATE.phase = PHASE_PLAYBACK_STARTING
    threading.Thread(target=lambda: _live_recover(gen, name),
                     daemon=True, name="live-source-switch").start()
    return {"ok": True, "starting": True, "auto": False,
            "sourceIndex": new}


def _select_live_source(index):
    """Manual quality/source pick: Auto turns off and only this source is
    tried (no automatic walking through the other channel streams)."""
    if not getattr(STATE, "link_active", False) or getattr(STATE, "link_kind", "") != "live":
        return {"ok": False, "error": "not_live"}
    streams = list(getattr(STATE, "live_streams", []) or [])
    if not streams:
        return {"ok": False, "error": "no_streams"}
    try:
        idx = int(index)
    except (TypeError, ValueError):
        return {"ok": False, "error": "bad_index"}
    if idx < 0 or idx >= len(streams):
        return {"ok": False, "error": "out_of_range"}
    name = STATE.link_title
    with CAST_LOCK:
        STATE.session_gen += 1
        gen = STATE.session_gen
        STATE.live_auto = False
        STATE.live_stream_idx = idx
        STATE.live_urls_left = []
        STATE.live_attempts = 0
        STATE.live_error = None
        STATE.live_error_message = ""
        STATE.link_active = True
        STATE.link_kind = "live"
        STATE.screen = "live"
        STATE.phase = PHASE_PLAYBACK_STARTING
    threading.Thread(target=lambda: _live_recover(gen, name),
                     daemon=True, name="live-source-select").start()
    return {"ok": True, "starting": True, "auto": False,
            "sourceIndex": idx}


def _set_live_auto(enabled):
    """Toggle automatic stream fallback. Manual picks turn it off; the
    phone can turn it back on at any time."""
    want = bool(enabled)
    with CAST_LOCK:
        STATE.live_auto = want
        retry = (want and getattr(STATE, "link_active", False)
                 and getattr(STATE, "link_kind", "") == "live"
                 and (STATE.phase == PHASE_ERROR or STATE.live_error))
        if retry:
            STATE.session_gen += 1
            gen = STATE.session_gen
            name = STATE.link_title
            STATE.live_stream_idx = -1
            STATE.live_urls_left = []
            STATE.live_attempts = 0
            STATE.live_error = None
            STATE.live_error_message = ""
            STATE.screen = "live"
            STATE.phase = PHASE_PLAYBACK_STARTING
    if retry:
        threading.Thread(target=lambda: _live_recover(gen, name),
                         daemon=True, name="live-auto-retry").start()
    if (getattr(STATE, "link_active", False)
            and getattr(STATE, "link_kind", "") == "live"):
        state = ("playing"
                 if STATE.phase == PHASE_PLAYBACK_ACTIVE else
                 ("error" if STATE.phase == PHASE_ERROR and STATE.live_error
                  else "starting"))
        _send_iptv_state(state, title=STATE.link_title,
                         error=STATE.live_error or "",
                         message=getattr(STATE, "live_error_message", "") or "",
                         quality=getattr(STATE, "live_source_name", "") or "",
                         codecWarning=getattr(STATE, "live_codec_warning", "") or "",
                         attempt=getattr(STATE, "live_attempts", 0) or 0,
                         source=getattr(STATE, "live_source_name", "") or "")
    return {"ok": True, "auto": want}


def live_play(channel_id="", stream_url="", title="", stream_index=0):
    """Start a Live TV channel (or raw stream URL) in the ONE mpv.
    Network work runs on a worker thread; state goes out as iptv.state."""
    channel_id = str(channel_id or "").strip()
    stream_url = str(stream_url or "").strip()
    if not channel_id and not stream_url:
        return {"ok": False, "error": "missing_id"}
    if channel_id and not stream_url:
        ch = IPTV.channel(channel_id)
        if not ch or not ch.get("streams"):
            return {"ok": False, "error": "no_streams"}
    try:
        si = int(stream_index or 0)
    except (TypeError, ValueError):
        si = 0
    threading.Thread(target=_live_worker,
                     args=(channel_id, stream_url, title, si),
                     daemon=True, name="live-start").start()
    return {"ok": True, "starting": True}


def _mpv_has_audio():
    """True when mpv has a selected audio track (poll briefly: HLS audio
    may appear a moment after the first video frame)."""
    for _ in range(8):
        try:
            tl = _mpv_get("track-list")
        except Exception:
            tl = None
        if isinstance(tl, list) and tl:
            has_audio_track = any(
                isinstance(t, dict) and t.get("type") == "audio" for t in tl)
            if has_audio_track:
                return True
            # track-list is complete once non-empty; no audio track at all
            if any(isinstance(t, dict) and t.get("type") == "video" for t in tl):
                time.sleep(0.2)
                continue
        ac = _mpv_get("audio-codec")
        if isinstance(ac, str) and ac and ac not in ("property unavailable", "no"):
            return True
        time.sleep(0.2)
    return False


def _live_fail_soft(gen, name, error, message):
    """Keep the Live TV session alive after a failed stream so the phone
    can pick another source instead of being kicked back to idle/ambient."""
    with CAST_LOCK:
        if STATE.session_gen != gen:
            return False
        STATE.live_error = error
        STATE.live_error_message = message
        STATE.link_active = True
        STATE.link_kind = "live"
        STATE.screen = "live"
        STATE.phase = PHASE_ERROR
        STATE.watch_started = False
        source = getattr(STATE, "live_source_name", "") or ""
        source_index = getattr(STATE, "live_stream_idx", 0)
        source_count = len(getattr(STATE, "live_streams", []) or [])
        try:
            _mpv_cmd("stop")
        except Exception:
            pass
        try:
            show_osd_text("Stream failed. Pick another source.", 5000)
        except Exception:
            pass
    log("live failed (kept session): %s [%s] %s: %s"
        % (name, source or "?", error, message))
    if STATE.session_gen != gen:
        return False
    _send_iptv_state("error", title=name, error=error, message=message,
                     source=source, sourceIndex=source_index,
                     sourceCount=source_count)
    return False


def _start_live_watcher(gen, name):
    with CAST_LOCK:
        if STATE.session_gen != gen:
            return
        STATE.live_watch_token += 1
        token = STATE.live_watch_token
    threading.Thread(target=_live_watcher, args=(gen, name, token),
                     daemon=True, name="live-watch").start()


def _live_commit(gen, channel_id, name, att, attempts, ai, si, codec, warning):
    with CAST_LOCK:
        if STATE.session_gen != gen:
            return False
        STATE.link_active = True
        STATE.link_kind = "live"
        STATE.link_title = name
        STATE.link_skip = []
        STATE.live_error = None
        STATE.live_error_message = ""
        STATE.live_codec_warning = warning
        STATE.live_urls_left = attempts[ai + 1:]
        STATE.live_stream_idx = si
        STATE.live_source_name = att.get("label", "") or ""
        STATE.live_source_count = len(getattr(STATE, "live_streams", []) or [])
        STATE.screen = "live"
        STATE.phase = PHASE_PLAYBACK_ACTIVE
        STATE.watch_started = True
        STATE.watch_position = 0.0
        STATE.link_duration = 0.0
    if channel_id:
        try:
            IPTV.record_recent(channel_id, name)
        except Exception:
            pass
        try:
            IPTV.set_good_stream(channel_id, att.get("url", ""),
                                 att.get("label", "") or "")
        except Exception:
            pass
    log("live playing after %d attempt(s): %s [%s] codec=%s%s"
        % (STATE.live_attempts, name, att.get("label", ""), codec or "?",
           " WARN: " + warning if warning else ""))
    try:
        _apply_default_english_audio()
    except Exception:
        pass
    show_osd_text(name, 4000)
    _send_iptv_state("playing", title=name, quality=att.get("label", ""),
                     codec=codec, codecWarning=warning,
                     attempt=STATE.live_attempts,
                     source=att.get("label", "") or "",
                     sourceIndex=si,
                     sourceCount=len(getattr(STATE, "live_streams", []) or []))
    # Multi-phone sync: every paired phone gets the snapshot when live TV
    # actually starts, so a second phone can show + control it.
    _broadcast_snapshot()
    _start_live_watcher(gen, name)
    return True


def _live_worker(channel_id, stream_url, title, stream_index=0, preferred_url=""):
    try:
        ch = IPTV.channel(channel_id) if channel_id else None
        streams = list(ch.get("streams") or []) if ch else []
        name = (title or (ch.get("name") if ch else "") or "Live TV").strip()
        if stream_url:
            streams.insert(0, {"url": stream_url, "user_agent": "",
                               "referrer": "", "quality": "", "labels": []})
        # Remembered best stream (audio + frames) goes first on auto play.
        if (not stream_url and not stream_index and channel_id
                and not preferred_url):
            try:
                pu, _ = IPTV.get_good_stream(channel_id)
                preferred_url = pu or ""
            except Exception:
                preferred_url = ""
        if preferred_url and not stream_url:
            for i, st in enumerate(streams):
                if str(st.get("url") or "") == preferred_url:
                    streams.insert(0, streams.pop(i))
                    break
        if not streams:
            _send_iptv_state("error", title=name, error="no_streams",
                             message="This channel has no stream.")
            return
        if STATE.casting:
            end_cast_session("live takeover")
        if STATE.link_active:
            stop_link_player()
        with CAST_LOCK:
            STATE.session_gen += 1
            gen = STATE.session_gen
            STATE.link_kind = "live"
            STATE.link_active = False
            STATE.link_title = name
            STATE.live_channel_id = channel_id or ""
            STATE.live_error = None
            STATE.live_error_message = ""
            STATE.live_codec_warning = ""
            STATE.live_streams = streams
            STATE.live_stream_idx = 0
            STATE.live_urls_left = []
            STATE.live_attempts = 0
            STATE.live_source_name = ""
            STATE.live_source_count = len(streams)
            STATE.phase = PHASE_PLAYBACK_STARTING
            STATE.screen = "connecting"
            _live_props()
            _apply_zoom(IPTV.effective_zoom(channel_id, live=True))
            _mpv_cmd("set_property", "http-header-fields", [])
        _send_iptv_state("starting", title=name,
                         sourceIndex=int(stream_index or 0),
                         sourceCount=len(streams))
        log("live start: %s (%d stream(s))" % (name, len(streams)))
        total = 0
        silent_fallback = None
        rejected_hevc = False
        start_si = 0
        if stream_index:
            try:
                start_si = max(0, min(int(stream_index), len(streams) - 1))
            except (TypeError, ValueError):
                start_si = 0
        auto_mode = bool(getattr(STATE, "live_auto", True))
        stream_slice = (streams[start_si:8] if auto_mode
                        else streams[start_si:start_si + 1])
        for si, st in enumerate(stream_slice, start=start_si):
            if STATE.session_gen != gen:
                return
            attempts = _expand_live_stream(st)
            if not attempts:
                continue
            with CAST_LOCK:
                STATE.live_stream_idx = si
            for ai, att in enumerate(attempts[:4]):
                if STATE.session_gen != gen:
                    return
                if total >= LIVE_MAX_ATTEMPTS:
                    break
                total += 1
                with CAST_LOCK:
                    STATE.live_attempts = total
                    STATE.live_source_name = att.get("label", "") or ""
                _send_iptv_state("starting", title=name, attempt=total,
                                 quality=att.get("label", ""),
                                 source=att.get("label", "") or "",
                                 sourceIndex=si,
                                 sourceCount=len(getattr(STATE, "live_streams", []) or []))
                ok, codec = _live_try_attempt(att, gen)
                if STATE.session_gen != gen:
                    return
                if not ok:
                    if codec == "unsupported_hevc":
                        rejected_hevc = True
                    log("live attempt %d failed (%s): %s"
                        % (total, codec, att.get("url", "")[:120]))
                    continue
                has_audio = _mpv_has_audio()
                if not has_audio:
                    # A TV channel with no sound is a bad stream; keep the
                    # picture only as a last resort and try the next one.
                    log("live attempt %d has no audio track, trying next: %s"
                        % (total, att.get("url", "")[:120]))
                    silent_fallback = (si, ai, att, attempts, codec)
                    continue
                warning = _codec_warning(codec)
                _live_commit(gen, channel_id, name, att, attempts, ai, si,
                             codec, warning)
                return
            if total >= LIVE_MAX_ATTEMPTS:
                break
        if silent_fallback and STATE.session_gen == gen:
            si, ai, att, attempts, old_codec = silent_fallback
            ok, codec = _live_try_attempt(att, gen)
            if ok and STATE.session_gen == gen:
                warning = ("This stream has no sound. The TV found no "
                           "stream with sound for this channel.")
                _live_commit(gen, channel_id, name, att, attempts, ai, si,
                             codec or old_codec, warning)
                return
        error = "unsupported_hevc" if rejected_hevc else "no_stream_worked"
        message = ("This channel only exposed HEVC/H.265 variants. Pi 3B+ has no "
                   "HEVC hardware decoder; choose an H.264 stream if available."
                   if rejected_hevc else
                   "This stream did not play. Pick another source or turn Auto on.")
        log("live failed: %s (all %d attempts)" % (name, total))
        _live_fail_soft(gen, name, error, message)
        return
    except Exception as exc:
        log("live worker crashed:", exc)
        gen = locals().get("gen")
        if gen is not None:
            _live_fail_soft(gen, title or "Live TV", "internal",
                            "The TV could not start this channel. Pick another source.")
        else:
            _send_iptv_state("error", title=title or "Live TV", error="internal",
                             message="The TV could not start this channel.")


def _live_watcher(gen, name, token=None):
    """Watchdog: a dead or frozen live stream moves to the next URL /
    stream automatically in Auto mode; a manual stream stays in Live TV
    with an error so the phone can pick another source."""
    last_pos = None
    last_move = time.time()
    stalled_polls = 0
    while True:
        time.sleep(1.0)
        if (STATE.session_gen != gen or not STATE.link_active
                or STATE.link_kind != "live"):
            return
        if (token is not None
                and token != getattr(STATE, "live_watch_token", 0)):
            return
        now = time.time()
        pos = _link_time_pos()
        dead = False
        if _mpv_get("eof-reached") is True:
            dead = True
        elif pos is None and _mpv_get("core-idle") is True:
            dead = True
        elif pos is not None and last_pos is not None and abs(pos - last_pos) < 0.01:
            if now - last_move > LIVE_STALL_SECONDS:
                dead = True
        if pos is not None and (last_pos is None or abs(pos - last_pos) >= 0.01):
            last_pos = pos
            last_move = now
            stalled_polls = 0
        elif _mpv_get("paused-for-cache") is True:
            stalled_polls += 1
            if stalled_polls >= LIVE_STALL_SECONDS:
                dead = True
        else:
            stalled_polls = 0
        if dead:
            if not getattr(STATE, "live_auto", True):
                log("live stream stalled/ended (manual, not switching): %s" % name)
                _live_fail_soft(
                    gen, name, "stream_lost",
                    "This source stopped. Pick another source or turn Auto on.")
                return
            log("live stream stalled/ended: %s -> fallback" % name)
            _live_recover(gen, name)
            return


def _live_recover(gen, name):
    """Try remaining URLs of this stream, then later catalogue streams."""
    while STATE.session_gen == gen and STATE.link_active:
        att = None
        st = None
        with CAST_LOCK:
            if STATE.live_urls_left:
                att = STATE.live_urls_left.pop(0)
            elif not getattr(STATE, "live_auto", True):
                # Manual: try the picked stream once (plus its HLS variants
                # via live_urls_left), never walk to other streams.
                if (STATE.live_attempts > 0
                        or STATE.live_stream_idx < 0
                        or STATE.live_stream_idx >= len(STATE.live_streams)):
                    break
                st = STATE.live_streams[STATE.live_stream_idx]
            else:
                STATE.live_stream_idx += 1
                if (STATE.live_stream_idx >= len(STATE.live_streams)
                        or STATE.live_attempts >= LIVE_MAX_ATTEMPTS + 8):
                    break
                st = STATE.live_streams[STATE.live_stream_idx]
        if att is None and st is not None:
            atts = _expand_live_stream(st)
            if not atts:
                continue
            with CAST_LOCK:
                STATE.live_urls_left = atts[1:]
                att = atts[0]
        if att is None:
            continue
        with CAST_LOCK:
            STATE.live_attempts += 1
            STATE.live_source_name = att.get("label", "") or ""
            STATE.phase = PHASE_PLAYBACK_STARTING
        _send_iptv_state("starting", title=name, attempt=STATE.live_attempts,
                         quality=att.get("label", ""),
                         source=att.get("label", "") or "",
                         sourceIndex=getattr(STATE, "live_stream_idx", 0),
                         sourceCount=len(getattr(STATE, "live_streams", []) or []))
        ok, codec = _live_try_attempt(att, gen)
        if ok and STATE.session_gen == gen:
            warning = _codec_warning(codec)
            with CAST_LOCK:
                if STATE.session_gen != gen:
                    return False
                STATE.live_codec_warning = warning
                STATE.live_source_name = att.get("label", "") or ""
                STATE.live_error = None
                STATE.live_error_message = ""
                STATE.link_active = True
                STATE.link_kind = "live"
                STATE.screen = "live"
                STATE.phase = PHASE_PLAYBACK_ACTIVE
                STATE.watch_started = True
            try:
                IPTV.set_good_stream(STATE.live_channel_id, att.get("url", ""),
                                     att.get("label", "") or "")
            except Exception:
                pass
            log("live recovered -> %s [%s] codec=%s"
                % (name, att.get("label", ""), codec or "?"))
            _send_iptv_state("playing", title=name, quality=att.get("label", ""),
                             codec=codec, codecWarning=warning,
                             attempt=STATE.live_attempts,
                             source=att.get("label", "") or "",
                             sourceIndex=getattr(STATE, "live_stream_idx", 0),
                             sourceCount=len(getattr(STATE, "live_streams", []) or []))
            _start_live_watcher(gen, name)
            return True
    if STATE.session_gen != gen:
        return False
    if getattr(STATE, "live_auto", True):
        message = "The channel stopped and no backup stream worked. Pick another source."
    else:
        message = "This source did not play. Pick another source or turn Auto on."
    _live_fail_soft(gen, name, "stream_lost", message)
    return False


# ---- local movies

def _media_root_file():
    return os.path.join(iptv.default_data_dir(), "media_root.txt")

def _media_root():
    try:
        p = open(_media_root_file()).read().strip()
        if p and os.path.isdir(p):
            return p
    except OSError:
        pass
    return MEDIA_ROOT or iptv.media_dir()


def _media_list(rel_dir=""):
    root = os.path.realpath(_media_root())
    try:
        os.makedirs(root, exist_ok=True)
    except OSError:
        pass
    rel_dir = (rel_dir or "").strip().strip("/")
    target = os.path.realpath(os.path.join(root, rel_dir) if rel_dir else root)
    if not (target == root or target.startswith(root + os.sep)):
        return None
    if not os.path.isdir(target):
        return None
    items = []
    try:
        names = sorted(os.listdir(target), key=lambda s: s.lower())
    except OSError:
        names = []
    for name in names:
        if name.startswith("."):
            continue
        full = os.path.join(target, name)
        rel = os.path.relpath(full, root).replace(os.sep, "/")
        if os.path.isdir(full):
            items.append({"name": name, "path": rel, "isDir": True,
                          "size": 0, "kind": "dir"})
            continue
        ext = os.path.splitext(name)[1].lower()
        if ext in VIDEO_EXTS:
            kind = "video"
        elif ext in AUDIO_EXTS:
            kind = "audio"
        else:
            continue
        try:
            size = os.path.getsize(full)
        except OSError:
            size = 0
        items.append({"name": name, "path": rel, "isDir": False,
                      "size": size, "kind": kind})
    return {"root": _media_root(), "dir": rel_dir, "items": items}


def _media_resolve(rel):
    root = os.path.realpath(_media_root())
    rel = (rel or "").strip().strip("/")
    if not rel:
        return None
    target = os.path.realpath(os.path.join(root, rel))
    if not target.startswith(root + os.sep) or not os.path.isfile(target):
        return None
    return target


def _media_codec(path):
    try:
        p = subprocess.run(
            ["ffprobe", "-v", "error", "-select_streams", "v:0",
             "-show_entries", "stream=codec_name", "-of", "csv=p=0", path],
            capture_output=True, text=True, timeout=8)
        lines = [x.strip().lower() for x in (p.stdout or "").splitlines() if x.strip()]
        return lines[0] if lines else ""
    except Exception:
        return ""


def media_play(rel):
    target = _media_resolve(rel)
    if not target:
        return {"ok": False, "error": "not_found"}
    name = os.path.basename(target)
    threading.Thread(target=_media_worker,
                     args=(target, name, str(rel).strip().strip("/")),
                     daemon=True, name="media-start").start()
    return {"ok": True, "starting": True, "title": name}


def _media_worker(path, name, rel):
    try:
        if STATE.casting:
            end_cast_session("media takeover")
        if STATE.link_active:
            stop_link_player()
        codec = _media_codec(path)
        with CAST_LOCK:
            STATE.session_gen += 1
            gen = STATE.session_gen
            STATE.link_kind = "movie"
            STATE.link_active = False
            STATE.link_title = name
            STATE.link_skip = []
            STATE.live_channel_id = ""
            STATE.live_error = None
            STATE.live_codec_warning = ""
            STATE.media_path = rel
            STATE.media_title = name
            STATE.phase = PHASE_PLAYBACK_STARTING
            STATE.screen = "connecting"
            STATE.link_duration = 0.0
            STATE.watch_started = False
            _live_props()
            _apply_zoom(IPTV.get_global_zoom())
            _mpv_cmd("set_property", "http-header-fields", [])
            _mpv_cmd("set_property", "hwdec", "v4l2m2m")
            _mpv_cmd("set_property", "cache", "yes")
            _mpv_cmd("set_property", "cache-secs",
                     str(int(_watch_knob("mediaCacheSecs", 30))))
            _mpv_cmd("set_property", "demuxer-readahead-secs",
                     str(int(_watch_knob("mediaCacheSecs", 30))))
            _mpv_cmd("set_property", "demuxer-max-bytes",
                     "%dMiB" % int(_watch_knob("mediaMaxBytesMiB", 64)))
            _mpv_cmd("set_property", "demuxer-max-back-bytes", "16MiB")
            ok = mpv_loadfile(path)
        if not ok:
            _media_fail(gen, name, "The TV did not open this file.")
            return
        deadline = time.monotonic() + 15.0
        pos = None
        matched = False
        matched_at = 0.0
        while time.monotonic() < deadline:
            if STATE.session_gen != gen:
                return
            cur_path = _mpv_get("path")
            p_now = _link_time_pos()
            now = time.monotonic()
            if (isinstance(cur_path, str) and cur_path
                    and (cur_path == path
                         or os.path.realpath(cur_path) == os.path.realpath(path))):
                if not matched:
                    matched = True
                    matched_at = now
                if p_now is not None and (now - matched_at >= 0.6 or p_now > 0.05):
                    pos = p_now
                    break
            time.sleep(0.2)
        if pos is None:
            _media_fail(gen, name, "This file did not start (unsupported codec or damaged file).")
            return
        time.sleep(0.2)
        actual = str(_mpv_get("video-codec") or codec or "").lower()
        warning = ""
        if actual and not any(k in actual for k in ("h264", "avc", "hevc", "h265")):
            warning = ("This file uses %s. The Pi can play H.264 smoothly; "
                       "other codecs may stutter." % actual)
        dur = _mpv_get("duration")
        with CAST_LOCK:
            if STATE.session_gen != gen:
                return
            STATE.link_active = True
            STATE.link_kind = "movie"
            STATE.link_title = name
            STATE.link_duration = float(dur or 0) if isinstance(dur, (int, float)) else 0.0
            STATE.watch_started = True
            STATE.screen = "media"
            STATE.phase = PHASE_PLAYBACK_ACTIVE
        log("media playing: %s codec=%s%s" % (name, actual or "?",
            " WARN: " + warning if warning else ""))
        _send_media_state("playing", title=name, codecWarning=warning)
        threading.Thread(target=_media_watcher, args=(gen, name),
                         daemon=True, name="media-watch").start()
    except Exception as exc:
        log("media worker crashed:", exc)
        _send_media_state("error", title=rel, error="internal",
                          message="The TV could not play this file.")


def _media_fail(gen, name, message):
    with CAST_LOCK:
        if STATE.session_gen != gen:
            return
        STATE.link_kind = ""
        STATE.media_path = ""
        to_idle("media failed")
    log("media failed: %s" % name)
    _send_media_state("error", title=name, error="no_stream_worked",
                      message=message)


def _media_watcher(gen, name):
    seen_pos = False
    while True:
        time.sleep(1.0)
        if (STATE.session_gen != gen or not STATE.link_active
                or STATE.link_kind != "movie"):
            return
        pos = _link_time_pos()
        dur = _mpv_get("duration")
        if isinstance(dur, (int, float)):
            STATE.link_duration = float(dur)
        if pos is not None:
            STATE.watch_position = float(pos)
            seen_pos = True
        ended = (_mpv_get("eof-reached") is True)
        gone = (pos is None and seen_pos and _mpv_get("core-idle") is True)
        if ended or gone:
            with CAST_LOCK:
                if STATE.session_gen != gen:
                    return
                STATE.link_active = False
                STATE.link_kind = ""
                STATE.media_path = ""
                to_idle("media ended")
            log("media ended: %s" % name)
            _send_media_state("idle", title=name)
            return


# ---- website fallback (direct URL or page/embed scrape on the Pi)

def _is_direct_media_url(url):
    """True when a phone-handed URL is already a media stream, not a page."""
    try:
        path = (urllib.parse.urlsplit(str(url or "")).path or "").lower()
    except Exception:
        return False
    if any(path.endswith(ext) for ext in iptv.DIRECT_EXTS):
        return True
    low = str(url or "").lower()
    return ("videoplayback" in low or "mime=video" in low
            or "mime=audio" in low)


def _web_reresolve_job(url, pos, title, old_gen):
    """Re-resolve a Pi-resolved page stream (expired token) and resume it."""
    try:
        res = iptv.web_resolve(url, timeout=45)
        if STATE.session_gen != old_gen:
            return
        if not res.get("ok"):
            log("web reresolve failed: %s" % (res.get("error") or "?"))
            return
        ok, err = start_link_player(
            res["url"], res.get("audio_url"),
            title or res.get("title") or url, res.get("vcodec", ""), None,
            rung="", bitrate_bps=0, start_pos=pos, reresolve=True,
            fast=True, referrer=res.get("referrer") or "")
        if STATE.session_gen != old_gen + 1:
            return
        if ok:
            with CAST_LOCK:
                STATE.link_kind = "web"
                STATE.link_source = url
            log("web reresolve playing at %.1fs: %s" % (pos, title or url))
        else:
            log("web reresolve start failed: %s" % err)
    except Exception as exc:
        log("web reresolve crashed:", exc)


def _web_start_job(url, send=None):
    def reply(payload):
        if send is not None:
            try:
                send(payload)
            except Exception:
                pass
        else:
            _ws_broadcast(payload)
    try:
        gen0 = STATE.session_gen
        log("web resolve: %s" % url[:160])
        res = iptv.web_resolve(url, timeout=45)
        if STATE.session_gen != gen0:
            log("web resolve superseded")
            return
        if not res.get("ok"):
            msg = res.get("error") or "incompatible: this site is not supported"
            log("web resolve failed: %s" % msg)
            reply({"type": "session.state", "state": "error",
                   "error": msg})
            return
        if STATE.casting:
            end_cast_session("web takeover")
        pre = STATE.session_gen
        ok, err = start_link_player(
            res["url"], res.get("audio_url"), res.get("title") or url,
            res.get("vcodec", ""), None, rung="",
            bitrate_bps=0, start_pos=0.0, reresolve=False, fast=True,
            referrer=res.get("referrer") or "")
        if STATE.session_gen != pre + 1:
            log("web start superseded (gen)")
            return
        if ok:
            with CAST_LOCK:
                STATE.link_kind = "web"
                STATE.link_source = url
                STATE.watch_rung = ""
                STATE.watch_reresolve_attempts = (
                    3 if _is_direct_media_url(url) else 0)
            reply({"type": "session.state", "state": "playing",
                   "title": STATE.link_title})
            _stats_cmd(True)
            _send_watch_status()
        else:
            reply({"type": "session.state", "state": "error",
                   "error": err or "web_unplayable"})
    except Exception as exc:
        log("web job crashed:", exc)
        reply({"type": "session.state", "state": "error",
               "error": "incompatible: the TV could not play this link"})


# ---- TV remote via CEC (volume + full key whitelist)

CEC_LOCK = threading.Lock()

CEC_UI_CMDS = {
    "input_select": "input-select",
    "select_av_input": "select-av-input-function",
    "up": "up",
    "down": "down",
    "left": "left",
    "right": "right",
    "select": "select",
    "enter": "enter",
    "exit": "back",
    "root_menu": "device-root-menu",
    "setup_menu": "device-setup-menu",
    "electronic_program_guide": "electronic-program-guide",
    "display_information": "display-information",
    "channel_up": "channel-up",
    "channel_down": "channel-down",
    "previous_channel": "previous-channel",
    "number_0": "number-0-or-number-10",
    "number_1": "number-1",
    "number_2": "number-2",
    "number_3": "number-3",
    "number_4": "number-4",
    "number_5": "number-5",
    "number_6": "number-6",
    "number_7": "number-7",
    "number_8": "number-8",
    "number_9": "number-9",
    "clear": "clear",
    "play": "play",
    "stop": "stop",
    "pause": "pause",
    "rewind": "rewind",
    "fast_forward": "fast-forward",
    "forward": "skip-forward",
    "backward": "skip-backward",
    "page_up": "page-up",
    "page_down": "page-down",
    "timer_programming": "timer-programming",
    "help": "help",
}


def _cec_bin():
    return shutil.which("cec-ctl")


def _cec_available():
    return os.path.exists(CEC_DEV) and _cec_bin() is not None


def _cec_run(args, timeout=5):
    global CEC_PRIO_WAITERS
    if not _cec_available():
        return 1, "cec unavailable"
    # Tell the low-priority volume worker a normal key is waiting so it backs
    # off instead of making this key queue behind another volume step.
    with CEC_PRIO_GUARD:
        CEC_PRIO_WAITERS += 1
    try:
        with CEC_LOCK:
            p = subprocess.run([_cec_bin(), "-d", CEC_DEV] + list(args),
                               capture_output=True, text=True, timeout=timeout)
        return p.returncode, (p.stdout or "") + (p.stderr or "")
    except Exception as exc:
        return 1, str(exc)
    finally:
        with CEC_PRIO_GUARD:
            CEC_PRIO_WAITERS -= 1


def _cec_status():
    return {"available": _cec_available(), "device": CEC_DEV,
            "note": ("TV volume uses the HDMI cable (CEC); if the TV does "
                     "not answer, the TV player volume is used instead.")
            if _cec_available() else "CEC is not available on this TV."}


CEC_VOL_COND = threading.Condition()
CEC_VOL_PENDING = 0
CEC_VOL_WORKER = None
CEC_VOL_MAX_PENDING = 8     # cap a fast burst; extra taps are dropped
CEC_VOL_MIN_GAP = 0.12      # seconds between CEC steps so the TV is not flooded
CEC_PRIO_WAITERS = 0        # non-volume CEC commands waiting for the adapter
CEC_PRIO_GUARD = threading.Lock()


def _cec_volume_step(step):
    """Send ONE TV volume step (CEC, mpv fallback). Returns the method used.

    Volume is low priority: when another TV key is waiting for the CEC
    adapter (or it is busy), return "deferred" so the step is retried later
    instead of making that key wait behind a burst of volume steps."""
    if not _cec_available():
        _mpv_cmd("add", "volume", 5 * step)
        return "mpv"
    with CEC_PRIO_GUARD:
        if CEC_PRIO_WAITERS > 0:
            return "deferred"
    if not CEC_LOCK.acquire(timeout=0.2):
        return "deferred"
    try:
        p = subprocess.run(
            [_cec_bin(), "-d", CEC_DEV, "--playback", "--to", "0",
             "--user-control-pressed",
             "ui-cmd=" + ("volume-up" if step > 0 else "volume-down")],
            capture_output=True, text=True, timeout=2)
        rc, out = p.returncode, (p.stdout or "") + (p.stderr or "")
    except Exception:
        return "deferred"
    finally:
        CEC_LOCK.release()
    if rc == 0 and "Not Acknowledged" not in out:
        return "cec"
    _mpv_cmd("add", "volume", 5 * step)
    return "mpv"


def _cec_volume_worker():
    """Drain queued volume clicks in order, paced. Keeping this off the HTTP
    request threads means rapid clicks never pile up behind CEC_LOCK, and the
    pacing/cap stops a fast burst from flooding the TV's CEC stack."""
    global CEC_VOL_PENDING
    last = 0.0
    while True:
        with CEC_VOL_COND:
            while CEC_VOL_PENDING == 0:
                CEC_VOL_COND.wait()
        gap = CEC_VOL_MIN_GAP - (time.monotonic() - last)
        if gap > 0:
            time.sleep(gap)
        with CEC_VOL_COND:
            if CEC_VOL_PENDING == 0:
                continue
            step = 1 if CEC_VOL_PENDING > 0 else -1
            CEC_VOL_PENDING -= step
        try:
            res = _cec_volume_step(step)
        except Exception as exc:
            log("cec volume step failed:", exc)
            res = "mpv"
        if res == "deferred":
            # Another key needs the TV; put the step back and retry shortly.
            with CEC_VOL_COND:
                CEC_VOL_PENDING = max(
                    -CEC_VOL_MAX_PENDING,
                    min(CEC_VOL_MAX_PENDING, CEC_VOL_PENDING + step))
            time.sleep(0.05)
            continue
        last = time.monotonic()


def _cec_volume_enqueue(step):
    global CEC_VOL_PENDING, CEC_VOL_WORKER
    with CEC_VOL_COND:
        if CEC_VOL_WORKER is None or not CEC_VOL_WORKER.is_alive():
            CEC_VOL_WORKER = threading.Thread(
                target=_cec_volume_worker, daemon=True, name="cec-volume")
            CEC_VOL_WORKER.start()
        CEC_VOL_PENDING = max(
            -CEC_VOL_MAX_PENDING,
            min(CEC_VOL_MAX_PENDING, CEC_VOL_PENDING + int(step)))
        CEC_VOL_COND.notify()


CEC_PLAYER_CMDS = {
    "play": ("play", {}),
    "pause": ("pause", {}),
    "play_pause": ("toggle", {}),
    "toggle": ("toggle", {}),
    "stop": ("stop", {}),
    "rewind": ("seek_back", {"delta": 10}),
    "fast_forward": ("seek_forward", {"delta": 10}),
    "forward": ("seek_forward", {"delta": 30}),
    "backward": ("seek_back", {"delta": 30}),
}


def _cec_action(action):
    if action == "status":
        return _cec_status()
    if action in CEC_PLAYER_CMDS and _current_kind() in (
            "youtube", "link", "iptv", "cast", "audio"):
        cmd_action, extra = CEC_PLAYER_CMDS[action]
        res = _execute_remote_command(cmd_action, dict(extra))
        ok = bool(res.get("ok"))
        out = {"ok": ok, "method": "player" if ok else "none",
               "cec": False, "action": action}
        if ok and action in ("play", "pause", "play_pause", "toggle"):
            paused = res.get("paused")
            if paused is None:
                paused = _mpv_get("pause") is True
            out["paused"] = bool(paused)
            out["message"] = "TV player paused" if paused else "TV player playing"
        elif ok and action == "stop":
            out["message"] = "TV player stopped"
        elif ok:
            out["message"] = "Skipped on TV player"
        else:
            out["message"] = ("That key is not available right now"
                              if res.get("error") == "not_seekable"
                              else "The TV player did not answer")
        return out
    if action == "volume_up":
        if not _cec_available():
            _mpv_cmd("add", "volume", 5)
            return {"ok": True, "method": "mpv", "cec": False,
                    "message": "TV player volume +5"}
        _cec_volume_enqueue(1)
        return {"ok": True, "method": "cec", "cec": True, "queued": True}
    if action == "volume_down":
        if not _cec_available():
            _mpv_cmd("add", "volume", -5)
            return {"ok": True, "method": "mpv", "cec": False,
                    "message": "TV player volume -5"}
        _cec_volume_enqueue(-1)
        return {"ok": True, "method": "cec", "cec": True, "queued": True}
    if action == "mute":
        rc, out = _cec_run(["--playback", "--to", "0",
                            "--user-control-pressed", "ui-cmd=mute"])
        if rc == 0 and "Not Acknowledged" not in out:
            return {"ok": True, "method": "cec", "cec": True}
        _mpv_cmd("cycle", "mute")
        return {"ok": True, "method": "mpv", "cec": False,
                "message": "TV did not answer CEC; TV player mute toggled"}
    if action in ("tv_on", "power_on"):
        rc, out = _cec_run(["--playback", "--to", "0", "--image-view-on"])
        ok = rc == 0 and "Not Acknowledged" not in out
        return {"ok": ok, "cec": ok, "method": "cec" if ok else "none",
                "message": "TV wake sent" if ok else "TV did not answer CEC"}
    if action in ("tv_off", "power_off"):
        rc, out = _cec_run(["--playback", "--to", "0", "--standby"])
        ok = rc == 0 and "Not Acknowledged" not in out
        return {"ok": ok, "cec": ok, "method": "cec" if ok else "none",
                "message": "TV standby sent" if ok else "TV did not answer CEC"}
    ui_cmd = CEC_UI_CMDS.get(action)
    if ui_cmd:
        rc, out = _cec_run(["--playback", "--to", "0",
                            "--user-control-pressed", "ui-cmd=" + ui_cmd,
                            "--user-control-released"])
        if rc == 0 and "Not Acknowledged" not in out:
            return {"ok": True, "method": "cec", "cec": True}
        return {"ok": False, "method": "none", "cec": False,
                "message": "TV did not answer CEC"}
    return {"ok": False, "error": "unknown_action", "action": action}


def on_paired_change():
    """Pairing state changed: refresh the OSD text only (WH021) — the
    idle image is never reloaded for a text change."""
    if STATE is None:
        return
    show_pairing_text()


# ---------------------------------------------------------------- mDNS

def encode_name(name):
    out = b""
    for label in name.rstrip(".").split("."):
        raw = label.encode("utf-8")
        out += bytes([len(raw)]) + raw
    return out + b"\x00"


def _iface_ipv4(name):
    try:
        import fcntl
        packed = struct.pack("256s", name.encode()[:15])
        out = fcntl.ioctl(socket.socket(socket.AF_INET, socket.SOCK_DGRAM).fileno(),
                          0x8915, packed)  # SIOCGIFADDR
        return socket.inet_ntoa(out[20:24])
    except OSError:
        return None


def primary_ip():
    # Prefer wlan0 when present: this Pi's eth0 lost L2 (cable/switch) while
    # its wlan0 stays routable from the phone subnet (field finding,
    # 2026-12-14). Phones reach the wlan address routed; on a healthy
    # wired setup wlan0 usually has no address and eth0 wins by fallthrough.
    wlan = _iface_ipv4("wlan0")
    if wlan and not wlan.startswith("127."):
        return wlan
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("192.0.2.1", 9))  # TEST-NET, never actually sends
        return sock.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        sock.close()


class MdnsResponder(threading.Thread):
    def __init__(self, state: ReceiverState):
        super().__init__(daemon=True, name="mdns")
        self.state = state
        hostname = socket.gethostname()
        self.host_name = "%s.local" % hostname
        self.instance = "%s.%s" % (state.name, SERVICE_TYPE)
        self.ip = primary_ip()
        # Google Cast discovery (_googlecast._tcp.local): makes the Pi
        # APPEAR in Cast sender device lists (YouTube / Chrome). Discovery
        # only — official senders then require Google deviceauth (a device
        # certificate signed by Google's CA; Chromium cast_auth_util
        # VerifyCredentials) and drop non-certified receivers, so a tap in
        # the YouTube/ReVanced app still cannot connect. We never fake or
        # use Google certificates; the working YouTube path stays AF-2.
        self.gcast_service = "_googlecast._tcp.local"
        safe = "".join(c if c.isalnum() or c in "-_" else "-"
                       for c in state.name).strip("-") or "CastPanel"
        self.gcast_instance = "%s.%s" % (safe, self.gcast_service)
        seed = socket.gethostname()
        try:
            with open("/etc/machine-id") as fh:
                seed += fh.read().strip()
        except OSError:
            pass
        self.gcast_id = hashlib.md5(seed.encode()).hexdigest()
        self._seen5353 = {}  # ip -> last time a :5353 querier (Cast SDK) asked

    def build_response(self, wanted, records=None):
        """wanted: set of qtypes to include (255 = all)."""
        order = [12, 33, 16, 1]
        types = order if 255 in wanted else [t for t in order if t in wanted]
        if not types:
            return None
        recs = records if records is not None else self._full_records()
        answers = [recs[t] for t in types]
        header = struct.pack(">HHHHHH", 0, 0x8400, 0, len(answers), 0, 0)
        return header + b"".join(answers)

    def _full_records(self):
        ttl = 120
        instance_b = encode_name(self.instance)
        service_b = encode_name(SERVICE_TYPE)
        host_b = encode_name(self.host_name)

        def rr(name_b, rtype, rdata, flush=False):
            # DNS RR wire format: NAME, TYPE, CLASS (1 = IN; top bit is the
            # mDNS cache-flush flag), TTL, RDLENGTH, RDATA.
            klass = 1 | (0x8000 if flush else 0)
            return (name_b + struct.pack(">HHI", rtype, klass, ttl)
                    + struct.pack(">H", len(rdata)) + rdata)

        ptr_rdata = instance_b
        srv_rdata = struct.pack(">HHH", 0, 0, self.state.port) + host_b
        txt_rdata = b"".join(bytes([len(s)]) + s for s in
                             [b"v=1", ("name=" + self.state.name).encode("utf-8"), b"path=/control"])
        a_rdata = socket.inet_aton(self.ip)
        return {
            12: rr(service_b, 12, ptr_rdata),
            33: rr(instance_b, 33, srv_rdata, flush=True),
            16: rr(instance_b, 16, txt_rdata, flush=True),
            1: rr(host_b, 1, a_rdata, flush=True),
        }

    @staticmethod
    def _make_rr(name_b, rtype, rdata, flush=False, ttl=120):
        klass = 1 | (0x8000 if flush else 0)
        return (name_b + struct.pack(">HHI", rtype, klass, ttl)
                + struct.pack(">H", len(rdata)) + rdata)

    def _googlecast_records(self):
        # Chromium openscreen doc: PTR _googlecast._tcp.local -> instance,
        # SRV port 8009, TXT id/ve/ca/fn/st/md, A host (mDNS TTLs <= 120).
        instance_b = encode_name(self.gcast_instance)
        service_b = encode_name(self.gcast_service)
        host_b = encode_name(self.host_name)
        txt_strings = [
            ("id=" + self.gcast_id).encode(),
            b"ve=02",
            b"ca=5",
            ("fn=" + self.state.name).encode("utf-8"),
            b"st=0",
            b"md=Chromecast",
        ]
        txt_rdata = b"".join(bytes([len(s)]) + s for s in txt_strings)
        srv_rdata = struct.pack(">HHH", 0, 0, 8009) + host_b
        return {
            12: self._make_rr(service_b, 12, instance_b),
            33: self._make_rr(instance_b, 33, srv_rdata, flush=True),
            16: self._make_rr(instance_b, 16, txt_rdata, flush=True),
            1: self._make_rr(host_b, 1, socket.inet_aton(self.ip), flush=True),
        }

    def announce(self, sock):
        packets = [self.build_response({255}),
                   self.build_response({255}, self._googlecast_records())]
        for packet in packets:
            if packet:
                for _ in range(3):
                    try:
                        sock.sendto(packet, (MDNS_GROUP, MDNS_PORT))
                    except OSError as exc:
                        log("mDNS announce failed:", exc)
                    time.sleep(0.25)

    def run(self):
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(("", MDNS_PORT))
        except OSError as exc:
            log("mDNS bind failed (continuing without discovery):", exc)
            return
        mreq = socket.inet_aton(MDNS_GROUP) + struct.pack("=I", socket.INADDR_ANY)
        try:
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
        except OSError as exc:
            log("mDNS join multicast failed:", exc)
        log("mDNS responder up: %s at %s:%d (ip %s); googlecast %s" % (self.instance, self.host_name, self.state.port, self.ip, self.gcast_instance))
        self.announce(sock)
        wanted_names = {SERVICE_TYPE, self.instance, self.host_name,
                        self.gcast_service, self.gcast_instance}
        sock.settimeout(5.0)
        while True:
            try:
                data, addr = sock.recvfrom(65536)
            except socket.timeout:
                # Receiver now starts before network-online (fast boot):
                # refresh the advertised IP when the network arrives.
                fresh_ip = primary_ip()
                if fresh_ip != self.ip and not fresh_ip.startswith("127."):
                    log("mDNS ip %s -> %s (network came up)" % (self.ip, fresh_ip))
                    self.ip = fresh_ip
                    self.announce(sock)
                # Routed setups (phone on a different subnet than the Pi's
                # NICs) never hear multicast: also unicast-announce to any
                # configured phone IPs so NSD discovery still finds us.
                # Include the googlecast packet + IPs of :5353 queriers we
                # have already answered (Cast SDK senders bind 5353; APs
                # drop wired->wireless multicast, unicast crosses fine).
                now = time.time()
                self._seen5353 = {ip: t for ip, t in self._seen5353.items()
                                  if now - t < 600}
                targets = list(self.state.announce_unicast_to) + list(self._seen5353)
                if targets:
                    for packet in (self.build_response({255}),
                                   self.build_response({255}, self._googlecast_records())):
                        if not packet:
                            continue
                        for ip in targets:
                            try:
                                sock.sendto(packet, (ip, MDNS_PORT))
                            except OSError:
                                pass
                continue
            except OSError:
                continue
            try:
                response = self._handle_query(data, wanted_names)
            except Exception as exc:  # never let a bad packet kill discovery
                log("mDNS query parse error:", exc)
                continue
            if response:
                log("mDNS answer ->", addr)
                if addr[1] == MDNS_PORT:
                    self._seen5353[addr[0]] = time.time()
                dest = addr if addr[1] != MDNS_PORT else (MDNS_GROUP, MDNS_PORT)
                try:
                    sock.sendto(response, dest)
                    if dest[0] == MDNS_GROUP:
                        # Also unicast a copy: home APs commonly drop
                        # wired->wireless multicast, so a multicast-only
                        # answer never reaches WiFi senders (field finding:
                        # Pi answered Cast queries, YouTube never listed it).
                        sock.sendto(response, addr)
                except OSError:
                    pass

    def _handle_query(self, data, wanted_names):
        if len(data) < 12:
            return None
        _qid, _flags, qdcount, _an, _ns, _ar = struct.unpack(">HHHHHH", data[:12])
        offset = 12
        answers = []
        custom = None
        gcast = None
        for _ in range(qdcount):
            labels = []
            while offset < len(data):
                length = data[offset]
                offset += 1
                if length == 0:
                    break
                if length & 0xC0:
                    offset += 1  # compression pointer ends the name here
                    break
                labels.append(data[offset:offset + length].decode("utf-8", "replace"))
                offset += length
            if offset + 4 > len(data):
                return None
            qtype, _qclass = struct.unpack(">HH", data[offset:offset + 4])
            offset += 4
            qname = ".".join(labels)
            if qname in (self.gcast_service, self.gcast_instance):
                if gcast is None:
                    gcast = self._googlecast_records()
                recs = gcast
            elif qname in wanted_names:
                if custom is None:
                    custom = self._full_records()
                recs = custom
            else:
                continue
            if qtype == 255:
                answers.extend(recs.values())
            elif qtype in recs:
                answers.append(recs[qtype])
        if not answers:
            return None
        header = struct.pack(">HHHHHH", 0, 0x8400, 0, len(answers), 0, 0)
        return header + b"".join(answers)


# ---------------------------------------------------------------- Lane B audio (RTSP/RTP -> mpv)

AAC_SF_INDEX = {96000: 0, 88200: 1, 64000: 2, 48000: 3, 44100: 4, 32000: 5,
                24000: 6, 22050: 7, 16000: 8, 12000: 9, 11025: 10, 8000: 11}


def _adts_header(frame_len, sf_index=3):
    flen = 7 + frame_len
    profile, channels = 1, 2  # AAC-LC, stereo (sf_index from session rate)
    # channel_configuration is split across byte2 bit0 (MSB), byte3 bit7
    # (MID) and byte3 bit6 (LSB). Omitting the MID bit made stereo(2)
    # encode as config 0 (PCE) -> ffmpeg "0 channels" -> mpv never
    # demuxes (WH016 A2 root cause, proven vs ffmpeg-generated ADTS).
    return bytes([
        0xFF, 0xF1,
        ((profile & 3) << 6) | ((sf_index & 15) << 2) | ((channels >> 2) & 1),
        (((channels >> 1) & 1) << 7) | ((channels & 1) << 6) | ((flen >> 11) & 3),
        (flen >> 3) & 0xFF,
        ((flen & 7) << 5) | 0x1F,
        0xFC,
    ])


# ---------------------------------------------------------------- WH021 live TS muxer + FIFO writers

def _mux_crc32(data):
    """MPEG CRC-32 (poly 0x04C11DB7, init 0xFFFFFFFF) for PAT/PMT."""
    crc = 0xFFFFFFFF
    for b in data:
        crc ^= b << 24
        for _ in range(8):
            if crc & 0x80000000:
                crc = ((crc << 1) ^ 0x04C11DB7) & 0xFFFFFFFF
            else:
                crc = (crc << 1) & 0xFFFFFFFF
    return crc


def _mux_pts_bytes(prefix, v):
    v &= (1 << 33) - 1
    return bytes([
        (prefix << 4) | (((v >> 30) & 7) << 1) | 1,
        (v >> 22) & 0xFF,
        (((v >> 15) & 0x7F) << 1) | 1,
        (v >> 7) & 0xFF,
        ((v & 0x7F) << 1) | 1,
    ])


def _mux_pcr_bytes(pcr90):
    base = pcr90 & ((1 << 33) - 1)
    return bytes([
        (base >> 25) & 0xFF,
        (base >> 17) & 0xFF,
        (base >> 9) & 0xFF,
        (base >> 1) & 0xFF,
        ((base & 1) << 7) | 0x7E,  # reserved 011111 + ext bit9=0
        0,                          # ext low 8 bits
    ])


class TsMuxer:
    """PAT/PMT/PES MPEG-TS from depacketized AUs (WH021 / PLAN 8.3).

    Video: Annex-B AU bytes, RTP ts at 90 kHz. Audio: ADTS-framed AAC,
    RTP ts at the session sample rate. Both tracks share the phone's
    common capture clock (WH021 elapsedRealtime epoch), so absolute
    90 kHz values are comparable across tracks; a global base (the
    first-seen track's start) maps them to a small starting PTS.
    If audio leads video by >200 ms at video start, leading audio
    frames are trimmed — video is never slowed to chase audio
    (PLAN 6.2.14). PCR rides the video PID every <=100 ms; PAT/PMT
    repeat every 40 ms. DTS == PTS (Baseline, no B-frames).
    """

    PID_PAT, PID_PMT, PID_VIDEO, PID_AUDIO = 0x0000, 0x0100, 0x0101, 0x0102
    START_PTS90 = 90000
    LEAD_TRIM_90K = 18000  # 200 ms

    def __init__(self, has_audio, sample_rate=48000):
        self.has_audio = has_audio
        self.sample_rate = sample_rate or 48000
        self.cc = {self.PID_PAT: 0, self.PID_PMT: 0,
                   self.PID_VIDEO: 0, self.PID_AUDIO: 0}
        self.last_psi = 0.0
        self.last_pcr = 0.0
        self.global_base = None   # absolute 90k ticks of first-seen start
        self.v_prev_raw = None
        self.v_unwrapped = 0
        self.v_shift = 0
        self.v_started = False
        self.v_start_pts = None   # output PTS90 of the first video AU
        self.a_prev_raw = None
        self.a_unwrapped = 0
        self.a_shift = 0
        self.a_started = False
        self.a_delay90 = 0  # audio PTS delay vs video (90k ticks); set by writer

    # --- timestamp normalization (32-bit RTP unwrap -> common 90k) ---
    # Each track unwraps by delta from its raw 32-bit start. The two raw
    # epochs only coincide until one clock wraps (video 90k wraps at
    # ~13.3 h uptime, audio 48k at ~24.8 h), so they cannot be compared
    # absolutely. Instead the SECOND track to start aligns its timeline
    # to the first track's current position (both first frames are
    # ~now): start skew between tracks is preserved, wrap offsets are
    # absorbed into the per-track shift computed once at first frame.
    def _audio_abs90(self):
        return self.a_unwrapped * 90000 // self.sample_rate + self.a_shift

    def _video_pts90(self, rtp_ts):
        if self.v_prev_raw is None:
            self.v_prev_raw = rtp_ts
            self.v_unwrapped = rtp_ts
            if self.a_started:
                self.v_shift = self._audio_abs90() - self.v_unwrapped
            self.v_started = True
        else:
            delta = (rtp_ts - self.v_prev_raw) & 0xFFFFFFFF
            if delta >= 0x80000000:
                delta -= 0x100000000
            self.v_prev_raw = rtp_ts
            self.v_unwrapped += delta
        abs90 = self.v_unwrapped + self.v_shift
        if self.global_base is None:
            self.global_base = abs90
        pts = self.START_PTS90 + (abs90 - self.global_base)
        if self.v_start_pts is None:
            self.v_start_pts = pts
        return pts

    def _audio_pts90(self, rtp_ts):
        if self.a_prev_raw is None:
            self.a_prev_raw = rtp_ts
            self.a_unwrapped = rtp_ts
            if self.v_started:
                self.a_shift = ((self.v_unwrapped + self.v_shift)
                                - self.a_unwrapped * 90000 // self.sample_rate)
            self.a_started = True
        else:
            delta = (rtp_ts - self.a_prev_raw) & 0xFFFFFFFF
            if delta >= 0x80000000:
                delta -= 0x100000000
            self.a_prev_raw = rtp_ts
            self.a_unwrapped += delta
        abs90 = self._audio_abs90()
        if self.global_base is None:
            self.global_base = abs90
        return self.START_PTS90 + (abs90 - self.global_base) + self.a_delay90

    # --- PSI ------------------------------------------------------------
    def _pat(self):
        section = bytes([0x00, 0xB0, 0x0D, 0x00, 0x01, 0xC1, 0x00, 0x00,
                         0x00, 0x01, 0xE1, 0x00])
        return b"\x00" + section + struct.pack(">I", _mux_crc32(section))

    def _pmt(self):
        streams = bytes([0x1B, 0xE1, 0x01, 0xF0, 0x00])  # H.264 video
        if self.has_audio:
            streams += bytes([0x0F, 0xE1, 0x02, 0xF0, 0x00])  # AAC ADTS
        section = bytes([0x02, 0xB0, 0x09 + len(streams) + 4, 0x00, 0x01,
                         0xC1, 0x00, 0x00, 0xE1, 0x01, 0xF0, 0x00]) + streams
        return b"\x00" + section + struct.pack(">I", _mux_crc32(section))

    def _psi(self):
        return (self._emit(self.PID_PAT, self._pat(), True) +
                self._emit(self.PID_PMT, self._pmt(), True))

    # --- PES + TS packetization -----------------------------------------
    def _pes(self, stream_id, payload, pts90, with_dts):
        if with_dts:
            hdr = _mux_pts_bytes(0x3, pts90) + _mux_pts_bytes(0x1, pts90)
            flags2 = 0xC0  # PTS+DTS
            pes_len = 0    # unbounded (allowed for video in TS)
        else:
            hdr = _mux_pts_bytes(0x2, pts90)
            flags2 = 0x80  # PTS only
            pes_len = 3 + len(hdr) + len(payload)
        head = (bytes([0x00, 0x00, 0x01, stream_id]) +
                struct.pack(">H", pes_len & 0xFFFF) +
                bytes([0x80, flags2, len(hdr)]) + hdr)
        return head + payload

    def _emit(self, pid, body, pusi_first, pcr90=None):
        """Split body into 188-byte TS packets with stuffing adaptation
        fields; PCR (6 bytes) rides the first packet when requested."""
        out = bytearray()
        pos = 0
        total = len(body)
        first = True
        while True:
            remaining = total - pos
            pusi = bool(pusi_first and first)
            pcr = pcr90 if first else None
            if pcr is not None:
                af_len = 7
                if remaining <= 176:
                    af_len = max(7, 183 - remaining)
                take = min(remaining, 183 - af_len)
                af = bytes([af_len, 0x10]) + _mux_pcr_bytes(pcr)
                if af_len > 8:
                    af += b"\xff" * (af_len - 8)
            elif remaining > 184:
                af = b""
                take = 184
            elif remaining == 184:
                af = b""
                take = 184
            elif remaining == 183:
                af = bytes([1, 0x00])  # flags-only adaptation field
                take = 182
            else:
                af_len = 183 - remaining
                af = bytes([af_len, 0x00]) + b"\xff" * (af_len - 1)
                take = remaining
            afc = 0x30 if af else 0x10  # adaptation_field_control (already shifted)
            out += bytes([0x47, (0x40 if pusi else 0) | (pid >> 8),
                          pid & 0xFF, afc | self.cc[pid]])
            self.cc[pid] = (self.cc[pid] + 1) & 0xF
            out += af
            out += body[pos:pos + take]
            pos += take
            first = False
            if pos >= total:
                break
        return bytes(out)

    # --- public feed ------------------------------------------------------
    def add_video(self, au, rtp_ts, now):
        pts = self._video_pts90(rtp_ts)
        out = bytearray()
        if now - self.last_psi >= 0.04:
            out += self._psi()
            self.last_psi = now
        pcr = None
        if now - self.last_pcr >= 0.04:
            pcr = pts
            self.last_pcr = now
        out += self._emit(self.PID_VIDEO, self._pes(0xE0, au, pts, True),
                          True, pcr)
        return bytes(out)

    def add_audio(self, adts, rtp_ts, now):
        pts = self._audio_pts90(rtp_ts)
        if (self.v_start_pts is not None
                and pts < self.v_start_pts - self.LEAD_TRIM_90K):
            return b""  # audio leads video by >200 ms: trim the lead
        out = bytearray()
        if now - self.last_psi >= 0.04:
            out += self._psi()
            self.last_psi = now
        out += self._emit(self.PID_AUDIO, self._pes(0xC0, adts, pts, False),
                          True)
        return bytes(out)


def _open_fifo_writer(path, gen):
    """Open a FIFO for writing without ever blocking forever: retry
    O_WRONLY|O_NONBLOCK until mpv is reading or the session generation
    moves on (stop/crash). Returns a blocking fd or None."""
    import fcntl
    fd = None
    while STATE.session_gen == gen:
        try:
            fd = os.open(path, os.O_WRONLY | os.O_NONBLOCK)
            break
        except OSError:
            time.sleep(0.05)
    if fd is None:
        return None
    try:
        flags = fcntl.fcntl(fd, fcntl.F_GETFL)
        fcntl.fcntl(fd, fcntl.F_SETFL, flags & ~os.O_NONBLOCK)
    except OSError:
        pass
    return fd


def _write_all(fd, data):
    view = memoryview(data)
    while view:
        n = os.write(fd, view)
        view = view[n:]


def _queue_live(kind, payload, rtp_ts):
    q = STATE.live_queue
    if q is None:
        return
    try:
        q.put_nowait((kind, payload, rtp_ts, time.monotonic()))
    except queue.Full:
        pass  # extreme backlog only; Task-4 counters show if this bites


def _ebml_size(n, width=None):
    if width is None:
        width = 1
        while n >= (1 << (7 * width)) - 1 and width < 8:
            width += 1
    return (n | (1 << (7 * width))).to_bytes(width, "big")


def _ebml_el(id_bytes, payload):
    return id_bytes + _ebml_size(len(payload)) + payload


def _ebml_uint(id_bytes, val):
    body = b"\x00" if val == 0 else val.to_bytes((val.bit_length() + 7) // 8, "big")
    return _ebml_el(id_bytes, body)


def _ebml_str(id_bytes, s):
    return _ebml_el(id_bytes, s.encode("ascii"))


def _ebml_block(track, rel_ms, keyframe, payload):
    body = (bytes([0x80 | track])
            + int(rel_ms).to_bytes(2, "big", signed=True)
            + bytes([0x80 if keyframe else 0x00]) + payload)
    return _ebml_el(b"\xa3", body)


def _parse_adts_hdr(hdr):
    profile = (hdr[2] >> 6) & 0x03
    sf_idx = (hdr[2] >> 2) & 0x0F
    chan = ((hdr[2] & 0x01) << 2) | ((hdr[3] >> 6) & 0x03)
    protection_absent = hdr[1] & 0x01
    rates = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
             16000, 12000, 11025, 8000, 7350]
    rate = rates[sf_idx] if sf_idx < len(rates) else 44100
    obj_type = profile + 1
    asc = bytes([(obj_type << 3) | (sf_idx >> 1),
                 ((sf_idx & 1) << 7) | ((chan or 2) << 3)])
    return asc, rate, (chan or 2), (7 if protection_absent else 9)


class MatroskaMuxer:
    """Streaming Matroska: MJPEG video track (sparse card frames)
    + AAC audio track, push-model for the live FIFO. mpv loadfiles
    it ONCE per audio session; card swaps are new video blocks —
    the audio channel is never reloaded (continuous playback).
    Validated standalone on the Pi (ffprobe/mp4 thumbs) 2026-12-15."""

    CLUSTER_MS = 5000
    _UNKNOWN = b"\x01\xff\xff\xff\xff\xff\xff\xff"

    def __init__(self, width=1920, height=1080):
        self.width = width
        self.height = height
        self.cluster_start = None
        self.pending = bytearray()
        self._hdr_len = 7

    def header(self, first_adts):
        import struct as _struct
        asc, rate, chans, self._hdr_len = _parse_adts_hdr(first_adts[:7])
        ebml = _ebml_el(b"\x1a\x45\xdf\xa3",
                        _ebml_uint(b"\x42\x86", 1) + _ebml_uint(b"\x42\xf7", 1)
                        + _ebml_uint(b"\x42\xf2", 4) + _ebml_uint(b"\x42\xf3", 8)
                        + _ebml_str(b"\x42\x82", "matroska")
                        + _ebml_uint(b"\x42\x87", 4) + _ebml_uint(b"\x42\x85", 2))
        info = _ebml_el(b"\x15\x49\xa9\x66",
                        _ebml_uint(b"\x2a\xd7\xb1", 1000000)
                        + _ebml_str(b"\x4d\x80", "castpanel"))
        video = _ebml_el(b"\xae",
                         _ebml_uint(b"\xd7", 1) + _ebml_uint(b"\x73\xc5", 1)
                         + _ebml_uint(b"\x83", 1) + _ebml_uint(b"\x9c", 0)
                         + _ebml_str(b"\x86", "V_MJPEG")
                         + _ebml_uint(b"\xb0", self.width)
                         + _ebml_uint(b"\xba", self.height)
                         + _ebml_uint(b"\x23\xe3\x83", 1000000000))
        audio_inner = _ebml_el(b"\xe1",
                               _ebml_el(b"\xb5", _struct.pack(">d", float(rate)))
                               + _ebml_uint(b"\x9f", chans))
        audio = _ebml_el(b"\xae",
                         _ebml_uint(b"\xd7", 2) + _ebml_uint(b"\x73\xc5", 2)
                         + _ebml_uint(b"\x83", 2) + _ebml_uint(b"\x9c", 0)
                         + _ebml_str(b"\x86", "A_AAC")
                         + _ebml_el(b"\x63\xa2", asc)
                         + audio_inner)
        tracks = _ebml_el(b"\x16\x54\xae\x6b", video + audio)
        segment = b"\x18\x53\x80\x67" + self._UNKNOWN
        return ebml + segment + info + tracks

    def _cluster_open(self, ts_ms):
        self.cluster_start = ts_ms
        self.pending += (b"\x1f\x43\xb6\x75" + self._UNKNOWN
                         + _ebml_uint(b"\xe7", ts_ms))

    def _emit(self, track, ts_ms, keyframe, payload):
        if (self.cluster_start is None
                or ts_ms - self.cluster_start >= self.CLUSTER_MS
                or ts_ms < self.cluster_start):
            if self.cluster_start is not None:
                out = bytes(self.pending)
                self.pending = bytearray()
                self._cluster_open(ts_ms)
                self.pending += _ebml_block(track, 0, keyframe, payload)
                return out
            self._cluster_open(ts_ms)
        self.pending += _ebml_block(track, ts_ms - self.cluster_start,
                                     keyframe, payload)
        return b""

    def audio_block(self, adts_frame, ts_ms):
        return self._emit(2, ts_ms, False, adts_frame[self._hdr_len:])

    def video_block(self, jpeg_bytes, ts_ms):
        return self._emit(1, ts_ms, True, jpeg_bytes)

    def flush(self):
        out = bytes(self.pending)
        self.pending = bytearray()
        return out


def _live_writer(gen, stop_evt, ts_mode, has_audio, synthetic_video=False):
    """One writer thread per session: live.ts (muxed A/V) or live.aac
    (audio-only ADTS). On EPIPE (mpv loadfiled away mid-session, e.g. a
    now-playing card reload on track change) the writer reopens the
    FIFO while this session generation is still current; session end
    (generation move / stop event) terminates it. mpv itself is
    systemd-owned and never respawned here (WH021)."""
    path = LIVE_TS_FIFO if ts_mode else LIVE_MKV_FIFO
    muxer = TsMuxer(has_audio, STATE.session_sample_rate) if ts_mode else None
    if muxer is not None:
        # synthetic_video (audio-only sessions): card frames are
        # synthesised on the audio RTP clock itself, so there is
        # no pipeline skew to compensate — the +350 ms screen-cast
        # delay would be false A/V skew and mpv paces/jumps to it.
        delay_ms = STATE.audio_delay_ms
        try:
            delay_ms = float(STATE.settings.get("audioDelayMs", delay_ms))
        except Exception:
            pass
        muxer.a_delay90 = (0 if synthetic_video
                           else int(delay_ms * 90))
    t0 = time.monotonic()
    while STATE.session_gen == gen and not stop_evt.is_set():
        fd = _open_fifo_writer(path, gen)
        if fd is None:
            return
        log("live writer open (%s, gen=%d)" % ("live.ts" if ts_mode else "live.mkv", gen))
        try:
            # Grow the FIFO to 1 MiB: a 1080p card PES (~112 KB)
            # exceeds the 64 KB default pipe buffer, so the single
            # writer thread blocked mid-PES and starved audio
            # (playback stall/jump at keepalive cadence — self-test).
            import fcntl
            fcntl.fcntl(fd, 1032, 1048576)  # F_SETPIPE_SZ
        except Exception:
            pass
        hdr_sent = False
        pending_img = None
        last_a_rtp = None
        last_a_wall = time.monotonic()
        last_au = None
        last_v_wall = 0.0
        bootstrap_done = False
        ka_pool = None
        ka_idx = 0
        if ts_mode:
            # Initial card AU (encoded by to_audio_png): emitted
            # with the first audio frame at that frame's rtp_ts
            # so A/V share the phone's RTP clock epoch.
            pending_img = getattr(STATE, "card_au", None)
            STATE.card_au = None
        if not ts_mode:
            muxer = MatroskaMuxer()
            pending_img = STATE.card_jpeg
            STATE.card_jpeg = None
        try:
            while STATE.session_gen == gen and not stop_evt.is_set():
                try:
                    kind, payload, rtp_ts, t_enq = STATE.live_queue.get(timeout=0.25)
                except queue.Empty:
                    continue
                now = time.monotonic()
                if ts_mode:
                    if kind == "a" and not muxer.has_audio:
                        # Audio joined a video-first session (merged RTSP
                        # tracks): declare the PID from the next PMT (<=40ms).
                        muxer.has_audio = True
                        log("live.ts: audio track joined mid-session")
                    if kind == "a":
                        last_a_rtp = rtp_ts
                        last_a_wall = now
                    if kind == "v":
                        data = muxer.add_video(payload, rtp_ts, now)
                        last_v_wall = now
                    elif kind == "img":
                        # Card AU: synthesize rtp_ts on the audio
                        # clock (48 kHz RTP) so its PTS lands at
                        # 'now' in stream time; audio untouched.
                        # synth in 90 kHz video-RTP units: the muxer
                        # adds video deltas raw (phone H264 RTP is
                        # 90 kHz); audio-clock ticks must convert
                        # (else video runs at 48/90 = 0.53x and mpv
                        # sync-drops half the audio — self-test).
                        synth = (last_a_rtp * 90000 // 48000
                                 + int((now - last_a_wall) * 90000)
                                 if last_a_rtp is not None else 0)
                        seg = (payload if isinstance(payload, (list, tuple))
                               else [payload])
                        data = muxer.add_video(seg[0], synth, now)
                        last_au = seg[0]
                        ka_pool = list(seg)  # whole segment incl IDR: P-only cycling rewinds frame_num -> progressive still corruption
                        ka_idx = 0
                        last_v_wall = now
                    else:
                        data = muxer.add_audio(payload, rtp_ts, now)
                    if (kind == "a" and not bootstrap_done
                            and pending_img is None and last_au is None):
                        # Bootstrap burst: repeat the startup card
                        # AU at 10 fps for the first 2 s of stream
                        # time. mpv will not start playback on zero-
                        # to-one video frames (self-tests: stuck
                        # (Buffering) ~7 s, then jump-cut); a dense
                        # frame burst at pts 0 starts it at ~0.
                        bootstrap_done = True
                        bau = getattr(STATE, "bootstrap_au", None)
                        if bau:
                            bseg = (bau if isinstance(bau, (list, tuple))
                                    else [bau] * 21)
                            base90 = rtp_ts * 90000 // 48000
                            burst = b""
                            for i, bframe in enumerate(bseg):
                                burst += muxer.add_video(
                                    bframe, base90 + i * 9000, now)
                            # after the first audio PES: byte order
                            # audio-first lets mpv select both tracks
                            # at start (burst-first started video-only
                            # playback; late audio never auto-selected)
                            data = data + burst
                            last_au = bseg[0]
                            ka_pool = list(bseg)  # incl IDR (frame_num-safe cycle)
                            ka_idx = 0
                            last_v_wall = now
                    if pending_img is not None and kind == "a":
                        # First audio frame: lead with the initial
                        # card AU at this frame's timestamp.
                        pseg = (pending_img if isinstance(pending_img, (list, tuple))
                                else [pending_img])
                        data = muxer.add_video(pseg[0], rtp_ts * 90000 // 48000, now) + data
                        last_au = pseg[0]
                        ka_pool = list(pseg)
                        ka_idx = 0
                        last_v_wall = now
                        pending_img = None
                    elif (kind == "a" and last_au is not None
                            and now - last_v_wall >= 1.0):
                        # Keepalive: mpv will not start/keep sync on
                        # a sparse video track (self-tests
                        # 2026-12-15: one IDR then silence =
                        # (Buffering) forever; 1 fps repeat of the
                        # same AU starts instantly). Audio untouched.
                        kau = last_au
                        if ka_pool:
                            kau = ka_pool[ka_idx % len(ka_pool)]
                            ka_idx += 1
                        data = muxer.add_video(kau, rtp_ts * 90000 // 48000, now) + data
                        last_v_wall = now
                elif kind == "img":
                    # Card frame for the Matroska video track: mpv
                    # swaps the picture at this timestamp; the audio
                    # channel is never touched (continuous playback).
                    if hdr_sent:
                        data = (muxer.video_block(payload, int((t_enq - t0) * 1000))
                                + muxer.flush())
                    else:
                        pending_img = payload
                        data = b""
                else:
                    if not hdr_sent:
                        _write_all(fd, muxer.header(payload))
                        hdr_sent = True
                        if pending_img:
                            _write_all(fd, muxer.video_block(
                                pending_img, int((t_enq - t0) * 1000)) + muxer.flush())
                            pending_img = None
                    data = (muxer.audio_block(payload, int((t_enq - t0) * 1000))
                            + muxer.flush())
                if data:
                    _write_all(fd, data)
                    if STATE is not None:
                        # WH022 counters: push-to-sink latency EMA (enqueue
                        # -> FIFO write complete), surfaced in [stats].
                        dt = int((time.monotonic() - t_enq) * 1000)
                        old = STATE.rtp_stats.get("pushMs", 0)
                        STATE.rtp_stats["pushMs"] = dt if not old else int(old * 0.9 + dt * 0.1)
        except (BrokenPipeError, OSError) as exc:
            log("live writer pipe broken (%s); reopening if session alive" % exc)
        finally:
            try:
                os.close(fd)
            except OSError:
                pass
        time.sleep(0.2)


def begin_rtsp_session(tracks, stop_evt):
    """PLAY transitions (WH021): writers first (FIFO opens unblock when
    mpv loadfiles), then connecting screen (video) or now-playing
    still + audio-add (audio-only). Caller holds CAST_LOCK."""
    STATE.session_gen += 1
    gen = STATE.session_gen
    STATE.session_id = secrets.token_hex(6)
    STATE.link_source = "rtsp"
    STATE.link_thumb_url = ""
    STATE.link_is_live = True
    STATE.live_queue = queue.Queue(maxsize=4096)
    STATE.live_started = False
    STATE.card_pushed_key = None
    STATE.session_started_at = time.time()
    STATE.writer_synthetic = 1 not in tracks
    if 1 in tracks:
        threading.Thread(target=_live_writer,
                         args=(gen, stop_evt, True, 0 in tracks),
                         daemon=True, name="live-ts").start()
        # Async like audio: to_connecting takes MPV_TRANSITION_LOCK +
        # IPC retries while mpv may be mid-transition for the other
        # lane; synchronous here stalled the sibling lane PLAY ~9 s
        # (field 2026-12-15 23:19: video RTP bound after the audio
        # watchdog had already killed the session).
        def _video_start(gen=gen):
            if STATE.session_gen == gen:
                to_connecting("RTSP PLAY media=%s" % STATE.session_media)
        threading.Thread(target=_video_start, daemon=True,
                         name="video-start").start()
    elif 0 in tracks:
        threading.Thread(target=_live_writer,
                         args=(gen, stop_evt, True, True, True),
                         daemon=True, name="live-aac").start()
        # Async: loadfile + audio-add verify can take seconds (mpv
        # settle race); PLAY must respond immediately or the phone
        # read-times-out, retries SETUP, and each retry replaces the
        # session forever (field 2026-12-15 17:09, 'RTSP read timed
        # out retrying' loop). RTP frames queue meanwhile.
        def _audio_start(gen=gen):
            if STATE.session_gen == gen:
                to_audio_png(gen)
        threading.Thread(target=_audio_start, daemon=True,
                         name="audio-start").start()
    if STATE.session_gen == gen:
        STATE.screen = "connecting"
        STATE.phase = PHASE_PLAYBACK_STARTING
    _broadcast_snapshot()


class RtpDepacketizer:
    """RFC 3640 AAC-hbr: reassemble AU fragments (single AU per packet
    from our client). Yields (frame, rtp_ts); sequence-gap counters
    (WH021 Task 4: loss %) accumulate in self.stats."""

    def __init__(self):
        self.frag = bytearray()
        self.expect = None
        self.frag_ts = 0
        self.last_seq = None
        self.stats = {"aPackets": 0, "aLost": 0}

    def feed(self, packet):
        frames = []
        if len(packet) < 12 or (packet[1] & 0x7F) != 96:
            return frames
        self.stats["aPackets"] += 1
        seq = struct.unpack(">H", packet[2:4])[0]
        rtp_ts = struct.unpack(">I", packet[4:8])[0]
        if self.last_seq is not None and seq != self.last_seq:
            gap = (seq - self.last_seq - 1) & 0xFFFF
            if gap:
                self.stats["aLost"] += gap
                if self.expect is not None:
                    self.frag = bytearray()  # torn AU: drop the remainder
                    self.expect = None
        self.last_seq = seq
        cc = packet[0] & 0x0F
        hlen = 12 + 4 * cc
        if packet[0] & 0x10:  # extension header present
            if len(packet) < hlen + 4:
                return frames
            ext_words = struct.unpack(">H", packet[hlen + 2:hlen + 4])[0]
            hlen += 4 + 4 * ext_words
        payload = packet[hlen:]
        if len(payload) < 2:
            return frames
        au_bits = struct.unpack(">H", payload[:2])[0]
        if au_bits >= 16:
            if au_bits != 16:
                log("RTP AU-headers-length", au_bits, "(only single-AU handled)")
            au = payload[2:4]
            self.expect = ((au[0] & 0x1F) << 8) | au[1]
            self.frag_ts = rtp_ts
            self.frag = bytearray(payload[4:])
        else:
            self.frag += payload
        if self.expect is not None and len(self.frag) >= self.expect:
            frames.append((bytes(self.frag[:self.expect]), self.frag_ts))
            self.frag = bytearray()
            self.expect = None
        return frames


_IDR_REQ_LOCK = threading.Lock()
_IDR_REQ_LAST = [0.0]


def _maybe_request_idr():
    """WH022/Luch loss recovery: on RTP loss the Pi asks the phone
    for an IDR over the WS control channel (rate-limited 1/s). The
    depacketizer drops AUs until that IDR lands. Bitrate is never
    touched; recovery is whole-GOP clean."""
    now = time.monotonic()
    with _IDR_REQ_LOCK:
        if now - _IDR_REQ_LAST[0] < 1.0:
            return
        _IDR_REQ_LAST[0] = now
    _ws_broadcast({"type": "request_idr"})


class H264Depacketizer:
    """RFC 3984 H.264 depacketizer (WH020 V02): single NAL, FU-A and STAP-A
    reassembly; (access_unit_annexb, rtp_ts) is emitted on the marker bit
    (all packets of an AU share one RTP timestamp). WH021 Task-4 loss
    counters: packets / lost packets / gap events / dropped AUs."""

    def __init__(self):
        self.au = bytearray()
        self.frag = bytearray()
        self.frag_type = None
        self.last_seq = None
        self.tainted = False
        self.dropped_au = 0
        self.packets = 0
        self.lost_packets = 0
        self.gap_events = 0
        self.broken = False  # WH022: after loss, drop until next IDR
        self.idr_seen = 0

    @staticmethod
    def _nal_bytes(payload):
        return b"\x00\x00\x00\x01" + payload

    @staticmethod
    def _au_has_idr(au):
        # Annex-B scan: any NAL with unit_type 5 (slice IDR) in this AU.
        i = au.find(b"\x00\x00\x00\x01")
        while i != -1:
            if i + 4 < len(au) and (au[i + 4] & 0x1F) == 5:
                return True
            i = au.find(b"\x00\x00\x00\x01", i + 4)
        return False

    def _flush(self, out, rtp_ts):
        if not self.au:
            return
        au = bytes(self.au)
        self.au = bytearray()
        if self._au_has_idr(au):
            self.idr_seen += 1
            self.broken = False
            out.append((au, rtp_ts))
        elif self.broken:
            # WH022/Luch: after packet loss, frames referencing the
            # lost picture are corrupt (the pixelation symptom) —
            # drop whole AUs until the next IDR; mpv freezes the last
            # good frame. Never play corrupt frames.
            self.dropped_au += 1
        else:
            out.append((au, rtp_ts))

    def feed(self, packet):
        out = []
        if len(packet) < 12 or (packet[1] & 0x7F) != 96:
            return out
        self.packets += 1
        cc = packet[0] & 0x0F
        hlen = 12 + 4 * cc
        if packet[0] & 0x10:
            if len(packet) < hlen + 4:
                return out
            ext_words = struct.unpack(">H", packet[hlen + 2:hlen + 4])[0]
            hlen += 4 + 4 * ext_words
        payload = packet[hlen:]
        if not payload:
            return out
        # Sequence-gap handling (field finding: bursty 6 Mbps IDR over wlan
        # lost ~half the AUs; emitting partial AUs produced macroblock
        # stripe corruption on the TV). A gap mid-AU taints the AU under
        # assembly: it is dropped whole at the marker so mpv conceals by
        # repeating the previous frame instead of decoding torn slices.
        # A gap between AUs (au empty, no fragment open) resyncs cleanly.
        seq = struct.unpack(">H", packet[2:4])[0]
        rtp_ts = struct.unpack(">I", packet[4:8])[0]
        if self.last_seq is not None:
            if seq == self.last_seq:
                return out  # duplicate packet
            if seq != (self.last_seq + 1) & 0xFFFF:
                self.gap_events += 1
                self.lost_packets += (seq - self.last_seq - 1) & 0xFFFF
                self.broken = True  # reference chain lost: drop-until-IDR
                _maybe_request_idr()
                if self.au or self.frag_type is not None:
                    self.tainted = True
                self.frag = bytearray()
                self.frag_type = None
        self.last_seq = seq
        nal_type = payload[0] & 0x1F
        marker = bool(packet[1] & 0x80)
        if 1 <= nal_type <= 23:
            self.au += self._nal_bytes(payload)
        elif nal_type == 24:  # STAP-A: 1-byte header + [size16 + NAL]*
            off = 1
            while off + 2 <= len(payload):
                size = struct.unpack(">H", payload[off:off + 2])[0]
                off += 2
                if size == 0 or off + size > len(payload):
                    break
                self.au += self._nal_bytes(payload[off:off + size])
                off += size
        elif nal_type == 28:  # FU-A
            if len(payload) < 2:
                return out
            fu_header = payload[1]
            start = bool(fu_header & 0x80)
            end = bool(fu_header & 0x40)
            frag_type = fu_header & 0x1F
            if start:
                self.frag = bytearray()
                self.frag_type = frag_type
                self.frag.append((payload[0] & 0xE0) | frag_type)
            if self.frag_type == frag_type:
                self.frag += payload[2:]
            if end:
                self.au += self._nal_bytes(bytes(self.frag))
                self.frag = bytearray()
                self.frag_type = None
        else:
            log("H264 depacketizer: unsupported NAL type %d" % nal_type)
        if marker:
            if self.tainted:
                self.au = bytearray()
                self.tainted = False
                self.dropped_au += 1
            else:
                self._flush(out, rtp_ts)
        return out


def end_cast_session(reason, evt=None):
    """Idempotent cast teardown (WH021): stop session writers, then
    loadfile idle in the SAME mpv process. Never kills/spawns mpv —
    that kill/respawn at session boundaries was the terminal flash
    (PLAN 4.5). Inline link-flag clearing: CAST_LOCK is non-reentrant
    and stop_link_player acquires it."""
    with CAST_LOCK:
        if evt is not None and STATE.rtp_stop_evt is not evt:
            return  # superseded by a newer session
        evt_to_stop = evt or STATE.rtp_stop_evt
        STATE.phase = PHASE_STOPPING
        STATE.casting = False
        STATE.rtp_stop_evt = None
        if evt_to_stop is not None:
            evt_to_stop.set()
        STATE.session_gen += 1  # live writers wind down (EPIPE on loadfile)
        STATE.video_active = False
        STATE.session_tracks = set()
        STATE.tracks_looping = set()
        STATE.session_id = ""
        STATE.link_active = False
        STATE.link_kind = ""
        STATE.link_skip = []
        STATE.link_title = ""
        STATE.link_source = ""
        STATE.link_thumb_url = ""
        STATE.link_is_live = False
        to_idle("session end: %s" % reason)
        log("cast session ended (%s); audioFrames=%d videoFrames=%d"
            % (reason, STATE.audio_frames, STATE.video_frames))
        # WH015 section 3 honesty: on RTP-timeout / player-crash death
        # the phone must NOTICE (OPTIONS keepalives against the idle
        # server once made the phone show LIVE forever). Closing the
        # RTSP TCP makes the phone's acknowledged keepalive fail ->
        # session marked broken -> reconnect/re-PLAY.
        if ("timeout" in reason or "crash" in reason) and STATE.rtsp_conn is not None:
            dead_conn = STATE.rtsp_conn
            STATE.rtsp_conn = None
            try:
                dead_conn.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                dead_conn.close()
            except OSError:
                pass
            log("RTSP conn closed (%s); phone will reconnect" % reason)
    _broadcast_snapshot()


def _lane_only_teardown(conn_tracks):
    """WH025 field fix (2026-12-15): an AUDIO-only RTSP connection
    ending (TEARDOWN or TCP close) while the video track is live in
    the merged session must not kill the mirror. Trigger in the
    field: the phone's BlockedDetector stops the audio lane ~3 s
    after a capture-blocking app (Morphe YouTube) plays silence;
    the lane's TEARDOWN used to end the WHOLE cast ("auto-disconnect
    after 2 seconds"). Video continues muted; the audio track is
    dropped from the merge set. Returns True if handled lane-locally."""
    try:
        tracks = set(conn_tracks or ())
        if tracks == {0} and 1 in (STATE.session_tracks or set()):
            STATE.session_tracks.discard(0)
            STATE.tracks_looping.discard(0)
            log("audio lane ended; video session continues (muted)")
            return True
    except Exception:
        pass
    return False


class RtspServer(threading.Thread):
    """Audio-only RTSP publisher endpoint + RTP/UDP receiver (single session)."""

    def __init__(self, state: ReceiverState):
        super().__init__(daemon=True, name="rtsp")
        self.state = state

    def run(self):
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            srv.bind(("0.0.0.0", self.state.rtsp_port))
            srv.listen(4)
        except OSError as exc:
            log("RTSP bind failed (continuing without Lane B):", exc)
            return
        log("RTSP on 0.0.0.0:%d (audio-only, RTP/AVP 96)" % self.state.rtsp_port)
        while True:
            try:
                conn, addr = srv.accept()
            except OSError:
                continue
            threading.Thread(target=self._handle_conn, args=(conn, addr), daemon=True).start()

    # -- helpers -------------------------------------------------------------
    @staticmethod
    def _respond(conn, code, cseq, extra_headers=(), body=b""):
        lines = ["RTSP/1.0 %d OK" % code, "CSeq: %s" % cseq]
        lines.extend(extra_headers)
        if body:
            lines.append("Content-Type: application/sdp")
            lines.append("Content-Length: %d" % len(body))
        conn.sendall(("\r\n".join(lines) + "\r\n\r\n").encode() + body)

    def _sdp(self, sample_rate=48000, media="a", sps_b64="", pps_b64=""):
        ip = primary_ip()
        sf_index = AAC_SF_INDEX.get(sample_rate, 3)
        if sf_index not in AAC_SF_INDEX.values():
            sample_rate = 48000
            sf_index = 3
        # AAC-LC AudioSpecificConfig: objectType(5)=2, samplingIndex(4), channelConfig(4)=2.
        config = ((2 << 11) | (sf_index << 7) | (2 << 3)) & 0xFFFF
        lines = [
            "v=0",
            "o=- 0 0 IN IP4 %s" % ip,
            "s=CastPanel",
            "c=IN IP4 %s" % ip,
            "t=0 0",
            "a=tool:castpanel-receiverd",
        ]
        if media in ("a", "av"):
            lines += [
                "m=audio %d RTP/AVP 96" % self.state.rtp_port,
                "b=AS:192",
                "a=rtpmap:96 MPEG4-GENERIC/%d/2" % sample_rate,
                "a=fmtp:96 streamtype=5;profile-level-id=1;mode=AAC-hbr;"
                "sizelength=13;indexlength=3;indexdeltalength=3;config=%04X" % config,
                "a=control:trackID=0",
            ]
        if media in ("v", "av"):
            # WH020 V01: H264/90000 PT96; sprop-parameter-sets carries the
            # phone's SPS/PPS (sent in-band by the encoder too — belt+braces).
            fmtp = "a=fmtp:96 packetization-mode=1"
            if sps_b64 and pps_b64:
                fmtp += ";sprop-parameter-sets=%s,%s" % (sps_b64, pps_b64)
            lines += [
                "m=video %d RTP/AVP 96" % (self.state.rtp_port + 2),
                "b=AS:2500",
                "a=rtpmap:96 H264/90000",
                fmtp,
                "a=control:trackID=1",
            ]
        return ("\r\n".join(lines) + "\r\n").encode()

    def _video_rtp_loop(self, udp_sock, stop_evt):
        # WH021: depacketize -> muxer queue -> the ONE mpv. The recv
        # thread never blocks on the FIFO (writer thread owns it; the
        # old design blocked here and overflowed the socket buffer).
        # No player respawn: mpv is systemd-owned; a crash lands on
        # idle via mpv_health_loop. First AU: connecting -> live.ts.
        dep = H264Depacketizer()
        last = time.time()
        first_at = None
        while not stop_evt.is_set():
            try:
                data, _addr = udp_sock.recvfrom(65535)
            except socket.timeout:
                if not stop_evt.is_set() and time.time() - max(last, STATE.last_frame_ts or 0.0) > 10:
                    log("video RTP timeout (no packets for 10s); ending cast session")
                    end_cast_session("video RTP timeout", evt=stop_evt)
                    return
                continue
            except OSError:
                return
            last = time.time()
            STATE.last_frame_ts = last
            for au, rtp_ts in dep.feed(data):
                STATE.video_frames += 1
                if first_at is None:
                    first_at = time.time()
                    log("first H264 access unit received from phone")
                if not STATE.live_started:
                    STATE.live_started = True
                    to_live_video()
                _queue_live("v", au, rtp_ts)
                if STATE.video_frames % 250 == 0:
                    log("RTP/H264 access units received:", STATE.video_frames,
                        "stats:", STATE.rtp_stats)
            STATE.rtp_stats["vPackets"] = dep.packets
            STATE.rtp_stats["vLost"] = dep.lost_packets
            STATE.rtp_stats["vGapEvents"] = dep.gap_events
            STATE.rtp_stats["vDroppedAu"] = dep.dropped_au
            STATE.rtp_stats["vIdr"] = dep.idr_seen
        try:
            udp_sock.close()
        except OSError:
            pass

    def _rtp_loop(self, udp_sock, stop_evt):
        dep = RtpDepacketizer()
        last = time.time()
        first_at = None
        while not stop_evt.is_set():
            try:
                data, _addr = udp_sock.recvfrom(4096)
            except socket.timeout:
                if not stop_evt.is_set() and time.time() - last > 4:
                    if (STATE.video_active or 1 in STATE.session_tracks
                            or (time.time() - getattr(STATE, "session_started_at", 0.0)) < 12.0):
                        log("audio RTP timeout (4s); merged/young session: video continues")
                        return
                    log("RTP timeout (no packets for 4s); ending cast session")
                    end_cast_session("RTP timeout", evt=stop_evt)
                    return
                continue
            except OSError:
                return
            last = time.time()
            STATE.last_frame_ts = last
            for frame, rtp_ts in dep.feed(data):
                if first_at is None:
                    first_at = time.time()
                    log("first AAC frame received from phone")
                adts = (_adts_header(len(frame),
                                     AAC_SF_INDEX.get(STATE.session_sample_rate, 3))
                        + frame)
                _queue_live("a", adts, rtp_ts)
                _lvl = sum(abs(b - 128) for b in frame) / max(1, len(frame))
                STATE.audio_level = STATE.audio_level * 0.85 + (_lvl / 64.0) * 0.15
                STATE.audio_frames += 1
                if STATE.audio_frames % 250 == 0:
                    log("RTP/ADTS frames received:", STATE.audio_frames)
            STATE.rtp_stats["aPackets"] = dep.stats["aPackets"]
            STATE.rtp_stats["aLost"] = dep.stats["aLost"]
        try:
            udp_sock.close()
        except OSError:
            pass

    # -- per-connection ------------------------------------------------------
    def _handle_conn(self, conn, addr):
        STATE.rtsp_conn = conn
        owns_cast = False
        my_evt = None
        session_id = secrets.token_hex(8)
        sample_rate = 48000
        conn_media = "a"
        conn_tracks = set()
        rfile = conn.makefile("rb")
        try:
            while True:
                first = rfile.readline()
                if not first:
                    break
                parts = first.decode("utf-8", "replace").strip().split()
                if len(parts) < 2:
                    continue
                method, url = parts[0], parts[1]
                headers = {}
                header_bytes = 0
                while True:
                    line = rfile.readline(8192)
                    header_bytes += len(line)
                    if header_bytes > 16384:  # WH017 E09: >16 KB RTSP header rejected (our client sends <1 KB)
                        log("RTSP header too large from %s; closing" % (addr,))
                        return
                    if not line or line in (b"\r\n", b"\n"):
                        break
                    text = line.decode("utf-8", "replace").strip()
                    if ":" in text:
                        k, v = text.split(":", 1)
                        headers[k.strip().lower()] = v.strip()
                if "cseq" not in headers:  # WH017 U10/E09: CSeq is REQUIRED on every request
                    log("RTSP missing CSeq from %s; 400" % (addr,))
                    self._respond(conn, 400, "0", ["Content-Length: 0"])
                    continue
                cseq = headers.get("cseq", "0")
                log("RTSP %s %s from %s" % (method, url, addr))
                if method == "OPTIONS":
                    self._respond(conn, 200, cseq,
                                  ["Public: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN"])
                elif method == "DESCRIBE":
                    try:
                        advertised = int(headers.get("x-castpanel-sample-rate", "48000"))
                    except ValueError:
                        advertised = 48000
                    sample_rate = advertised if advertised in AAC_SF_INDEX else 48000
                    # WH020: media selection + SPS/PPS arrive as DESCRIBE
                    # headers (X-CastPanel-Media: a|v|av; -SPS/-PPS base64).
                    media_hdr = headers.get("x-castpanel-media", "a").strip().lower()
                    conn_media = media_hdr if media_hdr in ("a", "v", "av") else "a"
                    sps_b64 = headers.get("x-castpanel-sps", "").strip()
                    pps_b64 = headers.get("x-castpanel-pps", "").strip()
                    for candidate in (sps_b64, pps_b64):
                        if candidate:
                            try:
                                base64.b64decode(candidate, validate=True)
                            except Exception:
                                sps_b64 = pps_b64 = ""
                                break
                    if sps_b64:
                        STATE.video_sps_b64 = sps_b64
                        STATE.video_pps_b64 = pps_b64
                    self._respond(conn, 200, cseq,
                                  body=self._sdp(sample_rate, conn_media, sps_b64, pps_b64))
                elif method == "SETUP":
                    # T-26: a second concurrent session is refused while frames
                    # are actively flowing from another owner. A reconnecting
                    # phone (frames stale >3 s, e.g. after Wi-Fi loss) replaces.
                    fresh = STATE.casting and (time.time() - STATE.last_frame_ts) < 3.0
                    if fresh and STATE.rtsp_owner and STATE.rtsp_owner != addr[0]:
                        log("RTSP SETUP refused (busy): %s while %s is streaming" % (addr, STATE.rtsp_owner))
                        self._respond(conn, 503, cseq, ["Session: %s" % session_id])
                        continue
                    if (STATE.casting and STATE.rtsp_owner == addr[0]
                            and (1 in STATE.session_tracks
                                 or (time.time() - getattr(STATE, "session_started_at", 0.0)) < 10.0
                                 or (time.time() - STATE.last_frame_ts) < 3.0)):
                        # Same owner adding its audio track to the live
                        # video session: keep the session (PLAY merges).
                        log("RTSP SETUP merge (same owner, live TS session kept): %s" % (addr,))
                    else:
                        end_cast_session("new RTSP session replaces old")
                    track_id = 1 if "trackid=1" in url.lower() else 0
                    conn_tracks.add(track_id)
                    base_port = self.state.rtp_port + 2 * track_id
                    transport = "RTP/AVP;unicast;client_port=%s;server_port=%d-%d" % (
                        headers.get("transport", "").split("client_port=")[-1].split(";")[0] or "0-0",
                        base_port, base_port + 1)
                    self._respond(conn, 200, cseq,
                                  ["Transport: " + transport,
                                   "Session: %s;timeout=60" % session_id])
                elif method == "PLAY":
                    tracks = set(conn_tracks) or {0}
                    spawn_tracks = tracks
                    video_join = False
                    takeover = False
                    with CAST_LOCK:
                        # Either lane may PLAY first (field 2026-12-15
                        # 23:19: audio-first made video PLAY reset the
                        # session and delayed its RTP bind past the
                        # audio watchdog). Merge whenever the same
                        # owner has a live session and this track is
                        # not already looping.
                        merged = (STATE.casting and STATE.rtsp_owner == addr[0]
                                  and STATE.rtp_stop_evt is not None
                                  and bool(STATE.session_tracks)
                                  and not (tracks & STATE.tracks_looping))
                        if merged:
                            # Audio track joins the live video session: same
                            # owner, same muxer, same stop event — no reset,
                            # no reload, video never blinks.
                            STATE.session_tracks |= tracks
                            STATE.tracks_looping |= tracks
                            my_evt = STATE.rtp_stop_evt
                            owns_cast = True
                            if 1 in tracks:
                                STATE.video_active = True
                            if 1 in tracks and getattr(STATE, "writer_synthetic", False):
                                # Video joins an audio-first session:
                                # replace the synthetic-card writer with
                                # the real A/V writer (gen bump winds the
                                # old one down; the same queue keeps
                                # draining; first AU loadfiles live.ts).
                                video_join = True
                                STATE.session_gen += 1
                                STATE.live_started = False
                                STATE.writer_synthetic = False
                            log("RTSP PLAY merge: tracks %s joined live session"
                                % sorted(tracks))
                        else:
                            # RTSP takeover beats a link session. Flags are
                            # cleared inline (CAST_LOCK is non-reentrant);
                            # the ONE mpv just loadfiles the next screen.
                            STATE.link_active = False
                            STATE.link_kind = ""
                            STATE.link_skip = []
                            STATE.link_title = ""
                            STATE.casting = True
                            STATE.rtsp_owner = addr[0]
                            STATE.session_sample_rate = sample_rate
                            STATE.session_media = conn_media
                            STATE.audio_frames = 0
                            STATE.video_frames = 0
                            STATE.live_started = False
                            STATE.rtp_stats = {"vPackets": 0, "vLost": 0,
                                               "vGapEvents": 0, "vDroppedAu": 0,
                                               "aPackets": 0, "aLost": 0,
                                               "vIdr": 0, "pushMs": 0}
                            if STATE.rtp_stop_evt is not None:
                                STATE.rtp_stop_evt.set()  # stop orphan loops
                            takeover = True
                            STATE.session_tracks = set(tracks)
                            STATE.tracks_looping = set(tracks)
                            my_evt = threading.Event()
                            STATE.rtp_stop_evt = my_evt
                            owns_cast = True
                            if 1 in tracks:
                                STATE.video_active = True
                    for track_id in sorted(spawn_tracks):
                        base_port = self.state.rtp_port + 2 * track_id
                        udp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                        udp_sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                        # 4 MB recv buffer (rmem_max): default 208 KB overflowed
                        # on any recv-thread stall -> RcvbufErrors storm +
                        # smeared video (field finding, /proc/net/snmp).
                        try:
                            udp_sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 * 1024 * 1024)
                        except OSError:
                            pass
                        try:
                            # Bind wildcard always. primary_ip() flips
                            # between eth0/wlan0 on this dual-homed Pi
                            # (wlan0 address comes and goes), so a socket
                            # bound to one iface address missed every
                            # packet sent to the SDP-advertised other
                            # address (field: vPkt=0 reconnect loops).
                            udp_sock.bind(("0.0.0.0", base_port))
                        except OSError as exc:
                            log("RTP bind failed (track %d):" % track_id, exc)
                            udp_sock = None
                        if udp_sock is not None:
                            udp_sock.settimeout(1.0)
                            loop = self._rtp_loop if track_id == 0 else self._video_rtp_loop
                            threading.Thread(target=loop, args=(udp_sock, my_evt),
                                             daemon=True, name="rtp-%d" % track_id).start()
                    self._respond(conn, 200, cseq,
                                  ["Session: " + session_id, "Range: npt=0.000-"])
                    # Session begin AFTER the loops are bound and the
                    # phone unblocked (begin is fast: writer spawn +
                    # async mpv transition). Gen/evt-guarded so a
                    # superseded PLAY cannot clobber a newer session.
                    with CAST_LOCK:
                        if STATE.rtp_stop_evt is my_evt and owns_cast:
                            if takeover:
                                begin_rtsp_session(tracks, my_evt)
                            elif video_join:
                                threading.Thread(
                                    target=_live_writer,
                                    args=(STATE.session_gen, my_evt, True, True, False),
                                    daemon=True, name="live-ts").start()
                                log("video track joined audio session: live.ts writer (gen=%d)"
                                    % STATE.session_gen)
                    log("RTSP PLAY: media=%s tracks=%s, RTP on %d/%d (one mpv, IPC transitions)"
                        % (conn_media, sorted(tracks),
                           self.state.rtp_port, self.state.rtp_port + 2))
                elif method == "PAUSE":
                    self._respond(conn, 200, cseq, ["Session: " + session_id])
                elif method == "TEARDOWN":
                    self._respond(conn, 200, cseq, ["Session: " + session_id])
                    if _lane_only_teardown(conn_tracks):
                        owns_cast = False
                        break
                    end_cast_session("RTSP TEARDOWN", evt=my_evt)
                    owns_cast = False
                    break
                else:
                    self._respond(conn, 501, cseq)
        except (OSError, ValueError) as exc:
            log("RTSP conn error:", exc)
        finally:
            if STATE.rtsp_conn is conn:
                STATE.rtsp_conn = None
            if owns_cast and not _lane_only_teardown(conn_tracks):
                end_cast_session("RTSP TCP closed", evt=my_evt)
            try:
                rfile.close()
                conn.close()
            except OSError:
                pass


# ---------------------------------------------------------------- TV remote keys (mpv lua -> phone)

LUA_SCRIPT = """
local KEYS = "/tmp/castpanel-remote.keys"
local function emit(k)
  local f = io.open(KEYS, "a")
  if f then f:write(k .. "\\n") f:close() end
end
local function toggle() mp.commandv("cycle", "pause") emit("toggle") end
local function nxt() emit("next") end
local function prv() emit("previous") end
local function safe(name, fn) pcall(mp.add_key_binding, name, "cp_" .. name, fn) end
safe("p", toggle)
safe("XF86AudioPlay", toggle)
safe("n", nxt)
safe("XF86AudioNext", nxt)
safe("b", prv)
safe("XF86AudioPrev", prv)
"""


def install_lua_script():
    try:
        script_dir = os.path.expanduser("~/.config/mpv/scripts")
        os.makedirs(script_dir, exist_ok=True)
        path = os.path.join(script_dir, "castpanel-keys.lua")
        current = None
        if os.path.exists(path):
            with open(path, "r", encoding="utf-8") as fh:
                current = fh.read()
        if current != LUA_SCRIPT:
            with open(path, "w", encoding="utf-8") as fh:
                fh.write(LUA_SCRIPT)
            log("installed mpv remote-key lua script")
    except OSError as exc:
        log("lua script install failed:", exc)


def _mem_available_mb():
    try:
        with open("/proc/meminfo", "r") as fh:
            for line in fh:
                if line.startswith("MemAvailable:"):
                    return int(line.split()[1]) / 1024.0
    except OSError:
        pass
    return None


def _system_clean_memory():
    """Release only unused memory (page cache) via the root helper.
    Running apps and playback stay untouched. Returns {ok, message}."""
    before = _mem_available_mb()
    ok = False
    err = ""
    try:
        r = subprocess.run(
            ["sudo", "-n", "/usr/local/sbin/castpanel-clean-memory"],
            capture_output=True, text=True, timeout=15)
        ok = r.returncode == 0
        if not ok:
            err = (r.stderr or r.stdout or "").strip().replace(chr(10), " ")[:160]
    except Exception as exc:
        err = str(exc)[:160]
    after = _mem_available_mb()
    if not ok:
        msg = "Clean failed" + (": " + err if err else "")
        log("clean memory failed:", err)
        return {"ok": False, "message": msg}
    if before is not None and after is not None:
        delta = after - before
        msg = "Cleaned unused memory · %.0f MB free now (%+.0f MB)" % (after, delta)
    else:
        msg = "Cleaned unused memory"
    log(msg)
    return {"ok": True, "message": msg}


def _system_reboot():
    try:
        r = subprocess.run(
            ["sudo", "-n", "/usr/local/sbin/castpanel-reboot"],
            capture_output=True, timeout=15)
        if r.returncode != 0:
            log("reboot helper failed rc=%s" % r.returncode)
    except Exception as exc:
        log("reboot helper failed:", exc)


def _system_poweroff():
    try:
        r = subprocess.run(
            ["sudo", "-n", "/usr/local/sbin/castpanel-poweroff"],
            capture_output=True, timeout=15)
        if r.returncode != 0:
            log("poweroff helper failed rc=%s" % r.returncode)
    except Exception as exc:
        log("poweroff helper failed:", exc)


# ---------------------------------------------------------------- Bluetooth audio

BT_LOCK = threading.Lock()
BT_ROUTE_LOCK = threading.Lock()
BT_JOBS = queue.Queue()
BT_INFO_CACHE = {}       # mac -> (timestamp, info dict)
BT_LAST_REFRESH = 0.0


def _bt_cmd(args, timeout=12):
    """Run bluetoothctl as the cast user (BlueZ D-Bus policy allows it)."""
    env = dict(os.environ)
    env["LC_ALL"] = "C"
    try:
        r = subprocess.run(["/usr/bin/bluetoothctl"] + list(args),
                           capture_output=True, text=True, timeout=timeout, env=env)
        out = (r.stdout or "") + (r.stderr or "")
        return r.returncode, re.sub(r"\x1b\[[0-9;]*m", "", out)
    except subprocess.TimeoutExpired:
        return 124, "timeout"
    except Exception as exc:
        return 1, str(exc)


def _bt_root(action):
    """Start/stop bluetoothd + bluealsa through the root helper."""
    try:
        r = subprocess.run(["sudo", "-n", "/usr/local/sbin/castpanel-bt", action],
                           capture_output=True, text=True, timeout=20)
        if r.returncode != 0:
            log("bt helper %s failed rc=%s %s" % (
                action, r.returncode, (r.stderr or r.stdout or "").strip()[:120]))
        return r.returncode == 0
    except Exception as exc:
        log("bt helper %s failed:" % action, exc)
        return False


def _bt_parse_info(text):
    info = {"paired": False, "trusted": False, "connected": False,
            "name": "", "alias": "", "icon": "", "class": "",
            "uuids": [], "battery": None}
    for raw in text.splitlines():
        line = raw.strip()
        if line.startswith("Name: "):
            info["name"] = line[6:].strip()
        elif line.startswith("Alias: "):
            info["alias"] = line[7:].strip()
        elif line.startswith("Paired: "):
            info["paired"] = line[8:].strip().lower() == "yes"
        elif line.startswith("Trusted: "):
            info["trusted"] = line[9:].strip().lower() == "yes"
        elif line.startswith("Connected: "):
            info["connected"] = line[11:].strip().lower() == "yes"
        elif line.startswith("Icon: "):
            info["icon"] = line[6:].strip()
        elif line.startswith("Class: "):
            info["class"] = line[7:].strip()
        elif line.startswith("UUID: "):
            info["uuids"].append(line[6:].strip())
        elif line.startswith("Battery Percentage:"):
            m = re.search(r"\((\d+)\)", line)
            if m:
                info["battery"] = int(m.group(1))
    return info


def _bt_info(mac, timeout=6):
    rc, out = _bt_cmd(["info", mac], timeout=timeout)
    if "not available" in out.lower():
        return None
    return _bt_parse_info(out)


def _bt_is_audio(info):
    if not info:
        return False
    if info.get("icon") == "audio-card":
        return True
    for u in info.get("uuids", []):
        ul = u.lower()
        if any(x in ul for x in ("0000110b", "00001108", "0000111e", "00001112")):
            return True
    m = re.search(r"0x([0-9a-fA-F]+)", info.get("class", ""))
    if m:
        try:
            if ((int(m.group(1), 16) >> 8) & 0x1F) == 0x04:
                return True
        except ValueError:
            pass
    return False


def _bt_refresh_devices(force_info=False):
    global BT_LAST_REFRESH
    if not STATE.bt_enabled:
        with BT_LOCK:
            STATE.bt_devices = []
        return []
    now = time.time()
    if not force_info and (now - BT_LAST_REFRESH) < BT_REFRESH_MIN_SEC:
        with BT_LOCK:
            return list(STATE.bt_devices)
    BT_LAST_REFRESH = now
    _, out = _bt_cmd(["devices"], timeout=6)
    seen = []
    for line in out.splitlines():
        line = line.strip()
        if not line.startswith("Device "):
            continue
        parts = line.split(" ", 2)
        if len(parts) < 3:
            continue
        mac = parts[1].upper()
        if not re.match(r"^[0-9A-F]{2}(:[0-9A-F]{2}){5}$", mac):
            continue
        seen.append((mac, parts[2].strip()))
    _, pout = _bt_cmd(["devices", "Paired"], timeout=6)
    paired = set()
    for line in pout.splitlines():
        p = line.strip().split(" ", 2)
        if len(p) >= 2 and p[0] == "Device":
            paired.add(p[1].upper())
    _, cout = _bt_cmd(["devices", "Connected"], timeout=6)
    connected = set()
    for line in cout.splitlines():
        p = line.strip().split(" ", 2)
        if len(p) >= 2 and p[0] == "Device":
            connected.add(p[1].upper())
    devices = []
    for mac, name in seen:
        cached = BT_INFO_CACHE.get(mac)
        need = force_info or cached is None or (now - cached[0]) > BT_DEVICE_INFO_TTL
        if need:
            info = _bt_info(mac, timeout=4) or {}
            BT_INFO_CACHE[mac] = (now, info)
        else:
            info = cached[1]
        is_paired = mac in paired or bool(info.get("paired"))
        is_conn = mac in connected or bool(info.get("connected"))
        if not (is_paired or is_conn or _bt_is_audio(info)):
            continue
        nm = info.get("alias") or info.get("name") or name or mac
        devices.append({"address": mac, "name": nm,
                        "paired": is_paired, "connected": is_conn})
    devices.sort(key=lambda d: (not d["connected"], not d["paired"], d["name"].lower()))
    with BT_LOCK:
        STATE.bt_devices = devices
    return devices


def _bt_adapter_refresh():
    _, out = _bt_cmd(["show"], timeout=5)
    present = "Controller " in out
    powered = "Powered: yes" in out
    address = ""
    name = ""
    m = re.search(r"Controller ([0-9A-F:]{17})", out)
    if m:
        address = m.group(1)
    m = re.search(r"^\s*Alias:\s*(.+)$", out, re.M)
    if m:
        name = m.group(1).strip()
    adapter = {"present": present, "powered": powered,
               "name": name, "address": address}
    with BT_LOCK:
        STATE.bt_adapter = adapter
    return adapter


def _bt_save_settings():
    try:
        data = load_json(SETTINGS_PATH, {})
        if not isinstance(data, dict):
            data = {}
        data["bluetoothEnabled"] = bool(STATE.bt_enabled)
        data["bluetoothLastAddress"] = STATE.bt_last_mac or ""
        save_json(SETTINGS_PATH, data)
        STATE.settings = data
    except Exception as exc:
        log("bt settings save failed:", exc)


def _bt_audio_device_for(mac):
    return BT_AO_PREFIX + mac + ",PROFILE=a2dp"


def _bt_set_route(want_bt):
    """Switch the ONE mpv audio device (never both outputs at once)."""
    with BT_LOCK:
        mac = STATE.bt_connected_mac
    target = _bt_audio_device_for(mac) if (want_bt and mac) else BT_TV_DEVICE
    with BT_ROUTE_LOCK:
        cur = _mpv_get("audio-device")
        if cur != target:
            _mpv_cmd("set_property", "audio-device", target)
            cur = _mpv_get("audio-device")
            if cur != target:
                log("bt route set failed: want=%s got=%s" % (target, cur))
                return False
        with BT_LOCK:
            STATE.bt_audio_device = target
            STATE.bt_route = "bt" if target != BT_TV_DEVICE else "tv"
    return True


def _bt_status():
    with BT_LOCK:
        return {
            "enabled": bool(STATE.bt_enabled),
            "busy": STATE.bt_busy,
            "scanning": bool(STATE.bt_scanning),
            "error": STATE.bt_error,
            "route": STATE.bt_route,
            "audioDevice": STATE.bt_audio_device,
            "connected": STATE.bt_connected_mac,
            "battery": STATE.bt_battery,
            "adapter": dict(STATE.bt_adapter),
            "devices": list(STATE.bt_devices),
        }


def _bt_health_summary():
    with BT_LOCK:
        return {"enabled": bool(STATE.bt_enabled),
                "connected": STATE.bt_connected_mac,
                "route": STATE.bt_route, "battery": STATE.bt_battery,
                "busy": STATE.bt_busy, "error": STATE.bt_error}


def _bt_enqueue(job, *args):
    BT_JOBS.put((job,) + args)


def _bt_pcm_ready(mac):
    try:
        r = subprocess.run(["/usr/bin/bluealsa-cli", "list-pcms"],
                           capture_output=True, text=True, timeout=4)
        out = (r.stdout or "").lower()
        m = mac.lower()
        return (m in out) or (m.replace(":", "_") in out)
    except Exception:
        return False


def _bt_scan_stop():
    with BT_LOCK:
        was = STATE.bt_scanning
        STATE.bt_scanning = False
    if was:
        _bt_cmd(["scan", "off"], timeout=4)


def _bt_scan_thread():
    try:
        env = dict(os.environ)
        env["LC_ALL"] = "C"
        p = subprocess.Popen(
            ["/usr/bin/bluetoothctl", "--timeout", str(BT_SCAN_SECONDS), "scan", "on"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, env=env)
        t0 = time.time()
        while p.poll() is None and time.time() - t0 < BT_SCAN_SECONDS + 4:
            try:
                _bt_refresh_devices(force_info=False)
            except Exception:
                pass
            time.sleep(2.0)
        if p.poll() is None:
            p.kill()
        try:
            _bt_cmd(["scan", "off"], timeout=4)
        except Exception:
            pass
        _bt_refresh_devices(force_info=True)
    except Exception as exc:
        log("bt scan failed:", exc)
    finally:
        with BT_LOCK:
            STATE.bt_scanning = False


def _bt_scan_start():
    with BT_LOCK:
        if STATE.bt_scanning:
            return
        STATE.bt_scanning = True
        STATE.bt_error = None
    threading.Thread(target=_bt_scan_thread, daemon=True, name="bt-scan").start()


def _bt_start_stack():
    with BT_LOCK:
        STATE.bt_busy = "starting"
        STATE.bt_error = None
    try:
        _bt_root("start")
        ok = False
        for _ in range(12):
            _, out = _bt_cmd(["list"], timeout=5)
            if "Controller " in out:
                ok = True
                break
            time.sleep(0.5)
        if not ok:
            with BT_LOCK:
                STATE.bt_error = "Bluetooth adapter did not start."
            return
        _bt_cmd(["power", "on"], timeout=8)
        _bt_adapter_refresh()
        _bt_refresh_devices(force_info=False)
        mac = STATE.bt_last_mac
        if mac:
            info = _bt_info(mac, timeout=5)
            if info and info.get("paired"):
                _bt_connect(mac, manual=False)
            else:
                with BT_LOCK:
                    STATE.bt_last_mac = ""
                _bt_save_settings()
                _bt_set_route(False)
        else:
            _bt_set_route(False)
    finally:
        with BT_LOCK:
            if STATE.bt_busy == "starting":
                STATE.bt_busy = None


def _bt_stop_stack():
    with BT_LOCK:
        STATE.bt_busy = "stopping"
        STATE.bt_error = None
        mac = STATE.bt_connected_mac
    try:
        _bt_scan_stop()
        if mac:
            _bt_cmd(["disconnect", mac], timeout=8)
        with BT_LOCK:
            STATE.bt_connected_mac = None
            STATE.bt_battery = None
            STATE.bt_route = "tv"
            STATE.bt_devices = []
        _bt_set_route(False)
        _bt_root("stop")
        with BT_LOCK:
            STATE.bt_adapter = {"present": False, "powered": False,
                                "name": "", "address": ""}
    finally:
        with BT_LOCK:
            if STATE.bt_busy == "stopping":
                STATE.bt_busy = None


def _bt_pair(mac):
    mac = mac.upper()
    if not STATE.bt_enabled:
        with BT_LOCK:
            STATE.bt_error = "Turn on Bluetooth audio first."
        return
    if _bt_info(mac, timeout=5) is None:
        with BT_LOCK:
            STATE.bt_error = "Headphones not found. Scan again and keep them near the TV."
        return
    with BT_LOCK:
        STATE.bt_busy = "pairing"
        STATE.bt_error = None
    try:
        _bt_scan_stop()
        _, out = _bt_cmd(["--agent", "NoInputNoOutput", "--timeout", "20",
                          "pair", mac], timeout=25)
        low = out.lower()
        if ("pairing successful" not in low and "alreadyexists" not in low
                and "already paired" not in low):
            msg = "Pairing failed. Put the headphones in pairing mode and try again."
            if "authenticationfailed" in low or "authentication failed" in low:
                msg = "Pairing failed: the headphones rejected the connection."
            elif "not available" in low:
                msg = "Headphones not found. Scan again and keep them near the TV."
            with BT_LOCK:
                STATE.bt_error = msg
            log("bt pair failed:", out.strip().replace(chr(10), " ")[:200])
            return
        _bt_cmd(["trust", mac], timeout=8)
        _bt_refresh_devices(force_info=True)
        _bt_connect(mac, manual=True)
    finally:
        with BT_LOCK:
            if STATE.bt_busy == "pairing":
                STATE.bt_busy = None


def _bt_connect(mac, manual=True):
    mac = mac.upper()
    if not STATE.bt_enabled:
        with BT_LOCK:
            STATE.bt_error = "Turn on Bluetooth audio first."
        return False
    with BT_LOCK:
        STATE.bt_busy = "connecting"
        STATE.bt_error = None
        old = STATE.bt_connected_mac
    ok = False
    try:
        if old and old != mac:
            _bt_cmd(["disconnect", old], timeout=8)
        _bt_cmd(["power", "on"], timeout=8)
        _, out = _bt_cmd(["connect", mac], timeout=25)
        info = _bt_info(mac, timeout=6)
        if (info and info.get("connected")) or "already connected" in out.lower():
            ok = True
        else:
            with BT_LOCK:
                STATE.bt_error = ("Could not connect. Turn the headphones on and "
                                  "keep them near the TV.")
            log("bt connect failed:", out.strip().replace(chr(10), " ")[:200])
        if ok:
            if info and not info.get("trusted"):
                _bt_cmd(["trust", mac], timeout=6)
            with BT_LOCK:
                STATE.bt_connected_mac = mac
                STATE.bt_battery = info.get("battery") if info else None
                STATE.bt_last_mac = mac
            _bt_save_settings()
            for _ in range(8):
                if _bt_pcm_ready(mac):
                    break
                time.sleep(0.5)
            _bt_set_route(True)
            _bt_refresh_devices(force_info=True)
            log("bt connected %s -> audio route %s" % (mac, STATE.bt_audio_device))
    finally:
        with BT_LOCK:
            if STATE.bt_busy == "connecting":
                STATE.bt_busy = None
    return ok


def _bt_disconnect(mac):
    with BT_LOCK:
        mac = (mac or STATE.bt_connected_mac or "").upper()
    if not mac:
        return
    with BT_LOCK:
        STATE.bt_busy = "disconnecting"
        STATE.bt_error = None
    try:
        _bt_cmd(["disconnect", mac], timeout=10)
        with BT_LOCK:
            if STATE.bt_connected_mac == mac:
                STATE.bt_connected_mac = None
                STATE.bt_battery = None
            STATE.bt_last_mac = ""  # explicit disconnect: stay on TV
        _bt_save_settings()
        _bt_set_route(False)
        _bt_refresh_devices(force_info=True)
    finally:
        with BT_LOCK:
            STATE.bt_busy = None


def _bt_forget(mac):
    mac = mac.upper()
    with BT_LOCK:
        STATE.bt_busy = "removing"
        STATE.bt_error = None
        was_connected = STATE.bt_connected_mac == mac
    try:
        if was_connected:
            _bt_cmd(["disconnect", mac], timeout=8)
        _bt_cmd(["remove", mac], timeout=8)
        with BT_LOCK:
            if STATE.bt_connected_mac == mac:
                STATE.bt_connected_mac = None
                STATE.bt_battery = None
            if STATE.bt_last_mac == mac:
                STATE.bt_last_mac = ""
        BT_INFO_CACHE.pop(mac, None)
        _bt_save_settings()
        if was_connected:
            _bt_set_route(False)
        _bt_refresh_devices(force_info=True)
    finally:
        with BT_LOCK:
            STATE.bt_busy = None


def _bt_handle_job(job):
    name = job[0]
    if name == "init":
        if STATE.bt_enabled:
            _bt_start_stack()
        else:
            _bt_stop_stack()
    elif name == "enable":
        on = bool(job[1])
        if on:
            _bt_start_stack()
        else:
            _bt_stop_stack()
    elif name == "scan":
        if bool(job[1]) and STATE.bt_enabled:
            _bt_scan_start()
        else:
            _bt_scan_stop()
    elif name == "pair":
        _bt_pair(job[1])
    elif name == "connect":
        _bt_connect(job[1], manual=True)
    elif name == "disconnect":
        _bt_disconnect(job[1])
    elif name == "reconnect":
        _bt_disconnect(job[1])
        _bt_connect(job[1], manual=True)
    elif name == "forget":
        _bt_forget(job[1])
    elif name == "autoconnect":
        if (STATE.bt_enabled and STATE.bt_last_mac
                and not STATE.bt_connected_mac and not STATE.bt_busy):
            _bt_connect(STATE.bt_last_mac, manual=False)
    elif name == "power_on":
        _bt_cmd(["power", "on"], timeout=8)


def _bt_worker_loop():
    while True:
        job = BT_JOBS.get()
        try:
            _bt_handle_job(job)
        except Exception as exc:
            log("bt job failed:", job, exc)
            with BT_LOCK:
                STATE.bt_busy = None
                STATE.bt_error = "Bluetooth action failed."
        finally:
            BT_JOBS.task_done()


def _bt_watch_loop():
    """Low-rate reconcile: disconnect detection, battery, auto-reconnect,
    adapter power and mpv audio-device (mpv restart resets it to HDMI)."""
    last_battery = 0.0
    last_adapter = 0.0
    last_route = 0.0
    last_auto = 0.0
    while True:
        time.sleep(1.5)
        try:
            if not STATE.bt_enabled:
                continue
            with BT_LOCK:
                busy = STATE.bt_busy
                mac = STATE.bt_connected_mac
                last_mac = STATE.bt_last_mac
            if busy:
                continue
            now = time.time()
            if mac:
                info = _bt_info(mac, timeout=4)
                if info is None or not info.get("connected"):
                    with BT_LOCK:
                        if STATE.bt_connected_mac == mac:
                            STATE.bt_connected_mac = None
                            STATE.bt_battery = None
                    log("bt disconnected: %s -> audio back to TV" % mac)
                    _bt_set_route(False)
                    _bt_refresh_devices(force_info=False)
                else:
                    if now - last_battery >= 10.0:
                        last_battery = now
                        with BT_LOCK:
                            STATE.bt_battery = info.get("battery")
                    if now - last_route >= 4.0:
                        last_route = now
                        if _mpv_get("audio-device") != _bt_audio_device_for(mac):
                            _bt_set_route(True)
            else:
                if now - last_adapter >= 6.0:
                    last_adapter = now
                    ad = _bt_adapter_refresh()
                    if ad.get("present") and not ad.get("powered"):
                        _bt_enqueue("power_on")
                if last_mac and now - last_auto >= 12.0:
                    last_auto = now
                    info = _bt_info(last_mac, timeout=4)
                    if info and info.get("paired"):
                        _bt_enqueue("autoconnect")
                if now - last_route >= 6.0:
                    last_route = now
                    if _mpv_get("audio-device") != BT_TV_DEVICE:
                        _bt_set_route(False)
        except Exception as exc:
            log("bt watch error:", exc)


def forward_media_key(key):
    n = (STATE.ws_clients.count() if STATE else 0)
    log("TV-side remote key:", key, "-> %d phone(s)" % n
        if n else "(no phone connected)")
    if n:
        _ws_broadcast({"type": "media_key", "key": key})


def remote_keys_loop():
    offset = 0
    while True:
        time.sleep(0.3)
        try:
            size = os.path.getsize(REMOTE_KEYS_PATH)
        except OSError:
            continue
        if size < offset:
            offset = 0
        if size > offset:
            try:
                with open(REMOTE_KEYS_PATH, "r", encoding="utf-8") as fh:
                    fh.seek(offset)
                    data = fh.read()
                    offset = fh.tell()
            except OSError:
                continue
            for line in data.splitlines():
                key = line.strip()
                if key:
                    forward_media_key(key)


def code_rotation_loop():
    while True:
        time.sleep(CODE_ROTATION_SECONDS)
        try:
            STATE.rotate_code()
        except Exception as exc:
            log("code rotation failed:", exc)


# ---------------------------------------------------------------- HTTP + WS

def ws_frame(payload, opcode=1):
    header = bytearray([0x80 | opcode])
    n = len(payload)
    if n < 126:
        header.append(n)
    elif n < 65536:
        header.append(126)
        header += struct.pack(">H", n)
    else:
        header.append(127)
        header += struct.pack(">Q", n)
    return bytes(header) + payload


def read_ws_frame(rfile):
    head = rfile.read(2)
    if len(head) < 2:
        return None, None
    fin = head[0] & 0x80
    opcode = head[0] & 0x0F
    masked = head[1] & 0x80
    length = head[1] & 0x7F
    if length == 126:
        length = struct.unpack(">H", rfile.read(2))[0]
    elif length == 127:
        length = struct.unpack(">Q", rfile.read(8))[0]
    if length > 65536:
        # T-31: oversized WS frames are rejected by closing; never buffer them.
        return None, None
    mask = rfile.read(4) if masked else b""
    payload = bytearray()
    while len(payload) < length:
        chunk = rfile.read(min(65536, length - len(payload)))
        if not chunk:
            break
        payload += chunk
    if masked and mask:
        for i in range(len(payload)):
            payload[i] ^= mask[i % 4]
    return (opcode, bytes(payload), bool(fin))


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        log(fmt % args)

    def _json(self, status, payload):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        parsed = urllib.parse.urlsplit(self.path)
        if parsed.path in ("/iptv", "/iptv/status", "/iptv/catalogue",
                           "/iptv/channel", "/media", "/cec", "/scale"):
            self._live_tv_get(parsed)
            return
        if self.path == "/control":
            self.serve_ws()
        elif parsed.path == "/state":
            self._json(200, _build_state_snapshot())
        elif self.path == "/health":
            self._json(200, {
                "ok": True, "service": "castpanel-receiverd",
                "name": STATE.name, "paired": STATE.paired,
                "state": "casting" if STATE.casting else "idle",
                "rtspPort": STATE.rtp_port, "audioFrames": STATE.audio_frames,
                "videoFrames": STATE.video_frames, "videoActive": STATE.video_active,
                "linkActive": STATE.link_active, "linkTitle": STATE.link_title,
                "linkKind": STATE.link_kind,
                "liveChannelId": STATE.live_channel_id,
                "liveCodecWarning": STATE.live_codec_warning,
                "media": STATE.session_media, "screen": STATE.screen,
                "phase": STATE.phase,
                "mpvPid": STATE.mpv_pid, "rtp": STATE.rtp_stats,
                "ambientEnabled": STATE.ambient_enabled,
                "ambientPhotos": len(_ambient_photos()),
                "bluetooth": _bt_health_summary(),
                "piTempC": _pi_temp_c(),
                "piStats": _pi_stats(),
            })
        elif self.path == "/led":
            try:
                import led
                self._json(200, led.status())
            except Exception as e:
                self._json(500, {"error": str(e)})
        elif self.path == "/ambient":
            self._json(200, _ambient_status())
        elif parsed.path == "/ambient/photos":
            album = urllib.parse.parse_qs(parsed.query).get("album", [""])[0]
            self._json(200, _ambient_album_photos(album))
        elif parsed.path == "/ambient/photo.jpg":
            query = urllib.parse.parse_qs(parsed.query)
            data = _ambient_photo_thumbnail(
                query.get("album", [""])[0], query.get("id", [""])[0])
            if data:
                self.send_response(200)
                self.send_header("Content-Type", "image/jpeg")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            else:
                self._json(404, {"error": "photo_not_found"})
        elif parsed.path == "/ambient/photo-full.jpg":
            query = urllib.parse.parse_qs(parsed.query)
            data = _ambient_photo_bytes(query.get("album", [""])[0],
                                        query.get("id", [""])[0])
            if data and len(data) <= 25 * 1024 * 1024:
                self.send_response(200)
                self.send_header("Content-Type", "image/jpeg")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            else:
                self._json(404, {"error": "photo_not_found"})
        elif self.path == "/bluetooth":
            try:
                _bt_refresh_devices(force_info=False)
            except Exception:
                pass
            self._json(200, _bt_status())
        elif self.path == "/screen.jpg":
            data = _screen_preview_jpeg()
            if not data:
                self._json(503, {"error": "preview_unavailable"})
            else:
                self.send_response(200)
                self.send_header("Content-Type", "image/jpeg")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
        elif self.path == "/":
            body = ("<h1>%s</h1><p>CastPanel receiverd running.</p>" % STATE.name).encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        else:
            self._json(404, {"error": "not_found"})

    def do_POST(self):
        parsed = urllib.parse.urlsplit(self.path)
        if parsed.path in ("/iptv", "/media", "/cec", "/scale"):
            self._live_tv_post(parsed)
            return
        if self.path == "/led":
            try:
                import json as _j
                length = int(self.headers.get("Content-Length") or 0)
                data = _j.loads(self.rfile.read(length) or b"{}")
            except Exception:
                self._json(400, {"error": "bad_request"})
                return
            try:
                import led
                self._json(200, led.post_action(data))
            except Exception as e:
                self._json(400, {"error": str(e)})
            return
        if parsed.path == "/ambient/photo/delete":
            try:
                length = int(self.headers.get("Content-Length") or 0)
                data = json.loads(self.rfile.read(length) or b"{}")
            except (ValueError, TypeError):
                self._json(400, {"ok": False, "error": "bad_request"})
                return
            link = str(data.get("link") or data.get("album") or "")
            ids = data.get("ids")
            if ids is None and data.get("id") is not None:
                ids = [data.get("id")]
            if not link or not isinstance(ids, list) or not ids:
                self._json(400, {"ok": False, "error": "bad_request",
                                 "deleted": 0, "failed": ids or []})
                return
            res = _ambient_delete_photos(link, ids)
            if res.get("error") == "unknown_album":
                self._json(404, res)
            elif not res.get("ok"):
                self._json(400, res)
            else:
                self._json(200, res)
            return
        if parsed.path == "/ambient":
            self._ambient_post()
            return
        if parsed.path == "/remote":
            try:
                length = int(self.headers.get("Content-Length") or 0)
                data = json.loads(self.rfile.read(length) or b"{}")
            except (ValueError, TypeError):
                self._json(400, {"ok": False, "error": "bad_request"})
                return
            action = str(data.get("action") or data.get("command") or "")
            ack = _execute_remote_command(action, data)
            self._json(200 if ack.get("ok") else 400, ack)
            return
        if self.path == "/bluetooth":
            self._bluetooth_post()
            return
        if self.path != "/pair":
            self._json(404, {"error": "not_found"})
            return
        try:
            length = int(self.headers.get("Content-Length") or 0)
            data = json.loads(self.rfile.read(length) or b"{}")
            code = str(data.get("code", "")).strip()
        except (ValueError, TypeError):
            self._json(400, {"error": "bad_request"})
            return
        status, payload = STATE.check_code(code)
        self._json(status, payload)

    def _ambient_post(self):
        try:
            length = int(self.headers.get("Content-Length") or 0)
            data = json.loads(self.rfile.read(length) or b"{}")
        except (ValueError, TypeError):
            self._json(400, {"error": "bad_request"})
            return
        action = data.get("action")
        if action == "set_links":
            links = []
            names = {}
            for x in data.get("links") or []:
                # Items are {url, name} objects (owner-named albums);
                # plain strings still accepted for older clients.
                if isinstance(x, dict):
                    u = str(x.get("url") or "").strip()
                    nm = str(x.get("name") or "").strip()[:60]
                elif isinstance(x, str):
                    u, nm = x.strip(), ""
                else:
                    continue
                if u.startswith("http") and u not in links:
                    links.append(u)
                    if nm:
                        names[u] = nm
            STATE.ambient_links = links[:10]
            STATE.ambient_names = {u: names[u] for u in STATE.ambient_links
                                   if u in names}
            STATE.ambient_active = [u for u in STATE.ambient_active
                                    if u in STATE.ambient_links]
            for old in [u for u in STATE.ambient_albums if u not in links]:
                for it in STATE.ambient_albums[old].get("items", []):
                    try:
                        os.unlink(os.path.join(AMBIENT_DIR, it.get("file") or ""))
                    except OSError:
                        pass
                del STATE.ambient_albums[old]
            _ambient_save_state()
            _ambient_kick("links changed")
        elif action == "set_name":
            url = str(data.get("url") or "")
            if url in STATE.ambient_links:
                nm = str(data.get("name") or "").strip()[:60]
                if nm:
                    STATE.ambient_names[url] = nm
                elif url in STATE.ambient_names:
                    del STATE.ambient_names[url]
                _ambient_save_state()
        elif action == "set_active":
            urls = data.get("urls")
            if urls is None:
                url = data.get("url")
                urls = [url] if url else []
            if not isinstance(urls, list) or any(
                    u not in STATE.ambient_links for u in urls):
                self._json(400, {"error": "unknown_album"})
                return
            STATE.ambient_active = list(urls)
            if urls:
                STATE.ambient_enabled = True  # picking albums plays them
            _ambient_save_state()
            if (not STATE.casting and not STATE.link_active
                    and STATE.screen in ("idle", "ambient", "boot")):
                to_idle("ambient album selected")
        elif action == "set_smart_rotate":
            STATE.ambient_smart_rotate = bool(data.get("enabled"))
            _ambient_save_state()
            if STATE.ambient_smart_rotate:
                _ambient_backdrop_pass_async()
        elif action == "rotate_photo":
            result = _ambient_rotate_photo(
                str(data.get("album") or ""), str(data.get("id") or ""),
                int(data.get("degrees") or 90))
            if not result.get("ok"):
                self._json(404 if result.get("error") == "photo_not_found" else 500,
                           result)
                return
        elif action == "delete_photo":
            result = _ambient_delete_photo(
                str(data.get("album") or ""), str(data.get("id") or ""))
            if not result.get("ok"):
                self._json(404 if result.get("error") == "photo_not_found" else 500,
                           result)
                return
        elif action == "delete_photos":
            ids = data.get("ids")
            if ids is None and data.get("id") is not None:
                ids = [data.get("id")]
            result = _ambient_delete_photos(
                str(data.get("link") or data.get("album") or ""), ids or [])
            if not result.get("ok"):
                self._json(404 if result.get("error") == "unknown_album" else 400,
                           result)
                return
        elif action == "show_photo":
            try:
                duration = int(data.get("durationSeconds") or 30)
            except (TypeError, ValueError):
                duration = 30
            ok, error = _ambient_show_photo(
                str(data.get("album") or ""), str(data.get("id") or ""),
                duration)
            if not ok:
                status = 409 if error == "tv_busy" else 404 if error == "photo_not_found" else 500
                self._json(status, {"error": error})
                return
        elif action == "set_enabled":
            STATE.ambient_enabled = bool(data.get("enabled"))
            _ambient_save_state()
            # Never interrupt live playback. The flag is the desired state;
            # to_idle checks it under MPV_TRANSITION_LOCK when playback ends.
            if not STATE.casting and not STATE.link_active:
                if STATE.ambient_enabled:
                    if not (STATE.screen == "ambient"
                            and STATE.phase == PHASE_AMBIENT_ACTIVE):
                        if STATE.screen in ("idle", "ambient", "boot"):
                            to_idle("ambient enabled")
                elif (STATE.screen == "ambient"
                      or STATE.phase in (PHASE_AMBIENT_STARTING,
                                         PHASE_AMBIENT_ACTIVE,
                                         PHASE_RECOVERING)):
                    # Always serialize OFF with an in-flight ON transition.
                    to_idle("ambient disabled")
        elif action == "refresh":
            _ambient_kick("manual")
        elif action == "resync_album":
            url = str(data.get("url") or "")
            if url not in STATE.ambient_links:
                self._json(400, {"error": "unknown_album"})
                return
            _ambient_kick("resync %s" % url[:40])
        elif action in ("next", "prev"):
            # Manual slideshow skip from the phone (ambient screen only).
            if (STATE.screen == "ambient" and not STATE.casting
                    and not STATE.link_active):
                _mpv_cmd("playlist-next" if action == "next" else "playlist-prev")
        else:
            self._json(400, {"error": "unknown_action", "action": action})
            return
        self._json(200, _ambient_status())

    def _bluetooth_post(self):
        try:
            length = int(self.headers.get("Content-Length") or 0)
            data = json.loads(self.rfile.read(length) or b"{}")
        except (ValueError, TypeError):
            self._json(400, {"error": "bad_request"})
            return
        action = str(data.get("action") or "")
        if action not in ("refresh",):
            log("bt action: %s %s" % (action, str(data.get("address") or "").upper()))
        if action == "set_enabled":
            on = bool(data.get("enabled"))
            with BT_LOCK:
                STATE.bt_enabled = on
                STATE.bt_error = None
                if not on:
                    STATE.bt_scanning = False
            _bt_save_settings()
            _bt_enqueue("enable", on)
        elif action == "scan":
            on = bool(data.get("enabled", True))
            if on and not STATE.bt_enabled:
                self._json(409, {"error": "bluetooth_off"})
                return
            _bt_enqueue("scan", on)
        elif action == "pair":
            mac = str(data.get("address") or "").upper()
            if not mac:
                self._json(400, {"error": "missing_address"})
                return
            _bt_enqueue("pair", mac)
        elif action == "connect":
            mac = str(data.get("address") or "").upper()
            if not mac:
                self._json(400, {"error": "missing_address"})
                return
            _bt_enqueue("connect", mac)
        elif action == "disconnect":
            mac = str(data.get("address") or "").upper()
            _bt_enqueue("disconnect", mac)
        elif action == "reconnect":
            mac = str(data.get("address") or "").upper()
            if not mac:
                self._json(400, {"error": "missing_address"})
                return
            _bt_enqueue("reconnect", mac)
        elif action == "forget":
            mac = str(data.get("address") or "").upper()
            if not mac:
                self._json(400, {"error": "missing_address"})
                return
            _bt_enqueue("forget", mac)
        elif action == "refresh":
            _bt_refresh_devices(force_info=False)
        else:
            self._json(400, {"error": "unknown_action", "action": action})
            return
        self._json(200, _bt_status())

    # ---- Live TV / media / CEC REST (Phases 1-7)

    def _live_tv_get(self, parsed):
        route = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)

        def one(name, default=""):
            v = qs.get(name)
            return v[0] if v else default

        def many(name):
            out = []
            for v in qs.get(name, []) + qs.get(name + "[]", []):
                out += [x.strip() for x in v.split(",") if x.strip()]
            return out

        if route in ("/iptv", "/iptv/status"):
            payload = IPTV.meta()
            payload["now"] = _now_playing_summary()
            self._json(200, payload)
        elif route == "/iptv/catalogue":
            try:
                res = IPTV.search(
                    countries=many("country"), categories=many("category"),
                    languages=many("language"), q=one("q"),
                    source=one("source"),
                    my=one("my").lower() in ("1", "true", "yes"),
                    limit=int(one("limit", "50") or 50),
                    offset=int(one("offset", "0") or 0))
            except Exception as exc:
                self._json(500, {"error": "query_failed", "detail": str(exc)[:200]})
                return
            res["refreshing"] = IPTV.status().get("refreshing", False)
            res["lastError"] = IPTV.status().get("lastError")
            self._json(200, res)
        elif route == "/iptv/channel":
            ch = IPTV.channel(one("id"))
            if not ch:
                self._json(404, {"error": "not_found"})
            else:
                self._json(200, ch)
        elif route == "/media":
            res = _media_list(one("dir", ""))
            if res is None:
                self._json(404, {"error": "bad_dir"})
            else:
                res["now"] = _now_playing_summary()
                self._json(200, res)
        elif route == "/cec":
            self._json(200, _cec_status())
        elif route == "/scale":
            self._json(200, _scale_state(one("id")))

    def _live_tv_post(self, parsed):
        try:
            length = int(self.headers.get("Content-Length") or 0)
            data = json.loads(self.rfile.read(length) or b"{}")
            if not isinstance(data, dict):
                data = {}
        except (ValueError, TypeError):
            self._json(400, {"error": "bad_request"})
            return
        if parsed.path == "/iptv":
            self._iptv_post(data)
        elif parsed.path == "/media":
            self._media_post(data)
        elif parsed.path == "/scale":
            res = _scale_post(data)
            self._json(200 if res.get("ok") else 400, res)
        else:
            action = str(data.get("action") or "").strip()
            res = _cec_action(action)
            self._json(200 if res.get("ok", True) else 400, res)

    def _iptv_post(self, data):
        action = str(data.get("action") or "").strip()
        if action == "refresh":
            threading.Thread(target=IPTV.refresh, kwargs={"force": True},
                             daemon=True, name="iptv-manual").start()
            payload = IPTV.meta()
            payload["now"] = _now_playing_summary()
            self._json(200, payload)
        elif action in ("my_add", "my_remove"):
            cid = str(data.get("id") or "").strip()
            res = (IPTV.my_add(cid) if action == "my_add"
                   else IPTV.my_remove(cid))
            self._json(200 if res.get("ok") else 400, res)
        elif action == "play":
            cid = str(data.get("id") or "").strip()
            url = str(data.get("url") or "").strip()
            title = str(data.get("title") or "").strip()
            if not cid and not url:
                self._json(400, {"error": "missing_id"})
                return
            if url and not url.startswith(("http://", "https://")):
                self._json(400, {"error": "bad_url"})
                return
            if cid and not url and not IPTV.channel(cid):
                self._json(404, {"error": "unknown_channel"})
                return
            si = data.get("streamIndex", 0)
            res = live_play(cid, url, title, stream_index=si)
            self._json(200 if res.get("ok") else 400, res)
        elif action == "stop":
            stop_link_player()
            self._json(200, {"ok": True, "state": "idle"})
        elif action in ("source_next", "next_source"):
            res = _switch_live_source(1)
            self._json(200 if res.get("ok") else 400, res)
        elif action in ("source_prev", "prev_source"):
            res = _switch_live_source(-1)
            self._json(200 if res.get("ok") else 400, res)
        elif action in ("source_select", "select_source", "set_source"):
            idx = data.get("index", data.get("sourceIndex", data.get("streamIndex", 0)))
            res = _select_live_source(idx)
            self._json(200 if res.get("ok") else 400, res)
        elif action in ("set_auto", "auto", "source_auto"):
            raw = data.get("enabled", data.get("auto", True))
            if isinstance(raw, str):
                want = raw.strip().lower() in ("1", "true", "yes", "on")
            else:
                want = bool(raw)
            res = _set_live_auto(want)
            self._json(200, res)
        elif action == "add_m3u":
            url = str(data.get("url") or "").strip()
            name = str(data.get("name") or "").strip()
            res = IPTV.add_m3u(url, name)
            self._json(200 if res.get("ok") else 400, res)
        elif action == "remove_source":
            res = IPTV.remove_source(str(data.get("source") or "").strip())
            self._json(200 if res.get("ok") else 400, res)
        elif action == "web_play":
            url = str(data.get("url") or "").strip()
            if not url.startswith(("http://", "https://")):
                self._json(400, {"error": "bad_url"})
                return
            threading.Thread(target=_web_start_job, args=(url, None),
                             daemon=True, name="web-start").start()
            self._json(200, {"ok": True, "starting": True})
        elif action == "web_stop":
            stop_link_player()
            self._json(200, {"ok": True})
        else:
            self._json(400, {"error": "unknown_action", "action": action})

    def _media_post(self, data):
        action = str(data.get("action") or "").strip()
        if action == "play":
            res = media_play(str(data.get("path") or ""))
            self._json(200 if res.get("ok") else 404, res)
        elif action == "stop":
            if STATE.link_active and STATE.link_kind == "movie":
                stop_link_player()
            self._json(200, {"ok": True, "state": "idle"})
        elif action == "refresh":
            res = _media_list(str(data.get("dir") or ""))
            self._json(200 if res is not None else 404,
                       res if res is not None else {"error": "bad_dir"})
        elif action == "delete":
            rel = str(data.get("path") or "").strip()
            full = _media_resolve(rel)
            if full is None:
                # allow empty dir deletion
                root = os.path.realpath(_media_root())
                target = os.path.realpath(os.path.join(root, rel.strip().strip("/")))
                if (target != root and target.startswith(root + os.sep)
                        and os.path.isdir(target) and not os.listdir(target)):
                    try:
                        os.rmdir(target)
                        self._json(200, {"ok": True})
                        return
                    except OSError as e:
                        self._json(400, {"ok": False, "error": str(e)})
                        return
                self._json(404, {"ok": False, "error": "not_found"})
                return
            try:
                if os.path.isdir(full) and not os.path.islink(full):
                    if os.listdir(full):
                        self._json(400, {"ok": False, "error": "dir_not_empty"})
                        return
                    os.rmdir(full)
                else:
                    os.remove(full)
                self._json(200, {"ok": True})
            except OSError as e:
                self._json(400, {"ok": False, "error": str(e)})
        elif action == "rename":
            old_rel = str(data.get("path") or "").strip()
            new_name = str(data.get("newName") or "").strip()
            root = os.path.realpath(_media_root())
            old_full = os.path.realpath(os.path.join(root, old_rel.strip().strip("/")))
            if not (old_full != root and old_full.startswith(root + os.sep)):
                self._json(400, {"ok": False, "error": "bad_path"})
                return
            if not os.path.exists(old_full):
                self._json(404, {"ok": False, "error": "not_found"})
                return
            if not new_name or "/" in new_name or "\\" in new_name:
                self._json(400, {"ok": False, "error": "bad_name"})
                return
            new_full = os.path.join(os.path.dirname(old_full), new_name)
            new_full = os.path.realpath(new_full)
            if not (new_full != root and new_full.startswith(root + os.sep)):
                self._json(400, {"ok": False, "error": "bad_name"})
                return
            if os.path.exists(new_full):
                self._json(400, {"ok": False, "error": "exists"})
                return
            try:
                os.rename(old_full, new_full)
                self._json(200, {"ok": True, "path": os.path.relpath(new_full, root).replace(os.sep, "/")})
            except OSError as e:
                self._json(400, {"ok": False, "error": str(e)})
        elif action == "mkdir":
            rel = str(data.get("path") or "").strip()
            root = os.path.realpath(_media_root())
            target = os.path.realpath(os.path.join(root, rel.strip().strip("/")))
            if not (target != root and target.startswith(root + os.sep)):
                self._json(400, {"ok": False, "error": "bad_path"})
                return
            try:
                os.makedirs(target, exist_ok=True)
                self._json(200, {"ok": True})
            except OSError as e:
                self._json(400, {"ok": False, "error": str(e)})
        elif action == "set_root":
            path = str(data.get("path") or "").strip()
            if not path or not os.path.isabs(path):
                self._json(400, {"ok": False, "error": "bad_path"})
                return
            if not os.path.isdir(path):
                self._json(400, {"ok": False, "error": "not_a_dir"})
                return
            try:
                with open(_media_root_file(), "w") as f:
                    f.write(path)
            except OSError as e:
                self._json(500, {"ok": False, "error": str(e)})
                return
            self._json(200, {"ok": True, "root": path})
        else:
            self._json(400, {"error": "unknown_action", "action": action})

    def serve_ws(self):
        self.close_connection = True
        key = self.headers.get("Sec-WebSocket-Key")
        if not key:
            self._json(400, {"error": "bad_upgrade"})
            return
        accept = base64.b64encode(
            hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()
        ).decode()
        self.send_response(101, "Switching Protocols")
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", accept)
        self.end_headers()
        self.wfile.flush()
        self._send_lock = threading.Lock()
        log("ws client connected from", self.client_address)

        rfile = self.rfile
        # First frame must be hello with the token (10 s to authenticate);
        # after that the message loop runs until the client goes away.
        authed = False
        deadline = time.time() + 10
        fragment_buffer = b""
        while True:
            if not authed and time.time() > deadline:
                return
            frame = read_ws_frame(rfile)
            if frame is None or frame[0] is None:
                return
            opcode, payload, fin = frame
            if opcode == 8:
                return
            if opcode == 9:
                self.wfile.write(ws_frame(payload, opcode=10))
                self.wfile.flush()
                continue
            if opcode in (1, 2, 0):
                fragment_buffer += payload
                if not fin:
                    continue
                text = fragment_buffer.decode("utf-8", "replace")
                fragment_buffer = b""
            else:
                continue
            try:
                msg = json.loads(text)
            except ValueError:
                continue
            if not authed:
                if msg.get("type") == "hello" and STATE.check_token(str(msg.get("token", ""))):
                    authed = True
                    self._ws_cid = STATE.ws_clients.add(self._send_json)
                    lease = _WsLease(STATE.ws_clients, self._ws_cid)
                    STATE.ws_sender = self._send_json
                    self._send_json({"type": "welcome", "name": STATE.name,
                                     "state": "casting" if STATE.casting else "idle"})
                    # New phone gets the authoritative snapshot immediately.
                    self._send_json(_build_state_snapshot(_next_revision()))
                    log("ws authenticated (clients=%d)" % STATE.ws_clients.count())
                else:
                    self.wfile.write(ws_frame(struct.pack(">H", 4401) + b"unauthorized", opcode=8))
                    self.wfile.flush()
                    return
                continue
            mtype = msg.get("type")
            if mtype == "ping":
                self._send_json({"type": "pong"})
            elif mtype == "status":
                self._send_json({"type": "status",
                                 "state": "casting" if STATE.casting else "idle",
                                 "name": STATE.name})
                # WH025: one-shot status sync for the Pi-routed bar.
                if STATE.link_active:
                    _send_watch_status()
            elif mtype == "stop":
                end_cast_session("ws stop")
                self._send_json({"type": "stopped", "state": "idle"})
                log("ws stop -> idle card")
            elif mtype == "session.start":
                # Lane AF-2 (PLAN SS6.5): phone resolved the link; Pi only
                # plays the handed-off direct stream URL(s). Ack only after
                # mpv is verified alive (WH015 SS3 honesty).
                media = msg.get("media") or {}
                url = str(media.get("url", "")).strip()
                audio_url = str(media.get("audioUrl", "")).strip() or None
                title = str(msg.get("title", "")).strip()
                if not (url.startswith("http://") or url.startswith("https://")):
                    self._send_json({"type": "session.state", "state": "error",
                                     "error": "bad_url"})
                else:
                    # WH024: rung/resume fields (older phones omit them).
                    try:
                        resume_pos = float(media.get("resumePos") or 0)
                    except (TypeError, ValueError):
                        resume_pos = 0.0
                    try:
                        bitrate_bps = int(media.get("bitrateKbps") or 0) * 1000
                    except (TypeError, ValueError):
                        bitrate_bps = 0
                    vcodec = str(media.get("vcodec", ""))
                    is_live = bool(media.get("isLive"))
                    skip_segments = media.get("skipSegments")
                    rung = str(media.get("rung", ""))
                    reresolve = bool(media.get("reresolve"))
                    # Optional playback headers from the phone (Referer /
                    # User-Agent) for CDNs that need them on the media URL.
                    req_referer = str(media.get("referer") or "").strip()
                    req_user_agent = str(media.get("userAgent") or "").strip()
                    req_headers = media.get("headers")
                    if not isinstance(req_headers, dict):
                        req_headers = {}
                    send = self._send_json
                    gen0 = STATE.session_gen

                    def _start_job():
                        # WH025: the cold start (yt-dlp + mpv first frame)
                        # runs OFF the WS loop — queued behind it, a pause
                        # sent during start landed 94 s late (measured).
                        # Commands now process immediately; a pause issued
                        # mid-start sticks (mpv keeps the property across
                        # loadfile). Ack is gen-guarded: a stop/reresolve
                        # that bumped session_gen supersedes this ack.
                        if STATE.session_gen != gen0:
                            log("link start superseded before it began, dropped")
                            return
                        try:
                            if STATE.casting:
                                end_cast_session("link takeover")
                            play_url, play_audio = url, audio_url
                            play_title, play_vcodec = title, vcodec
                            referrer, page_source = req_referer, ""
                            if not vcodec and not _is_direct_media_url(url):
                                log("page link -> Pi web resolve: %s" % url[:160])
                                try:
                                    wr = iptv.web_resolve(url, timeout=30)
                                except Exception as wexc:
                                    wr = {"ok": False,
                                          "error": "incompatible: %s" % wexc}
                                if STATE.session_gen != gen0:
                                    return
                                if not wr.get("ok"):
                                    send({"type": "session.state",
                                          "state": "error",
                                          "error": wr.get("error")
                                          or "incompatible: no video found on this page"})
                                    log("page link resolve failed: %s"
                                        % (wr.get("error") or "?"))
                                    return
                                play_url = wr.get("url") or ""
                                play_audio = wr.get("audio_url") or None
                                play_title = title or wr.get("title") or url
                                play_vcodec = wr.get("vcodec") or ""
                                referrer = wr.get("referrer") or referrer
                                page_source = url
                            pre = STATE.session_gen
                            ok, err = start_link_player(
                                play_url, play_audio, play_title, play_vcodec,
                                skip_segments, rung=rung,
                                bitrate_bps=bitrate_bps, start_pos=resume_pos,
                                reresolve=reresolve, is_live=is_live,
                                referrer=referrer, user_agent=req_user_agent,
                                extra_headers=req_headers)
                            if ok and page_source:
                                with CAST_LOCK:
                                    if STATE.session_gen == pre + 1:
                                        STATE.link_kind = "web"
                                        STATE.link_source = page_source
                                        STATE.watch_reresolve_attempts = 0
                        except Exception as exc:  # never die silently
                            ok, err = False, "start_exception:%s" % exc
                            pre = STATE.session_gen
                        # start_link_player bumps gen exactly once; any
                        # further advance means we were superseded.
                        if STATE.session_gen != pre + 1:
                            log("link start superseded (gen), ack dropped")
                            return
                        try:
                            if ok:
                                send({"type": "session.state", "state": "playing",
                                      "title": STATE.link_title})
                                log("link session playing: %s" % STATE.link_title)
                                _stats_cmd(True)
                                _send_watch_status()
                            else:
                                send({"type": "session.state", "state": "error",
                                      "error": err})
                                log("link session failed: %s" % err)
                        except Exception:
                            pass

                    threading.Thread(target=_start_job, daemon=True,
                                       name="link-start").start()
                    log("link session start queued (async)")
            elif mtype == "session.stop":
                stop_link_player()
                self._send_json({"type": "session.state", "state": "idle"})
                log("link session stopped")
            elif mtype in ("state.get", "state.subscribe", "get_state"):
                self._send_json(_build_state_snapshot(_next_revision()))
            elif mtype in ("session.command", "remote.command", "remote"):
                action = str(msg.get("action", ""))
                self._send_json(_execute_remote_command(action, msg))
                if action == "stop":
                    # Legacy phones still expect the old session.state shape.
                    self._send_json({"type": "session.state", "state": "idle"})
            elif mtype == "web.play":
                web_url = str(msg.get("url") or "").strip()
                if not web_url.startswith(("http://", "https://")):
                    self._send_json({"type": "session.state", "state": "error",
                                     "error": "bad_url"})
                else:
                    threading.Thread(target=_web_start_job,
                                     args=(web_url, self._send_json),
                                     daemon=True, name="web-start-ws").start()
            elif mtype == "web.stop":
                stop_link_player()
                self._send_json({"type": "session.state", "state": "idle"})
            elif mtype == "iptv.stop":
                stop_link_player()
                self._send_json({"type": "iptv.state", "state": "idle"})
            elif mtype == "cast_state":
                if msg.get("state") == "casting":
                    # WH015 §3: the phone's local flag is NOT proof. Only an
                    # RTSP PLAY may flip STATE.casting; here we just record
                    # the advertised bitrate for the OSD shown after PLAY.
                    STATE.cast_meta["bitrate"] = int(msg.get("bitrate") or 0)
                    log("phone cast_state=casting noted (bitrate only, lane=%s; awaiting RTSP PLAY)" % msg.get("lane"))
                else:
                    end_cast_session("phone cast_state idle")
            elif mtype == "metadata":
                prev_key = (STATE.cast_meta.get("title"), STATE.cast_meta.get("artist"),
                            STATE.cast_meta.get("album"))
                STATE.cast_meta = {
                    "title": msg.get("title", ""), "artist": msg.get("artist", ""),
                    "album": msg.get("album", ""), "app": msg.get("app", ""),
                    "playing": bool(msg.get("playing")),
                    "positionMs": int(msg.get("positionMs") or 0),
                    "durationMs": int(msg.get("durationMs") or 0),
                    "bitrate": int(msg.get("bitrate") or STATE.cast_meta.get("bitrate", 0)),
                }
                STATE.meta_wall = time.time()
                # Multi-phone sync: push a fresh snapshot to every phone
                # when the casting phone's track/pause state changes.
                snap_key = (STATE.cast_meta["title"], STATE.cast_meta["artist"],
                            STATE.cast_meta["album"], STATE.cast_meta["app"],
                            STATE.cast_meta["playing"])
                snap_changed = snap_key != getattr(STATE, "cast_snap_key", None)
                STATE.cast_snap_key = snap_key
                if STATE.casting and snap_changed:
                    _broadcast_snapshot()
                art_b64 = msg.get("artworkB64") or ""
                if art_b64:
                    _apply_art_b64(art_b64)
                # Push when the WANTED card differs from the last
                # pushed one — not only on title change: the
                # session-start metadata often arrives before the
                # card pipeline exists (initial card renders
                # 'Unknown title'), and the re-sent metadata after
                # it must still trigger a push (regression fixed:
                # the art-hash check alone suppressed it forever).
                want_key = (STATE.cast_meta["title"],
                            STATE.cast_meta["artist"],
                            STATE.cast_meta["album"],
                            getattr(STATE, "art_hash", None))
                if (STATE.screen == "audio"
                        and want_key != getattr(STATE, "card_pushed_key", None)):
                    STATE.card_gen += 1
                    STATE.card_want_key = want_key
                    STATE.card_event.set()
                log("metadata: %r / %r (%s, playing=%s)" % (
                    STATE.cast_meta["title"], STATE.cast_meta["artist"],
                    STATE.cast_meta["app"], STATE.cast_meta["playing"]))
                if STATE.casting and STATE.screen == "audio":
                    show_osd_text("%s - %s" % (STATE.cast_meta.get("title") or "CastPanel",
                                               STATE.cast_meta.get("artist") or ""), 5000)
                elif STATE.casting and STATE.screen == "playing":
                    show_osd_text("Casting from %s"
                                  % (STATE.cast_meta.get("app") or "phone"), 5000)
            elif mtype == "artwork":
                # Split metadata/artwork frame (Android encodes artwork off
                # the main thread): update sleeve and re-render the card.
                art_b64 = msg.get("artworkB64") or ""
                changed = _apply_art_b64(art_b64)
                if changed:
                    meta = STATE.cast_meta or {}
                    want_key = (meta.get("title", ""), meta.get("artist", ""),
                                meta.get("album", ""),
                                getattr(STATE, "art_hash", None))
                    if (STATE.screen == "audio"
                            and want_key != getattr(STATE, "card_pushed_key", None)):
                        STATE.card_gen += 1
                        STATE.card_want_key = want_key
                        STATE.card_event.set()
                    log("artwork updated (%d b64 chars)" % len(art_b64))
            elif mtype == "unpair":
                STATE.unpair()
                end_cast_session("unpair")
                self._send_json({"type": "unpaired"})
            elif mtype == "system":
                action = str(msg.get("action", ""))
                if action == "clean_memory":
                    res = _system_clean_memory()
                    self._send_json({"type": "system.result",
                                     "action": "clean_memory",
                                     "ok": res["ok"],
                                     "message": res["message"]})
                elif action == "reboot":
                    self._send_json({"type": "system.result",
                                     "action": "reboot", "ok": True,
                                     "message": "TV is rebooting\u2026"})
                    timer = threading.Timer(0.8, _system_reboot)
                    timer.daemon = True
                    timer.start()
                elif action == "power_off":
                    self._send_json({"type": "system.result",
                                     "action": "power_off", "ok": True,
                                     "message": "TV is shutting down\u2026"})
                    timer = threading.Timer(0.8, _system_poweroff)
                    timer.daemon = True
                    timer.start()
                else:
                    self._send_json({"type": "system.result",
                                     "action": action, "ok": False,
                                     "message": "unknown system action"})
            else:
                self._send_json({"type": "error", "error": "unknown_type"})

    def _send_json(self, payload):
        # WH025: also called from the link watcher thread (status pushes)
        # and the async session-start job — serialize frame writes so
        # concurrent pushes never interleave bytes on the wire.
        lock = getattr(self, "_send_lock", None)
        if lock is None:
            lock = self._send_lock = threading.Lock()
        try:
            with lock:
                self.wfile.write(ws_frame(json.dumps(payload).encode("utf-8"), opcode=1))
                self.wfile.flush()
        except Exception:
            cid = getattr(self, "_ws_cid", None)
            if cid is not None and STATE is not None:
                STATE.ws_clients.remove(cid)
            raise


def _stats_loop():
    """WH022 step 4: Luch-style once-per-second counters in the
    journal (cumulative values also live in /health rtp). Silent
    while idle so the journal stays usable."""
    while True:
        time.sleep(1.0)
        try:
            if STATE is None or not STATE.casting:
                continue
            s = STATE.rtp_stats
            log("[stats] vPkt=%d vLost=%d aLost=%d vDrop=%d vIdr=%d pushMs=%d screen=%s pid=%d"
                % (s.get("vPackets", 0), s.get("vLost", 0), s.get("aLost", 0),
                   s.get("vDroppedAu", 0), s.get("vIdr", 0), s.get("pushMs", 0),
                   STATE.screen, STATE.mpv_pid))
        except Exception:
            pass


# ---------------------------------------------------------------- main

def main():
    global STATE, IPTV, MEDIA_ROOT
    settings = load_json(SETTINGS_PATH, {})
    STATE = ReceiverState(settings)
    IPTV = iptv.Catalogue(log=log)
    MEDIA_ROOT = iptv.media_dir()
    log("iptv catalogue: %s (%d channels); media folder: %s"
        % (IPTV.db_path, IPTV.status().get("channelCount", 0), MEDIA_ROOT))
    STATE.card_gen = 0
    STATE.card_event = threading.Event()

    def _bootstrap_card():
        # Pre-encoded generic card AU for the writer bootstrap
        # burst (audio-session instant start); encodes once at
        # boot on a side thread (~3 s, throttled Pi).
        try:
            # Neutral idle card, NOT the last song's card (field:
            # every cast start flashed a stale song card).
            from PIL import Image
            import io
            im = Image.open(IDLE_PNG_PATH).convert("RGB")
            if im.size != (1920, 1080):
                im = im.resize((1920, 1080))
            buf = io.BytesIO()
            im.save(buf, "JPEG", quality=88)
            STATE.bootstrap_au = _card_h264_segment(
                buf.getvalue(), 10, 21)
        except Exception:
            STATE.bootstrap_au = None
    threading.Thread(target=_bootstrap_card, daemon=True).start()

    def _card_worker():
        # Latest-generation card builder: renders+encodes ONLY
        # the newest metadata; a generation superseded during
        # encode is dropped, never queued (skip storms jump
        # straight to the current track's card).
        while True:
            STATE.card_event.wait()
            STATE.card_event.clear()
            # Debounce: metadata and artwork arrive as separate frames;
            # coalesce them (0.25 s) instead of rendering stale first art.
            time.sleep(0.25)
            gen = STATE.card_gen
            want_key = getattr(STATE, "card_want_key", None)
            if STATE.screen != "audio":
                continue
            try:
                card_path = (render_nowplaying_card()
                             or NOWPLAYING_PNG_PATH)
                if STATE.card_gen != gen:
                    continue  # superseded mid-render: skip encode
                jpg = _card_jpeg_bytes(card_path)
                seg = (_card_h264_segment(jpg, 1, 8) if jpg else None)
            except Exception as exc:
                log("card worker build failed:", exc)
                continue
            if STATE.card_gen != gen:
                continue
            if seg:
                _queue_live("img", seg, 0)
                STATE.card_pushed_key = want_key
                log("nowplaying card frame pushed "
                    "(audio uninterrupted)")
            else:
                log("nowplaying card encode failed; "
                    "keeping previous card")
    threading.Thread(target=_card_worker, daemon=True).start()

    ensure_runtime_dirs()
    ensure_screens()  # boot-only ffmpeg generation (WH021 Task 3)

    mdns = MdnsResponder(STATE)
    mdns.start()

    server = ThreadingHTTPServer(("0.0.0.0", STATE.port), Handler)
    server.daemon_threads = True
    log("HTTP/WS control on 0.0.0.0:%d (name=%r)" % (STATE.port, STATE.name))

    def _shutdown(signum, frame):
        # mpv is NOT killed here: the castpanel-mpv systemd unit owns
        # it and keeps/reruns it independently (WH021 T06).
        log("signal %d, shutting down" % signum)
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, _shutdown)
    signal.signal(signal.SIGINT, _shutdown)

    install_lua_script()
    _ambient_load_state()
    try:
        import led
        led.init()
        log("led controller initialized: driverOK=%s" % led.status().get("driverOK"))
    except Exception as e:
        log("led init failed: %s" % e)
    STATE.ambient_pass_running = False
    threading.Thread(target=code_rotation_loop, daemon=True, name="code-rotation").start()
    threading.Thread(target=remote_keys_loop, daemon=True, name="remote-keys").start()
    threading.Thread(target=mpv_health_loop, daemon=True, name="mpv-health").start()
    threading.Thread(target=_stats_loop, daemon=True, name="stats-1s").start()
    threading.Thread(target=_iptv_auto_loop, daemon=True, name="iptv-refresh").start()
    threading.Thread(target=_bt_worker_loop, daemon=True, name="bt-worker").start()
    threading.Thread(target=_bt_watch_loop, daemon=True, name="bt-watch").start()
    _bt_enqueue("init")
    RtspServer(STATE).start()
    threading.Thread(target=_ambient_osd_loop, daemon=True, name="ambient-osd").start()
    _ambient_backdrop_pass_async()
    if STATE.ambient_links:
        def _ambient_boot():
            time.sleep(5)
            _ambient_refresh("boot")
        threading.Thread(target=_ambient_boot, daemon=True, name="ambient-boot").start()

    try:
        server.serve_forever(poll_interval=0.5)
    finally:
        server.server_close()
    log("receiverd exiting")


if __name__ == "__main__":
    main()
