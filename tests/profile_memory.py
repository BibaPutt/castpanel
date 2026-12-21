#!/usr/bin/env python3
"""CastPanel memory and health profiler for Android + Raspberry Pi.

Read-only sampler. Takes one sample per --interval for --duration seconds and
writes a CSV. Intended for 0/10/30/60/90/120-minute soak evidence.

Examples:
  python tests/profile_memory.py --duration 0
  python tests/profile_memory.py --duration 7200 --interval 60 \
      --out tests/results/memory-2h.csv

Pi access uses paramiko (same dependency as tests/e2e/test_p0_e2e.py).
Android sampling needs an attached device and adb on PATH, or --adb.
"""
import argparse
import csv
import json
import os
import re
import subprocess
import sys
import time
import urllib.request
from datetime import datetime
from pathlib import Path


PI_HEALTH = "http://127.0.0.1:8787/health"


def adb_run(adb, serial, *args, timeout=20):
    cmd = [adb]
    if serial:
        cmd += ["-s", serial]
    cmd += list(args)
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout).stdout or ""
    except Exception:
        return ""


def parse_meminfo_kb(text, key):
    m = re.search(r"^" + re.escape(key) + r":\s+(\d+)", text, re.M)
    return int(m.group(1)) if m else None


def parse_mb(line, key):
    m = re.search(re.escape(key) + r":\s+(\d+)", line)
    return round(int(m.group(1)) / 1024.0, 1) if m else None


def sample_android(adb, serial, package):
    out = {}
    mem = adb_run(adb, serial, "shell", "dumpsys", "meminfo", package)
    out["android_pss_mb"] = parse_mb(mem, "TOTAL PSS")
    out["android_java_heap_mb"] = parse_mb(mem, "Java Heap")
    out["android_native_heap_mb"] = parse_mb(mem, "Native Heap")
    m = re.search(r"TOTAL:\s+(\d+)", mem)
    out["android_total_pss_kb"] = int(m.group(1)) if m else None
    pid = adb_run(adb, serial, "shell", "pidof", package).strip().split()
    out["android_pid"] = pid[0] if pid else None
    if out["android_pid"]:
        th = adb_run(adb, serial, "shell", "ps", "-T", "-p", out["android_pid"])
        out["android_threads"] = max(0, len(th.strip().splitlines()) - 1)
        # fd count is often blocked by SELinux; keep None when unavailable.
        fds = adb_run(adb, serial, "shell", "ls", f"/proc/{out['android_pid']}/fd")
        out["android_fd"] = len(fds.strip().splitlines()) if fds.strip() else None
        cmdline = adb_run(adb, serial, "shell", "cat", f"/proc/{out['android_pid']}/cmdline")
        out["android_foreground"] = package in cmdline
    else:
        out["android_threads"] = None
        out["android_fd"] = None
        out["android_foreground"] = False
    return out


def ssh_sample(client):
    # One shell round-trip per sample; all commands are read-only.
    cmd = (
        "echo __HEALTH__; curl -s --max-time 3 " + PI_HEALTH + "; echo; "
        "echo __MEM__; free -k | sed -n '2,3p'; "
        "echo __PROC__; ps -eo pid=,ppid=,comm=,rss=,pcpu=; "
        "echo __PSS__; "
        "for p in $(pgrep -x mpv) $(pgrep -x python3); do "
        "  echo PID=$p COMM=$(cat /proc/$p/comm 2>/dev/null); "
        "  grep -E '^(Rss|Pss):' /proc/$p/smaps_rollup 2>/dev/null; "
        "  grep '^Threads:' /proc/$p/status 2>/dev/null; "
        "  echo FDS=$(ls /proc/$p/fd 2>/dev/null | wc -l); "
        "done; "
        "echo __THROTTLE__; vcgencmd get_throttled 2>/dev/null; "
        "echo __TEMP__; vcgencmd measure_temp 2>/dev/null; "
        "echo __UPTIME__; cat /proc/uptime"
    )
    _, stdout, _ = client.exec_command(cmd, timeout=16)
    return stdout.read().decode("utf-8", "replace")


