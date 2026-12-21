#!/usr/bin/env python3
"""Install the CastPanel Pi system helpers used by the phone's remote
"Clean memory", "Reboot TV" and "Power off TV" buttons.

Creates small root-run helpers under /usr/local/sbin and a sudoers drop-in
that lets the cast user run ONLY these helpers without a password.
Idempotent; uses the Pi account password with sudo over a PTY.
"""
import argparse
import time

import paramiko

CLEAN_SH = """#!/bin/sh
# Release only unused page cache; running apps/playback stay untouched.
sync
echo 3 > /proc/sys/vm/drop_caches
"""

REBOOT_SH = """#!/bin/sh
exec /usr/bin/systemctl reboot
"""

POWEROFF_SH = """#!/bin/sh
exec /usr/bin/systemctl poweroff
"""

SUDOERS = (
    "cast ALL=(root) NOPASSWD: "
    "/usr/local/sbin/castpanel-clean-memory, "
    "/usr/local/sbin/castpanel-reboot, "
    "/usr/local/sbin/castpanel-poweroff, "
    "/usr/local/sbin/castpanel-bt start, "
    "/usr/local/sbin/castpanel-bt stop\n"
)


def sudo(client, password, cmd, wait=3.0):
    stdin, stdout, stderr = client.exec_command(
        "sudo -S -p '' sh -c " + repr(cmd), get_pty=True, timeout=30)
    stdin.write(password + "\n")
    stdin.flush()
    time.sleep(wait)
    out = stdout.read().decode(errors="replace")
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="192.168.1.17")
    ap.add_argument("--user", default="cast")
    ap.add_argument("--password", default="cast")
    args = ap.parse_args()

    client = paramiko.SSHClient()
    client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    client.connect(args.host, username=args.user, password=args.password, timeout=10)
    try:
        sftp = client.open_sftp()
        sftp.putfo(__import__("io").BytesIO(CLEAN_SH.encode()), "/tmp/castpanel-clean-memory")
        sftp.putfo(__import__("io").BytesIO(REBOOT_SH.encode()), "/tmp/castpanel-reboot")
        sftp.putfo(__import__("io").BytesIO(POWEROFF_SH.encode()), "/tmp/castpanel-poweroff")
        sftp.putfo(__import__("io").BytesIO(SUDOERS.encode()), "/tmp/castpanel-sudoers")
        sftp.close()
        script = (
            "install -o root -g root -m 755 /tmp/castpanel-clean-memory "
            "/usr/local/sbin/castpanel-clean-memory && "
            "install -o root -g root -m 755 /tmp/castpanel-reboot "
            "/usr/local/sbin/castpanel-reboot && "
            "install -o root -g root -m 755 /tmp/castpanel-poweroff "
            "/usr/local/sbin/castpanel-poweroff && "
            "install -o root -g root -m 440 /tmp/castpanel-sudoers "
            "/etc/sudoers.d/castpanel && "
            "rm -f /tmp/castpanel-clean-memory /tmp/castpanel-reboot /tmp/castpanel-poweroff /tmp/castpanel-sudoers && "
            "visudo -cf /etc/sudoers.d/castpanel && echo SYSTEM_HELPERS_OK"
        )
        print(sudo(client, args.password, script, wait=5.0))
    finally:
        client.close()


if __name__ == "__main__":
    main()
