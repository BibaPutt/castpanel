#!/usr/bin/env python3
"""Phase 0: enable the Raspberry Pi 3B+ onboard Bluetooth radio.

Removes `dtoverlay=disable-bt` from /boot/firmware/config.txt, enables
bluetooth.service, backs up the original config and reboots. Idempotent.
"""
import argparse
import io
import time

import paramiko


def run(client, cmd, timeout=30):
    _, out, err = client.exec_command(cmd, timeout=timeout)
    return (out.read().decode(errors="replace"),
            err.read().decode(errors="replace"))


def sudo(client, password, cmd, wait=3.0):
    stdin, stdout, _ = client.exec_command(
        "sudo -S -p '' " + cmd, get_pty=True, timeout=40)
    stdin.write(password + "\n")
    stdin.flush()
    time.sleep(wait)
    try:
        return stdout.read().decode(errors="replace")
    except Exception:
        return ""


def wait_pi(host, user, password, timeout=180):
    start = time.time()
    time.sleep(8)
    while time.time() - start < timeout:
        try:
            c = paramiko.SSHClient()
            c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
            c.connect(host, username=user, password=password, timeout=5)
            o, _ = run(c, "systemctl is-active castpanel-receiver; "
                         "curl -s --max-time 3 http://127.0.0.1:8787/health "
                         "| head -c 80", timeout=10)
            c.close()
            if "active" in o:
                return True, int(time.time() - start)
        except Exception:
            pass
        time.sleep(3)
    return False, int(time.time() - start)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="192.168.1.17")
    ap.add_argument("--user", default="cast")
    ap.add_argument("--password", default="cast")
    args = ap.parse_args()

    stamp = time.strftime("%Y%m%d-%H%M%S")
    script = """#!/bin/sh
set -e
CFG=/boot/firmware/config.txt
if grep -q '^dtoverlay=disable-bt' "$CFG"; then
  cp -n "$CFG" "$CFG.castpanel-bak-%s"
  sed -i 's/^dtoverlay=disable-bt/#dtoverlay=disable-bt disabled for CastPanel Bluetooth audio/' "$CFG"
  echo CONFIG_UPDATED
else
  echo CONFIG_ALREADY_OK
fi
systemctl enable bluetooth.service >/dev/null 2>&1 || true
grep -n 'disable-bt' "$CFG" || true
systemctl is-enabled bluetooth.service || true
""" % stamp
    reboot_script = """#!/bin/sh
(sleep 1; systemctl reboot) >/dev/null 2>&1 &
"""

    c = paramiko.SSHClient()
    c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    c.connect(args.host, username=args.user, password=args.password, timeout=10)
    try:
        sftp = c.open_sftp()
        sftp.putfo(io.BytesIO(script.encode()), "/tmp/phase0_bt.sh")
        sftp.putfo(io.BytesIO(reboot_script.encode()), "/tmp/phase0_reboot.sh")
        sftp.close()
        print(sudo(c, args.password, "sh /tmp/phase0_bt.sh", wait=4.0))
        sudo(c, args.password, "sh /tmp/phase0_reboot.sh", wait=1.0)
    finally:
        c.close()

    ok, secs = wait_pi(args.host, args.user, args.password)
    print("PI_BACK=%s after %ds" % (ok, secs))
    if not ok:
        raise SystemExit(1)

    c = paramiko.SSHClient()
    c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    c.connect(args.host, username=args.user, password=args.password, timeout=10)
    try:
        cmds = [
            ("bt_state", "systemctl is-active bluetooth; "
                         "timeout 5 bluetoothctl list; "
                         "timeout 8 bluetoothctl show | head -22; "
                         "ls -l /sys/class/bluetooth/ /dev/serial0 /dev/serial1 2>&1"),
            ("dmesg_bt", "dmesg | grep -i -E 'hci|bluetooth|ttyAMA|ttyS0|serial0' | tail -25"),
            ("res", "free -m | head -2; uptime; "
                    "systemd-analyze time 2>&1 | head -4; "
                    "ps -eo pid,rss,comm --sort=-rss | grep -E 'bluetoothd|mpv|receiverd' | head"),
            ("cfg", "cat /boot/firmware/cmdline.txt; echo; "
                    "grep -n 'disable-bt' /boot/firmware/config.txt"),
        ]
        for name, cmd in cmds:
            print("===== %s =====" % name)
            try:
                o, e = run(c, cmd, timeout=30)
                print(o.strip())
                if e.strip():
                    print("[stderr]", e.strip()[:400])
            except Exception as ex:
                print("ERR", ex)
    finally:
        c.close()


if __name__ == "__main__":
    main()