def parse_pi(text):
    out = {}
    health = {}
    m = re.search(r"__HEALTH__\s*(.*?)\s*__MEM__", text, re.S)
    if m:
        line = m.group(1).strip()
        try:
            health = json.loads(line)
        except ValueError:
            health = {}
    out["pi_health_ok"] = bool(health.get("ok"))
    out["pi_screen"] = health.get("screen")
    out["pi_phase"] = health.get("phase")
    out["pi_casting"] = health.get("state")
    out["pi_ambient_enabled"] = health.get("ambientEnabled")
    out["pi_ambient_photos"] = health.get("ambientPhotos")
    out["pi_mpv_pid"] = health.get("mpvPid")
    pi_stats = health.get("piStats") or {}
    out["pi_cpu_pct"] = pi_stats.get("cpuPercent")
    out["pi_temp_c"] = pi_stats.get("cpuTempC")
    out["pi_load1"] = pi_stats.get("load1")
    out["pi_mem_used_pct"] = pi_stats.get("memUsedPercent")
    out["pi_throttled_hex"] = (
        "0x%x" % pi_stats["throttled"]
        if isinstance(pi_stats.get("throttled"), int) else None
    )

    mem = re.search(r"__MEM__\s*(.*?)\s*__PROC__", text, re.S)
    if mem:
        for line in mem.group(1).strip().splitlines():
            parts = line.split()
            if len(parts) >= 4 and parts[0] == "Mem:":
                total, used, free = int(parts[1]), int(parts[2]), int(parts[3])
                out["pi_mem_total_mb"] = round(total / 1024.0, 1)
                out["pi_mem_used_mb"] = round(used / 1024.0, 1)
                out["pi_mem_free_mb"] = round(free / 1024.0, 1)
            elif len(parts) >= 3 and parts[0] == "Swap:":
                out["pi_swap_used_mb"] = round(int(parts[1]) / 1024.0, 1)

    procs = re.search(r"__PROC__\s*(.*?)\s*__PSS__", text, re.S)
    mpv_count = 0
    children = []
    if procs:
        for line in procs.group(1).strip().splitlines():
            parts = line.split()
            if len(parts) >= 5:
                pid, ppid, comm, rss, cpu = parts[0], parts[1], parts[2], parts[3], parts[4]
                if comm == "mpv":
                    mpv_count += 1
                    out["pi_mpv_rss_mb"] = round(int(rss) / 1024.0, 1)
                    out["pi_mpv_cpu_pct"] = float(cpu)
                elif comm in ("ffmpeg", "ffprobe"):
                    children.append(f"{comm}:{pid}")
    out["pi_mpv_count"] = mpv_count
    out["pi_media_children"] = ",".join(children)

    pss = re.search(r"__PSS__\s*(.*?)\s*__THROTTLE__", text, re.S)
    if pss:
        cur = None
        for line in pss.group(1).splitlines():
            if line.startswith("PID="):
                cur = line
            elif line.startswith("Rss:") and cur:
                rss_mb = round(int(line.split()[1]) / 1024.0, 1)
                if "COMM=mpv" in cur:
                    out["pi_mpv_rss_smaps_mb"] = rss_mb
                elif "COMM=python3" in cur:
                    out["pi_receiverd_rss_mb"] = rss_mb
            elif line.startswith("Pss:") and cur:
                pss_mb = round(int(line.split()[1]) / 1024.0, 1)
                if "COMM=mpv" in cur:
                    out["pi_mpv_pss_mb"] = pss_mb
                elif "COMM=python3" in cur:
                    out["pi_receiverd_pss_mb"] = pss_mb
            elif line.startswith("Threads:") and cur:
                if "COMM=mpv" in cur:
                    out["pi_mpv_threads"] = int(line.split()[1])
                elif "COMM=python3" in cur:
                    out["pi_receiverd_threads"] = int(line.split()[1])
            elif line.startswith("FDS=") and cur:
                if "COMM=mpv" in cur:
                    out["pi_mpv_fd"] = int(line.split("=", 1)[1])
                elif "COMM=python3" in cur:
                    out["pi_receiverd_fd"] = int(line.split("=", 1)[1])

    thr = re.search(r"__THROTTLE__\s*(.*?)\s*__TEMP__", text, re.S)
    if thr and "throttled=" in thr.group(1):
        out["pi_throttled_hex"] = thr.group(1).strip().split("throttled=", 1)[1].strip()
    temp = re.search(r"__TEMP__\s*(.*?)\s*__UPTIME__", text, re.S)
    if temp:
        m = re.search(r"temp=([0-9.]+)", temp.group(1))
        if m:
            out["pi_temp_c"] = float(m.group(1))
    up = re.search(r"__UPTIME__\s*([0-9.]+)", text)
    if up:
        out["pi_uptime_s"] = round(float(up.group(1)), 1)
    return out


