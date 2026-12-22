package app.castpanel.adfree

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lane AF-2 (PLAN SS6.5): pure picker + URL helpers, JVM-tested without NewPipe. */
class LinkStreamPickerTest {

    private fun cand(
        url: String = "http://x/v",
        isAudio: Boolean = false,
        muxed: Boolean = false,
        height: Int = 720,
        format: String = "mp4",
        bitrateKbps: Int = 2000,
        contentLength: Long = -1L,
        fps: Int = 0,
        lang: String = "",
        audioTrackName: String = "",
    ) = StreamCandidate(url, isAudio, muxed, height, format, bitrateKbps, contentLength, fps,
        lang, audioTrackName)

    @Test
    fun `muxed mp4 at or under 1080p is preferred, highest height wins`() {
        val result = LinkStreamPicker.pick(
            title = "T",
            muxed = listOf(
                cand(url = "http://x/720", muxed = true, height = 720),
                cand(url = "http://x/1080", muxed = true, height = 1080),
                cand(url = "http://x/2160", muxed = true, height = 2160),
            ),
            videoOnly = listOf(cand(url = "http://x/vo1080", height = 1080)),
            audio = listOf(cand(url = "http://x/a", isAudio = true, format = "m4a", height = 0)),
            hlsUrl = "http://x/live.m3u8",
            dashMpdUrl = null,
            isLive = false,
            maxHeight = 1080,
        )
        val link = (result as ResolveResult.Success).link
        assertEquals("http://x/1080", link.videoUrl)
        assertNull(link.audioUrl)
        assertTrue(link.muxed)
        assertEquals("h264", link.vcodec)
        assertEquals("aac", link.acodec)
    }

    @Test
    fun `english audio is preferred over a higher bitrate non-English track`() {
        val result = LinkStreamPicker.pick(
            title = "T",
            muxed = emptyList(),
            videoOnly = listOf(cand(url = "http://x/v720", height = 720)),
            audio = listOf(
                cand(url = "http://x/hi", isAudio = true, format = "m4a", height = 0,
                    bitrateKbps = 128, lang = "hi"),
                cand(url = "http://x/en", isAudio = true, format = "m4a", height = 0,
                    bitrateKbps = 64, lang = "en"),
            ),
            hlsUrl = null, dashMpdUrl = null, isLive = false,
        )
        val link = (result as ResolveResult.Success).link
        assertEquals("http://x/en", link.audioUrl)
    }

    @Test
    fun `separate video-only plus audio picks mp4 video and best m4a audio`() {
        val result = LinkStreamPicker.pick(
            title = "T",
            muxed = emptyList(),
            videoOnly = listOf(
                cand(url = "http://x/v720webm", height = 720, format = "webm"),
                cand(url = "http://x/v1080mp4", height = 1080, format = "mp4"),
            ),
            audio = listOf(
                cand(url = "http://x/a96", isAudio = true, format = "m4a", height = 0, bitrateKbps = 96),
                cand(url = "http://x/a160", isAudio = true, format = "m4a", height = 0, bitrateKbps = 160),
            ),
            hlsUrl = null,
            dashMpdUrl = null,
            isLive = false,
            maxHeight = 1080,
        )
        val link = (result as ResolveResult.Success).link
        assertEquals("http://x/v1080mp4", link.videoUrl)
        assertEquals("http://x/a160", link.audioUrl)
        assertFalse(link.muxed)
    }

    @Test
    fun `higher adaptive video beats low resolution muxed stream`() {
        val result = LinkStreamPicker.pick(
            title = "T",
            muxed = listOf(cand(url = "http://x/muxed144", muxed = true,
                height = 144, bitrateKbps = 80)),
            videoOnly = listOf(cand(url = "http://x/video720", height = 720)),
            audio = listOf(cand(url = "http://x/audio", isAudio = true,
                format = "m4a", height = 0)),
            hlsUrl = null, dashMpdUrl = null, isLive = false,
        )
        val link = (result as ResolveResult.Success).link
        assertEquals("http://x/video720", link.videoUrl)
        assertEquals("http://x/audio", link.audioUrl)
        assertEquals(720, link.rungHeight)
    }

    @Test
    fun `hls then dash manifest fallbacks when no progressive streams`() {
        val hls = LinkStreamPicker.pick(
            "T", emptyList(), emptyList(), emptyList(),
            hlsUrl = "http://x/master.m3u8", dashMpdUrl = "http://x/m.mpd", isLive = false,
        )
        assertEquals("http://x/master.m3u8", (hls as ResolveResult.Success).link.videoUrl)

        val dash = LinkStreamPicker.pick(
            "T", emptyList(), emptyList(), emptyList(),
            hlsUrl = null, dashMpdUrl = "http://x/m.mpd", isLive = false,
        )
        assertEquals("http://x/m.mpd", (dash as ResolveResult.Success).link.videoUrl)
    }

