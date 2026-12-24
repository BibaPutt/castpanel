package app.castpanel.adfree

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request as OkHttpRequest
import org.json.JSONArray
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * Lane AF-2 resolver (PLAN.md SS6.5): resolves a YouTube link ON THE PHONE
 * via NewPipeExtractor (GPL-3.0, pinned v0.27.1) and hands the Pi direct
 * stream URL(s) only. The Pi never resolves (dumb player, SS6.6).
 * Blocking: call off the main thread; the caller applies the 20 s timeout.
 * Failures are honest [ResolveResult.Failed] values — never a retry loop,
 * never a stubbed success (WH015 SS3).
 */
object AdFreeResolver {

    private const val TAG = "AdFreeResolver"

    @Volatile
    private var initialized = false

    // WH024: candidates of the last YouTube resolve, kept so an ABR
    // reresolve (rung switch / expiry resume) re-picks instantly from
    // memory instead of a second network extraction.
    @Volatile private var lastTitle = ""
    @Volatile private var lastMuxed: List<StreamCandidate> = emptyList()
    @Volatile private var lastVideoOnly: List<StreamCandidate> = emptyList()
    @Volatile private var lastAudio: List<StreamCandidate> = emptyList()
    @Volatile private var lastHls: String? = null
    @Volatile private var lastDash: String? = null
    @Volatile private var lastDurationSec = 0L
    @Volatile private var lastIsLive = false
    @Volatile private var lastSkip: List<Pair<Double, Double>> = emptyList()

    private fun initOnce() {
        if (initialized) return
        synchronized(this) {
            if (!initialized) {
                NewPipe.init(OkHttpDownloader())
                initialized = true
            }
        }
    }

    private fun resolveGoogleRedirect(url: String): String {
        val u = runCatching { java.net.URI(url) }.getOrNull() ?: return url
        val host = u.host?.lowercase() ?: ""
        // google.com/url?q=...
        if (host == "www.google.com" || host == "google.com") {
            val q = (u.query ?: "").split('&').firstOrNull { it.startsWith("q=") }?.substring(2)
            if (!q.isNullOrBlank()) {
                return runCatching { java.net.URLDecoder.decode(q, "UTF-8") }.getOrDefault(q)
            }
        }
        // follow redirects for share.google and other google share links
        if (host == "share.google" || host.endsWith(".google.com") || host == "google.com") {
            return try {
                val client = okhttp3.OkHttpClient.Builder()
                    .followRedirects(true)
                    .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                val req = okhttp3.Request.Builder().url(url).get().build()
                client.newCall(req).execute().use { resp ->
                    resp.request.url.toString()
                }
            } catch (e: Throwable) {
                url
            }
        }
        return url
    }

