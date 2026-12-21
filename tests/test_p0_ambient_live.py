#!/usr/bin/env python3
"""P0 live ambient state-machine tests against the Pi.

Checks:
  1. /health and /ambient expose the authoritative phase/screen fields.
  2. Rapid ON/OFF toggles end in the exact requested state (ON, then OFF),
     with the full verified mpv playlist count and one mpv process.
  3. Ambient toggles during an active RTSP cast never replace live playback;
     after TEARDOWN the desired ambient state is restored.
  4. Killing mpv is recovered by systemd + receiverd and returns to ambient.

Read/write only public CastPanel endpoints and one temporary RTSP session.
Results: tests/results/p0-ambient-live.json
"""
import json
import socket
import time
import urllib.request
from pathlib import Path

import paramiko

PI_HOST = "192.168.1.17"
PI_USER = "cast"
PI_PASS = "cast"
HTTP = "http://%s:8787" % PI_HOST
OUT = Path(__file__).resolve().parent / "results" / "p0-ambient-live.json"
IPC_HELPER = r'''
import socket, sys, json
s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
s.settimeout(3)
s.connect("/run/castpanel/mpv.sock")
s.sendall((json.dumps({"command": json.loads(sys.argv[1])}) + "\n").encode())
buf = b""
while b"\n" not in buf:
    chunk = s.recv(65536)
    if not chunk:
        break
    buf += chunk
sys.stdout.write(buf.decode(errors="replace"))
'''
RESULTS = []


def record(tid, desc, ok, evidence):
    status = "PASS" if ok else "FAIL"
    RESULTS.append({"id": tid, "desc": desc, "status": status, "evidence": str(evidence)[:2500]})
    print("[%s] %s %s :: %s" % (status, tid, desc, str(evidence)[:400]), flush=True)


def get_json(path):
    with urllib.request.urlopen(HTTP + path, timeout=6) as r:
        return json.loads(r.read().decode())


def post_ambient(action, **kw):
    body = json.dumps(dict(action=action, **kw)).encode()
    req = urllib.request.Request(HTTP + "/ambient", data=body, method="POST",
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=12) as r:
        return json.loads(r.read().decode())


def wait_for(pred, timeout_s, step=0.4):
    deadline = time.time() + timeout_s
    last = None
    while time.time() < deadline:
        try:
            last = get_json("/health")
            if pred(last):
                return True, last
        except Exception as exc:
            last = {"error": repr(exc)}
        time.sleep(step)
    return False, last


class Pi:
    def __init__(self):
        self.c = paramiko.SSHClient()
        self.c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
        self.c.connect(PI_HOST, username=PI_USER, password=PI_PASS, timeout=10)
        sftp = self.c.open_sftp()
        with sftp.open("/tmp/p0_ipc.py", "w") as f:
            f.write(IPC_HELPER)
        sftp.close()

    def sh(self, cmd, timeout=12):
        _, out, err = self.c.exec_command(cmd, timeout=timeout)
        return out.read().decode(errors="replace"), err.read().decode(errors="replace")

    def ipc(self, command):
        payload = json.dumps(command).replace("'", "'\"'\"'")
        out, err = self.sh("python3 /tmp/p0_ipc.py '%s'" % payload)
        lines = [ln for ln in out.splitlines() if ln.strip()]
        try:
            return json.loads(lines[-1]) if lines else {"raw": out, "err": err}
        except Exception:
            return {"raw": out, "err": err}

    def close(self):
        self.c.close()


def rapid_toggle(pi, end_enabled, n=20):
    t0 = time.time()
    enabled = not end_enabled
    for i in range(n):
        enabled = not enabled if i < n - 1 else end_enabled
        post_ambient("set_enabled", enabled=enabled)
        time.sleep(0.01)
    return round(time.time() - t0, 2)