    @Test
    fun `nothing playable and live streams fail honestly`() {
        val none = LinkStreamPicker.pick(
            "T",
            muxed = listOf(cand(url = "http://x/2160", muxed = true, height = 2160)),
            videoOnly = emptyList(), audio = emptyList(),
            hlsUrl = null, dashMpdUrl = null, isLive = false,
        )
        assertTrue(none is ResolveResult.Failed)

        val live = LinkStreamPicker.pick(
            "T",
            muxed = listOf(cand(muxed = true)),
            videoOnly = emptyList(), audio = emptyList(),
            hlsUrl = "http://x/live.m3u8", dashMpdUrl = null, isLive = true,
        )
        assertTrue(live is ResolveResult.Success)
        assertEquals("http://x/live.m3u8", (live as ResolveResult.Success).link.videoUrl)
        assertTrue(live.link.isLive)
    }

    @Test
    fun `video-only without audio does not fake a silent success`() {
        val result = LinkStreamPicker.pick(
            "T",
            muxed = emptyList(),
            videoOnly = listOf(cand(height = 720)),
            audio = emptyList(),
            hlsUrl = null, dashMpdUrl = null, isLive = false,
        )
        assertTrue(result is ResolveResult.Failed)
    }

    @Test
    fun `segment stub urls are rejected in favour of full files or dash`() {
        // Field evidence: 1.24 MB stub claiming 481 s at 2500 kbit/s (real
        // full file would be ~150 MB) — headers only, black video on the Pi.
        val stub = cand(url = "http://x/stub", height = 1080, bitrateKbps = 2500, contentLength = 1_243_777L)
        val full = cand(url = "http://x/720full", height = 720, bitrateKbps = 1500, contentLength = 90_000_000L)
        val audio = cand(url = "http://x/a", isAudio = true, format = "m4a", height = 0, bitrateKbps = 128, contentLength = 7_700_000L)
        val picked = LinkStreamPicker.pick(
            "T", emptyList(), listOf(stub, full), listOf(audio),
            hlsUrl = null, dashMpdUrl = "http://x/m.mpd", isLive = false, durationSec = 481,
        )
        assertEquals("http://x/720full", (picked as ResolveResult.Success).link.videoUrl)

        val onlyStub = LinkStreamPicker.pick(
            "T", emptyList(), listOf(stub), listOf(audio),
            hlsUrl = null, dashMpdUrl = "http://x/m.mpd", isLive = false, durationSec = 481,
        )
        assertEquals("http://x/m.mpd", (onlyStub as ResolveResult.Success).link.videoUrl)
    }

    @Test
    fun `60fps streams lose to 30fps under the height cap`() {
        val audio = cand(url = "http://x/a", isAudio = true, format = "m4a", height = 0, bitrateKbps = 128)
        val picked = LinkStreamPicker.pick(
            "T", emptyList(),
            listOf(
                cand(url = "http://x/1080p60", height = 1080, fps = 60, bitrateKbps = 12000),
                cand(url = "http://x/720p30", height = 720, fps = 30),
            ),
            listOf(audio),
            hlsUrl = null, dashMpdUrl = null, isLive = false,
        )
        assertEquals("http://x/720p30", (picked as ResolveResult.Success).link.videoUrl)

        val only60 = LinkStreamPicker.pick(
            "T", emptyList(),
            listOf(cand(url = "http://x/1080p60", height = 1080, fps = 60, bitrateKbps = 12000)),
            listOf(audio),
            hlsUrl = null, dashMpdUrl = null, isLive = false, maxHeight = 1080,
        )
        assertEquals("http://x/1080p60", (only60 as ResolveResult.Success).link.videoUrl)
    }

    @Test
    fun `h264 720p beats vp9 1080p because the Pi hardware-decodes h264 only`() {
        val audio = cand(url = "http://x/a", isAudio = true, format = "m4a", height = 0, bitrateKbps = 128)
        val picked = LinkStreamPicker.pick(
            "T", emptyList(),
            listOf(
                cand(url = "http://x/vp9-1080", height = 1080, format = "webm", bitrateKbps = 5000),
                cand(url = "http://x/avc-720", height = 720, format = "mp4", bitrateKbps = 2500),
            ),
            listOf(audio),
            hlsUrl = null, dashMpdUrl = null, isLive = false,
        )
        val link = (picked as ResolveResult.Success).link
        assertEquals("http://x/avc-720", link.videoUrl)
        assertEquals("h264", link.vcodec)
        assertEquals(720, link.rungHeight)
    }

