#!/usr/bin/env python3
"""CastPanel Live TV catalogue + stream helpers (stdlib only).

Pattern reference (ideas, no code copied): vichu259/prism-tv (MIT) —
line-by-line M3U parsing, fallback order, friendly error text and
playlist freshness. All code in this file is original CastPanel work.

What lives here:
  - Catalogue: SQLite mirror of iptv-org data (daily refresh with
    ETag/Last-Modified) plus user M3U playlists, filter search,
    My TV, facets (countries / categories / languages).
  - HLS: master playlist parser + "best for this Pi" ranking
    (<=1080p, H.264 preferred, <=30 fps).
  - Website resolver: direct media files, generic page/embed scraping
    (iframes + packed JWPlayer + HLS validation), or yt-dlp JSON.
"""
import hashlib
import html as _html
import json
import os
import re
import shutil
import sqlite3
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

API_BASE = "https://iptv-org.github.io/api/"
FILES = {
    "channels": "channels.json",
    "feeds": "feeds.json",
    "streams": "streams.json",
    "logos": "logos.json",
    "categories": "categories.json",
    "countries": "countries.json",
    "languages": "languages.json",
}
CATALOGUE_TTL = 24 * 3600
UA_API = "CastPanel/1.0 (Raspberry Pi receiver)"
UA_STREAM = ("Mozilla/5.0 (Linux; Android 10; CastPanel) AppleWebKit/537.36 "
             "(KHTML, like Gecko) Chrome/120.0 Safari/537.36")
DIRECT_EXTS = (".m3u8", ".mp4", ".webm", ".mkv", ".ts", ".mov", ".m4v",
               ".mp3", ".aac", ".m4a", ".ogg", ".flac")


def log_default(*args):
    pass


def default_data_dir():
    for cand in ("/var/lib/castpanel", os.path.expanduser("~/castpanel")):
        try:
            os.makedirs(cand, exist_ok=True)
            if os.access(cand, os.W_OK):
                return cand
        except OSError:
            continue
    return os.path.expanduser("~/castpanel")


def media_dir():
    for cand in ("/var/lib/castpanel/media",
                 os.path.expanduser("~/castpanel/media")):
        try:
            os.makedirs(cand, exist_ok=True)
            if os.access(cand, os.W_OK):
                return cand
        except OSError:
            continue
    return os.path.expanduser("~/castpanel/media")


# ---------------------------------------------------------------- HTTP

def http_get(url, headers=None, timeout=20):
    """GET -> (status, headers_dict, body_bytes). 304 is returned as status."""
    hdrs = {"User-Agent": UA_API}
    hdrs.update(headers or {})
    req = urllib.request.Request(url, headers=hdrs)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            rh = {k.lower(): v for k, v in resp.headers.items()}
            return resp.status, rh, resp.read()
    except urllib.error.HTTPError as exc:
        if exc.code == 304:
            return 304, {}, b""
        raise


# ---------------------------------------------------------------- M3U

_ATTR_RE = re.compile(r'([A-Za-z0-9_-]+)="([^"]*)"')
_HLS_ATTR_RE = re.compile(r'([A-Z0-9-]+)=("[^"]*"|[^,]*)')


def _extinf_name(line):
    """Channel title = text after the last comma outside quotes."""
    colon = line.find(":")
    i = colon + 1 if colon >= 0 else 0
    in_str = False
    last_quote = -1
    for j in range(i, len(line)):
        ch = line[j]
        if ch == '"':
            in_str = not in_str
            last_quote = j
    start = last_quote + 1 if last_quote > colon else i
    comma = line.find(",", start)
    return line[comma + 1:].strip() if comma >= 0 else ""


def _split_pipe_headers(line):
    """Kodi style `url|User-Agent=..&Referer=..` -> (url, headers dict)."""
    if "|" not in line:
        return line, {}
    url, opts = line.split("|", 1)
    hdrs = {}
    for part in re.split(r"[&|]", opts):
        if "=" not in part:
            continue
        key, val = part.split("=", 1)
        key = key.strip().lower()
        if key in ("user-agent", "user_agent", "ua"):
            hdrs["user-agent"] = val.strip()
        elif key in ("referer", "referrer", "http-referrer", "http-referer",
                     "http_referrer"):
            hdrs["referer"] = val.strip()
    return url.strip(), hdrs


def _parse_header_blob(text, pending):
    for part in re.split(r"[&|]", text):
        if "=" not in part:
            continue
        key, val = part.split("=", 1)
        key = key.strip().lower()
        if key in ("user-agent", "user_agent", "http-user-agent"):
            pending["ua"] = val.strip()
        elif key in ("referer", "referrer", "http-referrer",
                     "http-referer"):
            pending["ref"] = val.strip()


def parse_m3u(lines):
    """Yield channel dicts from any text iterable (bytes or str lines).

    Tolerates BOM, CRLF, missing #EXTM3U, EXTINF without attributes,
    #EXTGRP, #EXTVLCOPT / #KODIPROP header lines, Kodi pipe headers and
    plain URL lists.
    """
    pending = None
    grp = None
    for raw in lines:
        if isinstance(raw, bytes):
            raw = raw.decode("utf-8", "replace")
        line = raw.lstrip("\ufeff").strip()
        if not line:
            continue
        up = line.upper()
        if up.startswith("#EXTINF"):
            attrs = {k.lower(): v for k, v in _ATTR_RE.findall(line)}
            name = _extinf_name(line) or attrs.get("tvg-name") or ""
            pending = {"name": name, "attrs": attrs, "ua": "", "ref": ""}
            grp = None
            continue
        if up.startswith("#EXTGRP:"):
            grp = line.split(":", 1)[1].strip()
            continue
        if up.startswith("#EXTVLCOPT:") or up.startswith("#KODIPROP:"):
            if pending is not None:
                body = line.split(":", 1)[1].strip()
                low = body.lower()
                if low.startswith("inputstream.adaptive.stream_headers="):
                    _parse_header_blob(
                        body.split("=", 1)[1], pending)
                else:
                    _parse_header_blob(body, pending)
            continue
        if line.startswith("#"):
            continue
        if not line.lower().startswith(("http://", "https://", "rtmp://",
                                        "rtsp://", "udp://")):
            continue
        url, hdr = _split_pipe_headers(line)
        if pending is None:
            pending = {"name": "", "attrs": {}, "ua": "", "ref": ""}
        attrs = pending["attrs"]
        group = (attrs.get("group-title") or grp or "").strip()
        yield {
            "name": (pending["name"] or attrs.get("tvg-name")
                     or attrs.get("tvg-id")
                     or os.path.basename(urllib.parse.urlsplit(url).path)
                     or "Channel"),
            "url": url,
            "group": group,
            "tvg_id": attrs.get("tvg-id", ""),
            "tvg_logo": attrs.get("tvg-logo", ""),
            "user_agent": pending["ua"] or hdr.get("user-agent", ""),
            "referrer": pending["ref"] or hdr.get("referer", ""),
        }
        pending = None
        grp = None


# ---------------------------------------------------------------- HLS

def is_hls_url(url, content_type=""):
    p = urllib.parse.urlsplit(url).path.lower()
    return (p.endswith(".m3u8") or "m3u8" in url.lower()
            or "mpegurl" in (content_type or "").lower())


