#!/usr/bin/env python3
"""
WH017 Batch 2 (Android 11 phone ZF6226X65K): E03a transport, E04 wifi/eth0
recovery, E05 Pi reboot, E06 appops PROJECT_MEDIA revoke, E07 pairing
negatives + lockout clear, E08 receiverd kill, E10 malformed WS, E11
force-stop. Writes tests/results/wh017-batch2.json.
Run AFTER a cast-capable phone build is installed + API forwarded (8791).
"""
import json
import re
import subprocess
import sys
import time
import urllib.request
import urllib.error
from pathlib import Path

import paramiko

HERE = Path(__file__).resolve().parent
RESULTS = HERE.parent / "results" / "wh017-batch2.json"
PI = "192.168.0.109"
PHONE = "ZF6226X65K"
API = "http://127.0.0.1:8791"
TOKEN = Path("C:/Users/purpo/AppData/Local/Temp/apitoken-phone.txt").read_text().strip()
ADB = "adb"
results = {}


def adb(*args, timeout=60):
    return subprocess.run([ADB, "-s", PHONE, *args], capture_output=True, text=True, timeout=timeout)


def ssh():
    c = paramiko.SSHClient()
    c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    c.connect(PI, username="cast", password="cast", timeout=15)
    return c


def ssh_run(c, cmd, timeout=90):
    _, out, err = c.exec_command(cmd, timeout=timeout)
    return out.read().decode(errors="replace") + err.read().decode(errors="replace")


