package app.castpanel.adfree

import java.net.URI

/**
 * Lane AF-2 (PLAN.md SS6.5): models for a phone-resolved link handed to the
 * Pi as direct stream URL(s). The picker is pure Kotlin so it is JVM-testable
 * without NewPipeExtractor (WH015 T-03 pattern).
 */
data class StreamCandidate(
    val url: String,
    val isAudio: Boolean,
    val muxed: Boolean,
    val height: Int,
    val format: String,
    val bitrateKbps: Int,
    /** Bytes at the stated bitrate; -1 when the extractor reports none. */
    val contentLength: Long = -1L,
    /** Frames per second; 0 when the extractor reports none. */
    val fps: Int = 0,
    /** Audio language/track metadata (empty for video muxed streams). */
    val lang: String = "",
    val audioTrackName: String = "",
)

data class ResolvedLink(
    val title: String,
    val videoUrl: String,
    val audioUrl: String?,
    val vcodec: String,
    val acodec: String,
    val muxed: Boolean,
    /** SponsorBlock-style [start,end] seconds to skip on the Pi (owner request). */
    val skipSegments: List<Pair<Double, Double>> = emptyList(),
    /** WH024: picked video bitrate (0 = unknown) — Pi ABR yardstick. */
    val bitrateKbps: Int = 0,
    /** WH024: picked video height — the rung this pick actually is. */
    val rungHeight: Int = 0,
    /** True when the resolved media is a live stream (duration unknown). */
    val isLive: Boolean = false,
)

/** YouTube video id from watch/short/youtu.be/shorts/live URLs, else null. */
fun extractYouTubeId(url: String): String? {
    val u = runCatching { URI(url) }.getOrNull() ?: return null
    val host = u.host?.lowercase() ?: return null
    val path = u.path ?: ""
    fun valid(id: String?): String? =
        id?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{6,}")) }
    if (host == "youtu.be") {
        return valid(path.trim('/').split('/').firstOrNull())
    }
    if (host == "youtube.com" || host.endsWith(".youtube.com")) {
        (u.query ?: "").split('&').firstOrNull { it.startsWith("v=") }
            ?.let { return valid(it.substring(2)) }
        val seg = path.trim('/').split('/')
        if (seg.size >= 2 && seg[0] in setOf("shorts", "embed", "live", "v")) {
            return valid(seg[1])
        }
    }
    return null
}

sealed interface ResolveResult {
    data class Success(val link: ResolvedLink) : ResolveResult
    data class Failed(val reason: String) : ResolveResult
}

/** Extract the first http(s) URL from pasted/shared text. */
fun extractUrl(text: String): String? {
    val match = Regex("""https?://[^\s\"'<>]+""").find(text) ?: return null
    return match.value.trimEnd('.', ',', ';', '!', '?', ')', ']', '}', '"', '\'').ifBlank { null }
}

fun isYouTubeLink(url: String): Boolean {
    val host = runCatching { URI(url).host?.lowercase() }.getOrNull()
    if (host != null) {
        return host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com")
    }
    val lower = url.lowercase()
    return lower.contains("youtube.com") || lower.contains("youtu.be")
}

private val DIRECT_MEDIA_EXTS = listOf(
    ".m3u8", ".mp4", ".webm", ".mkv", ".ts", ".mov", ".m4v",
    ".mp3", ".aac", ".m4a", ".ogg", ".flac",
)

/** Direct media file/stream URL playable as-is; false for a web page. */
fun isDirectMediaUrl(url: String): Boolean {
    val path = runCatching { URI(url).path }.getOrNull()
        ?: url.substringBefore('?')
    val lower = path.lowercase()
    if (DIRECT_MEDIA_EXTS.any { lower.endsWith(it) }) return true
    val low = url.lowercase()
    return low.contains("videoplayback") || low.contains("mime=video") ||
        low.contains("mime=audio")
}

/** Content length from a googlevideo URL's clen param; -1 when absent. */
fun contentLengthFromUrl(url: String): Long {
    val q = url.substringAfter('?', "")
    if (q.isEmpty()) return -1L
    for (pair in q.split('&')) {
        if (pair.startsWith("clen=")) {
            return pair.substring(5).toLongOrNull() ?: -1L
        }
    }
    return -1L
}

/** "720p" -> 720, "1280x720" -> 720, "1080p60" -> 1080, "" -> 0. */
fun parseHeight(resolution: String?): Int {
    val res = resolution?.trim()?.lowercase().orEmpty()
    if (res.isEmpty()) return 0
    when {
        res.startsWith("8k") -> return 4320
        res.startsWith("4k") -> return 2160
        res.startsWith("2k") -> return 1440
    }
    val afterX = if ('x' in res) res.substringAfterLast('x') else res
    val digits = afterX.takeWhile { it.isDigit() }
    return digits.toIntOrNull() ?: 0
}

object LinkStreamPicker {
    const val MAX_HEIGHT = 1080