def parse_master_playlist(text, base_url):
    variants = []
    pending = None
    for raw in text.splitlines():
        line = raw.strip()
        if line.upper().startswith("#EXT-X-STREAM-INF:"):
            attrs = {}
            for k, v in _HLS_ATTR_RE.findall(
                    line.split(":", 1)[1] if ":" in line else ""):
                attrs[k.upper()] = v.strip().strip('"')
            pending = attrs
            continue
        if not line or line.startswith("#"):
            continue
        if pending is None:
            continue
        url = urllib.parse.urljoin(base_url, line)
        res = pending.get("RESOLUTION", "")
        m = re.match(r"(\d+)x(\d+)", res or "")
        w, h = (int(m.group(1)), int(m.group(2))) if m else (0, 0)
        try:
            bw = int(pending.get("BANDWIDTH")
                     or pending.get("AVERAGE-BANDWIDTH") or 0)
        except ValueError:
            bw = 0
        try:
            fps = float(pending.get("FRAME-RATE") or 0)
        except ValueError:
            fps = 0.0
        variants.append({
            "url": url, "width": w, "height": h, "bandwidth": bw,
            "fps": fps, "codecs": pending.get("CODECS", ""),
        })
        pending = None
    return variants


def rank_variants(variants):
    """Best first for a Pi 3B+: fits <=1080p, H.264, <=30 fps, then height."""
    def score(v):
        h = int(v.get("height") or 0)
        codecs = (v.get("codecs") or "").lower()
        h264 = (not codecs) or ("avc" in codecs) or ("h264" in codecs)
        fps = float(v.get("fps") or 0)
        std = (fps <= 30.5) if fps > 0 else True
        fit = 1 if (h == 0 or h <= 1080) else 0
        return (fit, 1 if h264 else 0, 1 if std else 0,
                h if 0 < h <= 1080 else 0, int(v.get("bandwidth") or 0))

    return sorted(variants, key=score, reverse=True)


def hls_variants(url, user_agent="", referrer="", timeout=6):
    """Fetch a master playlist and return real variants ordered best-first."""
    if not url.startswith(("http://", "https://")):
        return []
    if not is_hls_url(url):
        return []
    headers = {"User-Agent": user_agent or UA_STREAM}
    if referrer:
        headers["Referer"] = referrer
    try:
        status, _hdrs, body = http_get(url, headers, timeout=timeout)
    except Exception:
        return []
    if status != 200:
        return []
    text = body[:512 * 1024].decode("utf-8", "replace")
    if "#EXT-X-STREAM-INF" not in text.upper():
        return []
    return rank_variants(parse_master_playlist(text, url))


# ---------------------------------------------------------------- website resolver

UA_BROWSER = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
              "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
_B62 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
_PACKED_RE = re.compile(
    r"eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\("
    r"'((?:\\.|[^'\\])*)',(\d+),(\d+),'((?:\\.|[^'\\])*)'\.split\('\|'\)", re.S)
_MEDIA_EXT_RE = r"\.(?:m3u8|mp4|webm|mkv|mov|m4v)(?:\?[^\s\"'<>\\]*)?"
_IFRAME_RE = re.compile(r"<iframe\b[^>]*>", re.I)
_IFRAME_ATTR_RE = re.compile(
    r"""(?:src|data-src|data-litespeed-src|data-lazy-src|data-original)"""
    r"""\s*=\s*["']([^"']+)["']""", re.I)
_IMG_SEG_RE = re.compile(r"\.(?:jpe?g|png|webp|gif)(?:\?|$)", re.I)


def _packed_int(word, base):
    """Dean Edwards packer word -> index (base 62/36/… alphabet)."""
    if not word or base < 2 or base > len(_B62):
        return None
    w = word if base > 36 else word.lower()
    digits = _B62[:base]
    n = 0
    for ch in w:
        pos = digits.find(ch)
        if pos < 0:
            return None
        n = n * base + pos
    return n


def _unpack_js(text, depth=0):
    """Expand eval(function(p,a,c,k,e,d)…) packed JS (JWPlayer embeds)."""
    if depth > 3 or "eval(function(p,a,c,k,e," not in text:
        return text
    out = [text]
    for m in _PACKED_RE.finditer(text):
        p = m.group(1)
        base = int(m.group(2))
        words = m.group(4).split("|")
        p = p.replace("\\'", "'").replace('\\"', '"').replace("\\\\", "\\")

        def rep(mm):
            idx = _packed_int(mm.group(0), base)
            if idx is None or idx >= len(words) or not words[idx]:
                return mm.group(0)
            return words[idx]

        out.append(re.sub(r"\b\w+\b", rep, p))
    return "\n".join(out)


def _fetch_page(url, referer="", timeout=10, limit=2 * 1024 * 1024):
    """GET an HTML page with browser headers -> (final_url, ctype, text)."""
    hdrs = {
        "User-Agent": UA_BROWSER,
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language": "en-US,en;q=0.9",
    }
    if referer:
        hdrs["Referer"] = referer
    try:
        req = urllib.request.Request(url, headers=hdrs)
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read(limit)
            ctype = resp.headers.get("Content-Type", "")
            charset = resp.headers.get_content_charset() or "utf-8"
            return resp.geturl(), ctype, raw.decode(charset, "replace")
    except Exception:
        return None, "", ""


def _fetch_playlist(url, referer="", timeout=8):
    hdrs = {"User-Agent": UA_BROWSER}
    if referer:
        hdrs["Referer"] = referer
    try:
        req = urllib.request.Request(url, headers=hdrs)
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status != 200:
                return None
            return resp.read(2 * 1024 * 1024).decode("utf-8", "replace")
    except Exception:
        return None


def _page_title(text):
    m = re.search(
        r"""<meta[^>]+(?:property|name)=["']og:title["'][^>]+content=["']([^"']+)""",
        text, re.I)
    if not m:
        m = re.search(
            r"""<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["']og:title["']""",
            text, re.I)
    if not m:
        m = re.search(r"<title[^>]*>(.*?)</title>", text, re.I | re.S)
    if not m:
        return ""
    t = _html.unescape(re.sub(r"<[^>]+>", " ", m.group(1)))
    return re.sub(r"\s+", " ", t).strip()[:120]


def _page_iframes(text, base_url):
    out = []
    for tag in _IFRAME_RE.findall(text):
        for m in _IFRAME_ATTR_RE.finditer(tag):
            u = _html.unescape(m.group(1)).strip()
            if not u or u.startswith(("about:", "javascript:", "data:", "#")):
                continue
            if u.startswith("//"):
                u = "https:" + u
            u = urllib.parse.urljoin(base_url, u)
            if u.startswith(("http://", "https://")) and u not in out:
                out.append(u)
    return out


def _media_candidates(base_url, raw_html, unpacked):
    """Ordered candidate media URLs from a page + expanded JS."""
    blob = _html.unescape((raw_html + "\n" + unpacked).replace("\\/", "/"))
    seen, out = set(), []

    def add(raw, prio):
        u = (raw or "").strip().strip("\"'")
        if not u:
            return
        if u.startswith("//"):
            u = "https:" + u
        if u.startswith(("/", "./", "../")):
            u = urllib.parse.urljoin(base_url, u)
        if not u.startswith(("http://", "https://")) or u in seen:
            return
        seen.add(u)
        out.append((prio, len(out), u))

    key_re = re.compile(
        r"""(?:["']?(?:file|hls\d*|dash|source|stream_url|video_url|playlist|src)["']?)"""
        r"""\s*[:=]\s*["']([^"']+)["']""", re.I)
    for m in key_re.finditer(blob):
        val = m.group(1)
        if val.startswith(("http://", "https://", "//", "/")) and (
                re.search(_MEDIA_EXT_RE, val, re.I)
                or "/stream/" in val or "/hls" in val):
            add(val, 0)
    abs_re = re.compile(r"""https?://[^\s"'<>\\]+?""" + _MEDIA_EXT_RE, re.I)
    for m in abs_re.finditer(blob):
        add(m.group(0), 1)
    rel_re = re.compile(
        r"""["']((?:/|\.\.?/)[^"'<>\\\s]+?""" + _MEDIA_EXT_RE + r""")["']""", re.I)
    for m in rel_re.finditer(blob):
        add(m.group(1), 1)
    out.sort(key=lambda x: (x[0], x[1]))
    return [u for _p, _i, u in out]