    fun resolve(rawText: String, maxHeight: Int = LinkStreamPicker.MAX_HEIGHT): ResolveResult {
        val raw = extractUrl(rawText)
            ?: return ResolveResult.Failed("no link found in the text")
        val url = resolveGoogleRedirect(raw)
        if (!isYouTubeLink(url)) {
            lastMuxed = emptyList(); lastVideoOnly = emptyList()
            lastHls = null; lastDash = null; lastSkip = emptyList()
            // Direct media link (mp4/hls/…): handed to the Pi as-is.
            val lower = url.lowercase()
            if (lower.contains("widevine") || lower.contains("/drm/")) {
                return ResolveResult.Failed("DRM-protected links are not supported")
            }
            if (!isDirectMediaUrl(url)) {
                // Web page (movie site, embed, …): the Pi scrapes the page
                // and plays the stream (web.play fallback) — never hand mpv
                // an HTML page as if it were media.
                return ResolveResult.Failed("web page link")
            }
            return ResolveResult.Success(
                ResolvedLink(title = "", videoUrl = url, audioUrl = null,
                    vcodec = "", acodec = "", muxed = true),
            )
        }
        val startedNs = System.nanoTime()
        return try {
            initOnce()
            // YouTube's anonymous-access bot check (LOGIN_REQUIRED) is
            // intermittent: a short retry usually clears it. Stay well
            // inside the caller's 20 s resolve timeout.
            var info: StreamInfo
            var botTries = 0
            while (true) {
                try {
                    info = StreamInfo.getInfo(url)
                    break
                } catch (e: Throwable) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    val m = e.message ?: ""
                    val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000
                    if (m.contains("not a bot", ignoreCase = true) &&
                        botTries < 2 && elapsedMs < 12_000) {
                        botTries++
                        Log.w(TAG, "YouTube bot-check, retry $botTries")
                        Thread.sleep(900L)
                        continue
                    }
                    throw e
                }
            }
            val isLive = info.streamType == StreamType.LIVE_STREAM
            val muxed = info.videoStreams
                .filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
                .map { it.toCandidate(muxed = true) }
            val videoOnly = info.videoOnlyStreams
                .filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
                .map { it.toCandidate(muxed = false) }
            val audio = info.audioStreams
                .filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
                .map { it.toCandidate(muxed = false, isAudio = true) }
            lastTitle = info.name ?: ""
            lastMuxed = muxed; lastVideoOnly = videoOnly; lastAudio = audio
            lastHls = info.hlsUrl?.takeIf { it.isNotBlank() }
            lastDash = info.dashMpdUrl?.takeIf { it.isNotBlank() }
            lastDurationSec = info.duration
            lastIsLive = isLive
            val picked = LinkStreamPicker.pick(
                title = lastTitle,
                muxed = muxed,
                videoOnly = videoOnly,
                audio = audio,
                hlsUrl = lastHls,
                dashMpdUrl = lastDash,
                isLive = isLive,
                durationSec = info.duration,
                maxHeight = maxHeight,
            )
            if (picked is ResolveResult.Success) {
                // Owner request (2026-12-15): skip ad/self-promo segments.
                // Best-effort SponsorBlock fetch on the phone; segments are
                // handed to the Pi which seeks past them. Any failure here
                // leaves playback untouched (never fails the resolve).
                val segs = fetchSkipSegments(extractYouTubeId(url))
                lastSkip = segs
                if (segs.isNotEmpty()) {
                    Log.i(TAG, "sponsorblock segments=$segs")
                    return ResolveResult.Success(
                        picked.link.copy(skipSegments = segs),
                    )
                }
            }
            picked
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "resolve failed for $url", e)
            val msg = e.message ?: ""
            val reason = when {
                msg.contains("not a bot", ignoreCase = true) ->
                    "YouTube refused anonymous access (bot check) \u2014 wait a moment and try again"
                msg.contains("age", ignoreCase = true) ||
                    msg.contains("Sign in to confirm", ignoreCase = true) ->
                    "age-restricted videos cannot be resolved"
                msg.contains("Private video", ignoreCase = true) ->
                    "this video is private"
                msg.contains("unavailable", ignoreCase = true) ->
                    "video unavailable"
                else ->
                    "resolve failed: " + msg.take(140).ifBlank { e.javaClass.simpleName }
            }
            ResolveResult.Failed(reason)
        }
    }

    /**
     * WH024 ABR/expiry resume: re-pick at [maxHeight] from the cached
     * candidates of the last resolve (no network). Null when nothing
     * usable was ever resolved \u2014 the caller then re-resolves the
     * source text, which also mints fresh (unexpired) URLs.
     */
    fun repick(maxHeight: Int): ResolveResult? {
        if (lastMuxed.isEmpty() && lastVideoOnly.isEmpty()
            && lastHls.isNullOrBlank() && lastDash.isNullOrBlank()
        ) return null
        val picked = LinkStreamPicker.pick(
            title = lastTitle, muxed = lastMuxed, videoOnly = lastVideoOnly,
            audio = lastAudio, hlsUrl = lastHls, dashMpdUrl = lastDash,
            isLive = lastIsLive, durationSec = lastDurationSec, maxHeight = maxHeight,
        )
        return when (picked) {
            is ResolveResult.Success ->
                if (lastSkip.isNotEmpty()) {
                    ResolveResult.Success(picked.link.copy(skipSegments = lastSkip))
                } else picked
            is ResolveResult.Failed -> picked
        }
    }

    private val skipClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    /** SponsorBlock skip segments for [videoId]; empty on any failure. */
    private fun fetchSkipSegments(videoId: String?): List<Pair<Double, Double>> {
        if (videoId.isNullOrBlank()) return emptyList()
        val cats = "[\"sponsor\",\"selfpromo\",\"interaction\",\"intro\",\"outro\"," +
            "\"preview\",\"music_offtopic\",\"exclusive_access\"]"
        val encoded = java.net.URLEncoder.encode(cats, "UTF-8")
        val req = OkHttpRequest.Builder()
            .url("https://sponsor.ajay.app/api/skipSegments?videoID=$videoId&categories=$encoded")
            .header("User-Agent", "CastPanel")
            .build()
        return try {
            skipClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val arr = JSONArray(resp.body?.string() ?: return emptyList())
                val out = mutableListOf<Pair<Double, Double>>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("actionType") != "skip") continue
                    val seg = o.optJSONArray("segment") ?: continue
                    val s = seg.optDouble(0, -1.0)
                    val e = seg.optDouble(1, -1.0)
                    if (s >= 0.0 && e > s) out.add(s to e)
                }
                out.sortedBy { it.first }
            }
        } catch (e: Exception) {
            Log.w(TAG, "sponsorblock fetch failed: ${e.message}")
            emptyList()
        }
    }

    private fun Stream.toCandidate(muxed: Boolean, isAudio: Boolean = false): StreamCandidate {
        val f = format
        val fmt = when (f) {
            MediaFormat.MPEG_4 -> "mp4"
            MediaFormat.WEBM, MediaFormat.WEBMA -> "webm"
            MediaFormat.M4A -> "m4a"
            else -> f?.name?.lowercase() ?: "other"
        }
        val height = (this as? VideoStream)?.let { parseHeight(it.resolution) } ?: 0
        val br = when (this) {
            is VideoStream -> bitrate
            is AudioStream -> bitrate
            else -> 0
        }
        val audio = this as? AudioStream
        return StreamCandidate(
            url = content ?: "",
            isAudio = isAudio,
            muxed = muxed,
            height = height,
            format = fmt,
            bitrateKbps = if (br > 0) br / 1000 else 0,
            // 0.27.1 Stream exposes no contentLength; googlevideo URLs
            // carry it as the clen query param (stub URLs included).
            contentLength = contentLengthFromUrl(content ?: ""),
            fps = (this as? VideoStream)?.fps?.toInt() ?: 0,
            lang = audio?.audioLocale?.language.orEmpty(),
            audioTrackName = audio?.audioTrackName.orEmpty(),
        )
    }
}
