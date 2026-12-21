#!/usr/bin/env python3
"""P0 mpv ambient memory experiment (read-only except temporary mpv props).

Measures mpv RSS / Pi memory while the ambient slideshow runs in three
phases:
  A fade filter on (current production state)
  B fade filter cleared over IPC
  C hwdec set to "no" (fade still cleared)
Restores hwdec and the fade filter at the end and writes a CSV.

Usage: python tests/mpv_ambient_memory_experiment.py [--seconds 80]
"""
import argparse
import csv
import json
import time
import urllib.request
from pathlib import Path

import paramiko

PI_HOST = "192.168.1.17"
PI_USER = "cast"
PI_PASS = "cast"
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


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--seconds", type=int, default=80)
    ap.add_argument("--step", type=float, default=10.0)
    ap.add_argument("--fresh-mpv", action="store_true",
                    help="kill mpv first and wait for systemd+receiverd recovery")
    ap.add_argument("--out", default=str(Path(__file__).resolve().parent / "results" /
                                       "mpv-ambient-memory-experiment.csv"))
    args = ap.parse_args()

    client = paramiko.SSHClient()
    client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    client.connect(PI_HOST, username=PI_USER, password=PI_PASS, timeout=10)
    sftp = client.open_sftp()
    with sftp.open("/tmp/cp_ipc.py", "w") as f:
        f.write(IPC_HELPER)
    sftp.close()

    def sh(cmd, timeout=10):
        _, out, err = client.exec_command(cmd, timeout=timeout)
        return out.read().decode(errors="replace"), err.read().decode(errors="replace")

    def ipc(command):
        payload = json.dumps(command).replace("'", "'\"'\"'")
        out, err = sh("python3 /tmp/cp_ipc.py '%s'" % payload, timeout=10)
        lines = [ln for ln in out.splitlines() if ln.strip()]
        try:
            return json.loads(lines[-1]) if lines else {"raw": out, "err": err}
        except Exception:
            return {"raw": out, "err": err}

    def set_prop(name, value):
        cmd = ["set_property", name, value] if value != "__VF_SET__" else []
        return ipc(cmd)

    def health():
        try:
            with urllib.request.urlopen("http://%s:8787/health" % PI_HOST, timeout=4) as r:
                return json.loads(r.read().decode())
        except Exception:
            return {}

    def sample(phase, t0):
        out, _ = sh(
            "ps -o pid=,rss=,etime= -C mpv | head -1; "
            "ps -o pid=,rss= -C python3 | head -1; "
            "awk '/MemAvailable/{print $2}' /proc/meminfo; "
            "vcgencmd measure_temp 2>/dev/null | tr -d '\\r\\n'; echo; "
            "vcgencmd get_throttled 2>/dev/null | tr -d '\\r\\n'; echo")
        lines = [ln.strip() for ln in out.splitlines() if ln.strip()]
        mpv_pid = mpv_rss = recv_pid = recv_rss = None
        if lines:
            parts = lines[0].split()
            if len(parts) >= 2:
                mpv_pid, mpv_rss = int(parts[0]), round(int(parts[1]) / 1024.0, 1)
        if len(lines) > 1:
            parts = lines[1].split()
            if len(parts) >= 2 and parts[0] != (lines[0].split() or [""])[0]:
                recv_pid, recv_rss = int(parts[0]), round(int(parts[1]) / 1024.0, 1)
        avail_mb = round(int(lines[2]) / 1024.0, 1) if len(lines) > 2 and lines[2].isdigit() else None
        temp = lines[3].replace("temp=", "") if len(lines) > 3 else ""
        throttled = lines[4].replace("throttled=", "") if len(lines) > 4 else ""
        h = health()
        vf = ipc(["get_property", "vf"])
        hwdec = ipc(["get_property", "hwdec"])
        pcount = ipc(["get_property", "playlist-count"])
        path = ipc(["get_property", "path"])
        row = {
            "wall_time": time.strftime("%Y-%m-%d %H:%M:%S"),
            "phase": phase,
            "elapsed_s": round(time.time() - t0, 1),
            "mpv_pid": mpv_pid,
            "mpv_rss_mb": mpv_rss,
            "receiverd_pid": recv_pid,
            "receiverd_rss_mb": recv_rss,
            "pi_available_mb": avail_mb,
            "pi_temp_c": temp,
            "throttled": throttled,
            "screen": h.get("screen"),
            "phase_state": h.get("phase"),
            "playlist_count": pcount.get("data"),
            "vf": json.dumps(vf.get("data")),
            "hwdec": hwdec.get("data"),
            "path": path.get("data"),
        }
        print("%s %-4s t=%3ss mpvRSS=%sMB avail=%sMB count=%s vf=%s hwdec=%s" % (
            row["wall_time"], phase, row["elapsed_s"], mpv_rss, avail_mb,
            row["playlist_count"], row["vf"], row["hwdec"]), flush=True)
        return row

    if args.fresh_mpv:
        old = health().get("mpvPid")
        sh("kill %s" % old)
        print("killed mpv pid=%s; waiting for fresh ambient" % old, flush=True)
        deadline = time.time() + 45
        while time.time() < deadline:
            h = health()
            if (h.get("mpvPid") not in (None, 0, old)
                    and h.get("screen") == "ambient"
                    and h.get("phase") == "AMBIENT_ACTIVE"):
                print("fresh mpv pid=%s ready" % h.get("mpvPid"), flush=True)
                break
            time.sleep(1)
        time.sleep(2)

    rows = []
    t0 = time.time()
    try:
        print("before: vf=%s hwdec=%s" % (ipc(["get_property", "vf"]),
                                           ipc(["get_property", "hwdec"])), flush=True)
        # Phase A: current production state.
        deadline = time.time() + args.seconds
        while True:
            rows.append(sample("A_fade", t0))
            if time.time() >= deadline:
                break
            time.sleep(args.step)
        # Phase B: clear fade filter.
        print("clear vf:", ipc(["vf", "set", ""]), flush=True)
        time.sleep(9)  # let the next photo pick up the cleared chain
        deadline = time.time() + args.seconds
        while True:
            rows.append(sample("B_no_vf", t0))
            if time.time() >= deadline:
                break
            time.sleep(args.step)
        # Phase C: hwdec off.
        print("set hwdec no:", ipc(["set_property", "hwdec", "no"]), flush=True)
        time.sleep(9)
        deadline = time.time() + args.seconds
        while True:
            rows.append(sample("C_no_hwdec", t0))
            if time.time() >= deadline:
                break
            time.sleep(args.step)
    finally:
        print("restore hwdec:", ipc(["set_property", "hwdec", "v4l2m2m-copy"]), flush=True)
        print("restore vf:", ipc(["vf", "set",
                                  "fade=t=in:st=0:d=0.8,fade=t=out:st=7.2:d=0.8"]), flush=True)
        out = Path(args.out)
        out.parent.mkdir(parents=True, exist_ok=True)
        with out.open("w", newline="", encoding="utf-8") as f:
            w = csv.DictWriter(f, fieldnames=list(rows[0].keys()) if rows else ["phase"])
            w.writeheader()
            w.writerows(rows)
        print("wrote", out, "(%d samples)" % len(rows), flush=True)
        client.close()


if __name__ == "__main__":
    main()
