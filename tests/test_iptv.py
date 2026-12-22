#!/usr/bin/env python3
"""Unit tests for pi/iptv.py (catalogue, M3U, HLS ranking, filters)."""
import json
import os
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "pi"))
import iptv  # noqa: E402


class M3uTests(unittest.TestCase):
    def test_extinf_name_with_commas_and_attrs(self):
        line = ('#EXTINF:-1 tvg-id="a.in" tvg-logo="http://x/l.png" '
                'group-title="News; World",BBC News, HD')
        out = list(iptv.parse_m3u([
            "#EXTM3U\n",
            line + "\n",
            "http://example.com/a.m3u8\n",
        ]))
        self.assertEqual(len(out), 1)
        self.assertEqual(out[0]["name"], "BBC News, HD")
        self.assertEqual(out[0]["group"], "News; World")
        self.assertEqual(out[0]["tvg_logo"], "http://x/l.png")
        self.assertEqual(out[0]["url"], "http://example.com/a.m3u8")

    def test_vlcopt_and_pipe_headers(self):
        text = (
            "\ufeff#EXTM3U\r\n"
            "#EXTINF:-1,One\r\n"
            "#EXTVLCOPT:http-user-agent=MyAgent/1.0\r\n"
            "#EXTVLCOPT:http-referrer=http://ref.example/\r\n"
            "http://example.com/one.m3u8\r\n"
            "#EXTINF:-1,Two\r\n"
            "http://example.com/two.m3u8|User-Agent=PipeUA&Referer=http://pipe/\r\n"
        )
        out = list(iptv.parse_m3u(text.splitlines()))
        self.assertEqual(len(out), 2)
        self.assertEqual(out[0]["user_agent"], "MyAgent/1.0")
        self.assertEqual(out[0]["referrer"], "http://ref.example/")
        self.assertEqual(out[1]["user_agent"], "PipeUA")
        self.assertEqual(out[1]["referrer"], "http://pipe/")
        self.assertEqual(out[1]["url"], "http://example.com/two.m3u8")

    def test_extgrp_kodiprop_and_plain_urls(self):
        text = (
            "#EXTINF:-1,Chan A\n"
            "#EXTGRP:Sports\n"
            "#KODIPROP:inputstream.adaptive.stream_headers=User-Agent=KodiUA&Referer=http://k/\n"
            "http://example.com/a\n"
            "http://example.com/plain.m3u8\n"
        )
        out = list(iptv.parse_m3u(text.splitlines()))
        self.assertEqual(len(out), 2)
        self.assertEqual(out[0]["group"], "Sports")
        self.assertEqual(out[0]["user_agent"], "KodiUA")
        self.assertEqual(out[0]["referrer"], "http://k/")
        self.assertEqual(out[1]["name"], "plain.m3u8")


class HlsTests(unittest.TestCase):
    MASTER = """#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS="avc1.4d401e,mp4a.40.2"
low.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720,FRAME-RATE=25.000,CODECS="avc1.4d401f,mp4a.40.2"
mid.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,FRAME-RATE=30.000,CODECS="avc1.640028,mp4a.40.2"
high.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=12000000,RESOLUTION=3840x2160,CODECS="hvc1.1.6.L150"
uhd.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=6500000,RESOLUTION=1920x1080,FRAME-RATE=60.000,CODECS="avc1.640028"
high60.m3u8
"""

    def test_rank_prefers_1080p30_h264_and_skips_4k(self):
        variants = iptv.parse_master_playlist(self.MASTER,
                                              "http://h/x/master.m3u8")
        self.assertEqual(len(variants), 5)
        ranked = iptv.rank_variants(variants)
        self.assertEqual(ranked[0]["url"], "http://h/x/high.m3u8")
        urls = [v["url"] for v in ranked]
        self.assertEqual(urls[-1], "http://h/x/uhd.m3u8")
        self.assertTrue(urls.index("http://h/x/high.m3u8")
                        < urls.index("http://h/x/high60.m3u8"))

    def test_relative_urls_join(self):
        variants = iptv.parse_master_playlist(
            "#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1280x720\n"
            "sub/720.m3u8\n",
            "http://host/live/master.m3u8?x=1")
        self.assertEqual(variants[0]["url"], "http://host/live/sub/720.m3u8")


