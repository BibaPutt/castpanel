package app.castpanel.net

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WH015 T-03 (WS schema, phone side): builders emit the documented shapes. */
class WsProtocolTest {

    @Test
    fun `sessionStartLink emits the PLAN link shape`() {
        val obj = WsProtocol.sessionStartLink(
            "http://192.168.1.5:8791/cast/abc/files/v.mp4",
            null, "My Video", "h264", "aac",
        )
        assertEquals(1, obj.getInt("v"))
        assertEquals("session.start", obj.getString("type"))
        assertEquals("link", obj.getString("lane"))
        assertTrue(obj.getBoolean("adfree"))
        assertEquals("My Video", obj.getString("title"))
        val media = obj.getJSONObject("media")
        assertEquals("h264", media.getString("vcodec"))
        assertEquals("aac", media.getString("acodec"))
        assertFalse(media.has("audioUrl"))
    }

    @Test
    fun `sessionStartLink carries a separate audioUrl when present`() {
        val obj = WsProtocol.sessionStartLink(
            "http://x/v.mp4", "http://x/a.m4a", "T", "h264", "aac",
        )
        assertEquals("http://x/a.m4a", obj.getJSONObject("media").getString("audioUrl"))
        assertEquals("session.stop", WsProtocol.sessionStop().getString("type"))
        val cmd = WsProtocol.sessionCommand("pause")
        assertEquals("session.command", cmd.getString("type"))
        assertEquals("pause", cmd.getString("action"))
    }

    @Test
    fun `sessionStartLink carries skipSegments only when present`() {
        val with = WsProtocol.sessionStartLink(
            "http://x/v.mp4", null, "T", "h264", "aac",
            listOf(31.596 to 237.827, 302.0 to 305.5),
        )
        val segs = with.getJSONObject("media").getJSONArray("skipSegments")
        assertEquals(2, segs.length())
        assertEquals(237.827, segs.getJSONArray(0).getDouble(1), 0.001)
        val without = WsProtocol.sessionStartLink(
            "http://x/v.mp4", null, "T", "h264", "aac",
        )
        assertFalse(without.getJSONObject("media").has("skipSegments"))
    }

    @Test
    fun `sessionStartLink carries WH024 rung resume fields only when set`() {
        val bare = WsProtocol.sessionStartLink("http://x/v.mp4", null, "T", "h264", "aac")
        val bareMedia = bare.getJSONObject("media")
        assertFalse(bareMedia.has("rung"))
        assertFalse(bareMedia.has("bitrateKbps"))
        assertFalse(bareMedia.has("resumePos"))
        assertFalse(bareMedia.has("reresolve"))

        val full = WsProtocol.sessionStartLink(
            "http://x/v.mp4", null, "T", "h264", "aac",
            rung = "720p", bitrateKbps = 2800, resumePos = 123.5, reresolve = true,
        )
        val m = full.getJSONObject("media")
        assertEquals("720p", m.getString("rung"))
        assertEquals(2800, m.getInt("bitrateKbps"))
        assertEquals(123.5, m.getDouble("resumePos"), 0.001)
        assertTrue(m.getBoolean("reresolve"))
    }

    @Test
    fun `sessionStartLink carries extra playback headers without duplicating referer or userAgent`() {
        val bare = WsProtocol.sessionStartLink("http://x/v.mp4", null, "T", "h264", "aac")
        assertFalse(bare.getJSONObject("media").has("headers"))

        val full = WsProtocol.sessionStartLink(
            "http://x/v.mp4", null, "T", "h264", "aac",
            referer = "https://embed.vidrift.net/",
            userAgent = "UA",
            headers = linkedMapOf(
                "Referer" to "https://embed.vidrift.net/",
                "User-Agent" to "UA",
                "Origin" to "https://embed.vidrift.net",
                "sec-fetch-site" to "same-origin",
                "sec-fetch-dest" to "empty",
            ),
        )
        val m = full.getJSONObject("media")
        assertEquals("https://embed.vidrift.net/", m.getString("referer"))
        assertEquals("UA", m.getString("userAgent"))
        val h = m.getJSONObject("headers")
        assertEquals(3, h.length())
        assertFalse(h.has("Referer"))
        assertFalse(h.has("User-Agent"))
        assertEquals("https://embed.vidrift.net", h.getString("Origin"))
        assertEquals("same-origin", h.getString("sec-fetch-site"))
        assertEquals("empty", h.getString("sec-fetch-dest"))
    }

    @Test
    fun `hello carries type and token`() {
        val obj = WsProtocol.hello("tok123")
        assertEquals("hello", obj.getString("type"))
        assertEquals("tok123", obj.getString("token"))
    }

    @Test
    fun `ping stop unpair are bare typed objects`() {
        assertEquals("ping", WsProtocol.ping().getString("type"))
        assertEquals("stop", WsProtocol.stop().getString("type"))
        assertEquals("unpair", WsProtocol.unpair().getString("type"))
        assertEquals(1, WsProtocol.ping().length())
    }

    @Test
    fun `castState casting includes lane and bitrate, idle omits them`() {
        val on = WsProtocol.castState("casting", "B", 128_000)
        assertEquals("cast_state", on.getString("type"))
        assertEquals("casting", on.getString("state"))
        assertEquals("B", on.getString("lane"))
        assertEquals(128_000, on.getInt("bitrate"))
        val off = WsProtocol.castState("idle")
        assertEquals("idle", off.getString("state"))
        assertFalse(off.has("lane"))
        assertFalse(off.has("bitrate"))
    }

    @Test
    fun `metadata carries all fields with correct types`() {
        val obj = WsProtocol.metadata(
            title = "Song", artist = "Artist", album = "Album", app = "BitChord",
            pkg = "com.music.bitchord", playing = true,
            positionMs = 1234L, durationMs = 200_000L, bitrateBps = 128_000,
        )
        assertEquals("metadata", obj.getString("type"))
        assertEquals("Song", obj.getString("title"))
        assertEquals("com.music.bitchord", obj.getString("package"))
        assertTrue(obj.getBoolean("playing"))
        assertEquals(1234L, obj.getLong("positionMs"))
        assertEquals(200_000L, obj.getLong("durationMs"))
        assertEquals(128_000, obj.getInt("bitrate"))
    }

    @Test
    fun `mediaKey builder matches receiverd dispatch table`() {
        val obj = WsProtocol.mediaKey("next")
        assertEquals("media_key", obj.getString("type"))
        assertEquals("next", obj.getString("key"))
    }

    @Test
    fun `round-trip through JSON text preserves fields`() {
        val text = WsProtocol.hello("abc").toString()
        val parsed = JSONObject(text)
        assertEquals("hello", parsed.optString("type"))
        assertEquals("abc", parsed.optString("token"))
        // Unknown fields are tolerated by construction (optString defaults).
        assertEquals("", parsed.optString("nope"))
    }
}
