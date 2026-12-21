#!/usr/bin/env python3
"""Deploy pi/receiverd.py to the CastPanel Pi and restart its service.

Keeps a timestamped backup beside receiverd.py. Uses paramiko and the Pi
account password for the remote sudo restart. Read/write only receiverd.py.
"""
import argparse
import sys
import time
from pathlib import Path

import paramiko


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="192.168.1.17")
    ap.add_argument("--user", default="cast")
    ap.add_argument("--password", default="cast")
    ap.add_argument("--src", default=str(Path(__file__).resolve().parents[1] / "pi" / "receiverd.py"))
    ap.add_argument("--extra", default=str(Path(__file__).resolve().parents[1] / "pi" / "iptv.py"))
    ap.add_argument("--remote", default="/home/cast/castpanel/receiverd.py")
    ap.add_argument("--restart", action="store_true")
    args = ap.parse_args()

    client = paramiko.SSHClient()
    client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    client.connect(args.host, username=args.user, password=args.password, timeout=10)
    try:
        sftp = client.open_sftp()
        sftp.put(args.src, args.remote + ".new")
        extra = Path(args.extra)
        remote_dir = args.remote.rsplit("/", 1)[0]
        remote_extra = remote_dir + "/" + extra.name
        if extra.exists():
            sftp.put(str(extra), remote_extra + ".new")
        sftp.close()
        stamp = time.strftime("%Y%m%d-%H%M%S")
        extra_cmd = ""
        if extra.exists():
            extra_cmd = (
                f"[ -f {remote_extra} ] && cp {remote_extra} {remote_extra}.bak-{stamp}; "
                f"mv {remote_extra}.new {remote_extra} && "
                f"python3 -m py_compile {remote_extra} && "
            )
        cmd = (
            f"cp {args.remote} {args.remote}.bak-{stamp} && "
            f"mv {args.remote}.new {args.remote} && "
            f"{extra_cmd}"
            f"python3 -m py_compile {args.remote} && echo COMPILE_OK"
        )
        _, out, err = client.exec_command(cmd, timeout=20)
        print(out.read().decode(errors="replace"), end="")
        e = err.read().decode(errors="replace")
        if e:
            print(e, file=sys.stderr)
        if not args.restart:
            return
        # Remote sudo needs a PTY; ask for the account password once.
        stdin, stdout, stderr = client.exec_command(
            "sudo -S systemctl restart castpanel-receiver", get_pty=True, timeout=20)
        stdin.write(args.password + "\n")
        stdin.flush()
        time.sleep(3)
        _, hout, _ = client.exec_command(
            "systemctl is-active castpanel-receiver; curl -s --max-time 3 http://127.0.0.1:8787/health",
            timeout=15)
        print(hout.read().decode(errors="replace"))
    finally:
        client.close()


if __name__ == "__main__":
    main()
