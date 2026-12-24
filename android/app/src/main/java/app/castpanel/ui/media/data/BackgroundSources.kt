package app.castpanel.ui.media.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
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

    /** One stream inside `embedMeta` (`orionStreams`) or an `/api/source` reply. */
    data class VidriftStream(
        val index: Int = 0,
        val url: String = "",
        val proxyUrl: String = "",
        val type: String = "",
        val provider: String = "",
        val name: String = "",
        val label: String = "",
        /** Video heights from `rungs` (or the reply's `maxRes`). */
        val heights: List<Int> = emptyList(),
    )

    data class VidriftMeta(
        val primaryUrl: String,
        val fallbackUrl: String,
        val lang: String,
        val playbackToken: String = "",
        val parent: String = "watchwave.pro",
        val off: List<String> = emptyList(),
        val nx: Boolean = false,
        val orionStreams: List<VidriftStream> = emptyList(),
        val evionUrl: String = "",
        val vexonUrl: String = "",
        val selfhostUrl: String = "",
        val bigbangCodec: String = "",
    )

    /** A ready-to-list Flickola/WatchWave player stream (name + headers to play it on the TV). */
    data class FlickolaStream(
        val provider: String,
        val name: String,
        val url: String,
        val kind: String = "HLS",
        val quality: String = "",
        val headers: Map<String, String> = emptyMap(),
    )

    data class FlickolaResult(
        val url: String,
        val fallbackUrl: String = "",
        val lang: String = "",
        val streams: List<FlickolaStream> = emptyList(),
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

    private fun str(o: JSONObject, k: String): String =
        if (o.has(k) && !o.isNull(k)) o.optString(k).trim() else ""

    private fun parseVidriftStreams(arr: JSONArray?): List<VidriftStream> {
        if (arr == null) return emptyList()
        val out = ArrayList<VidriftStream>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val heights = ArrayList<Int>()
            val rungs = o.optJSONArray("rungs")
            if (rungs != null) {
                for (j in 0 until rungs.length()) {
                    val h = rungs.optJSONObject(j)?.optInt("height", 0) ?: 0
                    if (h > 0) heights += h
                }
            }
            out += VidriftStream(
                index = o.optInt("index", i),
                url = str(o, "url"),
                proxyUrl = str(o, "proxyUrl"),
                type = str(o, "type"),
                provider = str(o, "provider"),
                name = str(o, "name"),
                label = str(o, "label"),
                heights = heights,
            )
        }
        return out
    }

    /**
     * Reads `var embedMeta = {...};` from the VidRift embed shell HTML: the
     * baked BigBang HLS link (+ fallback), the Orion stream(s) and the token /
     * provider flags the player script uses to ask `/api/source` for the rest.
     */
    fun parseVidriftMeta(html: String): VidriftMeta? {
        val m = META_RE.find(html) ?: return null
        val o = runCatching { JSONObject(m.groupValues[1]) }.getOrNull() ?: return null
        val primary = str(o, "bigbangUrl")
        val fallback = str(o, "bigbangFallback")
        val orion = parseVidriftStreams(o.optJSONArray("orionStreams"))
        val token = str(o, "playbackToken")
        if (primary.isEmpty() && fallback.isEmpty() && orion.isEmpty() && token.isEmpty()) return null
        val off = ArrayList<String>()
        o.optJSONArray("off")?.let { a ->
            for (i in 0 until a.length()) a.optString(i).trim().lowercase().takeIf { it.isNotEmpty() }?.let { off += it }
        }
        return VidriftMeta(
            primaryUrl = primary,
            fallbackUrl = fallback,
            lang = str(o, "lang"),
            playbackToken = token,
            parent = str(o, "parent").ifEmpty { "watchwave.pro" },
            off = off,
            nx = o.optInt("nx", 0) != 0 || o.optBoolean("nx", false),
            orionStreams = orion,
            evionUrl = str(o, "evionUrl"),
            vexonUrl = str(o, "vexonUrl"),
            selfhostUrl = str(o, "selfhostUrl"),
            bigbangCodec = str(o, "bigbangCodec"),
        )
    }

    /** Parses an `/api/source/...?provider=...` reply into streams. */
    fun parseVidriftSource(body: String): List<VidriftStream> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        if (root.has("success") && !root.optBoolean("success", true)) return emptyList()
        val streams = parseVidriftStreams(root.optJSONArray("streams"))
        // Some relays (Titan, Atlas) give the top-level resolution instead of rungs.
        val maxRes = root.optInt("maxRes", 0)
        if (maxRes <= 0) return streams
        return streams.map { if (it.heights.isEmpty()) it.copy(heights = listOf(maxRes)) else it }
    }

    /** Display label for a VidRift provider key (same names the site's player shows). */
    fun providerLabel(p: String): String = when (p.trim().lowercase()) {
        "bigbang" -> "BigBang"
        "selfhost" -> "Direct"
        "turbo" -> "Turbo"
        "cine" -> "Cine"
        "comet" -> "Comet"
        "atlas" -> "Atlas"
        "anime" -> "Anime"
        "animedub" -> "Anime Dub"
        "titan" -> "Titan"
        "lyra" -> "Lyra"
        "vela" -> "Vela"
        "iarch" -> "Hindi"
        "orion" -> "Orion"
        "polaris" -> "Polaris"
        "evion" -> "Evion"
        "vexon" -> "Vexon"
        else -> p.trim().replaceFirstChar { it.uppercase() }
    }

    private val PROVIDER_ORDER = listOf("orion", "vela", "titan", "atlas", "lyra", "iarch")

    /**
     * Providers the site's player asks for this title, in its own order:
     * orion, vela, titan, atlas, lyra, iarch (minus `off`), then polaris (nx),
     * bigbang, and evion / vexon / selfhost only when the embed carries them.
     */
    fun providersFor(meta: VidriftMeta, skip: Set<String> = emptySet()): List<String> {
        val off = meta.off.toSet()
        val out = ArrayList<String>()
        for (p in PROVIDER_ORDER) if (p !in off && p !in skip) out += p
        if (meta.nx && "polaris" !in off && "polaris" !in skip) out += "polaris"
        if ("bigbang" !in off && "bigbang" !in skip) out += "bigbang"
        if (meta.evionUrl.isNotBlank() && "evion" !in off && "evion" !in skip) out += "evion"
        if (meta.vexonUrl.isNotBlank() && "vexon" !in off && "vexon" !in skip) out += "vexon"
        if (meta.selfhostUrl.isNotBlank() && "selfhost" !in off && "selfhost" !in skip) out += "selfhost"
        return out
    }

    private val CH_UA = "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\", \"Google Chrome\";v=\"131\""

    /**
     * Headers that pass the embed host's browser gate (Cloudflare): plain
     * UA/Referer alone gets 403 on the api paths and on Orion manifests; the
     * fetch metadata headers + client hints make it answer 200 like the page does.
     */
    fun embedFetchHeaders(): Map<String, String> = linkedMapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to EMBED_REFERER,
        "Origin" to EMBED_BASE,
        "sec-ch-ua" to CH_UA,
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "sec-fetch-dest" to "empty",
        "sec-fetch-mode" to "cors",
        "sec-fetch-site" to "same-origin",
    )

    /** Headers for third-party CDNs (hscow, darkbright6, …): embed Referer + browser UA. */
    fun externalHeaders(): Map<String, String> = linkedMapOf(
        "Referer" to EMBED_REFERER,
        "User-Agent" to UA,
    )

    private fun qualityOf(heights: List<Int>): String {
        val h = heights.maxOrNull() ?: 0
        return when {
            h <= 0 -> ""
            h >= 2000 -> "4K"
            else -> "${h}p"
        }
    }

    /**
     * Turns the embed's streams (Orion + baked BigBang fallback) and the
     * `/api/source` replies into the ordered, de-duplicated Flickola list.
     * Relative URLs live on the embed host and need [embedFetchHeaders];
     * absolute ones are third-party CDNs needing only [externalHeaders].
     */
    fun buildFlickolaStreams(
        meta: VidriftMeta,
        api: Map<String, List<VidriftStream>>,
    ): List<FlickolaStream> {
        val out = ArrayList<FlickolaStream>()
        val seen = HashSet<String>()

        fun add(providerKey: String, s: VidriftStream) {
            var url = s.url.trim()
            if (url.isEmpty()) url = s.proxyUrl.trim()
            if (url.isEmpty()) return
            val onEmbed = when {
                url.startsWith("/") -> { url = EMBED_BASE + url; true }
                url.startsWith("$EMBED_BASE/") -> true
                url.startsWith("http://") || url.startsWith("https://") -> false
                else -> return
            }
            if (!seen.add(url)) return
            val label = providerLabel(s.provider.ifBlank { providerKey })
            val raw = s.name.ifBlank { s.label }.trim()
            val name = when {
                raw.isEmpty() -> label
                raw.startsWith(label, ignoreCase = true) -> raw
                else -> "$label · $raw"
            }
            out += FlickolaStream(
                provider = label,
                name = name,
                url = url,
                kind = when {
                    s.type.isNotBlank() -> if (s.type.equals("hls", true)) "HLS" else s.type.uppercase()
                    else -> kindFromUrl(url)
                },
                quality = qualityOf(s.heights),
                headers = if (onEmbed) embedFetchHeaders() else externalHeaders(),
            )
        }

        // Orion leads (baked into embedMeta as orionStreams).
        meta.orionStreams.forEach { add("orion", it) }
        // Then every provider the player would ask the API for, in site order.
        val bigbangFromApi = api["bigbang"].orEmpty()
        for (p in providersFor(meta)) {
            api[p].orEmpty().forEach { add(p, it) }
        }
        // BigBang is also baked into embedMeta: use it when the API gave none.
        if (bigbangFromApi.isEmpty()) {
            fun baked(url: String, name: String) {
                if (url.isBlank() || !seen.add(url)) return
                out += FlickolaStream(
                    provider = "BigBang",
                    name = name,
                    url = url,
                    kind = kindFromUrl(url),
                    headers = externalHeaders(),
                )
            }
            baked(meta.primaryUrl, "BigBang 1")
            baked(meta.fallbackUrl, "BigBang 2")
        }
        return out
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
        ctx: Context,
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
                val html = parseVidriftMeta(resp.body?.string().orEmpty())
                    ?: return@withContext FlickolaResult(
                        url = "",
                        error = "Flickola: no video link in the VidRift embed right now.",
                    )
                // Every player server the site offers for this title: Orion comes
                // baked in embedMeta; the rest are asked from /api/source in the
                // site's own provider order. The host's bot gate rejects plain
                // HTTP clients (OkHttp gets 502), so the phone asks from a WebView.
                val skip = if (html.orionStreams.isNotEmpty()) setOf("orion") else emptySet()
                val providers = providersFor(html, skip)
                val api: Map<String, List<VidriftStream>> = if (html.playbackToken.isBlank() || providers.isEmpty()) {
                    emptyMap()
                } else {
                    val path = if (type == "tv") "tv/$id/${season ?: 1}/${episode ?: 1}" else "movie/$id"
                    VidriftWebFetch.fetch(ctx, path, html.playbackToken, html.parent, providers)
                }
                val streams = buildFlickolaStreams(html, api)
                if (streams.isEmpty()) {
                    return@withContext FlickolaResult(
                        url = "",
                        error = "Flickola: no video link in the VidRift embed right now.",
                    )
                }
                FlickolaResult(
                    url = streams.first().url,
                    fallbackUrl = if (html.fallbackUrl.isNotBlank() && html.fallbackUrl != html.primaryUrl) html.fallbackUrl else "",
                    lang = html.lang,
                    streams = streams,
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
