#!/usr/bin/env python3
"""Phase 1: unblock the Pi BT adapter and install bluez-alsa (A2DP bridge).

Idempotent. Runs apt with sudo over a PTY using the Pi account password.
"""
import argparse
import io
import time

import paramiko


def run(client, cmd, timeout=60):
    _, out, err = client.exec_command(cmd, timeout=timeout)
    return (out.read().decode(errors="replace"),
            err.read().decode(errors="replace"))


def sudo_script(client, password, script, wait=8.0):
    sftp = client.open_sftp()
    sftp.putfo(io.BytesIO(script.encode()), "/tmp/phase1.sh")
    sftp.close()
    stdin, stdout, _ = client.exec_command(
        "sudo -S -p '' sh /tmp/phase1.sh", get_pty=True, timeout=300)
    stdin.write(password + "\n")
    stdin.flush()
    time.sleep(wait)
    try:
        return stdout.read().decode(errors="replace")
    except Exception as ex:
        return "TIMEOUT %r" % ex


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="192.168.1.17")
    ap.add_argument("--user", default="cast")
    ap.add_argument("--password", default="cast")
    args = ap.parse_args()

    install_script = """#!/bin/sh
set -e
for r in /sys/class/rfkill/rfkill*; do
  if [ "$(cat $r/type)" = "bluetooth" ]; then
    echo 0 > $r/soft
    echo "unblocked $r soft=$(cat $r/soft)"
  fi
done
export DEBIAN_FRONTEND=noninteractive
if ! dpkg -s bluez-alsa-utils >/dev/null 2>&1; then
  apt-get install -y bluez-alsa-utils > /tmp/apt-bluealsa.log 2>&1
  echo "APT_INSTALLED"
else
  echo "APT_ALREADY_INSTALLED"
fi
tail -5 /tmp/apt-bluealsa.log 2>/dev/null || true
"""
    c = paramiko.SSHClient()
    c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    c.connect(args.host, username=args.user, password=args.password, timeout=10)
    try:
        print(sudo_script(c, args.password, install_script, wait=30.0))
        cmds = [
            ("power", "timeout 8 bluetoothctl power on 2>&1; "
                      "timeout 8 bluetoothctl show 2>&1 | grep -E 'Powered|PowerState|Alias'; "
                      "cat /sys/class/rfkill/rfkill0/soft"),
            ("pkgs", "dpkg -l bluez-alsa-utils libasound2-plugin-bluez 2>&1 | tail -3; "
                     "echo ---; dpkg -L bluez-alsa-utils 2>/dev/null | grep -E 'systemd|/bin/|\\.conf' | head -20; "
                     "echo ---; dpkg -L libasound2-plugin-bluez 2>/dev/null | tail -8; "
                     "echo ---; ls -l /var/lib/systemd/rfkill/ 2>&1"),
            ("unit", "systemctl list-unit-files --no-pager | grep -i bluealsa; "
                     "systemctl cat bluealsa 2>&1 | head -40; echo ---; "
                     "bluealsa --help 2>&1 | head -40"),
        ]
        for name, cmd in cmds:
            print("===== %s =====" % name)
            o, e = run(c, cmd)
            print(o.strip())
            if e.strip():
                print("[stderr]", e.strip()[:400])
    finally:
        c.close()


if __name__ == "__main__":
    main()
