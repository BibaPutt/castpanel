package app.castpanel.ui.media.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundSourcesTest {

    // ------------------------------------------------------------ Flickola

    @Test
    fun embedUrlMovieAndTv() {
        assertEquals(
            "https://embed.vidrift.net/embed/movie/550",
            BackgroundSources.vidriftEmbedUrl("movie", "550"),
        )
        assertEquals(
            "https://embed.vidrift.net/embed/movie/550",
            BackgroundSources.vidriftEmbedUrl("movie", "550", 1, 1),
        )
        assertEquals(
            "https://embed.vidrift.net/embed/tv/1399/2/5",
            BackgroundSources.vidriftEmbedUrl("tv", "1399", 2, 5),
        )
    }

    @Test
    fun parseMetaHandlesEscapedUrlsAndFallback() {
        val html = """
            <!doctype html><html><body><script>
            var embedMeta = {"nx":0,"bigbangUrl":"https:\/\/maple6.darkbright6.top\/p\/1eef7617688a2d4e\/index.m3u8?cdn=s2\u0026x=1","bigbangFallback":"https:\/\/maple6.darkbright6.top\/p\/1eef7617688a2d4e\/index.m3u8?cdn=pl","lang":"en","orionStreams":[]};
            </script></body></html>
        """.trimIndent()
        val meta = BackgroundSources.parseVidriftMeta(html)
        assertNotNull(meta)
        assertEquals("https://maple6.darkbright6.top/p/1eef7617688a2d4e/index.m3u8?cdn=s2&x=1", meta!!.primaryUrl)
        assertEquals("https://maple6.darkbright6.top/p/1eef7617688a2d4e/index.m3u8?cdn=pl", meta.fallbackUrl)
        assertEquals("en", meta.lang)
    }

    @Test
    fun parseMetaFallsBackWhenPrimaryMissing() {
        val html = """<script>var embedMeta = {"bigbangFallback":"https://cdn.example/p/index.m3u8"};</script>"""
        val meta = BackgroundSources.parseVidriftMeta(html)
        assertNotNull(meta)
        assertEquals("", meta!!.primaryUrl)
        assertEquals("https://cdn.example/p/index.m3u8", meta.fallbackUrl)
    }

    @Test
    fun parseMetaNullWhenNoLink() {
        assertNull(BackgroundSources.parseVidriftMeta("<html>nothing here</html>"))
        assertNull(BackgroundSources.parseVidriftMeta("""var embedMeta = {"lang":"en"};"""))
        assertNull(BackgroundSources.parseVidriftMeta("""var embedMeta = {broken json;"""))
    }

    @Test
    fun parseMetaReadsOrionTokenOffAndFlags() {
        val html = """<script>var embedMeta = {"nx":0,"off":["vela"],"bigbangUrl":"https://maple6.darkbright6.top/p/x/index.m3u8?cdn=s4","bigbangFallback":"https://maple6.darkbright6.top/p/x/index.m3u8?cdn=pl","lang":"en","playbackToken":"tok.abc","parent":"watchwave.pro","evionUrl":"","vexonUrl":"","selfhostUrl":null,"orionStreams":[{"index":0,"url":"/api/orion/abc/master.m3u8","proxyUrl":"","type":"hls","provider":"Orion","name":"Orion \u00b7 Hindi","rungs":[{"width":1146,"height":480}]}]};</script>"""
        val meta = BackgroundSources.parseVidriftMeta(html)
        assertNotNull(meta)
        meta!!
        assertEquals("tok.abc", meta.playbackToken)
        assertEquals("watchwave.pro", meta.parent)
        assertEquals(listOf("vela"), meta.off)
        assertTrue(!meta.nx)
        assertEquals(1, meta.orionStreams.size)
        assertEquals("/api/orion/abc/master.m3u8", meta.orionStreams[0].url)
        assertEquals("Orion \u00b7 Hindi", meta.orionStreams[0].name)
        assertEquals(listOf(480), meta.orionStreams[0].heights)
    }

    @Test
    fun providersFollowSiteOrderMinusOffAndOptionalOnes() {
        val base = BackgroundSources.VidriftMeta("", "", "en", playbackToken = "t", off = listOf("vela"))
        assertEquals(
            listOf("orion", "titan", "atlas", "lyra", "iarch", "bigbang"),
            BackgroundSources.providersFor(base),
        )
        val full = base.copy(
            nx = true,
            evionUrl = "https://e/x.m3u8",
            vexonUrl = "",
            selfhostUrl = "https://s/x.mp4",
        )
        assertEquals(
            listOf("orion", "titan", "atlas", "lyra", "iarch", "polaris", "bigbang", "evion", "selfhost"),
            BackgroundSources.providersFor(full),
        )
        assertEquals(
            listOf("titan", "atlas", "lyra", "iarch", "bigbang"),
            BackgroundSources.providersFor(base, skip = setOf("orion")),
        )
    }

    @Test
    fun parseSourceReplyKeepsStreamsAndTopLevelResolution() {
        val titan = """{"success":true,"provider":"titan","fellBack":false,"maxRes":720,"streams":[{"index":0,"url":"https://img1.hscow.com/hls/a/720/index.m3u8","proxyUrl":"","type":"hls","provider":"Titan","name":"Multi-audio"},{"index":1,"url":"https://img1.hscow.com/hls/b/720/index.m3u8","type":"hls","provider":"Titan","name":"Tamil"}]}"""
        val out = BackgroundSources.parseVidriftSource(titan)
        assertEquals(2, out.size)
        assertEquals(listOf(720), out[0].heights)
        assertEquals("Multi-audio", out[0].name)
        assertEquals("Tamil", out[1].name)
        assertTrue(BackgroundSources.parseVidriftSource("""{"success":false}""").isEmpty())
        assertTrue(BackgroundSources.parseVidriftSource("oh no").isEmpty())
    }

    @Test
    fun buildStreamsListsOrionThenProvidersThenBigBangFallback() {
        val meta = BackgroundSources.VidriftMeta(
            primaryUrl = "https://maple6.darkbright6.top/p/x/index.m3u8?cdn=s4",
            fallbackUrl = "https://maple6.darkbright6.top/p/x/index.m3u8?cdn=pl",
            lang = "en",
            off = listOf("vela"),
            orionStreams = listOf(
                BackgroundSources.VidriftStream(0, "/api/orion/abc/master.m3u8", "", "hls", "Orion", "Orion \u00b7 Hindi", "", listOf(480)),
            ),
        )
        val api = mapOf(
            "titan" to listOf(
                BackgroundSources.VidriftStream(0, "https://img1.hscow.com/hls/a/720/index.m3u8", "", "hls", "Titan", "Multi-audio", "", listOf(720)),
            ),
            "atlas" to listOf(
                BackgroundSources.VidriftStream(0, "https://img1.hscow.com/hls/c/720/index.m3u8", "", "hls", "Atlas", "", "", listOf(720)),
                BackgroundSources.VidriftStream(1, "", "https://e1.saltmeadow.link/proxy?u=1", "hls", "Atlas", "", "", listOf(720)),
            ),
        )
        val streams = BackgroundSources.buildFlickolaStreams(meta, api)
        assertEquals(
            listOf("Orion \u00b7 Hindi", "Titan \u00b7 Multi-audio", "Atlas", "Atlas", "BigBang 1", "BigBang 2"),
            streams.map { it.name },
        )
        // Embed-origin stream: absolute URL + the browser gate headers.
        assertEquals("https://embed.vidrift.net/api/orion/abc/master.m3u8", streams[0].url)
        assertEquals("480p", streams[0].quality)
        assertEquals("https://embed.vidrift.net/", streams[0].headers["Referer"])
        assertEquals("same-origin", streams[0].headers["sec-fetch-site"])
        // Third-party CDN: no fetch-metadata headers.
        assertEquals("https://img1.hscow.com/hls/a/720/index.m3u8", streams[1].url)
        assertEquals("720p", streams[1].quality)
        assertNull(streams[1].headers["sec-fetch-site"])
        assertEquals("https://embed.vidrift.net/", streams[1].headers["Referer"])
        // Empty url + proxyUrl: the proxy link is used.
        assertEquals("https://e1.saltmeadow.link/proxy?u=1", streams[3].url)
        assertEquals("BigBang 1", streams[4].name)
        assertEquals("BigBang 2", streams[5].name)
        assertEquals("HLS", streams[4].kind)
    }

    @Test
    fun buildStreamsPrefersApiBigBangAndDropsDuplicates() {
        val meta = BackgroundSources.VidriftMeta(
            primaryUrl = "https://maple6.darkbright6.top/p/x/index.m3u8?cdn=s4",
            fallbackUrl = "",
            lang = "en",
        )
        val api = mapOf(
            "bigbang" to listOf(
                BackgroundSources.VidriftStream(0, "https://maple6.darkbright6.top/p/x/index.m3u8?cdn=s4", "", "hls", "bigbang", "", "BigBang 1", emptyList()),
                BackgroundSources.VidriftStream(1, "https://maple6.darkbright6.top/p/x/index.m3u8?cdn=s4", "", "hls", "bigbang", "", "BigBang 1 dup", emptyList()),
            ),
        )
        val streams = BackgroundSources.buildFlickolaStreams(meta, api)
        assertEquals(listOf("BigBang 1"), streams.map { it.name })
        assertEquals("BigBang", streams[0].provider)
    }

    @Test
    fun webFetchParseResultsMapsRepliesToProvidersInOrder() {
        val raw = org.json.JSONArray(
            listOf(
                "",
                """OK:{"success":true,"provider":"titan","maxRes":720,"streams":[{"url":"https://img1.hscow.com/hls/a/720/index.m3u8","type":"hls","provider":"Titan","name":"Multi-audio"}]}""",
                "HTTP502:error code: 502",
                """FAIL:{"success":false,"streams":[]}""",
            ),
        ).toString()
        val out = VidriftWebFetch.parseResults(raw, listOf("vela", "titan", "atlas", "lyra"))
        assertEquals(setOf("titan"), out.keys)
        assertEquals("Multi-audio", out["titan"]!![0].name)
        assertEquals(listOf(720), out["titan"]!![0].heights)
        assertTrue(VidriftWebFetch.parseResults("not json", listOf("titan")).isEmpty())

        val js = VidriftWebFetch.buildScript("movie/27205", "tok.en", "watchwave.pro", """["titan","atlas"]""")
        assertTrue(js.contains("\"/api/source/movie/27205\""))
        assertTrue(js.contains("encodeURIComponent(p)+'&parent='"))
        assertTrue(js.contains("nofallback=1"))
        assertTrue(js.contains("CPProbe.onResults"))
        assertTrue(js.contains("""["titan","atlas"]"""))
    }

    // ------------------------------------------------------------- Harbour

    @Test
    fun imdbIdFromTmdbReply() {
        val body = """{"id":550,"imdb_id":"tt0137523","title":"Fight Club","external_ids":{"imdb_id":"tt0137523"}}"""
        assertEquals("tt0137523", BackgroundSources.imdbIdFromTmdbJson(body))
        assertNull(BackgroundSources.imdbIdFromTmdbJson("""{"id":550,"imdb_id":null}"""))
        assertNull(BackgroundSources.imdbIdFromTmdbJson("""{"id":550}"""))
    }

    @Test
    fun torrentioUrlMovieAndSeries() {
        assertEquals(
            "https://torrentio.strem.fun/stream/movie/tt0137523.json",
            BackgroundSources.torrentioUrl("movie", "tt0137523"),
        )
        assertEquals(
            "https://torrentio.strem.fun/stream/series/tt0944947:1:1.json",
            BackgroundSources.torrentioUrl("tv", "tt0944947", 1, 1),
        )
    }

    @Test
    fun torrentOnlyResultsAreCountedNotShown() {
        val body = """
            {"streams":[
              {"name":"Torrentio\n4k HDR","title":"Fight Club 1999 2160p HDR","infoHash":"abc123","fileIdx":0},
              {"name":"Torrentio\n1080p","title":"Fight Club 1999 1080p","infoHash":"def456","fileIdx":0}
            ]}
        """.trimIndent()
        val res = BackgroundSources.parseTorrentio(body)
        assertNull(res.error)
        assertEquals(0, res.playable.size)
        assertEquals(2, res.torrentOnly)
    }

    @Test
    fun directLinksKeepQualityAndKind() {
        val body = """
            {"streams":[
              {"name":"Torrentio\n1080p","title":"Fight Club 1999 1080p\nDual Audio","url":"https://cdn.example/fc-1080.m3u8?t=1"},
              {"name":"Torrentio\n720p","title":"Fight Club 1999 720p","url":"https://cdn.example/fc-720.mp4"},
              {"name":"Torrentio\n4k","title":"Fight Club 1999 4K","url":"https://cdn.example/fc-4k.mkv"},
              {"name":"Torrentio","title":"Torrent only","infoHash":"zzz","fileIdx":0},
              {"name":"Torrentio","title":"Null url","url":null}
            ]}
        """.trimIndent()
        val res = BackgroundSources.parseTorrentio(body)
        assertNull(res.error)
        assertEquals(3, res.playable.size)
        assertEquals(2, res.torrentOnly)
        assertEquals("https://cdn.example/fc-1080.m3u8?t=1", res.playable[0].url)
        assertEquals("1080p", res.playable[0].quality)
        assertEquals("HLS", res.playable[0].kind)
        assertEquals("Fight Club 1999 1080p", res.playable[0].name)
        assertEquals("720p", res.playable[1].quality)
        assertEquals("MP4", res.playable[1].kind)
        assertEquals("4K", res.playable[2].quality)
        assertEquals("MKV", res.playable[2].kind)
    }

    @Test
    fun torrentioErrorsAreReturnedNotThrown() {
        val bad = BackgroundSources.parseTorrentio("not json")
        assertNotNull(bad.error)
        assertTrue(bad.playable.isEmpty())

        val noStreams = BackgroundSources.parseTorrentio("""{"streams":[]}""")
        assertNull(noStreams.error)
        assertTrue(noStreams.playable.isEmpty())
        assertEquals(0, noStreams.torrentOnly)

        val missing = BackgroundSources.parseTorrentio("""{"oops":true}""")
        assertNotNull(missing.error)
    }

    // ------------------------------------------------- search suggestions

    private val searchBody = """
        {"page":1,"results":[
          {"media_type":"movie","id":111,"title":"Godfather","release_date":"2022-06-24"},
          {"media_type":"movie","id":238,"title":"The Godfather","release_date":"1972-03-14"},
          {"media_type":"tv","id":1396,"name":"Breaking Bad","first_air_date":"2008-01-20"},
          {"media_type":"person","id":525,"name":"Christopher Nolan"},
          {"media_type":"movie","id":"x1","title":"Bad Id"},
          {"media_type":"movie","id":238,"title":"The Godfather duplicate"}
        ]}
    """.trimIndent()

    @Test
    fun parseSearchKeepsOnlyMoviesAndShows() {
        val hits = BackgroundSources.parseSearchResults(searchBody)
        assertEquals(3, hits.size)
        assertEquals(BackgroundSources.TitleHit("movie", "111", "Godfather", "2022"), hits[0])
        assertEquals(BackgroundSources.TitleHit("movie", "238", "The Godfather", "1972"), hits[1])
        assertEquals(BackgroundSources.TitleHit("tv", "1396", "Breaking Bad", "2008"), hits[2])
        assertTrue(BackgroundSources.parseSearchResults("not json").isEmpty())
        assertTrue(BackgroundSources.parseSearchResults("""{"oops":true}""").isEmpty())
    }

    @Test
    fun pickBestSearchHitMatchesNameTypeAndYear() {
        val hits = BackgroundSources.parseSearchResults(searchBody)
        // Same name, remake vs classic: the year decides.
        assertEquals("111", BackgroundSources.pickBestSearchHit(hits, "movie", "Godfather", "2022")!!.id)
        assertEquals("238", BackgroundSources.pickBestSearchHit(hits, "movie", "The Godfather", "1972")!!.id)
        // Type must match: a TV suggestion never picks the movie.
        assertNull(BackgroundSources.pickBestSearchHit(hits, "tv", "Godfather", ""))
        assertEquals("1396", BackgroundSources.pickBestSearchHit(hits, "tv", "breaking bad", "")!!.id)
        // Exact name beats a shorter prefix match.
        assertEquals("238", BackgroundSources.pickBestSearchHit(hits, "movie", "The Godfather", "")!!.id)
        // Unrelated name is rejected.
        assertNull(BackgroundSources.pickBestSearchHit(hits, "movie", "Inception", "2010"))
        assertNull(BackgroundSources.pickBestSearchHit(hits, "movie", "   ", ""))
        assertNull(BackgroundSources.pickBestSearchHit(emptyList(), "movie", "The Godfather", ""))
    }
}
