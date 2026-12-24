package app.castpanel.ui.media.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Background sources for the title open in the WatchWave WebView (shown in the
 * cast sheet as "Play on TV" rows):
 *
 *  - Flickola = the VidRift embed shell (`embed.vidrift.net/embed/...`). The
 *    shell carries `embedMeta` with a direct HLS URL (+ fallback). The CDN
 *    only answers when a Referer is sent, so the caller must propagate
 *    [EMBED_REFERER] to the TV player.
 *  - Harbour = Stremio add-ons (Torrentio). Only direct http(s) links can play
 *    on the TV; torrent-only results are counted so the UI can say so.
 *
 * Every resolver returns errors inside its result instead of throwing.
 */
object BackgroundSources {

    const val EMBED_BASE = "https://embed.vidrift.net"
    const val EMBED_REFERER = "https://embed.vidrift.net/"
    const val WATCHWAVE_API = "https://watchwave.pro/api/public/tmdb"
    const val TORRENTIO = "https://torrentio.strem.fun"
    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    data class VidriftMeta(val primaryUrl: String, val fallbackUrl: String, val lang: String)

    data class FlickolaResult(
        val url: String,
        val fallbackUrl: String = "",
        val lang: String = "",
        val error: String? = null,
    )

    data class HarbourStream(
        val url: String,
        val name: String,
        val quality: String,
        val kind: String,
    )

    data class HarbourResult(
        val playable: List<HarbourStream> = emptyList(),
        val torrentOnly: Int = 0,
        val error: String? = null,
    )

    /** A movie/show from WatchWave's TMDB search (name + year + TMDB id). */
    data class TitleHit(
        val type: String,
        val id: String,
        val name: String,
        val year: String = "",
    )

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(9, TimeUnit.SECONDS)
        .callTimeout(14, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    // ------------------------------------------------------------ pure helpers

    /** `https://embed.vidrift.net/embed/{movie|tv}/{id}[/{season}/{episode}]` */
    fun vidriftEmbedUrl(type: String, id: String, season: Int? = null, episode: Int? = null): String {
        val t = if (type == "tv") "tv" else "movie"
        val base = "$EMBED_BASE/embed/$t/$id"
        return if (t == "tv" && season != null && episode != null) "$base/$season/$episode" else base
    }

    private val META_RE = Regex("var\\s+embedMeta\\s*=\\s*(\\{.*?\\});", RegexOption.DOT_MATCHES_ALL)

    /** Reads `var embedMeta = {...};` from the VidRift embed shell HTML. */
    fun parseVidriftMeta(html: String): VidriftMeta? {
        val m = META_RE.find(html) ?: return null
        val o = runCatching { JSONObject(m.groupValues[1]) }.getOrNull() ?: return null
        fun field(k: String): String = if (o.has(k) && !o.isNull(k)) o.optString(k).trim() else ""
        val primary = field("bigbangUrl")
        val fallback = field("bigbangFallback")
        if (primary.isEmpty() && fallback.isEmpty()) return null
        return VidriftMeta(primary, fallback, field("lang"))
    }

    private val IMDB_RE = Regex("\"imdb_id\"\\s*:\\s*\"(tt\\d+)\"")

    /** `"imdb_id":"tt0137523"` from a TMDB title reply. */
    fun imdbIdFromTmdbJson(body: String): String? = IMDB_RE.find(body)?.groupValues?.get(1)

    /** Torrentio stream URL: movie = `{imdb}`, series = `{imdb}:{season}:{episode}`. */
    fun torrentioUrl(type: String, imdb: String, season: Int? = null, episode: Int? = null): String =
        if (type == "tv" && season != null && episode != null) {
            "$TORRENTIO/stream/series/$imdb:$season:$episode.json"
        } else {
            "$TORRENTIO/stream/movie/$imdb.json"
        }

    private val QUALITY_RE = Regex("(?i)\\b(2160p|4k|1440p|1080p|720p|480p|360p|uhd)\\b")

    private fun qualityFromText(text: String): String {
        val m = QUALITY_RE.find(text)?.groupValues?.get(1)?.lowercase() ?: return ""
        return when (m) {
            "4k", "uhd" -> "4K"
            else -> m
        }
    }

    private fun kindFromUrl(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        val ext = path.substringAfterLast('/').substringAfterLast('.', "")
        return when (ext) {
            "m3u8" -> "HLS"
            "mp4", "m4v" -> "MP4"
            "mkv" -> "MKV"
            "webm" -> "WebM"
            else -> "Link"
        }
    }

    /** Parses a Torrentio `{"streams":[...]}` reply: direct http(s) links vs torrent-only. */
    fun parseTorrentio(body: String): HarbourResult {
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return HarbourResult(error = "Harbour: Torrentio returned an unreadable reply.")
        val arr = root.optJSONArray("streams")
            ?: return HarbourResult(error = "Harbour: Torrentio returned no streams.")
        val playable = ArrayList<HarbourStream>()
        var torrents = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            fun str(obj: JSONObject, k: String): String =
                if (obj.has(k) && !obj.isNull(k)) obj.optString(k).trim() else ""
            val url = str(o, "url")
            if (!(url.startsWith("http://") || url.startsWith("https://"))) {
                torrents += 1
                continue
            }
            val name = str(o, "name")
            val title = str(o, "title")
            val filename = o.optJSONObject("behaviorHints")?.let { str(it, "filename") }.orEmpty()
            val blob = "$name\n$title\n$filename"
            playable += HarbourStream(
                url = url,
                name = title.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank { "Harbour stream" },
                quality = qualityFromText(blob),
                kind = kindFromUrl(url),
            )
        }
        return HarbourResult(playable = playable, torrentOnly = torrents)
    }

