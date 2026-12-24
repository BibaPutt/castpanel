package app.castpanel.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Multi-phone sync: state.snapshot -> PiNow for every kind the Pi reports. */
class PiNowTest {

    @Test
    fun `idle or empty snapshot means nothing is playing on the TV`() {
        assertNull(PiNow.fromSnapshot(JSONObject("""{"type":"state.snapshot","kind":"idle"}""")))
        assertNull(PiNow.fromSnapshot(JSONObject("""{"type":"state.snapshot"}""")))
    }

    @Test
    fun `link snapshot carries title progress and capabilities`() {
        val snap = JSONObject(
            """
            {"type":"state.snapshot","revision":7,"kind":"link","title":"Inception",
             "source":"https://cdn.example/movie.m3u8",
             "playback":{"state":"playing","position":125.5,"duration":8880.0,
                         "speed":1.25,"paused":false,"isLive":false},
             "capabilities":{"canPause":true,"canSeek":true,"canSpeed":true,
                             "canVolume":true,"canMute":true,"canNext":false,
                             "canPrev":false,"canStop":true},
             "media":{"rung":"1080p"}}
            """.trimIndent(),
        )
        val now = PiNow.fromSnapshot(snap)!!
        assertEquals("link", now.kind)
        assertEquals("Inception", now.title)
        assertEquals("playing", now.state)
        assertTrue(now.isPlaying)
        assertEquals(125.5, now.positionSec!!, 0.001)
        assertEquals(8880.0, now.durationSec, 0.001)
        assertEquals(1.25f, now.speed, 0.001f)
        assertTrue(now.canSeek)
        assertTrue(now.canSpeed)
        assertTrue(now.canPause)
        assertTrue(now.canStop)
        assertFalse(now.canNext)
        assertFalse(now.isLive)
    }

    @Test
    fun `paused link is not playing`() {
        val snap = JSONObject(
            """
            {"type":"state.snapshot","kind":"youtube","title":"Clip",
             "playback":{"state":"paused","position":10.0,"duration":60.0,
                         "speed":1.0,"paused":true,"isLive":false},
             "capabilities":{"canPause":true,"canSeek":true,"canSpeed":true}}
            """.trimIndent(),
        )
        val now = PiNow.fromSnapshot(snap)!!
        assertEquals("youtube", now.kind)
        assertFalse(now.isPlaying)
        assertTrue(now.paused)
        assertTrue(now.canSeek)
    }

    @Test
    fun `cast snapshot from another phone is pause and volume only`() {
        val snap = JSONObject(
            """
            {"type":"state.snapshot","kind":"cast","title":"Casting from YouTube",
             "playback":{"state":"playing","position":42.0,"duration":0.0,
                         "speed":1.0,"paused":false,"isLive":false},
             "capabilities":{"canPause":true,"canSeek":false,"canSpeed":false,
                             "canVolume":true,"canNext":false,"canPrev":false,
                             "canStop":true},
             "media":{"app":"YouTube"}}
            """.trimIndent(),
        )
        val now = PiNow.fromSnapshot(snap)!!
        assertEquals("cast", now.kind)
        assertTrue(now.isPlaying)
        assertFalse(now.canSeek)
        assertFalse(now.canSpeed)
        assertTrue(now.canPause)
        assertEquals("YouTube", now.app)
    }

    @Test
    fun `audio snapshot keeps the Pi title and pause state`() {
        val snap = JSONObject(
            """
            {"type":"state.snapshot","kind":"audio","title":"Kesariya - Arijit Singh",
             "playback":{"state":"paused","position":30.0,"duration":240.0,
                         "speed":1.0,"paused":true,"isLive":false},
             "capabilities":{"canPause":true,"canSeek":false,"canSpeed":false,
                             "canVolume":true,"canStop":true},
             "media":{"artist":"Arijit Singh","album":"Brahmastra","app":"Spotify"}}
            """.trimIndent(),
        )
        val now = PiNow.fromSnapshot(snap)!!
        assertEquals("audio", now.kind)
        assertEquals("Kesariya - Arijit Singh", now.title)
        assertTrue(now.paused)
        assertFalse(now.isPlaying)
        assertFalse(now.canSeek)
        assertEquals("Arijit Singh", now.artist)
        assertEquals("Brahmastra", now.album)
        assertEquals(240.0, now.durationSec, 0.001)
    }

