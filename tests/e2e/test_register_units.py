#!/usr/bin/env python3
"""
WH017 register unit tests: U01 (SDP emitter), U09 (ADTS header builder),
U10 (RTSP parser robustness), U07 (mpv argv safety), I02-source (no
createVirtualDisplay in audio path; AudioRecord only after startForeground).

Runs under pytest or plain python3. U10 needs the live Pi (env
CASTPANEL_PI_HOST, default 192.168.0.109) and skips when unreachable.
"""
import importlib.util
import itertools
import os
import re
import socket
import sys
import types
from pathlib import Path

HERE = Path(__file__).resolve().parent
RECEIVERD_PATH = HERE.parents[1] / "pi" / "receiverd.py"
ANDROID_CAPTURE = HERE.parents[1] / "android" / "app" / "src" / "main" / "java" / "app" / "castpanel" / "capture"
PI_HOST = os.environ.get("CASTPANEL_PI_HOST", "192.168.0.109")
RTSP_PORT = 8654


def load_receiverd():
    spec = importlib.util.spec_from_file_location("receiverd_under_test", RECEIVERD_PATH)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


# --------------------------------------------------------------------- U01

def test_u01_sdp_emitter_audio_only():
    mod = load_receiverd()
    handler = object.__new__(mod.RtspServer)
    handler.state = types.SimpleNamespace(rtp_port=50002)
    sdp = handler._sdp(48000).decode()
    assert "m=audio 50002 RTP/AVP 96" in sdp, sdp
    assert "a=rtpmap:96 MPEG4-GENERIC/48000/2" in sdp
    assert "mode=AAC-hbr" in sdp
    assert "sizelength=13;indexlength=3;indexdeltalength=3" in sdp
    assert "a=control:trackID=0" in sdp
    assert sdp.startswith("v=0\r\n")


# --------------------------------------------------------------------- U09

def _parse_adts(hdr):
    assert len(hdr) == 7
    sync = (hdr[0] << 4) | (hdr[1] >> 4)
    profile = (hdr[2] >> 6) & 3
    sf_index = (hdr[2] >> 2) & 15
    chan_config = ((hdr[2] & 1) << 2) | ((hdr[3] >> 7) & 1) << 1 | ((hdr[3] >> 6) & 1)
    frame_len = ((hdr[3] & 3) << 11) | (hdr[4] << 3) | ((hdr[5] >> 5) & 7)
    return sync, profile, sf_index, chan_config, frame_len


def test_u09_adts_header_builder():
    mod = load_receiverd()
    # Production path: stereo (config 2), 48 kHz (sf_index 3).
    for frame_len in (0, 1, 100, 255, 1024, 4096):
        hdr = mod._adts_header(frame_len, 3)
        sync, profile, sf, ch, flen = _parse_adts(hdr)
        assert sync == 0xFFF, hdr.hex()
        assert sf == 3, hdr.hex()
        assert ch == 2, f"channel_config={ch} hdr={hdr.hex()} (WH016 silent-audio bug)"
        assert flen == 7 + frame_len, hdr.hex()
    # Sample-rate index plumbing (44100 -> 4).
    _, _, sf, ch, _ = _parse_adts(mod._adts_header(50, 4))
    assert (sf, ch) == (4, 2)
    # Regression pin: exact bytes for a known frame (guards the MID-bit fix).
    assert mod._adts_header(100, 3).hex() == "fff14c800d7ffc"


# --------------------------------------------------------------------- U10

def _rtsp_exchange(raw: bytes, timeout=5):
    try:
        s = socket.create_connection((PI_HOST, RTSP_PORT), timeout=timeout)
    except OSError:
        return None  # Pi unreachable -> caller skips
    s.settimeout(timeout)
    try:
        s.sendall(raw)
        resp = b""
        try:
            while len(resp) < 8192:
                chunk = s.recv(4096)
                if not chunk:
                    break
                resp += chunk
                if b"\r\n\r\n" in resp:
                    break
        except (socket.timeout, ConnectionResetError):
            pass
        return resp.decode(errors="replace")
    finally:
        s.close()


def _pi_alive():
    return _rtsp_exchange(b"OPTIONS rtsp://x/stream RTSP/1.0\r\nCSeq: 1\r\n\r\n") is not None


def test_u10_rtsp_parser_robustness():
    if not _pi_alive():
        print("U10 skipped: Pi unreachable")
        return
    cases = {
        "bad method": b"FROBNICATE rtsp://x/stream RTSP/1.0\r\nCSeq: 1\r\n\r\n",
        "missing CSeq": b"OPTIONS rtsp://x/stream RTSP/1.0\r\n\r\n",
        "huge header": b"OPTIONS rtsp://x/stream RTSP/1.0\r\nCSeq: 1\r\nX-Pad: " + b"A" * 20000 + b"\r\n\r\n",
        "negative Content-Length": b"DESCRIBE rtsp://x/stream RTSP/1.0\r\nCSeq: 1\r\nAccept: application/sdp\r\nContent-Length: -5\r\n\r\n",
        "garbage before handshake": b"\x00\x01\x02not rtsp at all\r\n\r\n",
    }
    for name, raw in cases.items():
        resp = _rtsp_exchange(raw)
        first = resp.splitlines()[0] if resp else "<closed/no response>"
        # Every malformed input must NOT yield a plain 200 (400/close/timeout ok),
        # except negative Content-Length which may be ignored -> still must survive.
        if name != "negative Content-Length":
            assert " 200 " not in first, f"{name} unexpectedly OK: {first!r}"
        assert _pi_alive(), f"receiverd died after case {name!r}"
    # Next valid session works after all malformed inputs.
    resp = _rtsp_exchange(b"DESCRIBE rtsp://x/stream RTSP/1.0\r\nCSeq: 2\r\nAccept: application/sdp\r\n\r\n")
    assert resp and " 200 " in resp.splitlines()[0] and "MPEG4-GENERIC" in resp