def _playlist_has_media(text):
    """True when an HLS media playlist has at least one real video segment
    (rejects ad playlists whose segments are image URLs)."""
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        low = line.lower()
        if _IMG_SEG_RE.search(line) or "ad-site" in low or "tiktokcdn" in low:
            continue
        return True
    return False


def _probe_stream(url, referer="", timeout=8):
    """Validate a candidate; for HLS pick the best ≤1080p H.264 variant."""
    hdrs = {"User-Agent": UA_BROWSER, "Accept": "*/*"}
    if referer:
        hdrs["Referer"] = referer
    try:
        req = urllib.request.Request(url, headers=hdrs)
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status != 200:
                return None
            ctype = (resp.headers.get("Content-Type") or "").lower()
            raw = resp.read(512 * 1024)
            final = resp.geturl()
    except Exception:
        return None
    head = raw[:512].lstrip()
    if not (head.startswith(b"#EXTM3U") or "mpegurl" in ctype):
        if "text/" in ctype or "html" in ctype or "xml" in ctype or "json" in ctype:
            return None
        if (ctype.startswith("video/") or ctype == "application/octet-stream"
                or raw[4:8] == b"ftyp" or raw[:4] == b"\x1aE\xdf\xa3"):
            return {"url": final, "kind": "direct", "vcodec": "", "height": 0}
        return None
    text = raw.decode("utf-8", "replace")
    if "#EXT-X-STREAM-INF" in text.upper():
        variants = rank_variants(parse_master_playlist(text, final))
        for v in variants[:5]:
            vurl = v.get("url") or ""
            if not vurl:
                continue
            lvl = _fetch_playlist(vurl, referer=referer, timeout=timeout)
            if lvl is None or not _playlist_has_media(lvl):
                continue
            h = int(v.get("height") or 0)
            codecs = (v.get("codecs") or "").lower()
            h264 = (not codecs) or "avc" in codecs or "h264" in codecs
            return {"url": vurl, "kind": "web",
                    "vcodec": "h264" if h264 else "", "height": h}
        return None
    if _playlist_has_media(text):
        return {"url": final, "kind": "web", "vcodec": "h264", "height": 0}
    return None


def resolve_open_page(url, timeout=20):
    """Resolve a generic web page: follows player iframes (trembed/VidHide-
    style embeds), expands packed JWPlayer JS and validates the stream.
    Returns a web_resolve-shaped dict or None."""
    if not url.startswith(("http://", "https://")):
        return None
    deadline = time.monotonic() + max(4.0, float(timeout))
    queue = [(url, "", 0)]
    seen_pages, title, pages = set(), "", 0
    while queue and pages < 6 and time.monotonic() < deadline:
        page_url, ref, depth = queue.pop(0)
        if page_url in seen_pages:
            continue
        seen_pages.add(page_url)
        remain = max(2.0, deadline - time.monotonic())
        final_url, _ctype, text = _fetch_page(
            page_url, referer=ref, timeout=min(10.0, remain))
        if not text:
            continue
        pages += 1
        base = final_url or page_url
        if not title:
            title = _page_title(text)
        unpacked = _unpack_js(text)
        if depth < 3:
            ifrs = _page_iframes(text, base)
            for ifr in ifrs:
                if ifr not in seen_pages and len(seen_pages) + len(queue) < 12:
                    queue.append((ifr, base, depth + 1))
        for cand in _media_candidates(base, text, unpacked):
            left = deadline - time.monotonic()
            if left <= 0.5:
                break
            found = _probe_stream(cand, referer=base,
                                  timeout=min(8.0, max(2.0, left)))
            if found:
                h = int(found.get("height") or 0)
                return {
                    "ok": True, "url": found["url"], "audio_url": None,
                    "title": title or "Web video",
                    "vcodec": found.get("vcodec") or "",
                    "rung": "1080p" if h >= 1000 else ("720p" if h >= 600 else ""),
                    "kind": found.get("kind") or "web",
                    "referrer": base,
                }
    return None


def _fmt_error(stderr, url):
    low = (stderr or "").lower()
    if "drm" in low or "widevine" in low or "protected" in low:
        return "incompatible: this site needs DRM (protected) playback"
    if ("not a bot" in low or "confirm you" in low
            or "login_required" in low):
        # YouTube's anonymous-access bot check (LOGIN_REQUIRED) is NOT
        # a real login requirement: it clears by itself on a retry.
        return ("incompatible: YouTube refused anonymous access "
                "(bot check) - try again")
    if "sign in" in low or "login" in low or "cookies" in low:
        return "incompatible: this site needs a login"
    if "unsupported url" in low:
        return "incompatible: this site is not supported by the TV extractor"
    if "timed out" in low or "timeout" in low:
        return "timeout: the site did not answer"
    return "incompatible: the TV could not find a video on this page"


