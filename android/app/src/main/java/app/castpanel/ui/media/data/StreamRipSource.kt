package app.castpanel.ui.media.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * StreamRip (https://streamrip.fun) — the direct-file resource WatchWave itself
 * uses for downloads: the title page lists mirrors (`/get?t=…`), each token
 * redirects once to a real `.mkv`/`.mp4` object (Cloudflare R2, pixeldrain,
 * Google's video CDN). Mirrors whose redirect lands on an HTML page are dead
 * and dropped by a 16-byte Range probe.
 *
 * The parsing helpers are pure so JVM unit tests cover them without network.
 */
object StreamRipSource {

    const val BASE = "https://streamrip.fun"
    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val PAGE_TIMEOUT_MS = 9_000L
    private const val HOP_TIMEOUT_MS = 4_000L
    private const val PROBE_TIMEOUT_MS = 4_500L
    private const val TOTAL_BUDGET_MS = 26_000L
    private const val HOP_WORKERS = 4
    private const val PROBE_WORKERS = 10
    private const val MAX_MIRRORS = 40
    private const val MAX_BODY_CHARS = 2_000_000

    /** One mirror anchor from the title page. */
    data class Mirror(
        val href: String,
        val quality: String,
        val host: String,
        val language: String,
        val size: String,
        val rank: Int,
        val text: String,
    )

    /** One mirror that redirected to a real video object. */
    data class File(
        val url: String,
        val quality: String,
        val host: String,
        val language: String,
        val size: String,
        val kind: String,
        val bytes: Long = 0L,
    ) {
        /** "1080p · Vault · Hindi + English · 26.39 GB" */
        val label: String
            get() = listOf(quality, host, language, size).filter { it.isNotBlank() }.joinToString(" · ")
    }

    /** Result of one resolve: page title (when parsed) + the live files. */
    data class Resolution(
        val pageTitle: String = "",
        val files: List<File> = emptyList(),
        val error: String? = null,
    )

    private val ANCHOR =
        Regex("""<a href="(/get\?t=[^"]+)"[^>]*class="[^"]*group[^"]*"[^>]*>([\s\S]*?)</a>""")
    private val TEXTS = Regex(""">([^<>]+)<""")
    private val QUALITY = Regex("""\b(\d{3,4}p|4k)\b""", RegexOption.IGNORE_CASE)
    private val SIZE = Regex("""\d+(?:\.\d+)?\s*(?:GB|MB|TB)""", RegexOption.IGNORE_CASE)
    private val TITLE = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val NO_LINKS = listOf("no links yet", "couldn't find download links")

    private val RANK = mapOf(
        "2160p" to 6, "4k" to 6, "1440p" to 5, "1080p" to 4, "720p" to 3, "480p" to 2, "360p" to 1,
    )

    /**
     * StreamRip title page for a TMDB id. Only numeric ids: the site routes are
     * `/movie/{id}` and `/tv/{id}/{season}/{episode}` (TV defaults to S1 E1).
     */
    fun pageUrl(type: String, id: String, season: Int? = null, episode: Int? = null): String? {
        val t = type.trim().lowercase()
        val clean = id.trim().substringBefore("?").substringBefore("&")
        if (clean.isEmpty() || !clean.all { it.isDigit() }) return null
        return when (t) {
            "movie" -> "$BASE/movie/$clean"
            "tv", "series" -> "$BASE/tv/$clean/${season ?: 1}/${episode ?: 1}"
            else -> null
        }
    }

    /** True when the page says there are no download links yet. */
    fun isEmptyPage(html: String): Boolean {
        val low = html.lowercase()
        return NO_LINKS.any { low.contains(it) }
    }

    /** Title from the HTML `<title>` ("Fight Club — WatchWave" → "Fight Club"). */
    fun parsePageTitle(html: String): String {
        val raw = TITLE.find(html)?.groupValues?.getOrNull(1) ?: return ""
        return raw.substringBefore(" — ")
            .substringBefore(" - ")
            .replace("&amp;", "&")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
            .replace("&quot;", "\"")
            .trim()
    }

    /** Anchor mirrors inside the `#downloads` section, best quality first. */
    fun parseMirrors(html: String): List<Mirror> {
        val cut = html.indexOf("id=\"downloads\"")
        if (cut < 0) return emptyList()
        val body = html.substring(cut)
        val seen = HashSet<String>()
        val out = ArrayList<Mirror>()
        for (m in ANCHOR.findAll(body)) {
            val href = m.groupValues[1]
            if (!seen.add(href)) continue
            val texts = TEXTS.findAll(m.groupValues[2]).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList()
            val text = texts.joinToString(" ")
            val quality = QUALITY.find(text)?.groupValues?.getOrNull(1) ?: continue
            val size = SIZE.find(text)?.value ?: ""
            val host = texts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: BASE.toHttpUrlOrNull()?.host.orEmpty()
            val language = texts.getOrNull(2)?.trim().orEmpty().let { lang ->
                if (lang.isEmpty() || lang.contains(Regex("""(?i)size\s*unknown|^unknown$""")) || lang.any { it.isDigit() }) "" else lang
            }
            out += Mirror(
                href = "$BASE$href",
                quality = quality,
                host = host,
                language = language,
                size = size,
                rank = RANK[quality.lowercase()] ?: 0,
                text = text,
            )
        }
        return out.sortedWith(compareByDescending<Mirror> { it.rank }.thenByDescending { parseSize(it.size) })
    }

    private fun parseSize(size: String): Long {
        val num = Regex("""\d+(?:\.\d+)?""").find(size)?.value?.toDoubleOrNull() ?: return 0L
        val mult = when {
            size.contains("TB", true) -> 1e12
            size.contains("GB", true) -> 1e9
            else -> 1e6
        }
        return (num * mult).toLong()
    }

    /**
     * Sniff the first bytes of a Range GET: EBML (mkv), `ftyp` (mp4), zero-led
     * matroska header, or a video Content-Type. Null = not a video file.
     */
    fun classifyHead(head: ByteArray, contentType: String): String? {
        if (head.isEmpty()) return null
        val ebml = head.size >= 4 && head[0] == 0x1a.toByte() && head[1] == 0x45.toByte() &&
            head[2] == 0xdf.toByte() && head[3] == 0xa3.toByte()
        val zeroLed = head.size >= 3 && head[0] == 0.toByte() && head[1] == 0.toByte() && head[2] == 0.toByte()
        val ftyp = head.size > 8 && String(head, 4, 4, Charsets.US_ASCII) == "ftyp"
        // `ftyp` first: MP4 boxes also start with 00 00 00 <size> like matroska.
        if (ftyp) return "mp4"
        if (ebml || zeroLed) return "mkv"
        val type = contentType.lowercase()
        if (type.startsWith("video/")) {
            return when {
                type.contains("mp4") -> "mp4"
                type.contains("webm") -> "webm"
                else -> "mkv"
            }
        }
        return null
    }

    /** Total object size from Content-Range ("bytes 0-15/3140932398") or Content-Length. */
    fun totalBytes(contentRange: String?, contentLength: String?): Long {
        contentRange?.substringAfterLast('/')?.trim()?.toLongOrNull()?.let { if (it > 0) return it }
        return contentLength?.trim()?.toLongOrNull() ?: 0L
    }

    // ------------------------------------------------------------- network

    private val hops = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    private val pageClient = OkHttpClient.Builder()
        .followRedirects(true)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(9, TimeUnit.SECONDS)
        .build()

    /** Fetch + parse + probe. Never throws; failures land in [Resolution.error]. */
    suspend fun resolve(type: String, id: String, season: Int? = null, episode: Int? = null): Resolution {
        val url = pageUrl(type, id, season, episode) ?: return Resolution(error = "no StreamRip page for this id")
        return withTimeoutOrNull(TOTAL_BUDGET_MS) { doResolve(url) }
            ?: Resolution(error = "StreamRip timed out")
    }

    private suspend fun doResolve(pageUrl: String): Resolution = withContext(Dispatchers.IO) {
        val fetched = fetchPage(pageUrl)
        val html = fetched.first
        if (html == null) return@withContext Resolution(error = fetched.second ?: "StreamRip page failed")
        val title = parsePageTitle(html)
        if (isEmptyPage(html)) return@withContext Resolution(pageTitle = title, error = "StreamRip has no links for this title yet")
        val mirrors = parseMirrors(html).take(MAX_MIRRORS)
        if (mirrors.isEmpty()) return@withContext Resolution(pageTitle = title, error = "StreamRip listed no mirrors")

        val hopSem = Semaphore(HOP_WORKERS)
        val probeSem = Semaphore(PROBE_WORKERS)
        val files = coroutineScope {
            mirrors.map { mirror ->
                async {
                    val loc = hopSem.withPermit { hop(mirror.href) } ?: return@async null
                    probeSem.withPermit { probe(loc, mirror) }
                }
            }.awaitAll().filterNotNull()
        }.sortedWith(compareByDescending<File> { RANK[it.quality.lowercase()] ?: 0 }.thenByDescending { it.bytes })

        if (files.isEmpty()) Resolution(pageTitle = title, error = "StreamRip mirrors are offline right now")
        else Resolution(pageTitle = title, files = files)
    }

    private fun fetchPage(url: String): Pair<String?, String?> {
        var lastError = "StreamRip page failed"
        for (attempt in 0 until 2) {
            try {
                val req = Request.Builder().url(url)
                    .header("User-Agent", UA)
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .header("Accept", "text/html,application/xhtml+xml")
                    .build()
                pageClient.newCall(req).execute().use { res ->
                    if (res.code == 404) return null to "StreamRip has no page for this title"
                    if ((res.code == 403 || res.code == 429 || res.code >= 500) && attempt == 0) {
                        lastError = "StreamRip http ${res.code}"
                    } else if (res.code != 200) {
                        return null to "StreamRip http ${res.code}"
                    } else {
                        val body = res.body?.string().orEmpty().take(MAX_BODY_CHARS)
                        return body to null
                    }
                }
            } catch (e: Exception) {
                lastError = "StreamRip: ${e.javaClass.simpleName}"
            }
            if (attempt == 0) runCatching { Thread.sleep(400) }
        }
        return null to lastError
    }

    /** One `/get?t=` hop, no redirects followed. Returns the absolute Location or null. */
    private fun hop(href: String): String? {
        try {
            val req = Request.Builder().url(href).header("User-Agent", UA).build()
            hops.newCall(req).execute().use { res ->
                val loc = res.header("Location") ?: return null
                val base = href.toHttpUrlOrNull() ?: return null
                return base.resolve(loc)?.toString()
            }
        } catch (_: Exception) {
            return null
        }
    }

    /** 16-byte Range probe of the redirected object; only real video containers pass. */
    private fun probe(url: String, mirror: Mirror): File? {
        try {
            val req = Request.Builder().url(url)
                .header("User-Agent", UA)
                .header("Range", "bytes=0-15")
                .build()
            hops.newCall(req).execute().use { res ->
                if (res.code != 200 && res.code != 206) return null
                val head = runCatching { res.peekBody(16).bytes() }.getOrDefault(ByteArray(0))
                val kind = classifyHead(head, res.header("Content-Type").orEmpty()) ?: return null
                return File(
                    url = url,
                    quality = mirror.quality,
                    host = mirror.host,
                    language = mirror.language,
                    size = mirror.size,
                    kind = kind,
                    bytes = totalBytes(res.header("Content-Range"), res.header("Content-Length")),
                )
            }
        } catch (_: Exception) {
            return null
        }
    }
}
