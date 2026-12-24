package app.castpanel.net

import org.json.JSONObject

/**
 * Builders for the phone -> Pi WebSocket control protocol (PLAN.md §7.2),
 * extracted from ControlClient/CastPanelState for WH015 T-03 JVM tests.
 * receiverd ignores unknown fields and unknown types ({"error":"unknown_type"}),
 * and rejects malformed JSON by dropping the message.
 */
internal object WsProtocol {

    fun hello(token: String): JSONObject =
        JSONObject().put("type", "hello").put("token", token)

    fun ping(): JSONObject = JSONObject().put("type", "ping")

    fun stop(): JSONObject = JSONObject().put("type", "stop")

    fun unpair(): JSONObject = JSONObject().put("type", "unpair")

    fun castState(state: String, lane: String? = null, bitrateBps: Int? = null): JSONObject {
        val obj = JSONObject().put("type", "cast_state").put("state", state)
        if (lane != null) obj.put("lane", lane)
        if (bitrateBps != null) obj.put("bitrate", bitrateBps)
        return obj
    }

    fun metadata(
        title: String,
        artist: String,
        album: String,
        app: String,
        pkg: String,
        playing: Boolean,
        positionMs: Long,
        durationMs: Long,
        bitrateBps: Int,
        artworkB64: String? = null,
    ): JSONObject =
        JSONObject().put("type", "metadata")
            .put("title", title).put("artist", artist)
            .put("album", album).put("app", app)
            .put("package", pkg)
            .put("playing", playing)
            .put("positionMs", positionMs).put("durationMs", durationMs)
            .put("bitrate", bitrateBps)
            .put("artworkB64", artworkB64 ?: "")

    /** Split artwork frame: keeps large Base64 JPEG off the metadata path. */
    fun artwork(artworkB64: String): JSONObject =
        JSONObject().put("type", "artwork").put("artworkB64", artworkB64)

    /** Pi -> phone direction (documented here so both sides share one schema). */
    fun mediaKey(key: String): JSONObject =
        JSONObject().put("type", "media_key").put("key", key)

    /**
     * Lane AF-2 link cast (PLAN.md SS7.3): phone-resolved direct stream
     * URL(s); the Pi is a dumb player. [audioUrl] is the separate audio
     * track for video-only picks (Pi mpv --audio-file).
     */
    fun sessionStartLink(
        url: String,
        audioUrl: String?,
        title: String,
        vcodec: String,
        acodec: String,
        skipSegments: List<Pair<Double, Double>> = emptyList(),
        rung: String = "",
        bitrateKbps: Int = 0,
        resumePos: Double = 0.0,
        reresolve: Boolean = false,
        isLive: Boolean = false,
        referer: String = "",
        userAgent: String = "",
        headers: Map<String, String> = emptyMap(),
    ): JSONObject {
        val media = JSONObject()
            .put("url", url)
            .put("vcodec", vcodec)
            .put("acodec", acodec)
        if (!audioUrl.isNullOrBlank()) media.put("audioUrl", audioUrl)
        // WH024 watch mode: ABR rung + resume position (omitted when unset).
        if (rung.isNotBlank()) media.put("rung", rung)
        if (bitrateKbps > 0) media.put("bitrateKbps", bitrateKbps)
        if (resumePos > 0.0) media.put("resumePos", resumePos)
        if (reresolve) media.put("reresolve", true)
        if (isLive) media.put("isLive", true)
        // HTTP headers the CDN needs (e.g. Flickola/VidRift HLS: Referer + browser UA).
        if (referer.isNotBlank()) media.put("referer", referer)
        if (userAgent.isNotBlank()) media.put("userAgent", userAgent)
        // Extra headers beyond Referer/User-Agent (e.g. the VidRift embed-host
        // gate needs Origin + Sec-Fetch-* + client hints on Orion manifests).
        val extra = JSONObject()
        headers.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank() &&
                !k.equals("Referer", ignoreCase = true) &&
                !k.equals("User-Agent", ignoreCase = true)
            ) extra.put(k, v)
        }
        if (extra.length() > 0) media.put("headers", extra)
        if (skipSegments.isNotEmpty()) {
            val arr = org.json.JSONArray()
            skipSegments.forEach { (s, e) ->
                arr.put(org.json.JSONArray().put(s).put(e))
            }
            media.put("skipSegments", arr)
        }
        return JSONObject()
            .put("v", 1)
            .put("type", "session.start")
            .put("lane", "link")
            .put("adfree", true)
            .put("media", media)
            .put("title", title)
    }

    fun sessionStop(): JSONObject = JSONObject().put("type", "session.stop")

    /** Website / direct link fallback: the Pi resolves the page (yt-dlp) and plays it. */
    fun webPlay(url: String): JSONObject =
        JSONObject().put("type", "web.play").put("url", url)

    fun webStop(): JSONObject = JSONObject().put("type", "web.stop")

    fun iptvStop(): JSONObject = JSONObject().put("type", "iptv.stop")

    fun sessionCommand(action: String): JSONObject =
        JSONObject().put("type", "session.command").put("action", action)

    // WH025 Pi-routed transport (the Watch session lives on the Pi).
    fun commandSeek(positionSec: Double): JSONObject =
        sessionCommand("seek").put("position", positionSec)

    fun commandSeekRel(deltaSec: Double): JSONObject =
        sessionCommand("seek_rel").put("delta", deltaSec)

    fun commandSpeed(speed: Double): JSONObject =
        sessionCommand("speed").put("speed", speed)

    /** sid null -> the Pi turns captions off. */
    fun commandSid(sid: Int?): JSONObject =
        sessionCommand("sid").put("sid", sid ?: -1)

    /** Pick an audio track id from watch.status.audio. */
    fun commandAid(aid: Int): JSONObject =
        sessionCommand("aid").put("aid", aid)

    /** TV video debug stats overlay on/off (persisted on the Pi). */
    fun commandStats(enabled: Boolean): JSONObject =
        sessionCommand("stats").put("stats", enabled)

    fun commandVolume(value: Int): JSONObject =
        sessionCommand("volume").put("value", value)

    /** Pi system actions: "clean_memory" | "reboot" | "power_off". */
    fun systemAction(action: String): JSONObject =
        JSONObject().put("type", "system").put("action", action)
}