def web_resolve(url, timeout=45):
    """Resolve a web page / direct media URL to a playable stream.

    Returns {ok, url, audio_url, title, vcodec, rung, kind} or
    {ok: False, error: "..."}.
    """
    url = (url or "").strip()
    if not url.startswith(("http://", "https://")):
        return {"ok": False, "error": "bad_url"}
    path = urllib.parse.urlsplit(url).path.lower()
    base = os.path.basename(path) or "Web video"
    if any(path.endswith(ext) for ext in DIRECT_EXTS):
        return {"ok": True, "url": url, "audio_url": None, "title": base,
                "vcodec": "", "rung": "", "kind": "direct"}
    t0 = time.monotonic()
    host = (urllib.parse.urlsplit(url).hostname or "").lower()
    if not (host == "youtu.be" or host == "youtube.com"
            or host.endswith(".youtube.com")):
        try:
            page = resolve_open_page(url, timeout=min(18, timeout))
        except Exception:
            page = None
        if page:
            return page
    yt = shutil.which("yt-dlp")
    if not yt:
        return {"ok": False, "error":
                "incompatible: no extractor is installed on the TV"}
    yt_timeout = max(10, int(timeout - (time.monotonic() - t0)))
    try:
        proc = subprocess.run(
            [yt, "-J", "--no-playlist", "--no-warnings",
             "--socket-timeout", "15", url],
            capture_output=True, text=True, timeout=yt_timeout)
    except subprocess.TimeoutExpired:
        return {"ok": False, "error": "timeout: the site did not answer"}
    except Exception as exc:
        return {"ok": False, "error": "incompatible: %s" % exc}
    if proc.returncode != 0:
        return {"ok": False, "error": _fmt_error(proc.stderr, url)}
    try:
        info = json.loads(proc.stdout or "{}")
    except ValueError:
        return {"ok": False, "error": "incompatible: bad site answer"}
    formats = info.get("formats") or []
    best_video = None
    best_muxed = None
    best_audio = None
    for f in formats:
        if not isinstance(f, dict):
            continue
        u = f.get("url") or ""
        if not str(u).startswith(("http://", "https://")):
            continue
        vc = str(f.get("vcodec") or "")
        ac = str(f.get("acodec") or "")
        proto = str(f.get("protocol") or "")
        h = int(f.get("height") or 0)
        try:
            fps = float(f.get("fps") or 0)
        except (TypeError, ValueError):
            fps = 0.0
        if vc == "none":
            if ac not in ("", "none"):
                sc = (int(f.get("abr") or f.get("tbr") or 0),)
                if best_audio is None or sc > best_audio[0]:
                    best_audio = (sc, f)
            continue
        if h > 1080:
            continue
        h264 = vc.startswith(("avc", "h264")) or "h264" in vc.lower()
        muxed = ac not in ("", "none")
        std = (fps <= 31.0) if fps > 0 else True
        httpish = ("http" in proto or "m3u8" in proto or proto == "")
        if not httpish:
            continue
        ext_ok = str(f.get("ext") or "").lower() in ("mp4", "m3u8", "webm")
        score = (1 if h264 else 0, 1 if std else 0, h,
                 1 if ext_ok else 0,
                 int(f.get("tbr") or f.get("vbr") or 0))
        if muxed:
            if best_muxed is None or score > best_muxed[0]:
                best_muxed = (score, f)
        else:
            if best_video is None or score > best_video[0]:
                best_video = (score, f)
    if best_muxed and best_video:
        pick = (best_video[1] if best_video[0] > best_muxed[0]
                else best_muxed[1])
    elif best_muxed:
        pick = best_muxed[1]
    else:
        pick = best_video[1] if best_video else None
    audio_url = None
    if pick is None:
        return {"ok": False, "error":
                "incompatible: no playable video format (H.264 up to 1080p)"}
    if best_video is not None and pick is best_video[1] and best_audio:
        audio_url = best_audio[1].get("url")
    vc = str(pick.get("vcodec") or "")
    h = int(pick.get("height") or 0)
    return {
        "ok": True, "url": pick.get("url"), "audio_url": audio_url,
        "title": str(info.get("title") or base)[:120],
        "vcodec": "h264" if (vc.startswith("avc") or "h264" in vc.lower()) else "",
        "rung": "1080p" if h >= 1000 else ("720p" if h >= 600 else ""),
        "kind": "web",
    }


# ---------------------------------------------------------------- database

SCHEMA = """
CREATE TABLE IF NOT EXISTS channels(
    id TEXT PRIMARY KEY, name TEXT, alt_names TEXT DEFAULT '',
    country TEXT DEFAULT '', categories TEXT DEFAULT '',
    is_nsfw INTEGER DEFAULT 0, website TEXT DEFAULT '',
    logo TEXT DEFAULT '', source TEXT DEFAULT 'iptv-org',
    grp TEXT DEFAULT '');
CREATE TABLE IF NOT EXISTS feeds(
    channel_id TEXT, feed_id TEXT, is_main INTEGER DEFAULT 0,
    languages TEXT DEFAULT '', broadcast_area TEXT DEFAULT '',
    PRIMARY KEY(channel_id, feed_id));
CREATE TABLE IF NOT EXISTS streams(
    channel_id TEXT, feed_id TEXT DEFAULT '', url TEXT,
    referrer TEXT DEFAULT '', user_agent TEXT DEFAULT '',
    quality TEXT DEFAULT '', labels TEXT DEFAULT '',
    rank INTEGER DEFAULT 0, ord INTEGER DEFAULT 0,
    PRIMARY KEY(channel_id, url));
CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT);
CREATE TABLE IF NOT EXISTS my_tv(
    channel_id TEXT PRIMARY KEY, added_at REAL DEFAULT 0);
CREATE TABLE IF NOT EXISTS sources(
    source TEXT PRIMARY KEY, kind TEXT DEFAULT 'm3u', url TEXT,
    name TEXT, added_at REAL DEFAULT 0);
CREATE TABLE IF NOT EXISTS facets(
    kind TEXT, id TEXT, name TEXT, count INTEGER DEFAULT 0,
    PRIMARY KEY(kind, id));
CREATE TABLE IF NOT EXISTS recent(
    seq INTEGER PRIMARY KEY AUTOINCREMENT, channel_id TEXT,
    title TEXT, at REAL DEFAULT 0);
CREATE TABLE IF NOT EXISTS channel_zoom(
    id TEXT PRIMARY KEY, percent INTEGER DEFAULT 0);
CREATE TABLE IF NOT EXISTS channel_good_stream(
    channel_id TEXT PRIMARY KEY, url TEXT DEFAULT '',
    source_name TEXT DEFAULT '', updated_at REAL DEFAULT 0);
CREATE INDEX IF NOT EXISTS idx_channels_name ON channels(name COLLATE NOCASE);
CREATE INDEX IF NOT EXISTS idx_channels_source ON channels(source);
CREATE INDEX IF NOT EXISTS idx_streams_channel ON streams(channel_id);
CREATE INDEX IF NOT EXISTS idx_feeds_channel ON feeds(channel_id);
"""


def _load_list(path):
    try:
        with open(path, "r", encoding="utf-8") as fh:
            data = json.load(fh)
        return data if isinstance(data, list) else []
    except (OSError, ValueError):
        return []


def _stream_rank(labels, quality):
    low = [str(x).lower() for x in labels or []]
    q = str(quality or "").lower()
    rank = 0
    if "geo-blocked" not in low:
        rank += 100
    if "not 24/7" not in low:
        rank += 20
    if q in ("720p", "1080p", "576p", "480p"):
        rank += 15
    elif q:
        rank += 5
    return rank


