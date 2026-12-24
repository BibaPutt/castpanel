#!/usr/bin/env python3
"""Build the bundled, locally cached "Sources & apps" catalog for CastPanel.

Output: android/app/src/main/assets/media/sources_apps.json

It merges three inputs into ONE searchable list:

  1. Orion-Data apps.json  (the Orion Store catalog - ~2,200 apps)
  2. The research list      (free media/anime/IPTV projects NOT in Orion-Data)
  3. WatchWave providers     (the embed URL templates WatchWave itself uses)

The output is static: the phone never re-fetches any of this. It is loaded once
from assets and searched in memory (see data/SourcesCatalog.kt).

Usage:
  python tools/build_media_sources_catalog.py --orion path/to/apps.json
  (or copy apps.json next to this script / pass --orion)

Re-run this script when apps.json or the lists below change.
"""

import argparse
import datetime
import json
import re
import sys
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUT_DEFAULT = ROOT / "android" / "app" / "src" / "main" / "assets" / "media" / "sources_apps.json"

# Display order of the groups. Keep in sync with SourcesCatalog.kt.
GROUPS = ("provider", "streaming", "anime", "iptv", "media", "other")
GROUP_ORDER = {g: i for i, g in enumerate(GROUPS)}

DESC_MAX = 220
VERSION = 1

# ---------------------------------------------------------------------------
# WatchWave embed providers (from WatchWave src/lib/api.ts + SourceTemplates.kt)
# Placeholders: {id} numeric title id, {season}, {episode}
# ---------------------------------------------------------------------------