    /** Lowercase, letters+digits only: "The God-Father!" → "the god father". */
    private fun normName(s: String): String =
        s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    /** Parses a TMDB `search/multi` reply: only movies + TV shows with a numeric id. */
    fun parseSearchResults(body: String): List<TitleHit> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("results") ?: return emptyList()
        val out = ArrayList<TitleHit>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val type = o.optString("media_type").trim().lowercase()
            if (type != "movie" && type != "tv") continue
            val id = o.opt("id")?.toString()?.trim().orEmpty()
            if (id.isEmpty() || id.length > 12 || !id.all { it.isDigit() }) continue
            fun text(k: String): String = if (o.has(k) && !o.isNull(k)) o.optString(k).trim() else ""
            val name = (if (type == "tv") text("name") else text("title"))
                .ifBlank { if (type == "tv") text("original_name") else text("original_title") }
            if (name.isEmpty()) continue
            val date = if (type == "tv") text("first_air_date") else text("release_date")
            val year = date.take(4).takeIf { it.length == 4 && it.all { c -> c.isDigit() } }.orEmpty()
            out += TitleHit(type, id, name, year)
        }
        return out.distinctBy { it.type to it.id }
    }

    /**
     * Best match for a tapped search suggestion among the search hits: same
     * type, name equal (or at least overlapping), year bonus when known. A
     * completely unrelated name scores 0 and is rejected.
     */
    fun pickBestSearchHit(hits: List<TitleHit>, type: String, query: String, year: String = ""): TitleHit? {
        val want = normName(query)
        if (want.isEmpty()) return null
        var best: TitleHit? = null
        var bestScore = 0
        for (h in hits) {
            if (h.type != type) continue
            val have = normName(h.name)
            if (have.isEmpty()) continue
            var score = when {
                have == want -> 10
                have.startsWith(want) || want.startsWith(have) -> 4
                have.contains(want) || want.contains(have) -> 2
                else -> 0
            }
            if (score > 0 && year.isNotEmpty() && h.year == year) score += 5
            if (score > bestScore) {
                best = h
                bestScore = score
            }
        }
        return best
    }

    // ------------------------------------------------------- network resolvers

    /**
     * Resolves a title tapped in WatchWave's search suggestions to its TMDB id
     * (the suggestion rows carry no id in the DOM). Uses WatchWave's own TMDB
     * search endpoint; returns null when nothing matches.
     */
    suspend fun searchTitle(type: String, query: String, year: String = ""): TitleHit? =
        withContext(Dispatchers.IO) {
            val q = query.trim()
            if (q.isEmpty()) return@withContext null
            try {
                val enc = java.net.URLEncoder.encode(q, "UTF-8")
                val url = "$WATCHWAVE_API/search/multi?language=en-US&query=$enc&page=1&include_adult=false"
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", UA)
                    .header("Accept", "application/json")
                    .build()
                client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) return@withContext null
                    pickBestSearchHit(parseSearchResults(r.body?.string().orEmpty()), type, q, year)
                }
            } catch (e: Exception) {
                null
            }
        }

    suspend fun resolveFlickola(
        type: String,
        id: String,
        season: Int? = null,
        episode: Int? = null,
    ): FlickolaResult = withContext(Dispatchers.IO) {
        try {
            val url = vidriftEmbedUrl(type, id, season, episode)
            // A plain UA alone gets 403 from the embed host: send full nav headers.
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
                .header("sec-ch-ua", "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\", \"Google Chrome\";v=\"131\"")
                .header("sec-ch-ua-mobile", "?0")
                .header("sec-ch-ua-platform", "\"Windows\"")
                .header("sec-fetch-dest", "iframe")
                .header("sec-fetch-mode", "navigate")
                .header("sec-fetch-site", "cross-site")
                .header("Upgrade-Insecure-Requests", "1")
                .header("Referer", "https://watchwave.pro/")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext FlickolaResult(
                        url = "",
                        error = "Flickola: VidRift embed returned HTTP ${resp.code}.",
                    )
                }
                val meta = parseVidriftMeta(resp.body?.string().orEmpty())
                val play = meta?.primaryUrl?.takeIf { it.isNotBlank() } ?: meta?.fallbackUrl.orEmpty()
                if (play.isBlank()) {
                    return@withContext FlickolaResult(
                        url = "",
                        error = "Flickola: no video link in the VidRift embed right now.",
                    )
                }
                FlickolaResult(
                    url = play,
                    fallbackUrl = if (play == meta?.primaryUrl) meta?.fallbackUrl.orEmpty() else "",
                    lang = meta?.lang.orEmpty(),
                )
            }
        } catch (e: Exception) {
            FlickolaResult(url = "", error = "Flickola: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    suspend fun resolveHarbour(
        type: String,
        id: String,
        season: Int? = null,
        episode: Int? = null,
    ): HarbourResult = withContext(Dispatchers.IO) {
        try {
            val metaUrl = "$WATCHWAVE_API/$type/$id?append_to_response=external_ids&language=en-US"
            val metaReq = Request.Builder()
                .url(metaUrl)
                .header("User-Agent", UA)
                .header("Accept", "application/json")
                .build()
            val imdb = client.newCall(metaReq).execute().use { r ->
                if (!r.isSuccessful) {
                    return@withContext HarbourResult(
                        error = "Harbour: could not look up the IMDb id (HTTP ${r.code}).",
                    )
                }
                imdbIdFromTmdbJson(r.body?.string().orEmpty())
            } ?: return@withContext HarbourResult(error = "Harbour: no IMDb id for this title yet.")

            val tReq = Request.Builder()
                .url(torrentioUrl(type, imdb, season, episode))
                .header("User-Agent", UA)
                .header("Accept", "application/json")
                .build()
            client.newCall(tReq).execute().use { r ->
                if (!r.isSuccessful) {
                    return@withContext HarbourResult(error = "Harbour: Torrentio returned HTTP ${r.code}.")
                }
                parseTorrentio(r.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            HarbourResult(error = "Harbour: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