    /**
     * Preference order (PLAN SS6.5): muxed MP4 (<=1080p) > separate H.264
     * video-only + AAC audio (Pi mpv --audio-file) > HLS manifest > DASH
     * manifest (mpv plays both directly). Anything else fails honestly;
     * the caller never retries or stubs a fake success.
     */
    fun pick(
        title: String,
        muxed: List<StreamCandidate>,
        videoOnly: List<StreamCandidate>,
        audio: List<StreamCandidate>,
        hlsUrl: String?,
        dashMpdUrl: String?,
        isLive: Boolean,
        durationSec: Long = 0,
        maxHeight: Int = MAX_HEIGHT,
    ): ResolveResult {
        // Live streams: prefer HLS (mpv plays it directly), then DASH, then
        // progressive. No stub/segment guards apply (content length unknown).
        if (isLive) {
            if (!hlsUrl.isNullOrBlank()) return ResolveResult.Success(
                ResolvedLink(title, hlsUrl, null, "h264", "aac", muxed = true, isLive = true))
            if (!dashMpdUrl.isNullOrBlank()) return ResolveResult.Success(
                ResolvedLink(title, dashMpdUrl, null, "h264", "aac", muxed = true, isLive = true))
        }

        fun playable(c: StreamCandidate) = c.url.isNotBlank()
        fun capped(c: StreamCandidate) = c.height in 1..maxHeight
        // Segment-stub guard (field evidence 2026-12-15): the extractor's
        // TV-client progressive URLs can be ~1.2 MB stubs claiming a 481 s
        // 1080p duration (20 kbit/s) — header-only, no decodable frames,
        // so the Pi shows black video with working audio. A real full-file
        // stream's size matches duration x bitrate; under 40% is a stub.
        // Frame-rate preference (field evidence 2026-12-15): a 1080p60
        // stream on the Pi's copy presentation path dropped 94% of frames
        // (owner's 4K60 test: ~5 shown of 60). When any <=30 fps stream
        // exists under the height cap, 60 fps candidates are dropped from
        // the pool entirely; unknown fps (0) stays eligible.
        fun smoothPool(cands: List<StreamCandidate>): List<StreamCandidate> {
            val s = cands.filter { it.fps <= 30 }
            return if (s.isNotEmpty()) s else cands
        }

        fun sane(c: StreamCandidate): Boolean {
            if (c.contentLength <= 0 || durationSec <= 0 || c.bitrateKbps <= 0) return true
            val expected = durationSec * c.bitrateKbps.toLong() * 125L
            return c.contentLength >= expected * 2 / 5
        }

        val allMuxed = smoothPool(muxed.filter { playable(it) && capped(it) && sane(it) })
        val allVideo = smoothPool(videoOnly.filter { playable(it) && capped(it) && sane(it) })
        // Pi 3B+ only hardware-decodes H.264: mp4/avc1 beats every webm
        // (VP9/AV1) rung even when the webm claims a higher resolution.
        // If any mp4 exists, drop non-mp4 candidates from both pools.
        val hasMp4 = allMuxed.any { it.format == "mp4" } ||
            allVideo.any { it.format == "mp4" }
        val muxedPool = if (hasMp4) allMuxed.filter { it.format == "mp4" } else allMuxed
        val videoPool = if (hasMp4) allVideo.filter { it.format == "mp4" } else allVideo
        val bestMuxed = muxedPool.sortedWith(
            compareByDescending<StreamCandidate> { it.height }
                .thenByDescending { it.bitrateKbps },
        ).firstOrNull()
        val bestVideo = videoPool.sortedWith(
            compareByDescending<StreamCandidate> { it.height }
                .thenByDescending { it.bitrateKbps },
        ).firstOrNull()
        // Prefer the highest real resolution across both muxed and adaptive
        // formats. The old muxed-first branch chose 144p even when separate
        // 720p video plus AAC audio were available.
        val useMuxed = bestMuxed != null &&
            (bestVideo == null || bestMuxed.height >= bestVideo.height)
        if (useMuxed) {
            val chosen = bestMuxed!!
            val mp4 = chosen.format == "mp4"
            return ResolveResult.Success(
                ResolvedLink(
                    title = title,
                    videoUrl = chosen.url,
                    audioUrl = null,
                    vcodec = if (mp4) "h264" else bestMuxed.format,
                    acodec = if (mp4) "aac" else "",
                    muxed = true,
                    bitrateKbps = chosen.bitrateKbps,
                    rungHeight = chosen.height,
                    isLive = isLive,
                ),
            )
        }
        // Default to an English audio track when the stream offers one
        // (owner request 2026-12-22), then highest AAC bitrate.
        fun isEnglishAudio(c: StreamCandidate): Boolean =
            c.lang.lowercase().startsWith("en") ||
                c.audioTrackName.lowercase().contains("english")
        val bestAudio = audio.filter { playable(it) && sane(it) }
            .sortedWith(
                compareByDescending<StreamCandidate> { it.format == "m4a" || it.format == "mp4" }
                    .thenByDescending { isEnglishAudio(it) }
                    .thenByDescending { it.bitrateKbps },
            ).firstOrNull()
        if (bestVideo != null && bestAudio != null) {
            val mp4 = bestVideo.format == "mp4"
            return ResolveResult.Success(
                ResolvedLink(
                    title = title,
                    videoUrl = bestVideo.url,
                    audioUrl = bestAudio.url,
                    vcodec = if (mp4) "h264" else bestVideo.format,
                    acodec = if (bestAudio.format == "m4a" || bestAudio.format == "mp4") "aac" else bestAudio.format,
                    muxed = false,
                    bitrateKbps = bestVideo.bitrateKbps,
                    rungHeight = bestVideo.height,
                    isLive = isLive,
                ),
            )
        }

        if (!hlsUrl.isNullOrBlank()) {
            return ResolveResult.Success(
                ResolvedLink(title, hlsUrl, null, "h264", "aac", muxed = true, isLive = isLive),
            )
        }
        if (!dashMpdUrl.isNullOrBlank()) {
            return ResolveResult.Success(
                ResolvedLink(title, dashMpdUrl, null, "h264", "aac", muxed = true, isLive = isLive),
            )
        }
        return ResolveResult.Failed("no playable stream found for this link")
    }
}