PROVIDERS = [
    {
        "id": "vidrift", "name": "Vidrift", "category": "Embed provider",
        "description": "Embed player used by WatchWave as its default movie, TV and anime source.",
        "kinds": ["movie", "tv", "anime"],
        "templates": {
            "movie": "https://embed.vidrift.net/embed/movie/{id}",
            "tv": "https://embed.vidrift.net/embed/tv/{id}/{season}/{episode}",
            "anime": "https://embed.vidrift.net/embed/anilist/{id}/{episode}",
        },
    },
    {
        "id": "vidbolt", "name": "Vidbolt", "category": "Embed provider",
        "description": "HD embed player for movies, TV and anime.",
        "kinds": ["movie", "tv", "anime"],
        "templates": {
            "movie": "https://vidbolt.pro/movie/{id}?theme=e50914&autoPlay=true&audio=english",
            "tv": "https://vidbolt.pro/tv/{id}/{season}/{episode}?theme=e50914&autoPlay=true&audio=english",
            "anime": "https://vidbolt.pro/anime/{id}/{episode}?theme=e50914&autoPlay=true&audio=english&idType=mal",
        },
    },
    {
        "id": "peachify", "name": "Peachify", "category": "Embed provider",
        "description": "Multi-server embed player for movies and TV.",
        "kinds": ["movie", "tv"],
        "templates": {
            "movie": "https://peachify.pro/embed/movie/{id}?dub=English&sub=English&autoNext=30&server=iron",
            "tv": "https://peachify.pro/embed/tv/{id}/{season}/{episode}?dub=English&sub=English&autoNext=30&server=iron",
        },
    },
    {
        "id": "filmu", "name": "Filmu", "category": "Embed provider",
        "description": "Embed player for movies, TV and anime.",
        "kinds": ["movie", "tv", "anime"],
        "templates": {
            "movie": "https://embed.filmu.in/movie/{id}",
            "tv": "https://embed.filmu.in/tv/{id}/{season}/{episode}",
            "anime": "https://embed.filmu.in/anime/{id}/1/{episode}",
        },
    },
    {
        "id": "videasy", "name": "Videasy", "category": "Embed provider",
        "description": "Embed player for movies and TV.",
        "kinds": ["movie", "tv"],
        "templates": {
            "movie": "https://player.videasy.net/movie/{id}",
            "tv": "https://player.videasy.net/tv/{id}/{season}/{episode}",
        },
    },
    {
        "id": "111movies", "name": "111Movies", "category": "Embed provider",
        "description": "Embed player for movies and TV.",
        "kinds": ["movie", "tv"],
        "templates": {
            "movie": "https://111movies.com/movie/{id}",
            "tv": "https://111movies.com/tv/{id}/{season}/{episode}",
        },
    },
    {
        "id": "vidcore", "name": "VidCore", "category": "Embed provider",
        "description": "Embed player for movies and TV.",
        "kinds": ["movie", "tv"],
        "templates": {
            "movie": "https://vidcore.org/embed/movie/{id}",
            "tv": "https://vidcore.org/embed/tv/{id}/{season}/{episode}",
        },
    },
    {
        "id": "vidking", "name": "VidKing", "category": "Embed provider",
        "description": "Embed player for movies and TV with episode selector.",
        "kinds": ["movie", "tv"],
        "templates": {
            "movie": "https://www.vidking.net/embed/movie/{id}?color=e50914&autoPlay=true",
            "tv": "https://www.vidking.net/embed/tv/{id}/{season}/{episode}?color=e50914&autoPlay=true&nextEpisode=true&episodeSelector=true",
        },
    },
    {
        "id": "vidsrcme_su", "name": "VidSrcMe.su", "category": "Embed provider",
        "description": "Embed player for movies and TV (TMDB id).",
        "kinds": ["movie", "tv"],
        "templates": {
            "movie": "https://vidsrcme.su/embed/movie?tmdb={id}",
            "tv": "https://vidsrcme.su/embed/tv?tmdb={id}&season={season}&episode={episode}",
        },
    },
    {
        "id": "cinesrc", "name": "CineSrc", "category": "Embed provider",
        "description": "Embed player for movies and TV.",
        "kinds": ["movie", "tv"],
        "templates": {
            "movie": "https://cinesrc.st/embed/movie/{id}",
            "tv": "https://cinesrc.st/embed/tv/{id}?s={season}&e={episode}",
        },
    },
    {
        "id": "vidsrc", "name": "VidSrc.in", "category": "Embed provider",
        "description": "Embed player for movies and TV.",
        "kinds": ["movie", "tv"],
        "templates": {
            "movie": "https://vidsrc.in/embed/movie/{id}",
            "tv": "https://vidsrc.in/embed/tv/{id}/{season}/{episode}",
        },
    },
    {
        "id": "nflixmovies", "name": "NflixMovies", "category": "Embed provider",
        "description": "Embed player kept by WatchWave as a last-resort movie/TV source.",
        "kinds": ["movie", "tv"],
        "templates": {
            "movie": "https://nflixmovies.app/embed/movie/{id}?brand=WatchWave&color=e50914&autoPlay=true",
            "tv": "https://nflixmovies.app/embed/tv/{id}/{season}/{episode}?brand=WatchWave&color=e50914&autoPlay=true",
        },
    },
    {
        "id": "bingr", "name": "Bingr", "category": "Embed provider",
        "description": "Embed player for movies, TV and anime (WatchWave's own brand).",
        "kinds": ["movie", "tv", "anime"],
        "templates": {
            "movie": "https://bingr.one/watch/movie/{id}",
            "tv": "https://bingr.one/watch/tv/{id}/{season}/{episode}",
            "anime": "https://bingr.one/watch/anime/{id}/{episode}",
        },
    },
    {
        "id": "megaplay", "name": "MegaPlay", "category": "Embed provider",
        "description": "Anime embed player (AniList id, sub/dub).",
        "kinds": ["anime"],
        "templates": {
            "anime": "https://megaplay.buzz/stream/ani/{id}/{episode}/sub",
        },
    },
    {
        "id": "animepahe", "name": "AnimePahe", "category": "Embed provider",
        "description": "Anime embed player (AniList id, sub/dub).",
        "kinds": ["anime"],
        "templates": {
            "anime": "https://vidnest.fun/animepahe/{id}/{episode}/sub",
        },
    },
]

# ---------------------------------------------------------------------------
# Research list: free media / anime / IPTV projects worth having even though
# the Orion-Data apps.json does not list them. Stars/stack/license are the
# values from the research pass (approximate, for context only).
# ---------------------------------------------------------------------------

