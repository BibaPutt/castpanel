#!/usr/bin/env python3
"""Small admin helper for Pi Bluetooth phases.

Usage:
  pi_bt_admin.py --cmd "shell command" [--cmd ...]      # run as cast
  pi_bt_admin.py --root-file path.sh                    # run a local script as root
"""
import argparse
import io
import time

import paramiko


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="192.168.1.17")
    ap.add_argument("--user", default="cast")
    ap.add_argument("--password", default="cast")
    ap.add_argument("--cmd", action="append", default=[])
    ap.add_argument("--root-file")
    ap.add_argument("--wait", type=float, default=6.0)
    args = ap.parse_args()

    c = paramiko.SSHClient()
    c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    c.connect(args.host, username=args.user, password=args.password, timeout=10)
    try:
        if args.root_file:
            with open(args.root_file, "r", encoding="utf-8") as fh:
                script = fh.read()
            sftp = c.open_sftp()
            sftp.putfo(io.BytesIO(script.encode()), "/tmp/castpanel-admin.sh")
            sftp.close()
            stdin, stdout, _ = c.exec_command(
                "sudo -S -p '' sh /tmp/castpanel-admin.sh",
                get_pty=True, timeout=180)
            stdin.write(args.password + "\n")
            stdin.flush()
            time.sleep(args.wait)
            try:
                print(stdout.read().decode(errors="replace"))
            except Exception as ex:
                print("ROOT_READ_TIMEOUT", ex)
        for cmd in args.cmd:
            print("===== %s =====" % cmd)
            _, out, err = c.exec_command(cmd, timeout=60)
            print(out.read().decode(errors="replace").strip())
            e = err.read().decode(errors="replace").strip()
            if e:
                print("[stderr]", e[:500])
    finally:
        c.close()


if __name__ == "__main__":
    main()