def main():
    pi = Pi()
    try:
        h = get_json("/health")
        a = get_json("/ambient")
        ok = ("phase" in h and "screen" in h and "phase" in a and "screen" in a
              and "lastFail" in a)
        record("P0-AMB-1", "/health and /ambient expose phase/screen", ok,
               "health.phase=%s screen=%s ambient.phase=%s screen=%s" % (
                   h.get("phase"), h.get("screen"), a.get("phase"), a.get("screen")))

        # Ensure starting ON.
        if not h.get("ambientEnabled"):
            post_ambient("set_enabled", enabled=True)
        wait_for(lambda x: x.get("screen") == "ambient" and x.get("phase") == "AMBIENT_ACTIVE",
                 25)

        # 1) Rapid toggles ending ON.
        dur = rapid_toggle(pi, True, 20)
        ok, h = wait_for(
            lambda x: (x.get("ambientEnabled") is True
                       and x.get("screen") == "ambient"
                       and x.get("phase") == "AMBIENT_ACTIVE"), 30)
        pcount = pi.ipc(["get_property", "playlist-count"])
        n_mpv, _ = pi.sh("ps -C mpv --no-headers | wc -l")
        photos = h.get("ambientPhotos")
        ok2 = ok and pcount.get("data") == photos and photos and int(n_mpv.strip() or 0) == 1
        record("P0-AMB-2", "20 rapid toggles ending ON -> ambient active, full playlist, 1 mpv",
               ok2, "toggle_s=%s health=(%s/%s enabled=%s photos=%s) playlist=%s mpv_procs=%s" % (
                   dur, h.get("screen"), h.get("phase"), h.get("ambientEnabled"),
                   photos, pcount.get("data"), n_mpv.strip()))

        # 2) Rapid toggles ending OFF.
        dur = rapid_toggle(pi, False, 20)
        ok, h = wait_for(
            lambda x: (x.get("ambientEnabled") is False
                       and x.get("screen") == "idle"
                       and x.get("phase") == "IDLE"), 20)
        a = get_json("/ambient")
        record("P0-AMB-3", "20 rapid toggles ending OFF -> idle, ambient disabled",
               ok and a.get("enabled") is False and a.get("phase") == "IDLE",
               "toggle_s=%s health=(%s/%s enabled=%s) ambient=(%s/%s enabled=%s)" % (
                   dur, h.get("screen"), h.get("phase"), h.get("ambientEnabled"),
                   a.get("screen"), a.get("phase"), a.get("enabled")))

        # Restore ON before cast guard test.
        post_ambient("set_enabled", enabled=True)
        ok, h = wait_for(lambda x: x.get("screen") == "ambient" and x.get("phase") == "AMBIENT_ACTIVE", 30)
        record("P0-AMB-4", "restore ambient ON after rapid toggles", ok,
               "health=(%s/%s enabled=%s)" % (h.get("screen"), h.get("phase"), h.get("ambientEnabled")))

        # 3) Toggle during live RTSP cast must not interrupt playback.
        s = socket.create_connection((PI_HOST, 8654), timeout=6)
        s.settimeout(6)
        try:
            def rtsp(req):
                s.sendall(req.encode())
                data = b""
                while b"\r\n\r\n" not in data:
                    chunk = s.recv(4096)
                    if not chunk:
                        break
                    data += chunk
                return data.decode(errors="replace").splitlines()[0] if data else ""

            r_opt = rtsp("OPTIONS rtsp://x/stream RTSP/1.0\r\nCSeq: 1\r\n\r\n")
            r_desc = rtsp("DESCRIBE rtsp://x/stream RTSP/1.0\r\nCSeq: 2\r\nAccept: application/sdp\r\n\r\n")
            r_setup = rtsp("SETUP rtsp://x/stream/trackID=0 RTSP/1.0\r\nCSeq: 3\r\n"
                           "Transport: RTP/AVP;unicast;client_port=6010-6011\r\n\r\n")
            r_play = rtsp("PLAY rtsp://x/stream RTSP/1.0\r\nCSeq: 4\r\nSession: x\r\n\r\n")
            okc, h = wait_for(lambda x: x.get("state") == "casting" or x.get("screen") in
                              ("connecting", "audio", "playing"), 8)
            cast_phase_before = h.get("phase")
            post_ambient("set_enabled", enabled=False)
            post_ambient("set_enabled", enabled=True)
            time.sleep(1.5)
            h2 = get_json("/health")
            still_live = (h2.get("state") == "casting" or h2.get("screen") in
                          ("connecting", "audio", "playing"))
            not_ambient = h2.get("screen") not in ("idle", "ambient") and h2.get("phase") not in (
                "IDLE", "AMBIENT_ACTIVE", "AMBIENT_STARTING")
            r_td = rtsp("TEARDOWN rtsp://x/stream RTSP/1.0\r\nCSeq: 5\r\nSession: x\r\n\r\n")
            record("P0-AMB-5", "ambient toggles during live cast do not replace playback",
                   okc and still_live and not_ambient,
                   "rtsp=%s/%s/%s/%s/%s cast_before=(%s/%s) after=(%s/%s enabled=%s)" % (
                       r_opt, r_desc, r_setup, r_play, r_td, h.get("screen"),
                       cast_phase_before, h2.get("screen"), h2.get("phase"),
                       h2.get("ambientEnabled")))
        finally:
            try:
                s.close()
            except Exception:
                pass
        ok, h = wait_for(lambda x: (x.get("state") == "idle" and not x.get("videoActive")
                                    and x.get("screen") == "ambient"
                                    and x.get("phase") == "AMBIENT_ACTIVE"), 30)
        record("P0-AMB-6", "ambient restored after cast TEARDOWN/close", ok,
               "health=(%s/%s state=%s enabled=%s)" % (
                   h.get("screen"), h.get("phase"), h.get("state"), h.get("ambientEnabled")))

        # 4) mpv kill -> systemd restart -> receiverd re-applies ambient.
        old_pid = (get_json("/health").get("mpvPid"))
        pi.sh("kill %s" % old_pid)
        ok_down = False
        deadline = time.time() + 8
        while time.time() < deadline:
            hd = get_json("/health")
            if hd.get("mpvPid") != old_pid or hd.get("phase") == "RECOVERING":
                ok_down = True
            if hd.get("mpvPid") not in (None, old_pid) and hd.get("phase") == "AMBIENT_ACTIVE":
                break
            time.sleep(0.5)
        ok, h = wait_for(lambda x: (x.get("mpvPid") not in (None, old_pid)
                                    and x.get("screen") == "ambient"
                                    and x.get("phase") == "AMBIENT_ACTIVE"), 35)
        pcount = pi.ipc(["get_property", "playlist-count"])
        vf = pi.ipc(["get_property", "vf"])
        vf_names = [x.get("name") for x in (vf.get("data") or []) if isinstance(x, dict)]
        fade_ok = vf_names.count("fade") == 2
        record("P0-AMB-7", "mpv kill/restart recovers to ambient with full playlist and fade vf",
               ok and pcount.get("data") == h.get("ambientPhotos") and fade_ok,
               "old_pid=%s new_pid=%s down_seen=%s health=(%s/%s photos=%s) playlist=%s vf=%s" % (
                   old_pid, h.get("mpvPid"), ok_down, h.get("screen"), h.get("phase"),
                   h.get("ambientPhotos"), pcount.get("data"), vf_names))
    finally:
        pi.close()

    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps({
        "run_at": time.strftime("%Y-%m-%dT%H:%M:%S"),
        "pi": PI_HOST,
        "results": RESULTS,
    }, indent=2), encoding="utf-8")
    print("wrote %s (%d failures)" % (OUT, sum(1 for r in RESULTS if r["status"] == "FAIL")))
    raise SystemExit(1 if any(r["status"] == "FAIL" for r in RESULTS) else 0)


if __name__ == "__main__":
    main()