RESEARCH = [
    {
        "id": "research-opalplayer", "name": "OpalPlayer", "repo": "OpalPlayer/OpalPlayer",
        "stars": 234, "stack": "Zig", "license": "GPL-3.0", "group": "streaming",
        "category": "Media", "platform": "PC",
        "description": "Native all-in-one media app: movies, TV, anime, live TV, torrents, Stremio add-ons and a Jellyfin/Plex/Emby client.",
    },
    {
        "id": "research-cove", "name": "Cove", "repo": "coveninja/cove",
        "stars": 174, "stack": "Kotlin", "license": "AGPL-3.0", "group": "streaming",
        "category": "Media", "platform": "Android / PC / TV",
        "description": "Desktop + Android + TV client with TMDB discovery, Stremio add-ons, Nuvio plugins and mpv playback.",
    },
    {
        "id": "research-cinebox", "name": "Cinebox", "repo": "dexsper/cinebox",
        "stars": 97, "stack": "Rust", "license": "GPL-3.0", "group": "streaming",
        "category": "Media", "platform": "PC / Android TV",
        "description": "Native Windows, Linux and Android TV app: TMDB catalog and torrent search in one window.",
    },
    {
        "id": "research-michaelbel-movies", "name": "Movies (michaelbel)", "repo": "michaelbel/movies",
        "stars": 347, "stack": "Kotlin/Compose", "license": "", "group": "streaming",
        "category": "Movies catalog", "platform": "Android / iOS / PC",
        "description": "TMDB discovery app for movies and TV across Android, iOS and desktop - a UI showcase, not a player.",
    },
    {
        "id": "research-streamit", "name": "Streamit", "repo": "sinnedpenguin/streamit",
        "stars": 49, "stack": "Svelte", "license": "MIT", "group": "streaming",
        "category": "Web app", "platform": "Web",
        "description": "Web app: trending, popular and top-rated catalog with search, quality and subtitle picker.",
    },
    {
        "id": "research-animity", "name": "Animity", "repo": "kl3jvi/animity",
        "stars": 1100, "stack": "Kotlin", "license": "MIT", "group": "anime",
        "category": "Anime", "platform": "Android",
        "description": "AniList-synced anime client with seasonal and top-10 home rows and an extension SDK (no sources bundled).",
    },
    {
        "id": "research-otakuworld", "name": "OtakuWorld", "repo": "jakepurple13/OtakuWorld",
        "stars": 652, "stack": "Kotlin", "license": "Apache-2.0", "group": "anime",
        "category": "Anime", "platform": "Android",
        "description": "Anime, manga and novel app sharing one UI.",
    },
    {
        "id": "research-dartotsu", "name": "Dartotsu", "repo": "aayush2622/Dartotsu",
        "stars": 610, "stack": "Dart", "license": "", "group": "anime",
        "category": "Anime", "platform": "Android",
        "description": "Multiplatform AniList client, the successor line to Dantotsu.",
    },
    {
        "id": "research-awery", "name": "Awery", "repo": "MrBoomDeveloper/Awery",
        "stars": 473, "stack": "Kotlin", "license": "", "group": "anime",
        "category": "Anime", "platform": "Android",
        "description": "Anime, movies and TV app based on Dantotsu/Saikou; still marked under development.",
    },
    {
        "id": "research-ipvio-stream", "name": "IPVIO-Stream", "repo": "Emrodev/IPVIO-Stream",
        "stars": 1000, "stack": "Kotlin", "license": "GPL-3.0", "group": "iptv",
        "category": "IPTV", "platform": "Android TV",
        "description": "Free IPTV player for Android TV & Fire TV: Xtream, M3U, Stalker, skip intro, IMDb/RT ratings. No channels bundled.",
    },
    {
        "id": "research-megacubo", "name": "Megacubo", "repo": "EdenwareApps/Megacubo",
        "stars": 639, "stack": "", "license": "GPL-3.0", "group": "iptv",
        "category": "IPTV", "platform": "PC / Android / TV",
        "description": "Free open-source IPTV/M3U player for desktop and Android since 2008, with community channel lists.",
    },
    {
        "id": "research-opentv", "name": "OpenTV", "repo": "opentvproject/opentv",
        "stars": 292, "stack": "Kotlin", "license": "GPL-3.0", "group": "iptv",
        "category": "IPTV", "platform": "Android TV / Android",
        "description": "Free, open-source IPTV player for Android TV, Fire TV, phones and tablets. No account, no subscription.",
    },
    {
        "id": "research-vespertv", "name": "VesperTV", "repo": "Adiv-Goldberg/VesperTV",
        "stars": 138, "stack": "", "license": "GPL-3.0", "group": "iptv",
        "category": "IPTV", "platform": "Android TV / Android / Windows",
        "description": "Universal media player for Android TV, Fire TV, phones and Windows: live IPTV (M3U/Xtream) with TV guide, add-ons and Jellyfin/Emby.",
    },
]