    @Test
    fun `muxed h264 is never replaced by video-only vp9`() {
        val audio = cand(url = "http://x/a", isAudio = true, format = "m4a", height = 0, bitrateKbps = 128)
        val picked = LinkStreamPicker.pick(
            "T",
            listOf(cand(url = "http://x/muxed360", muxed = true, height = 360, format = "mp4", bitrateKbps = 700)),
            listOf(cand(url = "http://x/vp9-1080", height = 1080, format = "webm", bitrateKbps = 5000)),
            listOf(audio),
            hlsUrl = null, dashMpdUrl = null, isLive = false,
        )
        val link = (picked as ResolveResult.Success).link
        assertEquals("http://x/muxed360", link.videoUrl)
        assertNull(link.audioUrl)
        assertTrue(link.muxed)
    }

    @Test
    fun `1080p30 beats 1080p60 at the same height`() {
        val audio = cand(url = "http://x/a", isAudio = true, format = "m4a", height = 0, bitrateKbps = 128)
        val picked = LinkStreamPicker.pick(
            "T", emptyList(),
            listOf(
                cand(url = "http://x/1080p60", height = 1080, fps = 60, bitrateKbps = 12000),
                cand(url = "http://x/1080p30", height = 1080, fps = 30, bitrateKbps = 5000),
            ),
            listOf(audio),
            hlsUrl = null, dashMpdUrl = null, isLive = false,
        )
        assertEquals("http://x/1080p30", (picked as ResolveResult.Success).link.videoUrl)
    }

    @Test
    fun `contentLengthFromUrl reads the clen param`() {
        assertEquals(1243777L, contentLengthFromUrl("https://x/videoplayback?itag=137&clen=1243777&dur=481"))
        assertEquals(80911999L, contentLengthFromUrl("https://x/videoplayback?clen=80911999&itag=137"))
        assertEquals(-1L, contentLengthFromUrl("https://x/movie.mp4"))
        assertEquals(-1L, contentLengthFromUrl("https://x/v?clen=abc"))
    }

    @Test
    fun `extractUrl finds the link inside shared text`() {
        assertEquals(
            "https://youtu.be/dQw4w9WgXcQ",
            extractUrl("check this https://youtu.be/dQw4w9WgXcQ please"),
        )
        assertEquals(
            "https://example.com/a.mp4",
            extractUrl("(https://example.com/a.mp4)"),
        )
        assertNull(extractUrl("no link here"))
    }

    @Test
    fun `isYouTubeLink classifies hosts`() {
        assertTrue(isYouTubeLink("https://www.youtube.com/watch?v=abc"))
        assertTrue(isYouTubeLink("https://youtu.be/abc"))
        assertTrue(isYouTubeLink("https://music.youtube.com/watch?v=abc"))
        assertFalse(isYouTubeLink("https://example.com/movie.mp4"))
        assertFalse(isYouTubeLink("https://notyoutube.com/watch?v=abc"))
    }

    @Test
    fun `direct media urls vs web pages`() {
        assertTrue(isDirectMediaUrl("https://example.com/movie.mp4"))
        assertTrue(isDirectMediaUrl("https://example.com/live/master.m3u8?t=1"))
        assertTrue(isDirectMediaUrl("https://rr1.googlevideo.com/videoplayback?itag=137"))
        assertFalse(isDirectMediaUrl("https://www.desicinemas.si/movies/main-vaapas-aaunga-dow/"))
        assertFalse(isDirectMediaUrl("https://example.com/watch?v=abc"))
    }

    @Test
    fun `extractYouTubeId handles watch youtu be shorts live forms`() {
        assertEquals("dQw4w9WgXcQ", extractYouTubeId("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=4s"))
        assertEquals("dQw4w9WgXcQ", extractYouTubeId("https://youtu.be/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", extractYouTubeId("https://youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", extractYouTubeId("https://music.youtube.com/watch?v=dQw4w9WgXcQ&list=RD"))
        assertEquals(null, extractYouTubeId("https://example.com/movie.mp4"))
        assertEquals(null, extractYouTubeId("not a url"))
    }

    @Test
    fun `parseHeight handles newpipe resolution strings`() {
        assertEquals(720, parseHeight("720p"))
        assertEquals(1080, parseHeight("1080p60"))
        assertEquals(720, parseHeight("1280x720"))
        assertEquals(2160, parseHeight("4K"))
        assertEquals(0, parseHeight(""))
        assertEquals(0, parseHeight(null))
    }
}
