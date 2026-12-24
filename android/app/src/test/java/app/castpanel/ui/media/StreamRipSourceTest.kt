package app.castpanel.ui.media

import app.castpanel.ui.media.data.StreamRipSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamRipSourceTest {

    private val sample = """
        <html><head><title>Fight Club &amp; Co — WatchWave</title></head><body>
        <a href="/get?t=outside" class="group"><span>720p</span><span>Outside</span></a>
        <section id="downloads">
        <a href="/get?t=low" class="group flex"><span>1080p</span><span>Vault</span><span>English</span><span>2.50 GB</span></a>
        <a href="/get?t=top" class="group flex"><span>4K</span><span>Vault</span><span>Hindi + English</span><span>66.39 GB</span></a>
        <a href="/get?t=top" class="group flex"><span>4K</span><span>Vault</span><span>Hindi + English</span><span>66.39 GB</span></a>
        <a href="/get?t=bad" class="group"><span>Unknown quality</span></a>
        <a href="/get?t=unk" class="group"><span>720p</span><span>Hub</span><span>Size unknown</span></a>
        </section>
        </body></html>
    """.trimIndent()

    @Test
    fun parseMirrorsReadsQualityHostLanguageSizeAndSkipsBadRows() {
        val mirrors = StreamRipSource.parseMirrors(sample)
        assertEquals(3, mirrors.size)
        val top = mirrors[0]
        assertEquals("https://streamrip.fun/get?t=top", top.href)
        assertEquals("4K", top.quality)
        assertEquals("Vault", top.host)
        assertEquals("Hindi + English", top.language)
        assertEquals("66.39 GB", top.size)
        assertEquals("1080p", mirrors[1].quality)
        // "Size unknown" is not a language.
        assertEquals("", mirrors[2].language)
        assertEquals("720p", mirrors[2].quality)
    }

    @Test
    fun parseMirrorsNeedsDownloadsSection() {
        assertTrue(StreamRipSource.parseMirrors("<html><body>nothing</body></html>").isEmpty())
    }

    @Test
    fun pageTitleAndEmptyState() {
        assertEquals("Fight Club & Co", StreamRipSource.parsePageTitle(sample))
        assertTrue(StreamRipSource.isEmptyPage("<p>No links yet for this title</p>"))
        assertFalse(StreamRipSource.isEmptyPage(sample))
    }

    @Test
    fun pageUrlOnlyAcceptsNumericIdsAndDefaultsTvToS1E1() {
        assertEquals("https://streamrip.fun/movie/550", StreamRipSource.pageUrl("movie", "550"))
        assertEquals("https://streamrip.fun/tv/1399/2/5", StreamRipSource.pageUrl("tv", "1399", 2, 5))
        assertEquals("https://streamrip.fun/tv/1399/1/1", StreamRipSource.pageUrl("series", "1399"))
        assertNull(StreamRipSource.pageUrl("movie", "tt0137523"))
        assertNull(StreamRipSource.pageUrl("anime", "21"))
        assertNull(StreamRipSource.pageUrl("movie", ""))
    }

    @Test
    fun classifyHeadDetectsContainers() {
        val ebml = byteArrayOf(0x1a.toByte(), 0x45.toByte(), 0xdf.toByte(), 0xa3.toByte(), 0, 0, 0, 0)
        assertEquals("mkv", StreamRipSource.classifyHead(ebml, "application/octet-stream"))
        val mp4 = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte())
        assertEquals("mp4", StreamRipSource.classifyHead(mp4, ""))
        assertEquals("webm", StreamRipSource.classifyHead(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9), "video/webm"))
        assertEquals("mkv", StreamRipSource.classifyHead(byteArrayOf(0, 0, 0, 1, 2, 3, 4, 5, 6), "text/plain"))
        assertNull(StreamRipSource.classifyHead("<!doctype html>".toByteArray(), "text/html; charset=UTF-8"))
        assertNull(StreamRipSource.classifyHead(ByteArray(0), "video/mp4"))
    }

    @Test
    fun totalBytesPrefersContentRangeTotal() {
        assertEquals(3140932398L, StreamRipSource.totalBytes("bytes 0-15/3140932398", "16"))
        assertEquals(16L, StreamRipSource.totalBytes(null, "16"))
        assertEquals(0L, StreamRipSource.totalBytes("bytes 0-15/*", null))
    }

    @Test
    fun fileLabelJoinsNonBlankParts() {
        val f = StreamRipSource.File(
            url = "https://x/y.mkv", quality = "1080p", host = "Vault",
            language = "Hindi + English", size = "26.39 GB", kind = "mkv",
        )
        assertEquals("1080p · Vault · Hindi + English · 26.39 GB", f.label)
    }

    // ------------------------------------------------------- WatchWave URL helpers

    @Test
    fun classifyMediaUrlKnowsStreamTypes() {
        assertEquals("HLS", classifyMediaUrl("https://cdn.example/master.m3u8?token=abc"))
        assertEquals("HLS", classifyMediaUrl("https://cdn.example/live/index.M3U8"))
        assertEquals("DASH", classifyMediaUrl("https://cdn.example/manifest.mpd"))
        assertEquals("MP4", classifyMediaUrl("https://cdn.example/video.mp4"))
        assertEquals("MKV", classifyMediaUrl("https://cdn.example/video.mkv"))
        assertEquals("WebM", classifyMediaUrl("https://cdn.example/video.webm"))
        assertNull(classifyMediaUrl("https://cdn.example/segment.ts"))
        assertNull(classifyMediaUrl("https://cdn.example/embed/abc"))
        assertNull(classifyMediaUrl("blob:https://watchwave.pro/123"))
        assertNull(classifyMediaUrl("data:video/mp4;base64,AAAA"))
        assertNull(classifyMediaUrl(""))
    }

    @Test
    fun parseWatchWaveTitleReadsMovieAndTvPages() {
        val movie = parseWatchWaveTitle("https://watchwave.pro/title/movie/550")
        assertNotNull(movie)
        assertEquals("movie", movie!!.type)
        assertEquals("550", movie.id)
        assertFalse(movie.isTv)
        assertEquals("movie:550", movie.key)

        val tv = parseWatchWaveTitle("https://watchwave.pro/title/tv/1399?season=2&episode=5")
        assertNotNull(tv)
        assertTrue(tv!!.isTv)
        assertEquals(2, tv.season)
        assertEquals(5, tv.episode)

        val tvDefault = parseWatchWaveTitle("https://www.watchwave.pro/title/tv/1399")
        assertEquals(1, tvDefault!!.season)
        assertEquals(1, tvDefault.episode)

        assertNull(parseWatchWaveTitle("https://watchwave.pro/movies"))
        assertNull(parseWatchWaveTitle("https://watchwave.pro/title/movie/abc"))
        assertNull(parseWatchWaveTitle("https://example.com/title/movie/550"))
    }

    @Test
    fun hostAndOriginHelpers() {
        assertEquals("cdn.example", hostOf("https://cdn.example:8443/a/b.m3u8?x=1"))
        assertEquals("https://cdn.example:8443", originOf("https://cdn.example:8443/a/b.m3u8?x=1"))
        assertEquals("", originOf("blob:https://watchwave.pro/1"))
    }

    @Test
    fun cardTitleRefAcceptsOnlyMovieOrTvWithNumericId() {
        assertEquals("movie:238", cardTitleRef("movie", "238")!!.key)
        assertEquals("tv:1396", cardTitleRef(" TV ", " 1396 ")!!.key)
        assertNull(cardTitleRef("anime", "21"))
        assertNull(cardTitleRef("person", "287"))
        assertNull(cardTitleRef("movie", ""))
        assertNull(cardTitleRef("movie", "abc"))
        assertNull(cardTitleRef(null, "238"))
        assertNull(cardTitleRef("movie", "1234567890123"))
    }

    @Test
    fun pickTitleRefMostRecentSignalWins() {
        val url = WatchWaveTitle("movie", "550")
        val card = WatchWaveTitle("movie", "238")
        // Opening a title dialog from search (card) after a /title/ page opened.
        assertEquals(card.key, pickTitleRef(url, 1L, null, 0L, card, 5L)!!.key)
        // Closing back to a /title/ page later.
        assertEquals(url.key, pickTitleRef(url, 9L, null, 0L, card, 5L)!!.key)
        // Embed and card describe the same title: the embed carries S/E.
        val ep = WatchWaveTitle("tv", "1396", 2, 3)
        val same = WatchWaveTitle("tv", "1396")
        assertEquals(ep.key, pickTitleRef(null, 0L, ep, 4L, same, 7L)!!.key)
        assertEquals(3, pickTitleRef(null, 0L, ep, 4L, same, 7L)!!.episode)
        // No signal at all.
        assertNull(pickTitleRef(null, 0L, null, 0L, null, 0L))
        // Embed wins when a cached detail call (same title) came after it.
        assertEquals(ep.key, pickTitleRef(null, 0L, ep, 4L, same, 7L)!!.key)
    }
}