# ---------------------------------------------------------------------------
# Classification heuristics for Orion-Data entries
# ---------------------------------------------------------------------------

# IPTV players: the identity (name/id/package) says it outright.
IPTV_IDENT_RE = re.compile(
    r"\biptv\b|iptv|\bm3u\b(?!8)|xtream|stalker|tivimate|tvirl|ott\s*navigator|iptvx",
    re.I,
)
# IPTV players: the description states it (IPTV, M3U playlist, Xtream, Stalker, TiviMate).
IPTV_DESC_RE = re.compile(
    r"\biptv\b|\bm3u\b(?!8)|xtream(?:\s*codes)?|stalker(?:\s*portal)?|tivimate",
    re.I,
)
LIVE_TV_RE = re.compile(r"\blive\s*(?:tv|channels|television)\b|\blive\s*&?\s*tv\b", re.I)
# Words that mean the app is about movies/series/anime content, not only live channels.
STREAM_CONTENT_RE = re.compile(
    r"\bmovies?\b|\bfilms?\b|tv\s*shows?|\bseries\b|\banime\b|stremio|cloudstream|nuvio|add-?ons?\b|extensions?\b",
    re.I,
)

ANIME_IDENT_RE = re.compile(
    r"anime|aniyomi|anikku|otaku|dantotsu|\bmanga\b|anilist|myanimelist|animepahe",
    re.I,
)
ANIME_DESC_RE = re.compile(
    r"anime\s*(?:stream\w*|player|watch\w*|client|app|hub|center|library|browser|source|tracker)|"
    r"watch\s*anime|anime\s*(?:&|and|\+)\s*(?:manga|movies?|series|tv|novels?)|"
    r"streaming\s*anime|anime\s*catalog|"
    r"anime\s*(?:,|&|and|\+)\s*(?:manga|manhwa|manhua|novels?)",
    re.I,
)
# Unambiguous streaming app identities (matched in name/id/package, any category).
STREAM_STRONG_RE = re.compile(
    r"cloudstream|stremio|nuvio|stream\s*goat|skystream|vega-app|watchwave|syncler|weyd|filmplus|"
    r"bee\s*tv|tea\s*tv|cinema\s*hd|moviebox|showbox|\bdxbi\b",
    re.I,
)
STREAM_DESC_RE = re.compile(
    # add-on ecosystems / known online video clients
    r"stremio|cloudstream|nuvio|freetube|newpipe|invidious|piped\b|peertube|"
    # "streaming app/client/platform/hub/browser/front-end/content"
    r"stream(?:ing|s)?\s+(?:app|client|platform|service|hub|browser|front-?end|content|providers?|sources?|website|site|application)\b|"
    # watch/stream/download/browse/discover movies|tv shows|series|anime|youtube
    r"(?:watch|watching|stream|streaming|download|browse|discover)\s+(?:and\s+\w+\s+)?"
    r"(?:movies?|tv\s*(?:shows?|series)|series|anime|youtube)\b|"
    # movie lists: "movies, series, anime and live TV", "Movies, shows, anime"
    r"\bmovies?\s*,\s*(?:and\s+|&\s+)?(?:tv\b|series\b|shows?\b|anime\b|music\b|live\s*tv\b)|"
    r"\bmovies?\s*(?:&|and|\+)\s*(?:tv\b|series\b|shows?\b|anime\b|live\s*tv\b)|"
    r"\btv\s*(?:shows?|series)\s*(?:,|&|and)\s*movies?\b|"
    r"\bshows?\s*,\s*(?:and\s+|&\s+)?(?:movies?|anime)\b|"
    # movie/series client or app
    r"movie\s*(?:&|and)\s*(?:series|show)\s*(?:client|app|streaming|browser)|"
    r"(?:movies?|series)\s+(?:streaming|client)\b|"
    r"video\s*on\s*demand|\bvod\b|"
    # torrent streaming
    r"torrent\s*(?:player|stream\w*|search)|stream\s*torrents?|"
    # self-hosted media servers
    r"(?:jellyfin|plex|emby|kodi)\s*(?:client|front-?end|media\s*(?:server|center|hub)|video\s*streaming\s*client)|"
    r"media\s*(?:center|hub)\b|"
    # YouTube frontends
    r"youtube\s*(?:client|front-?end|player|alternative|wrapper|extension)|"
    r"(?:client|front-?end|ad-?free|alternative|wrapper)\s+(?:for\s+)?youtube|"
    # modded streaming services
    r"netflix|prime\s*video|disney\s*\+|hotstar|crunchyroll|hbo\s*max|"
    r"entertainment\s+hub",
    re.I,
)
# "Track TV shows and movies" (trackers/diaries) are not players.
TRACKER_RE = re.compile(r"\b(?:track(?:er|ing|s)?|diary|watchlist|watch\s*list)\b", re.I)
PLAYER_INTENT_RE = re.compile(r"stream|watch\s+(?:movies?|tv|shows?|online)|\bplayer\b|streaming", re.I)

