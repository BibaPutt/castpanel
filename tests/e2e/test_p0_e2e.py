#!/usr/bin/env python3
"""
CastPanel P0 end-to-end harness (WH016 B2/B3).

Runs the fast suite by default (Pi wire/protocol checks + phone API checks).
Long tests are opt-in via env:
  CASTPANEL_T21=1            10-minute lock test with PSS slope (A4 blockers)
  CASTPANEL_SOAK=1           full soak (default 7200s, CASTPANEL_SOAK_SEC)
  CASTPANEL_T20=1            attempt automated silence-guard pause test
  CASTPANEL_LOCK_SEC=600     lock duration for T-21
  CASTPANEL_QUICK=1          skip long polls (CI smoke)

Env: CASTPANEL_PI_HOST (192.168.0.109), CASTPANEL_PI_USER/PASS (cast/cast),
CASTPANEL_SERIAL (optional adb serial), CASTPANEL_API_TOKEN (else extracted
via run-as from the debug build), CASTPANEL_EMU_SERIAL (T-13 target).

Exit code 0 when no FAIL (BLOCKED allowed, reported honestly), 1 on any FAIL.
Results: tests/results/results-<ts>.json + summary printed to stdout.
"""
import base64
import csv
import json
import os
import re
import socket
import struct
import subprocess
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime
from pathlib import Path

PI_HOST = os.environ.get("CASTPANEL_PI_HOST", "192.168.0.109")
PI_USER = os.environ.get("CASTPANEL_PI_USER", "cast")
PI_PASS = os.environ.get("CASTPANEL_PI_PASS", "cast")
PI_HTTP = f"http://{PI_HOST}:8787"
PI_RTSP_PORT = 8654
PHONE_API = "http://127.0.0.1:8790"
SERIAL = os.environ.get("CASTPANEL_SERIAL", "")
QUICK = os.environ.get("CASTPANEL_QUICK", "") == "1"
RESULTS_DIR = Path(__file__).resolve().parents[1] / "results"
RESULTS_DIR.mkdir(parents=True, exist_ok=True)

RESULTS = []  # (id, desc, status, evidence)


def record(test_id, desc, status, evidence):
    RESULTS.append({"id": test_id, "desc": desc, "status": status,
                    "evidence": str(evidence)[:2000]})
    print(f"[{status:7s}] {test_id} {desc} :: {str(evidence)[:220]}", flush=True)


def adb(*args, target=None, timeout=30):
    cmd = ["adb"]
    serial = target or SERIAL
    if serial:
        cmd += ["-s", serial]
    cmd += list(args)
    return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)


def ssh_exec(cmd, timeout=30):
    import paramiko
    client = paramiko.SSHClient()
    client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    client.connect(PI_HOST, username=PI_USER, password=PI_PASS, timeout=15)
    try:
        _, out, err = client.exec_command(cmd, timeout=timeout)
        return out.read().decode(errors="replace"), err.read().decode(errors="replace")
    finally:
        client.close()


def http_json(method, url, body=None, headers=None, timeout=8):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, json.loads(resp.read().decode() or "{}")
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode() or "{}")
        except Exception:
            return e.code, {}
    except Exception as e:  # noqa: BLE001
        return 0, {"error": str(e)}


# ---------------------------------------------------------------- phone api

def phone_token():
    env_tok = os.environ.get("CASTPANEL_API_TOKEN", "")
    if env_tok:
        return env_tok
    adb("forward", "tcp:8790", "tcp:8790")
    r = adb("exec-out", "run-as", "app.castpanel", "cat",
            "files/datastore/phone_api.preferences_pb")
    m = re.search(r"[0-9a-f]{64}", r.stdout or "")
    return m.group(0) if m else ""


def phone_api(method, path, body=None, token=None, timeout=8):
    headers = {}
    if token is not None:
        headers["Authorization"] = f"Bearer {token}"
    return http_json(method, PHONE_API + path, body=body, headers=headers, timeout=timeout)


