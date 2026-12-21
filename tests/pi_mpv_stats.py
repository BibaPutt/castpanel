#!/usr/bin/env python3
"""Print live decoder/display stats from the Pi's mpv IPC socket."""
import json
import socket
import sys
import time

import paramiko

REMOTE = r'''
import json, socket, time

sock = "/run/castpanel/mpv.sock"
PROPS = [
    "path", "video-codec", "audio-codec", "hwdec-current", "hwdec-interop",
    "width", "height", "container-fps", "estimated-vf-fps", "display-fps",
    "video-params", "video-format", "video-bitrate", "cache-speed",
    "cache-buffering-state", "demuxer-cache-duration",
    "frame-drop-count", "decoder-frame-drop-count", "vo-drop-frame-count",
    "speed", "current-pts", "time-pos", "paused-for-cache", "core-idle",
    "drop-frame-count",
]

def query(s, names):
    """Read matching mpv replies and ignore asynchronous event messages."""
    out = {}
    query.next_id = getattr(query, "next_id", 0)
    for n in names:
        query.next_id += 1
        request_id = query.next_id
        request = {"command": ["get_property", n], "request_id": request_id}
        s.sendall((json.dumps(request) + "\n").encode())
        while True:
            while b"\n" not in query.buffer:
                chunk = s.recv(65536)
                if not chunk:
                    raise ConnectionError("mpv IPC closed while reading a reply")
                query.buffer += chunk
            line, _, query.buffer = query.buffer.partition(b"\n")
            try:
                obj = json.loads(line)
            except (TypeError, ValueError):
                continue
            if obj.get("request_id") == request_id:
                out[n] = obj.get("data", obj.get("error"))
                break
    return out


query.buffer = bytearray()

try:
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(2)
    s.connect(sock)
except Exception as e:
    print("IPC_ERROR", e)
    raise SystemExit(0)

a = query(s, PROPS)
sample_seconds = 5.0
started = time.monotonic()
time.sleep(sample_seconds)
b = query(s, PROPS)
elapsed = time.monotonic() - started
def num(o, k):
    v = o.get(k)
    return float(v) if isinstance(v, (int, float)) else None

drop_props = ("frame-drop-count", "decoder-frame-drop-count")
drop_totals = {k: b.get(k) for k in drop_props}
drop_deltas = {}
for k in drop_props:
    try:
        drop_deltas[k] = int(b[k]) - int(a[k])
    except (TypeError, ValueError):
        drop_deltas[k] = None
params = b.get("video-params")
if isinstance(params, dict):
    params = {k: params.get(k) for k in ("pix_fmt", "colormatrix", "primaries", "gamma", "w", "h", "aspect", "rotate", "chroma_location", "stereo3d")}

vf = num(b, "estimated-vf-fps")
cfps = num(b, "container-fps")
speed = num(b, "speed")
print(json.dumps({
    "path": str(b.get("path"))[:140],
    "video_codec": b.get("video-codec"),
    "audio_codec": b.get("audio-codec"),
    "hwdec": b.get("hwdec-current"),
    "size": f"{b.get('width')}x{b.get('height')}",
    "container_fps": cfps,
    "estimated_vf_fps": vf,
    "display_fps": b.get("display-fps"),
    "speed": speed,
    "sample_seconds": round(elapsed, 2),
    "drop_totals": drop_totals,
    "drop_deltas": drop_deltas,
    "paused_for_cache": b.get("paused-for-cache"),
    "cache_speed": b.get("cache-speed"),
    "cache_buffer_pct": b.get("cache-buffering-state"),
    "demuxer_cache_s": b.get("demuxer-cache-duration"),
    "video_params": params,
    "video_format": b.get("video-format"),
    "bitrate": b.get("video-bitrate"),
}, indent=1))

s.sendall(b'{"command":["quit"]}\n') if False else None
s.close()
'''

cmd = "python3 - " + " ".join(sys.argv[1:]) if False else "python3 -"
c = paramiko.SSHClient()
c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
c.connect("192.168.1.17", username="cast", password="cast", timeout=10)
try:
    stdin, out, err = c.exec_command("python3 -", timeout=30)
    stdin.write(REMOTE)
    stdin.channel.shutdown_write()
    print(out.read().decode(errors="replace"))
    e = err.read().decode(errors="replace").strip()
    if e:
        print("[stderr]", e[:600])
finally:
    c.close()