MEDIA_CATS = {"media", "music", "tv", "streaming", "anime", "entertainment", "video"}
CAT_FIX = {
    "music": "Music",
    "media": "Media",
    "utilities": "Utility",
    "utility": "Utility",
    "educational": "Education",
    "education": "Education",
    "tools": "Tools",
    "tv": "TV",
    "streaming": "Streaming",
    "anime": "Anime",
}
CAT_FIX_CASE = {"music", "media", "utilities", "utility", "educational", "education", "tools", "tv", "streaming", "anime"}


def ws(text: str) -> str:
    return re.sub(r"\s+", " ", str(text or "")).strip()


def trim_desc(text: str, limit: int = DESC_MAX) -> str:
    t = ws(text)
    if len(t) <= limit:
        return t
    cut = t[: limit - 1]
    if " " in cut:
        cut = cut.rsplit(" ", 1)[0]
    return cut.rstrip(" ,.;:-") + "\u2026"


def is_http(value: str) -> bool:
    return isinstance(value, str) and value.strip().lower().startswith(("http://", "https://"))


def fix_category(raw: str) -> str:
    c = ws(raw)
    if not c:
        return ""
    low = c.lower()
    if low in CAT_FIX_CASE:
        return CAT_FIX.get(low, c)
    return c


def fix_platform(raw: str) -> str:
    p = ws(raw)
    low = p.lower()
    if low == "android":
        return "Android"
    if low == "pc":
        return "PC"
    if low == "tv":
        return "TV"
    if low == "windows":
        return "Windows"
    return p


def normalize_slug(slug: str) -> str:
    s = ws(slug).lower()
    s = re.sub(r"^https?://(?:www\.)?(?:github\.com|gitlab\.com)/", "", s)
    s = re.sub(r"\.git$", "", s)
    return s.strip("/")


def repo_url(raw_github: str, raw_gitlab: str, gitlab_domain: str, repo_url: str) -> str:
    gh = ws(raw_github)
    if gh:
        return gh if is_http(gh) else "https://github.com/" + gh.strip("/")
    gl = ws(raw_gitlab)
    if gl:
        if is_http(gl):
            return gl
        domain = ws(gitlab_domain) or "gitlab.com"
        if "://" not in domain:
            domain = "https://" + domain.strip("/")
        return domain.rstrip("/") + "/" + gl.strip("/")
    ru = ws(repo_url)
    if is_http(ru):
        return ru
    return ""


