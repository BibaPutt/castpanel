#!/usr/bin/env python3
"""Phase 1 experiment: prove mpv 0.40 can switch audio-device at runtime.

Plays a short local test video on the TV through the running mpv, switches
audio from HDMI (card1) to analog headphones (card0) and back, and checks
the ALSA PCM states. Restores the ambient screen by restarting receiverd.
No Bluetooth headphone is needed for this part.
"""
import io
import time

import paramiko

HOST, USER, PASS = "192.168.1.17", "cast", "cast"

REMOTE_MPV = r'''
import json, socket, sys, time
PATH = "/run/castpanel/mpv.sock"
def ipc(*cmd):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(4)
    s.connect(PATH)
    s.sendall((json.dumps({"command": list(cmd), "request_id": 1}) + "\n").encode())
    buf = b""
    for _ in range(20):
        buf += s.recv(65536)
        for line in buf.split(b"\n"):
            line = line.strip()
            if not line:
                continue
            try:
                o = json.loads(line)
            except Exception:
                continue
            if o.get("request_id") == 1:
                s.close()
                return o.get("data")
    s.close()
    return None
def status(card):
    try:
        with open("/proc/asound/card%d/pcm0p/sub0/status" % card) as fh:
            return fh.readline().strip()
    except Exception as ex:
        return "ERR %s" % ex
cmd = sys.argv[1]
if cmd == "play":
    print("loadfile:", ipc("loadfile", "/tmp/avtest.mp4"))
elif cmd == "state":
    print("time-pos=%s audio-device=%s pause=%s card1=%s card0=%s" % (
        ipc("get_property", "time-pos"), ipc("get_property", "audio-device"),
        ipc("get_property", "pause"), status(1), status(0)))
elif cmd == "set":
    print("set audio-device ->", ipc("set_property", "audio-device", sys.argv[2]))
elif cmd == "reload":
    print("audio-reload ->", ipc("audio-reload"))
elif cmd == "stop":
    print("stop ->", ipc("stop"))
'''

ROOT_RESTORE = """#!/bin/sh
systemctl disable --now bluealsa-aplay.service >/dev/null 2>&1 || true
systemctl restart bluealsa.service || true
systemctl restart castpanel-receiver.service
sleep 2
systemctl is-active castpanel-receiver bluealsa bluealsa-aplay
"""


def main():
    c = paramiko.SSHClient()
    c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    c.connect(HOST, username=USER, password=PASS, timeout=10)
    try:
        sftp = c.open_sftp()
        sftp.putfo(io.BytesIO(REMOTE_MPV.encode()), "/tmp/mpv_switch.py")
        sftp.close()

        def sh(cmd, timeout=60):
            _, out, err = c.exec_command(cmd, timeout=timeout)
            return (out.read().decode(errors="replace").strip(),
                    err.read().decode(errors="replace").strip())

        print("ffmpeg:", sh(
            "ffmpeg -nostdin -y -f lavfi -i testsrc=size=640x360:rate=25 "
            "-f lavfi -i sine=frequency=440:sample_rate=48000 -t 20 "
            "-c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:a aac -b:a 128k "
            "/tmp/avtest.mp4 2>&1 | tail -2; ls -l /tmp/avtest.mp4")[0])
        print("play:", sh("python3 /tmp/mpv_switch.py play")[0])
        time.sleep(4)
        print("t+4s:", sh("python3 /tmp/mpv_switch.py state")[0])
        print("switch to card0:", sh(
            "python3 /tmp/mpv_switch.py set 'alsa/plughw:CARD=Headphones,DEV=0'")[0])
        time.sleep(2)
        print("t+2s:", sh("python3 /tmp/mpv_switch.py state")[0])
        print("switch back HDMI:", sh(
            "python3 /tmp/mpv_switch.py set 'alsa/plughw:CARD=vc4hdmi,DEV=0'")[0])
        time.sleep(2)
        print("t+2s:", sh("python3 /tmp/mpv_switch.py state")[0])
        print("stop:", sh("python3 /tmp/mpv_switch.py stop")[0])
        time.sleep(1)

        # Restore ambient + disable bluealsa-aplay (root).
        sftp = c.open_sftp()
        sftp.putfo(io.BytesIO(ROOT_RESTORE.encode()), "/tmp/restore.sh")
        sftp.close()
        stdin, stdout, _ = c.exec_command(
            "sudo -S -p '' sh /tmp/restore.sh", get_pty=True, timeout=60)
        stdin.write(PASS + "\n")
        stdin.flush()
        time.sleep(6)
        try:
            print("restore:", stdout.read().decode(errors="replace").strip())
        except Exception as ex:
            print("restore read timeout", ex)
        time.sleep(3)
        print("health:", sh(
            "curl -s --max-time 3 http://127.0.0.1:8787/health | head -c 160")[0])
    finally:
        c.close()


if __name__ == "__main__":
    main()