class Catalogue:
    def __init__(self, data_dir=None, log=None):
        self.data_dir = data_dir or default_data_dir()
        self.db_path = os.path.join(self.data_dir, "iptv.db")
        self.cache_dir = os.path.join(self.data_dir, "iptv-cache")
        os.makedirs(self.cache_dir, exist_ok=True)
        self.log = log or log_default
        self.lock = threading.RLock()
        self.refreshing = False
        self._init_db()

    def _conn(self):
        c = sqlite3.connect(self.db_path, timeout=20)
        c.row_factory = sqlite3.Row
        return c

    def _init_db(self):
        with self.lock:
            c = self._conn()
            try:
                c.execute("PRAGMA journal_mode=WAL")
                c.executescript(SCHEMA)
                c.commit()
            finally:
                c.close()

    def _meta_get(self, key, default=""):
        c = self._conn()
        try:
            r = c.execute("SELECT value FROM meta WHERE key=?", (key,)).fetchone()
            return r["value"] if r else default
        finally:
            c.close()

    def _meta_set(self, key, value):
        c = self._conn()
        try:
            c.execute("INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)",
                      (key, str(value)))
            c.commit()
        finally:
            c.close()

    # ---- refresh

    def age_seconds(self):
        try:
            return time.time() - float(self._meta_get("last_refresh", "0"))
        except ValueError:
            return 1e12

    def refresh(self, force=False):
        with self.lock:
            if self.refreshing:
                return {"ok": True, "running": True}
            self.refreshing = True
        try:
            res = self._refresh_inner(force)
            self._meta_set("last_error", "" if res.get("ok")
                           else str(res.get("error") or "")[:200])
            return res
        except Exception as exc:
            self.log("iptv refresh failed:", exc)
            try:
                self._meta_set("last_error", str(exc)[:200])
            except Exception:
                pass
            return {"ok": False, "error": str(exc)[:200]}
        finally:
            with self.lock:
                self.refreshing = False

    def _refresh_inner(self, force):
        c = self._conn()
        try:
            meta = {r["key"]: r["value"]
                    for r in c.execute("SELECT key,value FROM meta")}
        finally:
            c.close()
        errors = []
        changed = False
        for key, fname in FILES.items():
            cache_path = os.path.join(self.cache_dir, fname)
            have = os.path.exists(cache_path)
            headers = {"Accept": "application/json"}
            et = meta.get("http:%s:etag" % fname, "")
            lm = meta.get("http:%s:lm" % fname, "")
            if have and not force:
                if et:
                    headers["If-None-Match"] = et
                if lm:
                    headers["If-Modified-Since"] = lm
            try:
                status, rh, body = http_get(API_BASE + fname, headers,
                                            timeout=40)
            except urllib.error.HTTPError as exc:
                if exc.code == 304:
                    continue
                errors.append("%s HTTP %s" % (fname, exc.code))
                continue
            except Exception as exc:
                errors.append("%s %s" % (fname, str(exc)[:80]))
                continue
            if status == 200 and body:
                tmp = cache_path + ".tmp"
                with open(tmp, "wb") as fh:
                    fh.write(body)
                os.replace(tmp, cache_path)
                if rh.get("etag"):
                    meta["http:%s:etag" % fname] = rh["etag"]
                if rh.get("last-modified"):
                    meta["http:%s:lm" % fname] = rh["last-modified"]
                changed = True
        c = self._conn()
        try:
            for k, v in meta.items():
                if k.startswith("http:"):
                    c.execute("INSERT OR REPLACE INTO meta(key,value)"
                              " VALUES(?,?)", (k, v))
            c.commit()
        finally:
            c.close()
        need_cache = ("channels", "streams")
        if any(not os.path.exists(os.path.join(self.cache_dir, FILES[k]))
               for k in need_cache):
            return {"ok": False, "error": "; ".join(errors)[:200]
                    or "no catalogue data yet"}
        if not changed and len(errors) >= len(FILES):
            return {"ok": False, "error": "; ".join(errors)[:200],
                    "kept": True}
        if not changed and self._meta_get("last_refresh", ""):
            self._meta_set("last_check", time.time())
            return {"ok": True, "changed": False, "warnings": errors}
        self._rebuild_from_cache()
        with self.lock:
            self._meta_set("last_refresh", time.time())
            self._meta_set("last_check", time.time())
        return {"ok": True, "changed": True, "warnings": errors}

    def _rebuild_from_cache(self):
        d = {k: _load_list(os.path.join(self.cache_dir, f))
             for k, f in FILES.items()}
        channels = d["channels"]
        feeds = d["feeds"]
        streams = d["streams"]
        logos_raw = d["logos"]
        logos = {}
        for item in logos_raw:
            if not isinstance(item, dict):
                continue
            ch = item.get("channel")
            url = item.get("url") or ""
            if not ch or not url.startswith("http"):
                continue
            if url.lower().split("?")[0].endswith(".svg"):
                continue
            logos.setdefault(ch, url)
        # country/category/language lookup names
        lookup = {
            "countries": {str(x.get("code") or "").upper(): {
                "name": str(x.get("name") or x.get("code") or ""),
                "flag": str(x.get("flag") or "")}
                for x in d["countries"] if isinstance(x, dict)},
            "categories": {str(x.get("id") or "").lower(): str(x.get("name") or x.get("id") or "")
                           for x in d["categories"] if isinstance(x, dict)},
            "languages": {str(x.get("code") or "").lower(): str(x.get("name") or x.get("code") or "")
                          for x in d["languages"] if isinstance(x, dict)},
        }
        lang_by_channel = {}
        feeds_by_channel = {}
        feed_set = set()
        for f in feeds:
            if not isinstance(f, dict):
                continue
            ch = f.get("channel")
            if not ch:
                continue
            langs = f.get("languages") or []
            if isinstance(langs, str):
                langs = [langs]
            low = [str(x).lower() for x in langs if x]
            langs_txt = ",".join(low)
            feed_id = str(f.get("id") or "")
            feeds_by_channel.setdefault(ch, []).append((
                feed_id, 1 if f.get("is_main") else 0, langs_txt,
                ",".join(str(x) for x in (f.get("broadcast_area") or []))
                if isinstance(f.get("broadcast_area"), list)
                else str(f.get("broadcast_area") or "")))
            lang_by_channel.setdefault(ch, set()).update(low)
            if feed_id:
                feed_set.add((ch, feed_id))
        streams_by_channel = {}
        for s in streams:
            if not isinstance(s, dict):
                continue
            ch = s.get("channel")
            url = s.get("url") or ""
            if not ch or not url.startswith(("http://", "https://")):
                continue
            labels = s.get("labels") or []
            if isinstance(labels, str):
                labels = [labels]
            streams_by_channel.setdefault(ch, []).append({
                "feed": str(s.get("feed") or ""),
                "url": url,
                "referrer": str(s.get("referrer") or ""),
                "user_agent": str(s.get("user_agent") or ""),
                "quality": str(s.get("quality") or ""),
                "labels": ",".join(str(x) for x in labels),
                "rank": _stream_rank(labels, s.get("quality")),
            })
        with self.lock:
            c = self._conn()
            try:
                c.execute("BEGIN")
                old_ids = [r[0] for r in c.execute(
                    "SELECT id FROM channels WHERE source='iptv-org'")]
                for i in range(0, len(old_ids), 500):
                    chunk = old_ids[i:i + 500]
                    marks = ",".join("?" * len(chunk))
                    c.execute("DELETE FROM streams WHERE channel_id IN (%s)" % marks, chunk)
                    c.execute("DELETE FROM feeds WHERE channel_id IN (%s)" % marks, chunk)
                    c.execute("DELETE FROM channels WHERE id IN (%s)" % marks, chunk)
                ch_rows = []
                feed_rows = []
                stream_rows = []
                skipped = 0
                for ch in channels:
                    if not isinstance(ch, dict):
                        continue
                    cid = str(ch.get("id") or "")
                    if not cid:
                        continue
                    slist = streams_by_channel.get(cid)
                    if not slist:
                        skipped += 1
                        continue
                    cats = ch.get("categories") or []
                    if isinstance(cats, str):
                        cats = [cats]
                    alt = ch.get("alt_names") or []
                    if isinstance(alt, str):
                        alt = [alt]
                    ch_rows.append((
                        cid, str(ch.get("name") or cid),
                        " | ".join(str(x) for x in alt),
                        str(ch.get("country") or "").upper(),
                        ",".join(str(x).lower() for x in cats),
                        1 if ch.get("is_nsfw") else 0,
                        str(ch.get("website") or ""),
                        logos.get(cid, ""), "iptv-org", ""))
                    for feed_id, is_main, langs_txt, area in feeds_by_channel.get(cid, []):
                        feed_rows.append((cid, feed_id, is_main, langs_txt, area))
                    slist.sort(key=lambda x: (-x["rank"], x["url"]))
                    for ord_i, s in enumerate(slist[:16]):
                        stream_rows.append((
                            cid, s["feed"], s["url"], s["referrer"],
                            s["user_agent"], s["quality"], s["labels"],
                            s["rank"], ord_i))
                for i in range(0, len(ch_rows), 1000):
                    c.executemany(
                        "INSERT OR REPLACE INTO channels(id,name,alt_names,country,"
                        "categories,is_nsfw,website,logo,source,grp) "
                        "VALUES(?,?,?,?,?,?,?,?,?,?)", ch_rows[i:i + 1000])
                for i in range(0, len(feed_rows), 2000):
                    c.executemany(
                        "INSERT OR REPLACE INTO feeds(channel_id,feed_id,is_main,"
                        "languages,broadcast_area) VALUES(?,?,?,?,?)",
                        feed_rows[i:i + 2000])
                for i in range(0, len(stream_rows), 1000):
                    c.executemany(
                        "INSERT OR REPLACE INTO streams(channel_id,feed_id,url,"
                        "referrer,user_agent,quality,labels,rank,ord) "
                        "VALUES(?,?,?,?,?,?,?,?,?)", stream_rows[i:i + 1000])
                c.execute("INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)",
                          ("lookup:countries", json.dumps(lookup["countries"])))
                c.execute("INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)",
                          ("lookup:categories", json.dumps(lookup["categories"])))
                c.execute("INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)",
                          ("lookup:languages", json.dumps(lookup["languages"])))
                # drop My TV entries for channels that no longer exist
                c.execute("DELETE FROM my_tv WHERE channel_id NOT IN "
                          "(SELECT id FROM channels)")
                c.execute("DELETE FROM recent WHERE channel_id NOT IN "
                          "(SELECT id FROM channels)")
                c.commit()
                self._rebuild_facets(c)
                self.log("iptv catalogue rebuilt: %d channels (%d without streams)"
                         % (len(ch_rows), skipped))
            finally:
                c.close()

    def _rebuild_facets(self, c):
        count = self._facets_from(c)
        c.execute("DELETE FROM facets")
        rows = []
        for kind, d in count.items():
            for k, v in d.items():
                if isinstance(v, int):
                    rows.append((kind, k, k, v))
                else:
                    rows.append((kind, k, str(v["name"]), int(v["count"])))
        c.executemany("INSERT OR REPLACE INTO facets(kind,id,name,count) "
                      "VALUES(?,?,?,?)", rows)
        c.commit()

    def _facets_from(self, c):
        try:
            lk_c = json.loads(self._meta_get("lookup:countries", "{}") or "{}")
        except ValueError:
            lk_c = {}
        try:
            lk_cat = json.loads(self._meta_get("lookup:categories", "{}") or "{}")
        except ValueError:
            lk_cat = {}
        try:
            lk_lang = json.loads(self._meta_get("lookup:languages", "{}") or "{}")
        except ValueError:
            lk_lang = {}
        countries, categories, languages, sources = {}, {}, {}, {}
        for r in c.execute("SELECT id,country,categories,source,grp FROM channels "
                           "WHERE is_nsfw=0"):
            src = r["source"] or "iptv-org"
            sources[src] = sources.get(src, 0) + 1
            cc = (r["country"] or "").upper()
            if cc:
                info = lk_c.get(cc) or {}
                e = countries.setdefault(cc, {"name": info.get("name") or cc, "count": 0})
                e["count"] += 1
            for tok in (r["categories"] or "").split(","):
                tok = tok.strip().lower()
                if not tok:
                    continue
                nm = (lk_cat.get(tok) if src == "iptv-org" else None) or tok.replace("-", " ").title()
                e = categories.setdefault(tok, {"name": nm, "count": 0})
                e["count"] += 1
            grp = (r["grp"] or "").strip()
            if grp:
                gid = grp.lower()
                e = categories.setdefault(gid, {"name": grp, "count": 0})
                e["count"] += 1
        seen = set()
        for r in c.execute("SELECT f.channel_id AS channel_id, f.languages AS languages "
                           "FROM feeds f JOIN channels c ON c.id=f.channel_id "
                           "WHERE c.is_nsfw=0"):
            cid = r["channel_id"]
            for tok in (r["languages"] or "").split(","):
                tok = tok.strip().lower()
                if not tok:
                    continue
                key = (cid, tok)
                if key in seen:
                    continue
                seen.add(key)
                nm = lk_lang.get(tok) or tok
                e = languages.setdefault(tok, {"name": nm, "count": 0})
                e["count"] += 1
        return {"countries": countries, "categories": categories,
                "languages": languages, "sources": sources}

    # ---- queries

    def status(self):
        c = self._conn()
        try:
            total = c.execute("SELECT COUNT(*) AS n FROM channels").fetchone()["n"]
            my_n = c.execute("SELECT COUNT(*) AS n FROM my_tv").fetchone()["n"]
            return {
                "refreshing": self.refreshing,
                "channelCount": total,
                "myCount": my_n,
                "lastRefresh": _num_or_none(self._meta_get("last_refresh", "")),
                "lastCheck": _num_or_none(self._meta_get("last_check", "")),
                "lastError": self._meta_get("last_error", "") or None,
                "running": 1 if self.refreshing else 0,
            }
        finally:
            c.close()

    def meta(self):
        c = self._conn()
        try:
            def rows(kind):
                return [{"id": r["id"], "name": r["name"], "count": r["count"]}
                        for r in c.execute(
                            "SELECT id,name,count FROM facets WHERE kind=? "
                            "ORDER BY count DESC, name COLLATE NOCASE", (kind,))]
            sources = [{"source": "iptv-org", "name": "iptv-org (built in)",
                        "kind": "builtin", "url": ""}]
            counts = {r["id"]: r["count"] for r in
                      c.execute("SELECT id,count FROM facets WHERE kind='sources'")}
            for r in c.execute("SELECT source,kind,url,name,added_at FROM sources "
                               "ORDER BY added_at"):
                sources.append({"source": r["source"], "name": r["name"] or r["url"],
                                "kind": r["kind"], "url": r["url"],
                                "channels": counts.get(r["source"], 0)})
            for s in sources:
                if s.get("kind") == "builtin":
                    s["channels"] = counts.get("iptv-org", 0)
            my_ids = [r[0] for r in c.execute("SELECT channel_id FROM my_tv")]
            recent = []
            for r in c.execute(
                    "SELECT c.id, c.name, c.logo FROM recent r JOIN channels c "
                    "ON c.id = r.channel_id ORDER BY r.seq DESC LIMIT 12"):
                recent.append({"id": r["id"], "name": r["name"],
                               "logo": r["logo"] or ""})
            out = self.status()
            out.update({
                "countries": rows("countries"),
                "categories": rows("categories"),
                "languages": rows("languages"),
                "sources": sources,
                "myIds": my_ids,
                "recent": recent,
            })
            return out
        finally:
            c.close()

    def search(self, countries=None, categories=None, languages=None,
               q="", source="", my=False, limit=50, offset=0,
               include_nsfw=False):
        limit = max(1, min(int(limit or 50), 200))
        offset = max(0, int(offset or 0))
        where = ["EXISTS(SELECT 1 FROM streams s WHERE s.channel_id=c.id)"]
        args = []
        if not include_nsfw:
            where.append("c.is_nsfw=0")
        if source:
            where.append("c.source=?")
            args.append(source)
        if my:
            where.append("EXISTS(SELECT 1 FROM my_tv m WHERE m.channel_id=c.id)")
        if q:
            # '|' separates OR alternatives ("f1|formula" -> f1 OR formula).
            # A plain query stays one term, exactly as before. LIKE is already
            # case-insensitive for ASCII in SQLite.
            terms = _query_terms(q) or [str(q)]
            where.append("(" + " OR ".join(
                "(c.name LIKE ? ESCAPE '\\' OR c.alt_names LIKE ? ESCAPE '\\')"
                for _ in terms) + ")")
            for term in terms:
                pat = "%" + _like_escape(term) + "%"
                args += [pat, pat]
        if countries:
            where.append("c.country IN (%s)" % ",".join("?" * len(countries)))
            args += [str(x).upper() for x in countries]
        if categories:
            ors = []
            for cat in categories:
                ors.append("(','||lower(c.categories)||',' LIKE ? ESCAPE '\\')")
                args.append("%," + _like_escape(str(cat).lower()) + ",%")
            where.append("(" + " OR ".join(ors) + ")")
        if languages:
            marks = ",".join("?" * len(languages))
            where.append(
                "EXISTS(SELECT 1 FROM feeds f WHERE f.channel_id=c.id AND "
                "(SELECT COUNT(DISTINCT value) FROM json_each("
                "'[\"' || replace(f.languages, ',', '\",\"') || '\"]') "
                "WHERE value IN (%s)) > 0)" % marks)
            args += [str(x).lower() for x in languages]
        clause = " AND ".join(where)
        c = self._conn()
        try:
            total = c.execute("SELECT COUNT(*) AS n FROM channels c WHERE " + clause,
                              args).fetchone()["n"]
            sql = (
                "SELECT c.id, c.name, c.country, c.categories, c.logo, c.grp, "
                "c.source, c.website, "
                "(SELECT COUNT(*) FROM streams s WHERE s.channel_id=c.id) AS streamCount, "
                "(SELECT group_concat(DISTINCT f.languages) FROM feeds f "
                " WHERE f.channel_id=c.id) AS languages, "
                "EXISTS(SELECT 1 FROM my_tv m WHERE m.channel_id=c.id) AS isMy "
                "FROM channels c WHERE " + clause +
                " ORDER BY isMy DESC, c.name COLLATE NOCASE ASC LIMIT ? OFFSET ?")
            rows = c.execute(sql, args + [limit, offset]).fetchall()
            try:
                lk_c = json.loads(self._meta_get("lookup:countries", "{}") or "{}")
            except ValueError:
                lk_c = {}
            items = []
            for r in rows:
                cc = (r["country"] or "").upper()
                info = lk_c.get(cc) or {}
                items.append({
                    "id": r["id"], "name": r["name"],
                    "country": cc, "countryName": info.get("name") or cc,
                    "categories": [x for x in (r["categories"] or "").split(",") if x],
                    "logo": r["logo"] or "",
                    "group": r["grp"] or "",
                    "source": r["source"] or "iptv-org",
                    "website": r["website"] or "",
                    "streamCount": r["streamCount"],
                    "languages": [x for x in (r["languages"] or "").split(",") if x],
                    "isMy": bool(r["isMy"]),
                })
            return {"items": items, "total": total, "offset": offset,
                    "limit": limit}
        finally:
            c.close()

    def channel(self, cid):
        c = self._conn()
        try:
            r = c.execute("SELECT * FROM channels WHERE id=?", (cid,)).fetchone()
            if not r:
                return None
            feeds = [{"feed": f["feed_id"], "isMain": bool(f["is_main"]),
                      "languages": [x for x in (f["languages"] or "").split(",") if x],
                      "area": f["broadcast_area"] or ""}
                     for f in c.execute(
                         "SELECT * FROM feeds WHERE channel_id=? ORDER BY is_main DESC",
                         (cid,))]
            streams = []
            for s in c.execute(
                    "SELECT * FROM streams WHERE channel_id=? ORDER BY rank DESC, ord ASC",
                    (cid,)):
                streams.append({
                    "url": s["url"], "feed": s["feed_id"] or "",
                    "quality": s["quality"] or "",
                    "labels": [x for x in (s["labels"] or "").split(",") if x],
                    "referrer": s["referrer"] or "",
                    "userAgent": s["user_agent"] or "",
                })
            is_my = c.execute("SELECT 1 FROM my_tv WHERE channel_id=?",
                              (cid,)).fetchone() is not None
            return {
                "id": r["id"], "name": r["name"], "country": r["country"] or "",
                "categories": [x for x in (r["categories"] or "").split(",") if x],
                "logo": r["logo"] or "", "website": r["website"] or "",
                "group": r["grp"] or "", "source": r["source"] or "iptv-org",
                "isMy": is_my, "feeds": feeds, "streams": streams,
            }
        finally:
            c.close()

    def streams_for(self, cid):
        ch = self.channel(cid)
        return ch["streams"] if ch else []

    def my_add(self, cid):
        if not cid:
            return {"ok": False, "error": "missing_id"}
        c = self._conn()
        try:
            if not c.execute("SELECT 1 FROM channels WHERE id=?", (cid,)).fetchone():
                return {"ok": False, "error": "unknown_channel"}
            c.execute("INSERT OR IGNORE INTO my_tv(channel_id,added_at) VALUES(?,?)",
                      (cid, time.time()))
            c.commit()
            return {"ok": True, "id": cid, "isMy": True}
        finally:
            c.close()

    def my_remove(self, cid):
        c = self._conn()
        try:
            c.execute("DELETE FROM my_tv WHERE channel_id=?", (cid,))
            c.commit()
            return {"ok": True, "id": cid, "isMy": False}
        finally:
            c.close()

    # ---- TV picture zoom (percent: 0 = 100%, +20 = 120%, max 100 = 200%)

    ZOOM_MIN = -20
    ZOOM_MAX = 100

    def get_global_zoom(self):
        try:
            return max(self.ZOOM_MIN, min(self.ZOOM_MAX,
                       int(round(float(self._meta_get("global_zoom", "0"))))))
        except (TypeError, ValueError):
            return 0

    def get_channel_zoom(self, cid):
        if not cid:
            return 0
        c = self._conn()
        try:
            r = c.execute("SELECT percent FROM channel_zoom WHERE id=?",
                          (str(cid),)).fetchone()
            if not r:
                return 0
            return max(self.ZOOM_MIN, min(self.ZOOM_MAX, int(r["percent"] or 0)))
        except Exception:
            return 0
        finally:
            c.close()

    def has_channel_zoom(self, cid):
        if not cid:
            return False
        c = self._conn()
        try:
            return c.execute("SELECT 1 FROM channel_zoom WHERE id=?",
                             (str(cid),)).fetchone() is not None
        finally:
            c.close()

    def effective_zoom(self, cid="", live=False):
        if live and cid and self.has_channel_zoom(cid):
            return self.get_channel_zoom(cid)
        return self.get_global_zoom()

    def set_good_stream(self, cid, url, source_name=""):
        if not cid or not url:
            return {"ok": False, "error": "missing"}
        c = self._conn()
        try:
            c.execute("INSERT OR REPLACE INTO channel_good_stream(channel_id,url,source_name,updated_at) VALUES(?,?,?,?)",
                      (str(cid), str(url), str(source_name or ""), time.time()))
            c.commit()
            return {"ok": True}
        except Exception as e:
            return {"ok": False, "error": str(e)}
        finally:
            c.close()

    def get_good_stream(self, cid):
        if not cid:
            return "", ""
        c = self._conn()
        try:
            r = c.execute("SELECT url,source_name FROM channel_good_stream WHERE channel_id=?",
                          (str(cid),)).fetchone()
            if not r:
                return "", ""
            return str(r["url"] or ""), str(r["source_name"] or "")
        except Exception:
            return "", ""
        finally:
            c.close()

    def set_zoom(self, target, percent, cid=""):
        try:
            pct = int(round(float(percent)))
        except (TypeError, ValueError):
            return {"ok": False, "error": "bad_percent"}
        pct = max(self.ZOOM_MIN, min(self.ZOOM_MAX, pct))
        cid = str(cid or "").strip()
        if target == "channel":
            if not cid:
                return {"ok": False, "error": "missing_id"}
            c = self._conn()
            try:
                if pct == 0:
                    # 0 on a channel means: follow the global scale again.
                    c.execute("DELETE FROM channel_zoom WHERE id=?", (cid,))
                else:
                    c.execute("INSERT OR REPLACE INTO channel_zoom(id,percent)"
                              " VALUES(?,?)", (cid, pct))
                c.commit()
            finally:
                c.close()
        else:
            self._meta_set("global_zoom", pct)
        return {
            "ok": True,
            "globalZoom": self.get_global_zoom(),
            "channelZoom": self.get_channel_zoom(cid) if target == "channel" else 0,
            "hasChannelOverride": self.has_channel_zoom(cid) if target == "channel" else False,
            "effectiveZoom": self.effective_zoom(cid, live=(target == "channel")),
            "target": target, "id": cid if target == "channel" else "",
        }

    def record_recent(self, cid, title=""):
        if not cid:
            return
        c = self._conn()
        try:
            c.execute("DELETE FROM recent WHERE channel_id=?", (cid,))
            c.execute("INSERT INTO recent(channel_id,title,at) VALUES(?,?,?)",
                      (cid, title or "", time.time()))
            c.execute("DELETE FROM recent WHERE seq NOT IN "
                      "(SELECT seq FROM recent ORDER BY seq DESC LIMIT 30)")
            c.commit()
        finally:
            c.close()

    # ---- M3U sources

    def add_m3u(self, url, name=""):
        url = (url or "").strip()
        if not url.startswith(("http://", "https://", "file://")):
            return {"ok": False, "error": "bad_url"}
        source = "m3u:" + hashlib.sha1(url.encode("utf-8")).hexdigest()[:12]
        entries = []
        try:
            headers = {"User-Agent": UA_STREAM}
            if url.startswith("file://"):
                with open(urllib.request.url2pathname(
                        urllib.parse.urlsplit(url).path), "rb") as fh:
                    entries = list(parse_m3u(fh))
            else:
                req = urllib.request.Request(url, headers=headers)
                with urllib.request.urlopen(req, timeout=25) as resp:
                    for entry in parse_m3u(resp):
                        entries.append(entry)
                        if len(entries) >= 20000:
                            break
        except Exception as exc:
            return {"ok": False, "error": "fetch_failed: %s" % str(exc)[:120]}
        if not entries:
            return {"ok": False, "error": "empty_playlist"}
        with self.lock:
            c = self._conn()
            try:
                c.execute("BEGIN")
                old = [r[0] for r in c.execute(
                    "SELECT id FROM channels WHERE source=?", (source,))]
                for i in range(0, len(old), 500):
                    chunk = old[i:i + 500]
                    marks = ",".join("?" * len(chunk))
                    c.execute("DELETE FROM streams WHERE channel_id IN (%s)" % marks, chunk)
                    c.execute("DELETE FROM feeds WHERE channel_id IN (%s)" % marks, chunk)
                    c.execute("DELETE FROM channels WHERE id IN (%s)" % marks, chunk)
                seen = {}
                ch_rows, feed_rows, st_rows = [], [], []
                for i, e in enumerate(entries):
                    base = source + ":" + hashlib.sha1(
                        (e["url"] + "|" + e["name"]).encode("utf-8")).hexdigest()[:10]
                    n = seen.get(base, 0)
                    seen[base] = n + 1
                    cid = base if n == 0 else "%s-%d" % (base, n)
                    grp = (e["group"] or "").strip()
                    ch_rows.append((cid, e["name"][:120], "", "", grp.lower(),
                                    0, "", e["tvg_logo"] or "", source, grp))
                    feed_rows.append((cid, "", 1, "", ""))
                    st_rows.append((cid, "", e["url"], e["referrer"] or "",
                                    e["user_agent"] or "", "", "", 50, i))
                c.executemany(
                    "INSERT OR REPLACE INTO channels(id,name,alt_names,country,"
                    "categories,is_nsfw,website,logo,source,grp) "
                    "VALUES(?,?,?,?,?,?,?,?,?,?)", ch_rows)
                c.executemany(
                    "INSERT OR REPLACE INTO feeds(channel_id,feed_id,is_main,"
                    "languages,broadcast_area) VALUES(?,?,?,?,?)", feed_rows)
                c.executemany(
                    "INSERT OR REPLACE INTO streams(channel_id,feed_id,url,"
                    "referrer,user_agent,quality,labels,rank,ord) "
                    "VALUES(?,?,?,?,?,?,?,?,?)", st_rows)
                c.execute("INSERT OR REPLACE INTO sources(source,kind,url,name,"
                          "added_at) VALUES(?,?,?,?,?)",
                          (source, "m3u", url, (name or url)[:120], time.time()))
                c.commit()
                self._rebuild_facets(c)
            finally:
                c.close()
        self.log("iptv m3u added: %s (%d channels)" % (source, len(entries)))
        return {"ok": True, "source": source, "channels": len(entries),
                "name": name or url}

    def remove_source(self, source):
        source = (source or "").strip()
        if not source or source == "iptv-org":
            return {"ok": False, "error": "cannot_remove_builtin"}
        with self.lock:
            c = self._conn()
            try:
                c.execute("BEGIN")
                old = [r[0] for r in c.execute(
                    "SELECT id FROM channels WHERE source=?", (source,))]
                for i in range(0, len(old), 500):
                    chunk = old[i:i + 500]
                    marks = ",".join("?" * len(chunk))
                    c.execute("DELETE FROM streams WHERE channel_id IN (%s)" % marks, chunk)
                    c.execute("DELETE FROM feeds WHERE channel_id IN (%s)" % marks, chunk)
                    c.execute("DELETE FROM channels WHERE id IN (%s)" % marks, chunk)
                c.execute("DELETE FROM sources WHERE source=?", (source,))
                c.execute("DELETE FROM my_tv WHERE channel_id NOT IN "
                          "(SELECT id FROM channels)")
                c.execute("DELETE FROM recent WHERE channel_id NOT IN "
                          "(SELECT id FROM channels)")
                c.commit()
                self._rebuild_facets(c)
            finally:
                c.close()
        return {"ok": True, "source": source}


def _query_terms(q):
    """Split a channel-name query into OR terms on '|'.

    No '|' -> the query is returned unchanged as a single term (legacy
    behaviour). With '|' -> trimmed, non-empty alternatives.
    """
    raw = str(q or "")
    if "|" not in raw:
        return [raw] if raw else []
    return [t.strip() for t in raw.split("|") if t.strip()]


def _like_escape(s):
    return (str(s).replace("\\", "\\\\").replace("%", "\\%")
            .replace("_", "\\_"))


def _num_or_none(v):
    try:
        f = float(v)
        return f if f > 0 else None
    except (TypeError, ValueError):
        return None
