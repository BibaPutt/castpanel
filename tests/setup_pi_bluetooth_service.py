#!/usr/bin/env python3
"""Install the root helper that starts/stops the Bluetooth audio stack.

Adds /usr/local/sbin/castpanel-bt (start|stop bluetooth.service + bluealsa.service)
and extends /etc/sudoers.d/castpanel so the cast user can run ONLY the
installed CastPanel helpers without a password. Idempotent.
"""
import argparse
import io
import time

import paramiko

BT_SH = """#!/bin/sh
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
"""

SUDOERS = (
    "cast ALL=(root) NOPASSWD: "
    "/usr/local/sbin/castpanel-clean-memory, "
    "/usr/local/sbin/castpanel-reboot, "
    "/usr/local/sbin/castpanel-poweroff, "
    "/usr/local/sbin/castpanel-bt start, "
    "/usr/local/sbin/castpanel-bt stop\n"
)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="192.168.1.17")
    ap.add_argument("--user", default="cast")
    ap.add_argument("--password", default="cast")
    args = ap.parse_args()

    c = paramiko.SSHClient()
    c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    c.connect(args.host, username=args.user, password=args.password, timeout=10)
    try:
        sftp = c.open_sftp()
        sftp.putfo(io.BytesIO(BT_SH.encode()), "/tmp/castpanel-bt")
        sftp.putfo(io.BytesIO(SUDOERS.encode()), "/tmp/castpanel-sudoers")
        sftp.close()
        script = (
            "install -o root -g root -m 755 /tmp/castpanel-bt /usr/local/sbin/castpanel-bt && "
            "install -o root -g root -m 440 /tmp/castpanel-sudoers /etc/sudoers.d/castpanel && "
            "rm -f /tmp/castpanel-bt /tmp/castpanel-sudoers && "
            "visudo -cf /etc/sudoers.d/castpanel && "
            "systemctl disable --now bluealsa-aplay.service >/dev/null 2>&1 || true; "
            "echo BT_HELPER_OK"
        )
        stdin, stdout, _ = c.exec_command(
            "sudo -S -p '' sh -c " + repr(script), get_pty=True, timeout=30)
        stdin.write(args.password + "\n")
        stdin.flush()
        time.sleep(4)
        print(stdout.read().decode(errors="replace"))
        _, out, _ = c.exec_command(
            "ls -l /usr/local/sbin/castpanel-bt; cat /etc/sudoers.d/castpanel; "
            "systemctl is-active bluealsa-aplay", timeout=15)
        print(out.read().decode(errors="replace"))
    finally:
        c.close()


if __name__ == "__main__":
    main()