class WebResolveTests(unittest.TestCase):
    def test_direct_media_url(self):
        res = iptv.web_resolve("http://example.com/clip/movie.m3u8?token=1")
        self.assertTrue(res["ok"])
        self.assertEqual(res["url"], "http://example.com/clip/movie.m3u8?token=1")

    def test_bad_url(self):
        res = iptv.web_resolve("ftp://x")
        self.assertFalse(res["ok"])
        self.assertEqual(res["error"], "bad_url")

    def _yt_resolve(self, formats):
        info = {"title": "T", "formats": formats}
        fake = subprocess.CompletedProcess([], 0, stdout=json.dumps(info), stderr="")
        with mock.patch.object(iptv.shutil, "which", return_value="/usr/bin/yt-dlp"), \
                mock.patch.object(iptv.subprocess, "run", return_value=fake):
            return iptv.web_resolve("https://www.youtube.com/watch?v=x")

    def test_ytdlp_picks_h264_1080_video_only_over_lowres_muxed(self):
        res = self._yt_resolve([
            {"url": "http://x/mux360.mp4", "vcodec": "avc1", "acodec": "mp4a",
             "height": 360, "fps": 30, "protocol": "https"},
            {"url": "http://x/v1080.mp4", "vcodec": "avc1", "acodec": "none",
             "height": 1080, "fps": 30, "protocol": "https"},
            {"url": "http://x/a.m4a", "vcodec": "none", "acodec": "mp4a",
             "abr": 128, "protocol": "https"},
        ])
        self.assertTrue(res["ok"])
        self.assertEqual(res["url"], "http://x/v1080.mp4")
        self.assertEqual(res["audio_url"], "http://x/a.m4a")
        self.assertEqual(res["rung"], "1080p")
        self.assertEqual(res["vcodec"], "h264")

    def test_ytdlp_never_picks_vp9_when_h264_muxed_exists(self):
        res = self._yt_resolve([
            {"url": "http://x/mux360.mp4", "vcodec": "avc1", "acodec": "mp4a",
             "height": 360, "fps": 30, "protocol": "https"},
            {"url": "http://x/vp9-1080.webm", "vcodec": "vp9", "acodec": "none",
             "height": 1080, "fps": 30, "ext": "webm", "protocol": "https"},
            {"url": "http://x/a.m4a", "vcodec": "none", "acodec": "mp4a",
             "abr": 128, "protocol": "https"},
        ])
        self.assertTrue(res["ok"])
        self.assertEqual(res["url"], "http://x/mux360.mp4")
        self.assertIsNone(res["audio_url"])


class CatalogueTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        d = self.tmp.name
        cache = os.path.join(d, "iptv-cache")
        os.makedirs(cache, exist_ok=True)
        files = {
            "channels.json": [
                {"id": "in.one", "name": "One India", "alt_names": ["One HD"],
                 "country": "IN", "categories": ["news", "general"],
                 "is_nsfw": False, "website": "http://one/"},
                {"id": "in.two", "name": "Two Sports", "alt_names": [],
                 "country": "IN", "categories": ["sports"],
                 "is_nsfw": False, "website": ""},
                {"id": "us.three", "name": "Three US", "alt_names": [],
                 "country": "US", "categories": ["sports", "news"],
                 "is_nsfw": False, "website": ""},
                {"id": "us.nsfw", "name": "NSFW", "alt_names": [],
                 "country": "US", "categories": ["news"],
                 "is_nsfw": True, "website": ""},
                {"id": "dead.chan", "name": "No Streams", "alt_names": [],
                 "country": "IN", "categories": ["news"],
                 "is_nsfw": False, "website": ""},
            ],
            "feeds.json": [
                {"channel": "in.one", "id": "sd", "is_main": True,
                 "languages": ["hin"], "broadcast_area": ["c/IN"]},
                {"channel": "in.two", "id": "main", "is_main": True,
                 "languages": ["hin", "eng"], "broadcast_area": []},
                {"channel": "us.three", "id": "main", "is_main": True,
                 "languages": ["eng"], "broadcast_area": []},
            ],
            "streams.json": [
                {"channel": "in.one", "feed": "sd", "url": "http://s/one-low",
                 "quality": "480p", "labels": ["Geo-blocked"]},
                {"channel": "in.one", "feed": "sd", "url": "http://s/one-hd",
                 "quality": "720p", "labels": [], "user_agent": "UA1",
                 "referrer": "http://ref/"},
                {"channel": "in.two", "feed": "main", "url": "http://s/two",
                 "quality": "1080p", "labels": []},
                {"channel": "us.three", "feed": "main", "url": "http://s/three",
                 "quality": "", "labels": ["Not 24/7"]},
                {"channel": "us.nsfw", "feed": "main", "url": "http://s/nsfw",
                 "quality": "", "labels": []},
            ],
            "logos.json": [
                {"channel": "in.one", "url": "http://logo/one.svg"},
                {"channel": "in.one", "url": "http://logo/one.png"},
            ],
            "categories.json": [{"id": "news", "name": "News"},
                                {"id": "sports", "name": "Sports"}],
            "countries.json": [{"code": "IN", "name": "India", "flag": "🇮🇳"},
                               {"code": "US", "name": "United States", "flag": "🇺🇸"}],
            "languages.json": [{"code": "hin", "name": "Hindi"},
                               {"code": "eng", "name": "English"}],
        }
        for fname, data in files.items():
            with open(os.path.join(cache, fname), "w", encoding="utf-8") as fh:
                json.dump(data, fh)
        self.cat = iptv.Catalogue(data_dir=d)
        self.cat._rebuild_from_cache()
        self.cat._meta_set("last_refresh", "1")

    def tearDown(self):
        self.tmp.cleanup()

    def test_list_hides_nsfw_and_channels_without_streams(self):
        res = self.cat.search()
        ids = [i["id"] for i in res["items"]]
        self.assertEqual(set(ids), {"in.one", "in.two", "us.three"})
        self.assertEqual(res["total"], 3)
        one = [i for i in res["items"] if i["id"] == "in.one"][0]
        self.assertEqual(one["logo"], "http://logo/one.png")
        self.assertEqual(one["countryName"], "India")

    def test_or_inside_type_and_across_types(self):
        # category OR: news or sports; country AND: IN
        res = self.cat.search(countries=["IN"],
                              categories=["news", "sports"])
        ids = {i["id"] for i in res["items"]}
        self.assertEqual(ids, {"in.one", "in.two"})
        # q AND category
        res = self.cat.search(q="two", categories=["sports"])
        self.assertEqual([i["id"] for i in res["items"]], ["in.two"])
        # language filter (OR inside type)
        res = self.cat.search(languages=["hin"])
        self.assertEqual({i["id"] for i in res["items"]},
                         {"in.one", "in.two"})
        res = self.cat.search(languages=["eng"], countries=["US"])
        self.assertEqual([i["id"] for i in res["items"]], ["us.three"])
        res = self.cat.search(categories=["sports"],
                              languages=["eng"])
        ids = {i["id"] for i in res["items"]}
        self.assertEqual(ids, {"in.two", "us.three"})

    def test_channel_streams_best_first_with_headers(self):
        ch = self.cat.channel("in.one")
        self.assertEqual(ch["streams"][0]["url"], "http://s/one-hd")
        self.assertEqual(ch["streams"][0]["userAgent"], "UA1")
        self.assertEqual(ch["streams"][0]["referrer"], "http://ref/")
        self.assertEqual(ch["streams"][1]["url"], "http://s/one-low")

    def test_my_tv_add_remove_and_meta(self):
        self.assertTrue(self.cat.my_add("in.two")["ok"])
        self.assertFalse(self.cat.my_add("nope")["ok"])
        res = self.cat.search(my=True)
        self.assertEqual([i["id"] for i in res["items"]], ["in.two"])
        meta = self.cat.meta()
        self.assertIn("in.two", meta["myIds"])
        cats = {c["id"]: c["count"] for c in meta["categories"]}
        self.assertEqual(cats["sports"], 2)
        self.assertEqual(cats["news"], 2)  # nsfw excluded from count? counted: in.one + us.three + us.nsfw
        langs = {c["id"]: c["count"] for c in meta["languages"]}
        self.assertEqual(langs["hin"], 2)
        self.cat.my_remove("in.two")
        self.assertEqual(self.cat.search(my=True)["total"], 0)

    def test_m3u_source_add_search_and_remove(self):
        m3u_path = os.path.join(self.tmp.name, "mine.m3u")
        with open(m3u_path, "w", encoding="utf-8") as fh:
            fh.write("#EXTM3U\n"
                     "#EXTINF:-1 group-title=\"My News\",Custom News\n"
                     "#EXTVLCOPT:http-user-agent=UA-X\n"
                     "http://s/custom1\n"
                     "#EXTINF:-1 group-title=\"My News\",Custom News\n"
                     "http://s/custom2\n")
        res = self.cat.add_m3u("file:///" + m3u_path.replace("\\", "/"),
                               name="Mine")
        self.assertTrue(res["ok"], res)
        self.assertEqual(res["channels"], 2)
        source = res["source"]
        found = self.cat.search(source=source, categories=["my news"])
        self.assertEqual(found["total"], 2)
        names = sorted(i["name"] for i in found["items"])
        self.assertEqual(names, ["Custom News", "Custom News"])
        meta = self.cat.meta()
        self.assertTrue(any(s["source"] == source for s in meta["sources"]))
        ch = self.cat.channel(found["items"][0]["id"])
        self.assertEqual(ch["streams"][0]["userAgent"], "UA-X")
        self.assertTrue(self.cat.remove_source(source)["ok"])
        self.assertEqual(self.cat.search(source=source)["total"], 0)

    def test_refresh_offline_keeps_existing_data(self):
        old = iptv.API_BASE
        try:
            iptv.API_BASE = "http://127.0.0.1:9/"
            res = self.cat.refresh(force=True)
            self.assertFalse(res["ok"])
            self.assertEqual(self.cat.search()["total"], 3)
        finally:
            iptv.API_BASE = old


if __name__ == "__main__":
    unittest.main()