# --------------------------------------------------------------------- U07

def test_u07_mpv_argv_no_shell_no_injection():
    src = RECEIVERD_PATH.read_text(encoding="utf-8")
    assert "shell=True" not in src
    # Audio mpv argv is a fixed list pinned to ALSA HDMI (WH016 A2).
    assert '"--ao=alsa"' in src and "alsa/plughw:CARD=vc4hdmi,DEV=0" in src
    # No string-formatted user input into subprocess argv: Popen call sites
    # pass list literals (cmd variables), never %-formatted commands.
    for m in re.finditer(r"Popen\(([^)]*)\)", src):
        assert "%" not in m.group(1).split(",")[0] or "cmd" in m.group(1)


# ------------------------------------------------------------------ I02-src

def test_i02_source_no_virtual_display_and_fgs_order():
    offenders = []
    for kt in ANDROID_CAPTURE.glob("*.kt"):
        if kt.name == "VideoCaptureService.kt":
            continue  # Lane C video (WH020) is the ONLY legal createVirtualDisplay user

        text = re.sub(r"//[^\n]*", "", kt.read_text(encoding="utf-8"))  # strip line comments
        if re.search(r"\.createVirtualDisplay\s*\(", text):
            offenders.append(kt.name)
    assert not offenders, f"createVirtualDisplay call sites: {offenders}"
    svc = (ANDROID_CAPTURE / "AudioCaptureService.kt").read_text(encoding="utf-8")
    assert svc.index("startForegroundNotification()") < svc.index("buildCaptureRecord("), \
        "AudioRecord must be created only after startForeground"


# --------------------------------------------------------------------- V01
# WH020: SDP video emission (H264/90000 PT96, sprop-parameter-sets).

def test_v01_sdp_video_and_av():
    mod = load_receiverd()
    handler = object.__new__(mod.RtspServer)
    handler.state = types.SimpleNamespace(rtp_port=50002)
    import base64 as _b64
    sps = _b64.b64encode(bytes.fromhex("6764001fac")).decode()
    pps = _b64.b64encode(bytes.fromhex("68ee06b2")).decode()
    sdp_v = handler._sdp(48000, "v", sps, pps).decode()
    assert "m=video 50004 RTP/AVP 96" in sdp_v, sdp_v
    assert "a=rtpmap:96 H264/90000" in sdp_v
    assert "packetization-mode=1" in sdp_v
    assert f"sprop-parameter-sets={sps},{pps}" in sdp_v
    assert "a=control:trackID=1" in sdp_v
    assert "m=audio" not in sdp_v
    sdp_av = handler._sdp(48000, "av", sps, pps).decode()
    assert "m=audio 50002 RTP/AVP 96" in sdp_av and "m=video 50004" in sdp_av
    sdp_a = handler._sdp(48000, "a").decode()
    assert "m=video" not in sdp_a  # audio-only unchanged (U01 regression)


# --------------------------------------------------------------------- V02
# WH020: RFC3984 H264 depacketizer (single / FU-A / STAP-A -> Annex-B AU).

_rtp_seq = itertools.count(1)


def _rtp(payload, seq=None, marker=False, pt=96):
    if seq is None:
        seq = next(_rtp_seq) & 0xFFFF
    hdr = bytearray(12)
    hdr[0] = 0x80
    hdr[1] = (0x80 if marker else 0) | pt
    hdr[2], hdr[3] = (seq >> 8) & 0xFF, seq & 0xFF
    return bytes(hdr) + payload


def test_v02_h264_depacketizer():
    mod = load_receiverd()
    dep = mod.H264Depacketizer()
    # single NAL units, AU flushed on marker
    assert dep.feed(_rtp(bytes.fromhex("6764001fac"))) == []
    out = dep.feed(_rtp(bytes.fromhex("684206b2"), marker=True))
    assert out == [bytes.fromhex("000000016764001fac00000001684206b2")], out
    # FU-A: SPS-sized IDR slice fragmented (header 0x65 -> ind 0x7c, hdr 0x85/0x45)
    dep2 = mod.H264Depacketizer()
    body = bytes(range(256)) * 4
    frag1 = bytes([0x7C, 0x85]) + body[:100]
    frag2 = bytes([0x7C, 0x45]) + body[100:]
    assert dep2.feed(_rtp(frag1)) == []
    out2 = dep2.feed(_rtp(frag2, marker=True))
    assert out2 == [b"\x00\x00\x00\x01" + bytes([0x65]) + body], out2[:1]
    # STAP-A: SPS+PPS in one packet
    dep3 = mod.H264Depacketizer()
    sps, pps = bytes.fromhex("6764001fac"), bytes.fromhex("68ee06b2")
    stap = bytes([0x78]) + len(sps).to_bytes(2, "big") + sps + len(pps).to_bytes(2, "big") + pps
    out3 = dep3.feed(_rtp(stap, marker=True))
    assert out3 == [b"\x00\x00\x00\x01" + sps + b"\x00\x00\x00\x01" + pps]
    # wrong PT ignored
    assert dep3.feed(_rtp(b"\x41\x00", pt=97)) == []


if __name__ == "__main__":
    fns = [v for k, v in sorted(globals().items()) if k.startswith("test_")]
    failed = 0
    for fn in fns:
        try:
            fn()
            print(f"PASS {fn.__name__}")
        except AssertionError as e:
            failed += 1
            print(f"FAIL {fn.__name__}: {e}")
    sys.exit(1 if failed else 0)
