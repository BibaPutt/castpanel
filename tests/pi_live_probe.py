#!/usr/bin/env python3
"""Play channels on the Pi one by one and print codec/fps/audio/drop stats.

Usage: py -3 tests/pi_live_probe.py PTCNews.in 10TV.in ...
Runs one SSH connection, uses receiverd HTTP API + mpv IPC.
"""
import json
import sys

import paramiko

REMOTE_GLOBAL = r'''
import json, socket, subprocess, time, urllib.request

API = "http://127.0.0.1:8787"
MPV_SOCK = "/run/castpanel/mpv.sock"

def post(action, **kw):
    body = json.dumps(dict(action=action, **kw)).encode()
    req = urllib.request.Request(API + "/iptv", data=body,
                                 headers={"Content-Type": "application/json"})
    return urllib.request.urlopen(req, timeout=10).read().decode()

def mpv_query(names):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(2)
    try:
        s.connect(MPV_SOCK)
    except Exception as e:
        return {"_err": str(e)}
    out = {}
    buf = b""
    try:
        for n in names:
            s.sendall((json.dumps({"command": ["get_property", n]}) + "\n").encode())
            while b"\n" not in buf:
                chunk = s.recv(65536)
                if not chunk:
                    break
                buf += chunk
            line, buf = buf.split(b"\n", 1) if b"\n" in buf else (buf, b"")
            try:
                obj = json.loads(line)
                out[n] = obj.get("data", obj.get("error"))
            except Exception:
                out[n] = None
    finally:
        s.close()
    return out

PROPS = ["path", "video-codec", "audio-codec", "hwdec-current", "width", "height",
         "container-fps", "estimated-vf-fps", "display-fps", "speed",
         "frame-drop-count", "decoder-frame-drop-count", "paused-for-cache"]

def probe(cid):
    try:
        start = post("play", id=cid)
    except Exception as e:
        print(cid, "PLAY_ERROR", e)
        return
    time.sleep(9)
    a = mpv_query(PROPS)
    time.sleep(4)
    b = mpv_query(PROPS)
    tr = mpv_query(["track-list"])
    tracks = []
    tl = tr.get("track-list")
    if isinstance(tl, list):
        tracks = [(t.get("type"), t.get("codec"), t.get("selected")) for t in tl]
    def n(d, k):
        v = d.get(k)
        return v if isinstance(v, (int, float)) else None
    st = json.loads(urllib.request.urlopen(API + "/iptv", timeout=10).read())
    now = st.get("now", {})
    d1, d2 = n(a, "frame-drop-count"), n(b, "frame-drop-count")
    print(json.dumps({
        "id": cid,
        "playing": now.get("state"),
        "channel": now.get("title"),
        "warn": now.get("codecWarning"),
        "vcodec": b.get("video-codec"),
        "acodec": b.get("audio-codec"),
        "tracks": tracks,
        "hwdec": b.get("hwdec-current"),
        "size": "%sx%s" % (b.get("width"), b.get("height")),
        "cfps": b.get("container-fps"),
        "vfps": b.get("estimated-vf-fps"),
        "disp": b.get("display-fps"),
        "speed": b.get("speed"),
        "drop_a": d1, "drop_b": d2,
        "drop_4s": (d2 - d1) if (d1 is not None and d2 is not None) else None,
        "cache_pause": b.get("paused-for-cache"),
        "url": str(b.get("path"))[:110],
    }))
    try:
        post("stop")
    except Exception:
        pass
    time.sleep(1.5)
'''

ids = sys.argv[1:]
c = paramiko.SSHClient()
c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
c.connect("192.168.1.17", username="cast", password="cast", timeout=10)
try:
    stdin, out, err = c.exec_command(
        "python3 - " + " ".join(ids), timeout=240)
    stdin.write(REMOTE_GLOBAL + "\nfor cid in %r:\n    probe(cid)\n" % ids)
    stdin.channel.shutdown_write()
    print(out.read().decode(errors="replace"))
    e = err.read().decode(errors="replace").strip()
    if e:
        print("[stderr]", e[:800])
finally:
    c.close()