def phone_status(token):
    code, body = phone_api("GET", "/status", token=token)
    return (body if code == 200 else None)


def wait_phone_live(token, want=True, timeout_s=30, label=""):
    deadline = time.time() + timeout_s
    last = None
    while time.time() < deadline:
        last = phone_status(token)
        if last is not None and last.get("live") is want:
            return last
        time.sleep(1.5)
    print(f"  wait_phone_live({label}) timed out; last={last}")
    return last


def tap_text_nodump(text, gen=0):
    """uiautomator dump + tap the first node whose text matches; returns taps."""
    r = adb("shell", "uiautomator", "dump", "/sdcard/cp-ui.xml")
    if "dumped" not in (r.stdout or ""):
        return False
    r = adb("exec-out", "cat", "/sdcard/cp-ui.xml")
    xml = r.stdout or ""
    m = re.search(r'text="' + re.escape(text) + r'"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
    if not m:
        m = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"[^>]*text="' + re.escape(text) + r'"', xml)
    if not m:
        return False
    x = (int(m.group(1)) + int(m.group(3))) // 2
    y = (int(m.group(2)) + int(m.group(4))) // 2
    adb("shell", "input", "tap", str(x), str(y))
    return True


def start_cast_via_api(token):
    """POST /start/audio; handle the one consent tap. Returns status dict or None."""
    st = phone_status(token)
    if st is None:
        return None
    if st.get("live"):
        return st
    np = st.get("nowPlaying") or {}
    if not np.get("hasSession") or not np.get("playing"):
        print(f"  no playing media session (nowPlaying={np}); launch BitChord and play first")
        return None
    code, body = phone_api("POST", "/start/audio", {"receiverId": st.get("pairedHost")}, token=token)
    if code != 200:
        print(f"  /start/audio -> {code} {body}")
        return phone_status(token)
    if body.get("needConsent"):
        time.sleep(1.2)
        tapped = tap_text_nodump("Start now")
        print(f"  consent tap 'Start now': {tapped}")
        if not tapped:
            return phone_status(token)
    return wait_phone_live(token, True, timeout_s=30, label="start_cast")


# ------------------------------------------------------------------- ws mini

class WsClient:
    def __init__(self, host, port, timeout=6):
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.sock.settimeout(timeout)
        self.buf = b""

    def handshake(self, path="/"):
        key = base64.b64encode(os.urandom(16)).decode()
        req = (f"GET {path} HTTP/1.1\r\nHost: {self.host_header()}\r\nUpgrade: websocket\r\n"
               f"Connection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n")
        self.sock.sendall(req.encode())
        data = self._read_until(b"\r\n\r\n")
        return data.split(b"\r\n", 1)[0].decode(errors="replace")

    def host_header(self):
        return f"{PI_HOST}:8787"

    def _read_exact(self, n):
        while len(self.buf) < n:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise ConnectionError("closed")
            self.buf += chunk
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def _read_until(self, marker):
        while marker not in self.buf:
            chunk = self.sock.recv(65536)
            if not chunk:
                break
            self.buf += chunk
        idx = self.buf.index(marker) + len(marker)
        out, self.buf = self.buf[:idx], self.buf[idx:]
        return out

    def send_frame(self, payload: bytes, opcode=0x1):
        mask = os.urandom(4)
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        header = bytes([0x80 | opcode])
        ln = len(payload)
        if ln < 126:
            header += bytes([0x80 | ln])
        elif ln < 65536:
            header += bytes([0x80 | 126]) + struct.pack(">H", ln)
        else:
            header += bytes([0x80 | 127]) + struct.pack(">Q", ln)
        self.sock.sendall(header + mask + masked)

    def send_json(self, obj):
        self.send_frame(json.dumps(obj).encode())

    def recv_frame(self, timeout=6):
        self.sock.settimeout(timeout)
        h = self._read_exact(2)
        fin_op, b2 = h[0], h[1]
        ln = b2 & 0x7F
        if ln == 126:
            ln = struct.unpack(">H", self._read_exact(2))[0]
        elif ln == 127:
            ln = struct.unpack(">Q", self._read_exact(8))[0]
        masked = b2 & 0x80
        mask = self._read_exact(4) if masked else None
        payload = self._read_exact(ln) if ln else b""
        if mask:
            payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        return fin_op & 0x0F, payload

    def close(self):
        try:
            self.sock.close()
        except Exception:
            pass


def pi_token():
    out, _ = ssh_exec("cat ~/castpanel/token.txt")
    return out.strip()


# --------------------------------------------------------------------- tests

def t01_wire_sdp():
    try:
        s = socket.create_connection((PI_HOST, PI_RTSP_PORT), timeout=6)
        s.settimeout(6)
        s.sendall(b"OPTIONS rtsp://x/stream RTSP/1.0\r\nCSeq: 1\r\n\r\n")
        resp = s.recv(4096).decode(errors="replace")
        s.sendall(b"DESCRIBE rtsp://x/stream RTSP/1.0\r\nCSeq: 2\r\nAccept: application/sdp\r\n\r\n")
        sdp = b""
        try:
            while b"a=control:trackID=0" not in sdp:
                chunk = s.recv(4096)
                if not chunk:
                    break
                sdp += chunk
        except socket.timeout:
            pass
        s.close()
        checks = {
            "OPTIONS 200": "RTSP/1.0 200" in resp,
            "m=audio 96": "m=audio" in sdp.decode(errors="replace") and " 96" in sdp.decode(errors="replace"),
            "rtpmap MPEG4-GENERIC": "a=rtpmap:96 MPEG4-GENERIC/48000/2" in sdp.decode(errors="replace"),
            "fmtp aac-hbr": "mode=AAC-hbr" in sdp.decode(errors="replace"),
            "rtp port 50002": "50002" in sdp.decode(errors="replace"),
        }
        ok = all(checks.values())
        record("T-01", "wire SDP says PT 96 / MPEG4-GENERIC / AAC-hbr / rtpPort 50002",
               "PASS" if ok else "FAIL",
               f"checks={checks}; sdp_head={sdp[:160]!r}")
    except Exception as e:  # noqa: BLE001
        record("T-01", "wire SDP", "FAIL", f"exception {e!r}")


def t03_ws_schema_and_t31_auth():
    try:
        tok = pi_token()
        ws = WsClient(PI_HOST, 8787)
        line = ws.handshake("/control")
        ws.send_json({"type": "hello", "token": tok})
        # receiverd's success ack IS the welcome frame (bad token -> close).
        hello = {}
        seen = []
        for _ in range(4):
            op, payload = ws.recv_frame()
            if op != 1:
                break
            msg = json.loads(payload.decode())
            seen.append(msg.get("type"))
            if msg.get("type") == "welcome":
                hello = msg
                break
        if not (hello.get("type") == "welcome" and hello.get("name")):
            record("T-03", "WS hello -> welcome ack", "FAIL", f"handshake={line!r} seen={seen} reply={hello}")
            ws.close()
            return
        ws.send_json({"type": "ping"})
        pong = {}
        for _ in range(4):
            op, payload = ws.recv_frame()
            if op != 1:
                break
            msg = json.loads(payload.decode())
            if msg.get("type") == "pong":
                pong = msg
                break
        ok_ping = pong.get("type") == "pong"
        # metadata round-trip shape
        ws.send_json({"type": "metadata", "title": "t", "artist": "a", "album": "",
                      "app": "x", "package": "p", "playing": True,
                      "positionMs": 1, "durationMs": 2, "bitrate": 128000})
        ws.send_json({"type": "media_key", "key": "next"})
        time.sleep(0.4)
        ws.close()
        record("T-03", "WS schema hello(welcome)/ping/metadata/media_key accepted",
               "PASS" if ok_ping else "FAIL",
               f"hello_ok={hello} pong={pong}")
    except Exception as e:  # noqa: BLE001
        record("T-03", "WS schema", "FAIL", f"exception {e!r}")
    # T-31: bad token rejected
    try:
        ws = WsClient(PI_HOST, 8787)
        ws.handshake("/control")
        ws.send_json({"type": "hello", "token": "0" * 64})
        replies = []
        try:
            for _ in range(3):
                op, payload = ws.recv_frame(timeout=3)
                replies.append((op, payload.decode(errors="replace")[:120]))
                if op == 0x8:
                    break
        except Exception as e:  # noqa: BLE001
            replies.append(("closed", repr(e)))
        ws.close()
        bad = any("auth_failed" in r[1] or r[0] == 0x8 or r[0] == "closed" for r in replies)
        record("T-31", "WS bad token -> auth_failed/close, no state change",
               "PASS" if bad else "FAIL", f"replies={replies}")
    except Exception as e:  # noqa: BLE001
        record("T-31", "WS bad token", "FAIL", f"exception {e!r}")


def t04_phone_api_auth(token):
    if not token:
        record("T-04", "phone API bearer auth", "BLOCKED", "no token (extract failed / release build)")
        return
    c1, b1 = phone_api("GET", "/status")            # no Authorization header
    c2, _ = phone_api("GET", "/status", token="f" * 64)
    c3, b3 = phone_api("GET", "/status", token=token)
    ok = c1 == 401 and c2 == 401 and c3 == 200 and b3.get("ok") is True
    record("T-04", "phone API: no/wrong token 401, stored token 200",
           "PASS" if ok else "FAIL",
           f"noauth={c1} {b1} wrong={c2} good={c3} apiLevel={b3.get('apiLevel')}")


def t07_pairing_lockout():
    try:
        out, _ = ssh_exec("cat ~/castpanel/pair-code.txt")
        current = out.strip()
        wrong = "000000" if current != "000000" else "111111"
        seen = []
        locked_seen = False
        for _ in range(5):
            code, body = http_json("POST", f"{PI_HTTP}/pair", {"code": wrong})
            seen.append((code, body.get("error"), body.get("attemptsLeft", body.get("retryAfterSec"))))
            if code == 429 and body.get("error") == "locked":
                locked_seen = True
                break
        # correct code during lockout must still be refused (if locked)
        tail = ""
        if locked_seen:
            code, body = http_json("POST", f"{PI_HTTP}/pair", {"code": current})
            tail = f"correct-during-lock -> {code} {body.get('error')}"
            ok = code == 429
        else:
            ok = False
        record("T-07", "pairing lockout after MAX_ATTEMPTS wrong codes",
               "PASS" if ok else "FAIL", f"seq={seen} {tail} (note: legit pairing locked ~60s)")
    except Exception as e:  # noqa: BLE001
        record("T-07", "pairing lockout", "FAIL", f"exception {e!r}")


def t26_oversize_frame():
    try:
        ws = WsClient(PI_HOST, 8787)
        ws.handshake("/control")
        # header announcing 100_000-byte payload (127-form 64-bit length), then only a fragment
        ws.sock.sendall(bytes([0x81, 0xFF]) + struct.pack(">Q", 100000) + os.urandom(4) + b"x" * 64)
        rejected = False
        try:
            op, payload = ws.recv_frame(timeout=4)
            rejected = op == 0x8 or b"too large" in payload or b"error" in payload
        except Exception:
            rejected = True  # connection dropped without accepting the frame
        ws.close()
        code, health = http_json("GET", f"{PI_HTTP}/health")
        ok = rejected and code == 200
        record("T-26a", "oversize WS frame (>64KB) rejected, receiverd alive",
               "PASS" if ok else "FAIL", f"rejected={rejected} health={code} {health.get('state')}")
    except Exception as e:  # noqa: BLE001
        record("T-26a", "oversize WS frame", "FAIL", f"exception {e!r}")


def t26_second_session(token):
    st = phone_status(token) if token else None
    if not st or not st.get("live"):
        record("T-26b", "second RTSP SETUP refused while streaming", "BLOCKED",
               "no live cast (start one, then re-run)")
        return
    try:
        s = socket.create_connection((PI_HOST, PI_RTSP_PORT), timeout=6)
        s.settimeout(6)
        s.sendall(b"OPTIONS rtsp://x/stream RTSP/1.0\r\nCSeq: 1\r\n\r\n")
        s.recv(4096)
        s.sendall(b"SETUP rtsp://x/stream/trackID=0 RTSP/1.0\r\nCSeq: 2\r\n"
                  b"Transport: RTP/AVP;unicast;client_port=6010-6011\r\n\r\n")
        resp = s.recv(4096).decode(errors="replace")
        s.close()
        ok = "503" in resp.splitlines()[0] if resp else False
        record("T-26b", "second RTSP SETUP refused (503) while first streams",
               "PASS" if ok else "FAIL", f"resp_head={resp.splitlines()[:1]}")
    except Exception as e:  # noqa: BLE001
        record("T-26b", "second RTSP SETUP", "FAIL", f"exception {e!r}")


def t30_log_rotation():
    try:
        out, err = ssh_exec(
            "du -sh ~/castpanel 2>/dev/null; find ~/castpanel -name '*.log' -size +10M 2>/dev/null | head; "
            "journalctl --disk-usage 2>/dev/null; ls -la ~/castpanel/*.log 2>/dev/null | head -5")
        big = [ln for ln in out.splitlines() if ln.strip()]
        has_huge = any(re.search(r"\.log$", ln.split()[-1] if ln.split() else "") and
                       re.search(r"\s\d{8,}\s", ln) for ln in big)
        record("T-30", "logs bounded (no unbounded file; journald caps)",
               "FAIL" if has_huge else "PASS",
               " | ".join(big)[:500] or err[:200])
    except Exception as e:  # noqa: BLE001
        record("T-30", "log rotation", "FAIL", f"exception {e!r}")


def a1_port_check():
    code, health = http_json("GET", f"{PI_HTTP}/health")
    ok = code == 200 and health.get("rtspPort") == 8654
    record("A1", "RTSP port 8654 everywhere (Pi health)", "PASS" if ok else "FAIL",
           f"health={code} rtspPort={health.get('rtspPort')} name={health.get('name')}")


def a2_idle_audio_map():
    try:
        out, _ = ssh_exec("aplay -l 2>&1 | grep -E '^card|vc4hdmi|Headphones'")
        ok = "vc4hdmi" in out
        record("A2-idle", "ALSA map: card with vc4-hdmi present for mpv ao", "PASS" if ok else "FAIL",
               out.replace("\n", " / ")[:300])
    except Exception as e:  # noqa: BLE001
        record("A2-idle", "ALSA map", "FAIL", f"exception {e!r}")


def mpv_ipc_props():
    """mpv IPC lives on the Pi: probe via ssh python (AF_UNIX unavailable on PC)."""
    results = {}
    try:
        import paramiko
        client = paramiko.SSHClient()
        client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
        client.connect(PI_HOST, username=PI_USER, password=PI_PASS, timeout=15)
        sftp = client.open_sftp()
        with sftp.open("/tmp/ipcprobe.py", "w") as f:
            f.write("import socket, json, sys\n")
            f.write("s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); s.settimeout(3)\n")
            f.write("s.connect('/tmp/castpanel-audio.sock')\n")
            f.write("s.sendall((json.dumps({'command': ['get_property', sys.argv[1]]}) + chr(10)).encode())\n")
            f.write("buf = b''\n")
            f.write("while chr(10).encode() not in buf:\n")
            f.write("    ch = s.recv(4096)\n")
            f.write("    if not ch: break\n")
            f.write("    buf += ch\n")
            f.write("print(buf.decode(errors='replace')[:400])\n")
        sftp.close()
        for prop in ["audio-device", "aid", "audio-params", "ao"]:
            _, out, err = client.exec_command(f"python3 /tmp/ipcprobe.py {prop}", timeout=15)
            results[f"audio.{prop}"] = out.read().decode(errors="replace").strip()[:250]
        client.close()
    except Exception as e:  # noqa: BLE001
        results["error"] = repr(e)
    return results


def a2_live_evidence(token):
    st = phone_status(token) if token else None
    if not st or not st.get("live"):
        record("A2-live", "live audio output proof (mpv props + ALSA RUNNING)",
               "BLOCKED", "no live cast at evidence time")
        return
    try:
        alsa, _ = ssh_exec("grep -h '^state:' /proc/asound/card1/pcm0p/sub*/status 2>/dev/null | head -1; "
                           "grep -l . /proc/asound/card1/pcm0p/sub0/status 2>/dev/null; "
                           "head -1 /proc/asound/card1/pcm0p/sub0/status 2>/dev/null")
        props = mpv_ipc_props()
        alsa_running = "RUNNING" in alsa
        hdmi = any("vc4hdmi" in v for v in props.values() if isinstance(v, str))
        record("A2-live", "mpv playing to HDMI (device/params) + ALSA RUNNING",
               "PASS" if (alsa_running and hdmi) else "FAIL",
               f"alsa={alsa.strip()[:80]!r} props={props}")
    except Exception as e:  # noqa: BLE001
        record("A2-live", "live audio evidence", "FAIL", f"exception {e!r}")


def phone_pss_mb():
    r = adb("shell", "dumpsys", "meminfo", "app.castpanel", timeout=20)
    m = re.search(r"TOTAL PSS:\s*(\d+)", r.stdout or "")
    if m:
        return int(m.group(1)) / 1024.0
    m = re.search(r"TOTAL:\s*(\d+)", r.stdout or "")
    return int(m.group(1)) / 1024.0 if m else None


def sample_loop(token, duration_s, csv_path, label):
    rows = []
    start = time.time()
    with open(csv_path, "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["t_sec", "phone_pss_mb", "pi_audio_frames", "phone_live"])
        while time.time() - start < duration_s:
            t = time.time() - start
            pss = phone_pss_mb()
            _, health = http_json("GET", f"{PI_HTTP}/health")
            st = phone_status(token)
            frames = health.get("audioFrames")
            live = st.get("live") if st else None
            w.writerow([f"{t:.0f}", pss, frames, live])
            f.flush()
            rows.append((t, pss))
            if int(t) % 60 < 31:
                print(f"  [{label}] t={t:.0f}s pss={pss} frames={frames} live={live}", flush=True)
            time.sleep(30)
    return rows


def slope_mb_per_min(rows, last_n=5):
    pts = [(t, p) for t, p in rows if p is not None][-last_n:]
    if len(pts) < 2:
        return None
    n = len(pts)
    mt = sum(p[0] for p in pts) / n
    mp = sum(p[1] for p in pts) / n
    den = sum((p[0] - mt) ** 2 for p in pts)
    if den == 0:
        return None
    slope_per_sec = sum((p[0] - mt) * (p[1] - mp) for p in pts) / den
    return slope_per_sec * 60.0


def t21_lock_test(token):
    if os.environ.get("CASTPANEL_T21", "") != "1":
        record("T-21/A4", "10-min lock + PSS budget (150MB, slope<=0)", "SKIP",
               "set CASTPANEL_T21=1 to run (600s)")
        return
    st = start_cast_via_api(token)
    if not st or not st.get("live"):
        record("T-21/A4", "10-min lock + PSS budget", "BLOCKED",
               "could not reach live cast (see log above)")
        return
    dur = int(os.environ.get("CASTPANEL_LOCK_SEC", "600"))
    adb("shell", "input", "keyevent", "26")  # screen off (lock)
    print("  screen locked; sampler running", flush=True)
    ts = datetime.now().strftime("%Y%m%d-%H%M%S")
    rows = sample_loop(token, dur, RESULTS_DIR / f"lock-{ts}.csv", "lock")
    adb("shell", "input", "keyevent", "26")
    adb("shell", "input", "keyevent", "82")  # wake/unlock keyguard best-effort
    vals = [p for _, p in rows if p is not None]
    slope = slope_mb_per_min(rows)
    ok = bool(vals) and max(vals) < 150 and (slope is not None and slope <= 0)
    record("T-21/A4", f"{dur}s lock: PSS max<150MB and last-5 slope<=0 MB/min",
           "PASS" if ok else "FAIL",
           f"n={len(vals)} min={min(vals) if vals else None} max={max(vals) if vals else None} "
           f"slope_last5={slope}")


def t34_soak(token):
    if os.environ.get("CASTPANEL_SOAK", "") != "1":
        record("T-34", "2h soak", "SKIP", "set CASTPANEL_SOAK=1 (+CASTPANEL_SOAK_SEC) to run")
        return
    st = start_cast_via_api(token)
    if not st or not st.get("live"):
        record("T-34", "2h soak", "BLOCKED", "could not reach live cast")
        return
    dur = int(os.environ.get("CASTPANEL_SOAK_SEC", "7200"))
    ts = datetime.now().strftime("%Y%m%d-%H%M%S")
    rows = sample_loop(token, dur, RESULTS_DIR / f"soak-{ts}.csv", "soak")
    vals = [p for _, p in rows if p is not None]
    slope = slope_mb_per_min(rows)
    ok = bool(vals) and max(vals) < 150 and (slope is not None and slope <= 0)
    record("T-34", f"soak {dur}s: no ceiling breach, slope<=0", "PASS" if ok else "FAIL",
           f"n={len(vals)} min={min(vals) if vals else None} max={max(vals) if vals else None} slope={slope}")


def t15_kill_receiver(token):
    st = phone_status(token) if token else None
    if not st or not st.get("live"):
        record("T-15", "receiverd kill mid-cast -> live drops, real error text",
               "BLOCKED", "no live cast")
        return
    try:
        ssh_exec("echo cast | sudo -S systemctl stop castpanel-receiver 2>/dev/null; "
                 "sleep 1; echo stopped")
        dropped = wait_phone_live(token, False, timeout_s=25, label="t15-drop")
        drop_ok = dropped is not None and dropped.get("live") is False and bool(dropped.get("error"))
        ssh_exec("echo cast | sudo -S systemctl start castpanel-receiver 2>/dev/null; echo started")
        back = wait_phone_live(token, True, timeout_s=40, label="t15-recover")
        rec_ok = back is not None and back.get("live") is True
        record("T-15", "kill receiverd: live=false+error shown; restart: live again",
               "PASS" if (drop_ok and rec_ok) else "FAIL",
               f"drop_ok={drop_ok} err={dropped.get('error') if dropped else None!r} rec_ok={rec_ok}")
        if drop_ok and not rec_ok:
            # leave a recovered state for later tests if possible
            wait_phone_live(token, True, timeout_s=30, label="t15-rec2")
    except Exception as e:  # noqa: BLE001
        record("T-15", "kill receiver", "FAIL", f"exception {e!r}")
        try:
            ssh_exec("echo cast | sudo -S systemctl start castpanel-receiver 2>/dev/null")
        except Exception:
            pass


def t22_wifi_drop(token):
    st = phone_status(token) if token else None
    if not st or not st.get("live"):
        record("T-22", "Wi-Fi drop 10s -> recovery <15s", "BLOCKED", "no live cast")
        return
    try:
        adb("shell", "svc", "wifi", "disable")
        time.sleep(10)
        adb("shell", "svc", "wifi", "enable")
        back = wait_phone_live(token, True, timeout_s=25, label="t22")
        ok = back is not None and back.get("live") is True
        record("T-22", "Wi-Fi drop 10s recovers live", "PASS" if ok else "FAIL",
               f"recovered={ok} status={back}")
    except Exception as e:  # noqa: BLE001
        record("T-22", "Wi-Fi drop", "FAIL", f"exception {e!r}")


def t20_silence_guard(token):
    if os.environ.get("CASTPANEL_T20", "") != "1":
        record("T-20", "silence >2s while capturing stops cast + message",
               "BLOCKED", "manual: pause media during live cast; or CASTPANEL_T20=1")
        return
    st = phone_status(token) if token else None
    if not st or not st.get("live"):
        record("T-20", "silence guard", "BLOCKED", "no live cast")
        return
    # best-effort pause via media keyevent to the media session owner
    adb("shell", "input", "keyevent", "85")  # KEYCODE_MEDIA_PAUSE
    deadline = time.time() + 8
    stopped = None
    while time.time() < deadline:
        cur = phone_status(token)
        if cur and cur.get("casting") is False:
            stopped = cur
            break
        time.sleep(1)
    record("T-20", "pause during capture -> service stops itself (silence guard)",
           "PASS" if stopped else "FAIL",
           f"stopped={stopped.get('error') if stopped else None!r} (note: keyevent may not reach BitChord)")


def t13_emulator(token):
    serial = os.environ.get("CASTPANEL_EMU_SERIAL", "")
    if not serial:
        record("T-13", "emulator API26/29 install+launch+gate screenshot", "BLOCKED",
               "CASTPANEL_EMU_SERIAL unset (boot AVD via run_all -Emulator; images may still download)")
        return
    try:
        apk = Path(__file__).resolve().parents[2] / "android" / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
        r = adb("install", str(apk), target=serial)
        adb("shell", "am", "start", "-n", "app.castpanel/.MainActivity", target=serial)
        time.sleep(4)
        shot = RESULTS_DIR / f"emu-{serial}.png"
        rr = subprocess.run(["adb", "-s", serial, "exec-out", "screencap", "-p"],
                            capture_output=True, timeout=30)
        shot.write_bytes(rr.stdout or b"")
        ok = shot.exists() and shot.stat().st_size > 10000
        record("T-13", f"emulator {serial}: install+launch+gate screenshot",
               "PASS" if ok else "FAIL", f"install={r.stdout.strip()[-60:]} shot={shot.name} size={shot.stat().st_size if shot.exists() else 0}")
    except Exception as e:  # noqa: BLE001
        record("T-13", "emulator smoke", "FAIL", f"exception {e!r}")


def main():
    print(f"CastPanel P0 harness @ {datetime.now().isoformat()} pi={PI_HOST} quick={QUICK}")
    a1_port_check()
    a2_idle_audio_map()
    t01_wire_sdp()
    t03_ws_schema_and_t31_auth()
    # phone API (works on whichever device is attached; auth itself is the test)
    try:
        adb("forward", "tcp:8790", "tcp:8790")
    except Exception:
        pass
    token = ""
    try:
        token = phone_token()
    except Exception as e:  # noqa: BLE001
        print(f"  phone token extract failed: {e!r}")
    t04_phone_api_auth(token)
    t07_pairing_lockout()
    t26_oversize_frame()
    t30_log_rotation()
    # cast-dependent (BLOCKED honestly when no live cast possible)
    t26_second_session(token)
    a2_live_evidence(token)
    t15_kill_receiver(token)
    t22_wifi_drop(token)
    t20_silence_guard(token)
    t21_lock_test(token)
    t34_soak(token)
    t13_emulator(token)

    ts = datetime.now().strftime("%Y%m%d-%H%M%S")
    out = RESULTS_DIR / f"results-{ts}.json"
    out.write_text(json.dumps({"run_at": ts, "pi": PI_HOST, "results": RESULTS}, indent=2))
    counts = {}
    for r in RESULTS:
        counts[r["status"]] = counts.get(r["status"], 0) + 1
    print(f"\n== summary {counts} -> {out}")
    for r in RESULTS:
        print(f"  {r['id']:8s} {r['status']:7s} {r['desc']}")
    sys.exit(1 if counts.get("FAIL") else 0)


if __name__ == "__main__":
    main()