def main():
    here = Path(__file__).resolve().parent
    ap = argparse.ArgumentParser(description="CastPanel Android + Pi memory profiler")
    ap.add_argument("--pi-host", default=os.environ.get("CASTPANEL_PI_HOST", "192.168.1.17"))
    ap.add_argument("--pi-user", default=os.environ.get("CASTPANEL_PI_USER", "cast"))
    ap.add_argument("--pi-pass", default=os.environ.get("CASTPANEL_PI_PASS", "cast"))
    ap.add_argument("--serial", default=os.environ.get("CASTPANEL_SERIAL", ""))
    ap.add_argument("--package", default="app.castpanel")
    ap.add_argument("--adb", default=os.environ.get("ADB", "adb"))
    ap.add_argument("--duration", type=int, default=0, help="seconds; 0 = one sample")
    ap.add_argument("--interval", type=int, default=30)
    ap.add_argument("--out", default="")
    ap.add_argument("--skip-pi", action="store_true")
    ap.add_argument("--skip-android", action="store_true")
    args = ap.parse_args()

    ts = datetime.now().strftime("%Y%m%d-%H%M%S")
    out_path = Path(args.out) if args.out else here / "results" / f"memory-{ts}.csv"
    out_path.parent.mkdir(parents=True, exist_ok=True)

    client = None
    if not args.skip_pi:
        import paramiko
        client = paramiko.SSHClient()
        client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
        client.connect(args.pi_host, username=args.pi_user, password=args.pi_pass, timeout=10)

    rows = []
    start = time.time()
    try:
        while True:
            elapsed = round(time.time() - start, 1)
            row = {"elapsed_s": elapsed, "captured_at": datetime.now().isoformat(timespec="seconds")}
            if not args.skip_android:
                try:
                    row.update(sample_android(args.adb, args.serial, args.package))
                except Exception as exc:
                    row["android_error"] = repr(exc)
            if not args.skip_pi and client is not None:
                try:
                    row.update(parse_pi(ssh_sample(client)))
                except Exception as exc:
                    row["pi_error"] = repr(exc)
            if not rows:
                fieldnames = list(row.keys())
            else:
                for k in row:
                    if k not in fieldnames:
                        fieldnames.append(k)
            rows.append(row)
            with open(out_path, "w", newline="", encoding="utf-8") as fh:
                w = csv.DictWriter(fh, fieldnames=fieldnames, extrasaction="ignore")
                w.writeheader()
                w.writerows(rows)
            print(
                f"t={elapsed:.0f}s android_pss={row.get('android_pss_mb')}MB "
                f"pi_used={row.get('pi_mem_used_mb')}/{row.get('pi_mem_total_mb')}MB "
                f"mpv_rss={row.get('pi_mpv_rss_smaps_mb') or row.get('pi_mpv_rss_mb')}MB "
                f"recv_rss={row.get('pi_receiverd_rss_mb')}MB "
                f"mpv_count={row.get('pi_mpv_count')} screen={row.get('pi_screen')} "
                f"phase={row.get('pi_phase')} thr={row.get('pi_throttled_hex')}",
                flush=True,
            )
            if args.duration <= 0 or time.time() - start >= args.duration:
                break
            time.sleep(max(1, args.interval))
    finally:
        if client is not None:
            client.close()
    print(f"wrote {out_path} ({len(rows)} samples)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
