package app.castpanel.ui.media.data

import app.castpanel.ui.media.MediaTitle
import app.castpanel.ui.media.StreamSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * PlavioHD (https://hd.plavio.site) — community Stremio-style add-on that
 * aggregates ~58 scraper providers and returns direct playable links (HLS,
 * DASH, direct MKV/MP4) for a TMDB/IMDb id.
 *
 * URLs are short-lived signed links, so every picker open / play resolves
 * fresh. Parsing is pure so JVM unit tests cover classification + ordering.
 */
object PlavioSource {

    const val BASE = "https://hd.plavio.site"
    const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val QUALITY_RE = Regex("""(?i)\b(2160p|4k|1440p|1080p|720p|480p|360p)\b""")
    private val SIZE_RE = Regex("""\d+(?:\.\d+)?\s*(?:GB|MB)""", RegexOption.IGNORE_CASE)
    private val LANGS = listOf(
        "Hindi", "English", "Tamil", "Telugu", "Malayalam", "Kannada", "Bengali", "Marathi",
        "Punjabi", "Urdu", "Gujarati", "Japanese", "Korean", "Spanish", "French", "German",
        "Chinese", "Arabic", "Russian", "Italian", "Portuguese", "Turkish", "Indonesian",
    )

    /** One parsed stream before it becomes a [StreamSource]. */
    data class Parsed(
        val url: String,
        val kind: String,
        val provider: String,
        val quality: String,
        val qualityRank: Int,
        val languages: List<String>,
        val size: String,
        val headers: Map<String, String>,
    ) {
        val displayName: String
            get() = listOf(provider, quality.ifBlank { kind }).filter { it.isNotBlank() }.joinToString(" · ")
        val subtitle: String
            get() = buildList {
                val p = this@Parsed
                add(p.kind)
                if (p.languages.isNotEmpty()) add(p.languages.joinToString(", "))
                if (p.size.isNotBlank()) add(p.size)
            }.joinToString(" · ")
    }

    /**
     * PlavioHD stream endpoint for a catalog title. Keys look like
     * `movie:550` / `tv:1399`; an id that already carries `tmdb:` or `tt` is
     * kept as-is. Returns null for anime/demo keys (no PlavioHD id).
     */
    fun endpoint(type: String, id: String, season: Int?, episode: Int?): String? {
        val t = type.trim().lowercase()
        val raw = id.trim()
        if (raw.isEmpty()) return null
        val norm = if (raw.startsWith("tmdb:") || raw.startsWith("tt")) raw else "tmdb:$raw"
        return when (t) {
            "movie" -> "$BASE/stream/movie/$norm.json"
            "series", "tv" -> "$BASE/stream/series/$norm:${season ?: 1}:${episode ?: 1}.json"
            else -> null
        }
    }

    /** Endpoints to try for [title] in order. Empty when PlavioHD has no id for it. */
    fun endpoints(title: MediaTitle, season: Int?, episode: Int?): List<String> {
        val key = title.key.trim()
        val idx = key.indexOf(':')
        if (idx <= 0) return emptyList()
        val url = endpoint(key.substring(0, idx), key.substring(idx + 1), season, episode) ?: return emptyList()
        return listOf(url)
    }

    /**
     * Playable kind for a stream URL, or null when it cannot be handed to
     * ExoPlayer / mpv (zip/rar archives, attachment downloads, embed pages).
     */
    fun classify(url: String): String? {
        val u = url.trim().lowercase()
        if (u.isEmpty() || !u.startsWith("http")) return null
        if (u.contains(".zip") || u.contains(".rar") || u.contains("response-content-disposition") || u.contains("filename=")) {
            return null
        }
        val path = u.substringBefore('?').substringBefore('#')
        return when {
            path.endsWith(".m3u8") || u.contains(".m3u8") -> "HLS"
            path.endsWith(".mpd") || u.contains(".mpd") -> "DASH"
            u.contains("pixeldrain.dev/api/file/") || u.contains("pixeldrain.com/api/file/") -> "FILE"
            path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") ||
                path.endsWith(".mov") || path.endsWith(".m4v") || path.endsWith(".avi") -> "FILE"
            u.contains(".r2.cloudflarestorage.com/") -> "FILE"
            else -> null
        }
    }

    fun qualityOf(text: String): String {
        val m = QUALITY_RE.find(text)?.groupValues?.getOrNull(1) ?: return ""
        return when (m.lowercase()) {
            "4k", "2160p" -> "4K"
            else -> m.lowercase()
        }
    }

    fun qualityRank(quality: String): Int = when (quality.lowercase()) {
        "4k", "2160p" -> 5
        "1440p" -> 4
        "1080p" -> 3
        "720p" -> 2
        "480p" -> 1
        "360p" -> 1
        else -> 0
    }

    /** Provider is the token before the trailing quality marker in `name`. */
    fun providerOf(name: String, quality: String): String {
        val tokens = name.split(Regex("""\s+""")).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return ""
        var end = tokens.size
        if (end > 1 && (tokens[end - 1].equals(quality, true) || QUALITY_RE.matches(tokens[end - 1]))) end -= 1
        if (end <= 0) return ""
        return tokens[end - 1]
    }

    fun languagesOf(text: String): List<String> {
        val out = ArrayList<String>()
        for (lang in LANGS) {
            if (Regex("""(?i)\b$lang\b""").containsMatchIn(text)) out += lang
        }
        return out
    }

    /** Headers the add-on asks the player to send (Referer / User-Agent / Origin). */
    fun headersOf(hints: JSONObject?): Map<String, String> {
        val req = hints?.optJSONObject("proxyHeaders")?.optJSONObject("request") ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = req.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = req.optString(k, "")
            if (v.isNotBlank()) out[k] = v
        }
        return out
    }

    /** Classify + rank one raw `streams[]` entry. Null when not playable. */
    fun parseOne(obj: JSONObject): Parsed? {
        val url = obj.optString("url", "").trim()
        val kind = classify(url) ?: return null
        val name = obj.optString("name", "").trim()
        val info = obj.optString("title", "").trim()
        val quality = qualityOf("$name $info")
        return Parsed(
            url = url,
            kind = kind,
            provider = providerOf(name, quality).ifBlank { "Plavio" },
            quality = quality,
            qualityRank = qualityRank(quality),
            languages = languagesOf("$name $info"),
            size = SIZE_RE.find(info)?.value ?: "",
            headers = headersOf(obj.optJSONObject("behaviorHints")),
        )
    }

    /**
     * Parse a PlavioHD `/stream/...json` response. Only playable streams are
     * returned, ordered by quality (best first) and then by kind
     * (HLS → DASH → file); ties keep the provider's original order.
     */
    fun parse(json: String?): List<StreamSource> {
        if (json.isNullOrBlank()) return emptyList()
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("streams") ?: return emptyList()
        data class Ranked(val rank: Int, val kindRank: Int, val index: Int, val parsed: Parsed)

        val ranked = ArrayList<Ranked>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val p = parseOne(obj) ?: continue
            if (!seen.add(p.url)) continue
            val kindRank = when (p.kind) {
                "HLS" -> 0
                "DASH" -> 1
                else -> 2
            }
            ranked += Ranked(p.qualityRank, kindRank, i, p)
        }
        return ranked
            .sortedWith(compareByDescending<Ranked> { it.rank }.thenBy { it.kindRank }.thenBy { it.index })
            .map { r ->
                val p = r.parsed
                StreamSource(
                    id = "plavio:${r.index}:${Integer.toHexString(p.url.hashCode())}",
                    name = p.displayName,
                    subtitle = p.subtitle,
                    embedUrl = p.url,
                    directUrl = p.url,
                    headers = p.headers,
                )
            }
    }

    /** Fresh resolve for a title. Network errors return an empty list (embeds still work). */
    suspend fun fetch(
        client: OkHttpClient,
        title: MediaTitle,
        season: Int?,
        episode: Int?,
    ): List<StreamSource> = withContext(Dispatchers.IO) {
        val urls = endpoints(title, season, episode)
        for (url in urls) {
            val body = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", BROWSER_UA)
                    .header("Accept", "application/json, */*")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
            }.getOrNull()
            val list = parse(body)
            if (list.isNotEmpty()) return@withContext list
        }
        emptyList()
    }
}