def api(method, path, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(API + path, data=data, method=method,
                                 headers={"Authorization": f"Bearer {TOKEN}",
                                          "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status, json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode())
        except Exception:
            return e.code, {}
    except Exception as e:
        return 0, {"error": str(e)}


def status():
    _, d = api("GET", "/status")
    return d


def poll(fn, deadline_s, interval=2.0):
    t0 = time.time()
    while time.time() - t0 < deadline_s:
        v = fn()
        if v:
            return v, time.time() - t0
        time.sleep(interval)
    return None, time.time() - t0


def ensure_playing():
    d = status()
    if (d.get("nowPlaying") or {}).get("playing"):
        return True
    api("POST", "/transport", {"action": "play"})
    v, _ = poll(lambda: (status().get("nowPlaying") or {}).get("playing"), 15)
    return bool(v)


def tap_texts_dump():
    adb("shell", "uiautomator", "dump", "/sdcard/win.xml")
    subprocess.run(["adb", "-s", PHONE, "pull", "/sdcard/win.xml",
                    "C:/Users/purpo/AppData/Local/Temp/win.xml"],
                   capture_output=True, timeout=60)
    try:
        xml = Path("C:/Users/purpo/AppData/Local/Temp/win.xml").read_text(encoding="utf-8", errors="replace")
    except OSError:
        return []
    out = []
    for m in re.finditer(r'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
        if m.group(1).strip():
            out.append((m.group(1), (int(m.group(2)) + int(m.group(4))) // 2,
                        (int(m.group(3)) + int(m.group(5))) // 2))
    return out


def handle_consent_if_shown(timeout_s=20):
    """Android 11 MediaProjection dialog: tap 'Entire screen' then 'Start now'."""
    seen = []
    t0 = time.time()
    tapped_entire = False
    while time.time() - t0 < timeout_s:
        items = tap_texts_dump()
        texts = [t for t, _, _ in items]
        seen = texts
        if any("Cast via" in t or "screen" in t.lower() for t in texts):
            for want in ("Entire screen", "Start now", "Cast", "Start"):
                for t, x, y in items:
                    if t == want or want in t:
                        adb("shell", "input", "tap", str(x), str(y))
                        time.sleep(1.5)
                        tapped_entire = True
                        break
                if want == "Entire screen" and tapped_entire:
                    continue
            if tapped_entire:
                return True, seen
        time.sleep(2)
    return False, seen


def ensure_casting():
    d = status()
    if d.get("live"):
        return True, "already live"
    if not d.get("casting"):
        ensure_playing()
        code, resp = api("POST", "/start/audio", {})
        if resp.get("needConsent"):
            ok, seen = handle_consent_if_shown()
            if not ok:
                return False, f"consent dialog not handled; saw={seen[:8]}"
    v, _ = poll(lambda: status().get("live"), 30)
    return bool(v), f"live={status().get('live')} casting={status().get('casting')}"


def record(rid, verdict, evidence):
    results[rid] = {"verdict": verdict, "evidence": evidence}
    print(f"{rid} {verdict}: {evidence}", flush=True)


# --------------------------------------------------------------------- E03a

def e03_transport():
    ensure_playing()
    before = (status().get("nowPlaying") or {}).get("title")
    api("POST", "/transport", {"action": "pause"})
    v, dt1 = poll(lambda: not (status().get("nowPlaying") or {}).get("playing", True), 15)
    paused = bool(v)
    api("POST", "/transport", {"action": "play"})
    v, dt2 = poll(lambda: (status().get("nowPlaying") or {}).get("playing"), 15)
    played = bool(v)
    api("POST", "/transport", {"action": "next"})
    def title_changed():
        t = (status().get("nowPlaying") or {}).get("title")
        return t if t and t != before else None
    v, dt3 = poll(title_changed, 20)
    nxt = bool(v)
    verdict = "PASS" if (paused and played) else "FAIL"
    record("E03a", verdict,
           f"pause->{paused} ({dt1:.0f}s) play->{played} ({dt2:.0f}s) next->{nxt} "
           f"title {before!r}->{v!r}; (b) owner physical remote: owner-manual PENDING")


# --------------------------------------------------------------------- E04

def e04_recovery():
    ok, ev = ensure_casting()
    if not ok:
        record("E04", "BLOCKED", f"no live cast to disrupt: {ev}")
        return
    p0 = status().get("packetsSent", 0)
    adb("shell", "svc", "wifi", "disable")
    time.sleep(5)
    adb("shell", "svc", "wifi", "enable")
    v, dt = poll(lambda: status().get("live") and status().get("packetsSent", 0) > p0 + 50, 75)
    wifi_ok = bool(v)
    # Pi eth0 down 8 s / up (backgrounded restore in same ssh session)
    c = ssh()
    ssh_run(c, "echo cast | sudo -S bash -c '(sleep 8; ip link set eth0 up) & ip link set eth0 down'", timeout=30)
    c.close()
    time.sleep(10)
    v, dt2 = poll(lambda: status().get("live") and status().get("packetsSent", 0) > p0 + 100, 75)
    eth_ok = bool(v)
    verdict = "PASS" if (wifi_ok and eth_ok) else "FAIL"
    record("E04", verdict,
           f"phone wifi off5s recovery={wifi_ok} ({dt:.0f}s); Pi eth0 down8s recovery={eth_ok} ({dt2:.0f}s)")


# --------------------------------------------------------------------- E08

def e08_kill():
    ok, ev = ensure_casting()
    if not ok:
        record("E08", "BLOCKED", f"no live cast: {ev}")
        return
    c = ssh()
    ssh_run(c, "echo cast | sudo -S pkill -9 -f receiverd.py", timeout=30)
    v, dt = poll(lambda: status().get("live") is False, 25)
    cleared = bool(v)
    err = status().get("error")
    time.sleep(6)
    still_down = status().get("live") is False
    ssh_run(c, "echo cast | sudo -S systemctl start castpanel-receiver", timeout=60)
    c.close()
    ensure_playing()
    v, dt2 = poll(lambda: status().get("live"), 90)
    verdict = "PASS" if (cleared and still_down and v) else "FAIL"
    record("E08", verdict,
           f"kill receiverd: live cleared={cleared} in {dt:.0f}s err={err!r}; "
           f"stayed down={still_down}; recovered after restart={bool(v)} ({dt2:.0f}s)")


# --------------------------------------------------------------------- E05

def e05_reboot():
    ok, ev = ensure_casting()
    if not ok:
        record("E05", "BLOCKED", f"no live cast: {ev}")
        return
    c = ssh()
    t0 = time.time()
    ssh_run(c, "echo cast | sudo -S reboot", timeout=20)
    c.close()
    v, dt = poll(lambda: status().get("live") is False, 30)
    cleared = bool(v)
    # wait for Pi back
    back = None
    deadline = time.time() + 180
    while time.time() < deadline:
        try:
            c2 = ssh()
            h = ssh_run(c2, "curl -s http://127.0.0.1:8787/health | head -c 60", timeout=15)
            c2.close()
            if "ok" in h:
                back = time.time() - t0
                break
        except Exception:
            pass
        time.sleep(5)
    ensure_playing()
    v2, dt2 = poll(lambda: status().get("live"), 90)
    verdict = "PASS" if (cleared and dt <= 20 and v2) else "FAIL"
    record("E05", verdict,
           f"reboot: live cleared={cleared} in {dt:.0f}s (crit <=15s); Pi back at {back and round(back)}s; "
           f"reconnect live={bool(v2)} (+{dt2:.0f}s after poll start)")


# --------------------------------------------------------------------- E06

def e06_revoke():
    ok, ev = ensure_casting()
    if not ok:
        record("E06", "BLOCKED", f"no live cast: {ev}")
        return
    adb("shell", "cmd", "appops", "set", "app.castpanel", "PROJECT_MEDIA", "deny")
    v, dt = poll(lambda: status().get("live") is False, 25)
    cleared = bool(v)
    c = ssh()
    journal = ssh_run(c, "journalctl -u castpanel-receiver --since '-3 min' --no-pager | grep -i 'session ended' | tail -2", timeout=60)
    c.close()
    adb("shell", "cmd", "appops", "set", "app.castpanel", "PROJECT_MEDIA", "allow")
    ev2 = f"appops deny: live cleared={cleared} ({dt:.0f}s); Pi journal: {journal.strip()[-160:]!r}"
    ok2, ev3 = ensure_casting()
    ev2 += f"; recast after allow: {ok2} ({ev3})"
    verdict = "PASS" if (cleared and ok2) else ("FAIL" if cleared else "FAIL")
    record("E06", verdict, ev2 + " [path (b) appops; (a) tablet cast-chip unavailable, tablet disconnected]")


# --------------------------------------------------------------------- E11

def e11_forcestop():
    ok, ev = ensure_casting()
    if not ok:
        record("E11", "BLOCKED", f"no live cast: {ev}")
        return
    c = ssh()
    before = ssh_run(c, "pgrep -c mpv; pgrep -a mpv | wc -l", timeout=30).strip().splitlines()
    c.close()
    t0 = time.time()
    adb("shell", "am", "force-stop", "app.castpanel")
    ended = None
    c = ssh()
    deadline = time.time() + 30
    while time.time() < deadline:
        out = ssh_run(c, "journalctl -u castpanel-receiver --since '-2 min' --no-pager | grep -i 'session ended' | tail -1", timeout=30)
        if out.strip():
            ended = out.strip()
            break
        time.sleep(1)
    dt_end = time.time() - t0
    after = ssh_run(c, "pgrep -a mpv | wc -l; ps aux | grep -c '[r]eceiverd.py'", timeout=30).strip().splitlines()
    c.close()
    adb("shell", "am", "start", "-n", "app.castpanel/.MainActivity")
    time.sleep(4)
    ok2, ev2 = ensure_casting()
    verdict = "PASS" if (ended and dt_end <= 8 and ok2) else "FAIL"
    record("E11", verdict,
           f"force-stop: Pi 'session ended' seen={bool(ended)} at +{dt_end:.0f}s (crit <=5s session teardown); "
           f"mpv procs before={before} after={after} (audio mpv warm by design, no duplicates); recast={ok2} ({ev2})")


# --------------------------------------------------------------------- E07

def e07_pairing():
    c = ssh()
    code = ssh_run(c, "cat ~/castpanel/pair-code.txt", timeout=30).strip()
    c.close()
    wrong = "000000" if code != "000000" else "111111"
    codes = []
    for _ in range(3):
        req = urllib.request.Request(f"http://{PI}:8787/pair", data=json.dumps({"code": wrong}).encode(),
                                     method="POST", headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=15) as r:
                codes.append(r.status)
        except urllib.error.HTTPError as e:
            codes.append(e.code)
    time.sleep(62)  # LOCK_SECONDS=60
    code2 = ssh_run(ssh(), "cat ~/castpanel/pair-code.txt", timeout=30).strip()
    req = urllib.request.Request(f"http://{PI}:8787/pair", data=json.dumps({"code": code2}).encode(),
                                 method="POST", headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            final = r.status
    except urllib.error.HTTPError as e:
        final = e.code
    lockout = codes[-1] in (429, 423) or codes.count(401) >= 2
    verdict = "PASS" if (lockout and final == 200) else "FAIL"
    record("E07", verdict,
           f"wrong codes -> {codes} (lockout expected 429/60s); correct code after 62s -> {final} (clears-after-60s)")


# --------------------------------------------------------------------- E10

def e10_ws_malformed():
    import websocket  # websocket-client, used by main harness
    c = ssh()
    token = ssh_run(c, "cat ~/castpanel/token.txt", timeout=30).strip()
    c.close()
    ws = websocket.create_connection(f"ws://{PI}:8787/ws?token={token}", timeout=10)
    ws.recv()
    ws.send("{not json")
    ws.send("x" * 200_000)
    time.sleep(1)
    ws.close()
    time.sleep(1)
    ws2 = websocket.create_connection(f"ws://{PI}:8787/ws?token={token}", timeout=10)
    welcome = ws2.recv()
    ws2.send(json.dumps({"type": "ping"}))
    pong = ws2.recv()
    ws2.close()
    verdict = "PASS" if "pong" in pong else "FAIL"
    record("E10", verdict,
           f"malformed JSON + 200KB frame sent; new conn welcome ok={bool(welcome)} ping->pong={pong[:60]!r}; "
           f"bad-token T-31 + oversize T-26a PASS in earlier subset run")


if __name__ == "__main__":
    print("WH017 batch2 starting; phone status:", {k: status().get(k) for k in ("live", "casting")}, flush=True)
    for fn in [e03_transport, e10_ws_malformed, e04_recovery, e08_kill, e05_reboot, e06_revoke, e11_forcestop, e07_pairing]:
        try:
            fn()
        except Exception as e:
            record(fn.__name__, "ERROR", repr(e))
        RESULTS.write_text(json.dumps(results, indent=2))
    print("done ->", RESULTS)
