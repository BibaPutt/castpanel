#!/usr/bin/env python3
"""Reboot the Pi and verify baseline after boot (Bluetooth off by default)."""
import io
import time

import paramiko

HOST, USER, PASS = "192.168.1.17", "cast", "cast"


def wait_pi(timeout=180):
    start = time.time()
    time.sleep(8)
    while time.time() - start < timeout:
        try:
            c = paramiko.SSHClient()
            c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
            c.connect(HOST, username=USER, password=PASS, timeout=5)
            _, out, _ = c.exec_command(
                "systemctl is-active castpanel-receiver; "
                "curl -s --max-time 3 http://127.0.0.1:8787/health | head -c 80",
                timeout=10)
            o = out.read().decode(errors="replace")
            c.close()
            if "active" in o:
                return True, int(time.time() - start)
        except Exception:
            pass
        time.sleep(3)
    return False, int(time.time() - start)


def main():
    c = paramiko.SSHClient()
    c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    c.connect(HOST, username=USER, password=PASS, timeout=10)
    try:
        sftp = c.open_sftp()
        sftp.putfo(io.BytesIO(b"#!/bin/sh\n(sleep 1; systemctl reboot) >/dev/null 2>&1 &\n"),
                   "/tmp/reboot_pi.sh")
        sftp.close()
        stdin, _, _ = c.exec_command("sudo -S -p '' sh /tmp/reboot_pi.sh",
                                     get_pty=True, timeout=30)
        stdin.write(PASS + "\n")
        stdin.flush()
        time.sleep(2)
    finally:
        c.close()
    ok, secs = wait_pi()
    print("PI_BACK=%s after %ds" % (ok, secs))
    if not ok:
        raise SystemExit(1)
    time.sleep(5)
    c = paramiko.SSHClient()
    c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    c.connect(HOST, username=USER, password=PASS, timeout=10)
    try:
        for name, cmd in [
            ("services", "systemctl is-active castpanel-receiver castpanel-mpv "
                         "bluetooth bluealsa; systemctl is-enabled bluetooth bluealsa 2>&1"),
            ("api", "curl -s --max-time 4 http://127.0.0.1:8787/bluetooth; echo; "
                    "curl -s --max-time 4 http://127.0.0.1:8787/health | python3 -c "
                    "'import sys,json; d=json.load(sys.stdin); print({k:d.get(k) for k in "
                    "(\"ok\",\"state\",\"screen\",\"phase\",\"ambientPhotos\",\"bluetooth\")})'"),
            ("res", "free -m | head -2; uptime; systemd-analyze time 2>&1 | head -3; "
                    "ps -eo pid,rss,pcpu,comm --sort=-rss | grep -E "
                    "'bluetoothd|bluealsa|mpv|receiverd' | grep -v grep"),
        ]:
            print("===== %s =====" % name)
            _, out, err = c.exec_command(cmd, timeout=30)
            print(out.read().decode(errors="replace").strip())
            e = err.read().decode(errors="replace").strip()
            if e:
                print("[stderr]", e[:300])
    finally:
        c.close()


if __name__ == "__main__":
    main()