def classify_orion(name: str, id_: str, pkg: str, desc: str, category: str) -> str:
    cat = category.lower()
    ident = " ".join([name or "", id_ or "", pkg or ""])
    text = desc or ""
    media_like = cat in MEDIA_CATS

    # 1. IPTV named as such in the app identity.
    if IPTV_IDENT_RE.search(ident):
        return "iptv"
    # 2. Anime apps (category, identity, or description intent).
    if cat == "anime":
        return "anime"
    if ANIME_IDENT_RE.search(ident):
        return "anime"
    if cat in ("media", "streaming") and ANIME_DESC_RE.search(text):
        return "anime"
    # 3. Apps that are ONLY about live TV / live channels -> IPTV.
    if media_like and LIVE_TV_RE.search(text) and not STREAM_CONTENT_RE.search(text) \
            and not re.search(r"jellyfin|plex|emby|kodi", text, re.I):
        return "iptv"
    # 4. Streaming apps: known identities, or description says movies/series streaming.
    if STREAM_STRONG_RE.search(ident):
        return "streaming"
    # Music apps (YouTube Music / Spotify clients, players) stay in "media": this
    # catalog is about movie / series / anime / live TV sources.
    if (media_like or cat == "streaming") and cat != "music":
        is_tracker = TRACKER_RE.search(text) and not PLAYER_INTENT_RE.search(text)
        if not is_tracker and STREAM_DESC_RE.search(text):
            return "streaming"
    # 5. IPTV players that describe themselves with IPTV/M3U/Xtream/Stalker words.
    if (media_like or IPTV_DESC_RE.search(ident)) and IPTV_DESC_RE.search(text) \
            and not re.search(r"jellyfin|plex|emby|kodi", text, re.I):
        return "iptv"
    # 6. Rest of Media / Music / TV -> media.
    if media_like:
        return "media"
    return "other"


def convert_orion(a: dict) -> dict:
    name = ws(a.get("name")) or ws(a.get("id"))
    desc = trim_desc(a.get("description"))
    category = fix_category(a.get("category"))
    platform = fix_platform(a.get("platform"))
    pkg = ws(a.get("packageName"))
    group = classify_orion(name, ws(a.get("id")), pkg, a.get("description") or "", category)
    icon = ws(a.get("icon"))
    download = ws(a.get("downloadUrl"))
    raw_id = ws(a.get("id"))
    if not raw_id:
        # A few Orion entries have an empty id; derive a stable one from repo/package/name.
        fallback = ws(a.get("githubRepo")) or ws(a.get("packageName")) or name
        raw_id = "orion-" + re.sub(r"[^a-z0-9]+", "-", fallback.lower()).strip("-")[:60]
    return {
        "id": raw_id,
        "name": name,
        "description": desc,
        "icon": icon if is_http(icon) else "",
        "category": category,
        "platform": platform,
        "repo": repo_url(a.get("githubRepo"), a.get("gitlabRepo"), a.get("gitlabDomain"), a.get("repoUrl")),
        "download": download if is_http(download) else "",
        "package": pkg,
        "group": group,
        "origin": "orion",
    }


def convert_provider(p: dict) -> dict:
    return {
        "id": "provider-" + p["id"],
        "name": p["name"],
        "description": trim_desc(p.get("description")),
        "icon": "",
        "category": p.get("category", "Embed provider"),
        "platform": "Web embed",
        "repo": "",
        "download": "",
        "package": "",
        "group": "provider",
        "origin": "watchwave",
        "kinds": list(p.get("kinds", [])),
        "templates": dict(p.get("templates", {})),
    }


def convert_research(r: dict) -> dict:
    slug = r["repo"]
    return {
        "id": r["id"],
        "name": r["name"],
        "description": trim_desc(r.get("description")),
        "icon": "",
        "category": r.get("category", ""),
        "platform": r.get("platform", ""),
        "repo": "https://github.com/" + slug,
        "download": "",
        "package": "",
        "group": r.get("group", "other"),
        "origin": "research",
        "stars": int(r.get("stars", 0)),
        "stack": r.get("stack", ""),
        "license": r.get("license", ""),
    }


def sort_key(app: dict):
    return (
        GROUP_ORDER.get(app.get("group", "other"), 99),
        -int(app.get("stars", 0) or 0),
        app.get("name", "").lower(),
    )