    @Test
    fun `iptv snapshot is live and never seekable even if caps claim otherwise`() {
        val snap = JSONObject(
            """
            {"type":"state.snapshot","kind":"iptv","title":"Star Sports 1",
             "playback":{"state":"playing","position":null,"duration":0.0,
                         "speed":1.0,"paused":false,"isLive":true},
             "capabilities":{"canPause":true,"canSeek":true,"canSpeed":true,
                             "canNext":true,"canPrev":true}}
            """.trimIndent(),
        )
        val now = PiNow.fromSnapshot(snap)!!
        assertEquals("iptv", now.kind)
        assertTrue(now.isLive)
        assertFalse(now.canSeek)
        assertTrue(now.canNext)
        assertTrue(now.canPrev)
        assertNull(now.positionSec)
    }

    @Test
    fun `ambient snapshot uses the fallback title when empty`() {
        val snap = JSONObject(
            """
            {"type":"state.snapshot","kind":"ambient","title":"",
             "playback":{"state":"playing","position":null,"duration":0.0,
                         "speed":1.0,"paused":false,"isLive":false},
             "capabilities":{"canPause":true,"canSeek":false,"canSpeed":false,
                             "canNext":true,"canPrev":true},
             "media":{"photos":12,"enabled":true}}
            """.trimIndent(),
        )
        val now = PiNow.fromSnapshot(snap)!!
        assertEquals("ambient", now.kind)
        assertEquals("Ambient photos", now.title)
        assertTrue(now.canNext)
        assertFalse(now.canSeek)
        assertFalse(now.canSpeed)
    }

    @Test
    fun `missing capabilities fall back to honest kind defaults`() {
        val audio = PiNow.fromSnapshot(
            JSONObject(
                """
                {"type":"state.snapshot","kind":"audio","title":"Song - Singer",
                 "playback":{"state":"playing","position":5.0,"duration":200.0,
                             "paused":false,"isLive":false}}
                """.trimIndent(),
            ),
        )!!
        assertFalse(audio.canSeek)
        assertFalse(audio.canSpeed)
        assertTrue(audio.canPause)
        assertTrue(audio.canStop)

        val link = PiNow.fromSnapshot(
            JSONObject(
                """
                {"type":"state.snapshot","kind":"link","title":"Movie",
                 "playback":{"state":"playing","position":5.0,"duration":100.0,
                             "paused":false,"isLive":false}}
                """.trimIndent(),
            ),
        )!!
        assertTrue(link.canSeek)
        assertTrue(link.canSpeed)

        val live = PiNow.fromSnapshot(
            JSONObject(
                """
                {"type":"state.snapshot","kind":"link","title":"Live",
                 "playback":{"state":"playing","position":null,"duration":0.0,
                             "paused":false,"isLive":true}}
                """.trimIndent(),
            ),
        )!!
        assertTrue(live.isLive)
        assertFalse(live.canSeek)
        assertTrue(live.canSpeed)
    }

    @Test
    fun `fallback titles are plain english for every kind`() {
        assertEquals("Music on TV", PiNow.fallbackTitle("audio"))
        assertEquals("Casting to TV", PiNow.fallbackTitle("cast"))
        assertEquals("Ambient photos", PiNow.fallbackTitle("ambient"))
        assertEquals("Live TV", PiNow.fallbackTitle("iptv"))
        assertEquals("TV player", PiNow.fallbackTitle("link"))
        assertEquals("TV player", PiNow.fallbackTitle("youtube"))
    }
}
