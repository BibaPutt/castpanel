package app.castpanel.ui

import org.json.JSONObject

/**
 * Authoritative "what is playing on the TV" parsed from the Pi's
 * state.snapshot. Every paired phone receives the same snapshot, so any
 * phone can show the title, progress and controls for what another phone
 * cast (WatchWave link, YouTube, live TV, screen mirror, music, ambient).
 */
data class PiNow(
    /** youtube | link | iptv | cast | audio | ambient */
    val kind: String,
    val title: String,
    val source: String = "",
    /** playing | paused | starting | error */
    val state: String = "starting",
    val paused: Boolean = false,
    val isLive: Boolean = false,
    val positionSec: Double? = null,
    val durationSec: Double = 0.0,
    val speed: Float = 1f,
    val canPause: Boolean = true,
    val canSeek: Boolean = false,
    val canSpeed: Boolean = false,
    val canNext: Boolean = false,
    val canPrev: Boolean = false,
    val canStop: Boolean = true,
    val canVolume: Boolean = true,
    val artist: String = "",
    val album: String = "",
    val app: String = "",
    val error: String? = null,
) {
    /** True only when the Pi says it is playing and not paused. */
    val isPlaying: Boolean get() = state == "playing" && !paused

    val isVideoLink: Boolean get() = kind == KIND_LINK || kind == KIND_YOUTUBE

    companion object {
        const val KIND_LINK = "link"
        const val KIND_YOUTUBE = "youtube"
        const val KIND_IPTV = "iptv"
        const val KIND_CAST = "cast"
        const val KIND_AUDIO = "audio"
        const val KIND_AMBIENT = "ambient"

        /** Plain-English header fallback when the Pi snapshot has no title. */
        fun fallbackTitle(kind: String): String = when (kind) {
            KIND_AUDIO -> "Music on TV"
            KIND_CAST -> "Casting to TV"
            KIND_AMBIENT -> "Ambient photos"
            KIND_IPTV -> "Live TV"
            else -> "TV player"
        }

        /**
         * Null when the TV is idle (or the snapshot has no usable kind).
         * Missing capability flags fall back to what the kind can really do
         * on the Pi, never to a guess that a button works.
         */
        fun fromSnapshot(snap: JSONObject): PiNow? {
            val kind = snap.optString("kind").trim()
            if (kind.isBlank() || kind == "idle") return null
            val pb = snap.optJSONObject("playback")
            val caps = snap.optJSONObject("capabilities")
            val media = snap.optJSONObject("media")

            val isLive = (pb?.optBoolean("isLive", false) ?: false) ||
                snap.optBoolean("isLive", false) || kind == KIND_IPTV

            val position = when {
                pb != null && !pb.isNull("position") ->
                    pb.optDouble("position").takeIf { !it.isNaN() }
                !snap.isNull("position") ->
                    snap.optDouble("position").takeIf { !it.isNaN() }
                else -> null
            }
            val durationRaw = pb?.optDouble("duration", 0.0)
                ?: snap.optDouble("duration", 0.0)
            val duration = if (durationRaw.isNaN() || durationRaw < 0.0) 0.0 else durationRaw

            val paused = pb?.optBoolean("paused", false) ?: snap.optBoolean("paused", false)
            val speedRaw = pb?.optDouble("speed", 1.0) ?: snap.optDouble("speed", 1.0)
            val speed = if (speedRaw.isNaN() || speedRaw <= 0.0) 1f else speedRaw.toFloat()
            val state = pb?.optString("state").orEmpty()
                .ifBlank { snap.optString("state") }
                .ifBlank { if (paused) "paused" else "playing" }

            val canPause = caps?.optBoolean("canPause", true) ?: true
            val speedDefault = kind == KIND_LINK || kind == KIND_YOUTUBE
            val canSpeed = caps?.optBoolean("canSpeed", speedDefault) ?: speedDefault
            val playlistDefault = kind == KIND_IPTV || kind == KIND_AMBIENT
            val canNext = caps?.optBoolean("canNext", playlistDefault) ?: playlistDefault
            val canPrev = caps?.optBoolean("canPrev", playlistDefault) ?: playlistDefault
            val seekDefault = (kind == KIND_LINK || kind == KIND_YOUTUBE) &&
                !isLive && duration > 0.0
            val canSeek = (caps?.optBoolean("canSeek", seekDefault) ?: seekDefault) &&
                !isLive && kind != KIND_IPTV && kind != KIND_CAST &&
                kind != KIND_AUDIO && kind != KIND_AMBIENT
            val canStop = caps?.optBoolean("canStop", true) ?: true
            val canVolume = caps?.optBoolean("canVolume", true) ?: true

            val rawTitle = snap.optString("title").trim()
            val artist = media?.optString("artist").orEmpty().trim()
            val album = media?.optString("album").orEmpty().trim()
            val app = media?.optString("app").orEmpty().trim()
            val error = if (snap.isNull("error")) null
                else snap.optString("error").trim().takeIf { it.isNotEmpty() }

            return PiNow(
                kind = kind,
                title = rawTitle.ifBlank { fallbackTitle(kind) },
                source = snap.optString("source").trim(),
                state = state,
                paused = paused,
                isLive = isLive,
                positionSec = position,
                durationSec = duration,
                speed = speed,
                canPause = canPause,
                canSeek = canSeek,
                canSpeed = canSpeed,
                canNext = canNext,
                canPrev = canPrev,
                canStop = canStop,
                canVolume = canVolume,
                artist = artist,
                album = album,
                app = app,
                error = error,
            )
        }
    }
}