def build(orion_path: Path, out_path: Path) -> dict:
    raw = json.loads(orion_path.read_text(encoding="utf-8"))
    if not isinstance(raw, list):
        raise SystemExit("Orion apps.json must be a JSON array")

    apps = []
    seen_ids = set()
    for item in raw:
        if not isinstance(item, dict):
            continue
        app = convert_orion(item)
        if not app["id"] or not app["name"] or app["id"] in seen_ids:
            continue
        seen_ids.add(app["id"])
        apps.append(app)

    # Dedupe research entries against Orion by repo slug (and by id).
    orion_slugs = set()
    for app in apps:
        for link in (app.get("repo", ""), app.get("download", "")):
            if link:
                m = re.search(r"github\.com/([^/]+/[^/#?]+)", link)
                if m:
                    orion_slugs.add(normalize_slug(m.group(1)))
                m = re.search(r"gitlab\.com/([^/]+/[^/#?]+)", link)
                if m:
                    orion_slugs.add(normalize_slug(m.group(1)))
    orion_names = {a["name"].lower() for a in apps}

    added_research = 0
    for r in RESEARCH:
        slug = normalize_slug(r["repo"])
        if slug in orion_slugs or r["id"] in seen_ids:
            continue
        # Same name already present in Orion? Keep Orion's entry (it has icon/download).
        if r["name"].lower() in orion_names and slug in orion_slugs:
            continue
        app = convert_research(r)
        seen_ids.add(app["id"])
        apps.append(app)
        added_research += 1

    # WatchWave providers always come from this script so templates stay in sync.
    added_providers = 0
    for p in PROVIDERS:
        app = convert_provider(p)
        if app["id"] in seen_ids:
            continue
        seen_ids.add(app["id"])
        apps.append(app)
        added_providers += 1

    apps.sort(key=sort_key)

    counts_by_group = Counter(a["group"] for a in apps)
    counts_by_origin = Counter(a["origin"] for a in apps)

    doc = {
        "version": VERSION,
        "generatedAt": datetime.date.today().isoformat(),
        "source": "Orion-Data apps.json + research list + WatchWave providers",
        "counts": {
            "total": len(apps),
            "byGroup": {g: counts_by_group.get(g, 0) for g in GROUPS},
            "byOrigin": {
                "orion": counts_by_origin.get("orion", 0),
                "research": counts_by_origin.get("research", 0),
                "watchwave": counts_by_origin.get("watchwave", 0),
            },
        },
        "apps": apps,
    }

    out_path.parent.mkdir(parents=True, exist_ok=True)
    text = json.dumps(doc, ensure_ascii=False, separators=(",", ":"))
    out_path.write_text(text, encoding="utf-8", newline="\n")

    print("wrote", out_path)
    print("size  %.1f KB" % (len(text.encode("utf-8")) / 1024.0))
    print("total", len(apps), "| orion", counts_by_origin.get("orion", 0),
          "| research", counts_by_origin.get("research", 0),
          "| watchwave", counts_by_origin.get("watchwave", 0))
    for g in GROUPS:
        print("  %-10s %5d" % (g, counts_by_group.get(g, 0)))
    print("research skipped (already in Orion):", len(RESEARCH) - added_research,
          "| providers added:", added_providers)
    return doc


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--orion", default="", help="path to Orion-Data apps.json")
    parser.add_argument("--out", default=str(OUT_DEFAULT), help="output JSON path")
    args = parser.parse_args(argv)

    candidates = []
    if args.orion:
        candidates.append(Path(args.orion))
    candidates += [
        ROOT / "tools" / "orion_apps.json",
        ROOT.parent / "orion_apps.json",
        Path.cwd() / "orion_apps.json",
    ]
    orion_path = next((p for p in candidates if p.is_file()), None)
    if orion_path is None:
        print("ERROR: apps.json not found. Pass --orion path/to/apps.json", file=sys.stderr)
        return 1
    print("orion input:", orion_path)
    build(orion_path, Path(args.out))
    return 0


if __name__ == "__main__":
    sys.exit(main())
