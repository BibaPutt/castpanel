package app.castpanel.ui.media.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Live TV channel groups for the Live TV tab. Every channel here is a real
 * channel from a community Stremio-style live add-on (PlavioLive,
 * https://addon.plavio.site) — nothing is generated. Channel ids are resolved
 * to a fresh HLS URL on every play (`/stream/tv/{id}.json`).
 */
enum class LiveGroup(val label: String, val blurb: String) {
    Cricket("Indian cricket", "Cricket channels and live cricket events"),
    Formula1("Formula 1", "F1 and motorsport channels"),
    Football("Football", "Football channels and live matches"),
    GeneralSports("General sports", "Tennis, basketball, combat sports, Olympics and more"),
    News("News", "News channels"),
    Entertainment("Entertainment", "Movies, series, music, comedy and kids"),
    Other("Other live TV", "Everything else that is live now"),
}

/** One live channel as shown in the Live TV group list. */
data class PlavioChannel(
    val id: String,
    val name: String,
    val source: String,
    val logo: String = "",
    val group: LiveGroup = LiveGroup.Other,
)

object PlavioLiveSource {

    const val BASE = "https://addon.plavio.site"
    const val BROWSER_UA = PlavioSource.BROWSER_UA

    private const val CATALOG_TTL_MS = 10 * 60 * 1000L
    private const val STREAM_TTL_MS = 60 * 1000L

    /** Catalogs that mix many kinds of channels; filtered into every group. */
    private val MIXED = listOf(
        "plaviohd-live-tv",
        "plaviohd-live-sportsfree",
        "plaviohd-live-samsung-in",
        "plaviohd-live-samsung-us",
        "plaviohd-live-lg-us",
        "plaviohd-live-xumo",
        "plaviohd-live-rakuten-uk",
        "plaviohd-live-pluto",
    )

    /** Catalogs that belong to one group as a whole. */
    private val WHOLE: Map<LiveGroup, List<String>> = mapOf(
        LiveGroup.Formula1 to listOf("plaviohd-live-motor-sports"),
        LiveGroup.GeneralSports to listOf(
            "plaviohd-live-sports", "plaviohd-live-tennis", "plaviohd-live-basketball",
            "plaviohd-live-american-football", "plaviohd-live-hockey", "plaviohd-live-baseball",
            "plaviohd-live-rugby", "plaviohd-live-golf", "plaviohd-live-fight", "plaviohd-live-afl",
            "plaviohd-live-darts", "plaviohd-live-billiards", "plaviohd-live-pluto-sports",
        ),
        LiveGroup.News to listOf("plaviohd-live-pluto-news"),
        LiveGroup.Entertainment to listOf(
            "plaviohd-live-pluto-entertainment", "plaviohd-live-pluto-movies", "plaviohd-live-pluto-series",
            "plaviohd-live-pluto-comedy", "plaviohd-live-pluto-reality", "plaviohd-live-pluto-crime",
            "plaviohd-live-pluto-kids", "plaviohd-live-pluto-classic-tv", "plaviohd-live-pluto-en-espanol",
            "plaviohd-live-pluto-home-food", "plaviohd-live-pluto-game-shows", "plaviohd-live-pluto-music",
            "plaviohd-live-pluto-sci-fi", "plaviohd-live-pluto-anime", "plaviohd-live-pluto-docs-science",
            "plaviohd-live-pluto-westerns",
        ),
    )

    private val CRICKET = Regex(
        """(?i)\bcricket\b|willow|star sports|dd sports|sports18|sony ten|ten sports|ptv sports|geo super|sky sports cricket""",
    )
    private val FORMULA1 = Regex(
        """(?i)\bf1\b|formula|motogp|nascar|indycar|grand prix|sky sports racing|motor ?sport""",
    )
    private val FOOTBALL = Regex(
        """(?i)football|soccer|premier league|la liga|serie a|bundesliga|champions league|europa league|espn|bein sport|dazn|\bmls\b|fifa|uefa|liga mx|ligue 1|eredivisie""",
    )
    private val GENERAL_SPORTS = Regex(
        """(?i)tennis|basketball|\bnba\b|\bnhl\b|\bmlb\b|hockey|baseball|rugby|golf|\bufc\b|\bmma\b|\bwwe\b|boxing|fight|darts|snooker|billiards|\bafl\b|olymp|eurosport|sport|\btsn\b|red bull tv""",
    )
    private val NEWS = Regex(
        """(?i)\bnews\b|cnn|bbc|ndtv|aaj tak|aajtak|republic|times now|al jazeera|fox news|cnbc|news18|\babp\b|zeenews|wion|reuters|bloomberg|newsmax|scripps|cbsn|nbc news|abc news|weather|firstpost|lokmat|tv9|india today|mirror now|good morning""",
    )
    private val ENTERTAINMENT = Regex(
        """(?i)movie|series|comedy|reality|crime|kids|cartoon|music|classic tv|game show|sci-fi|anime|western|home & food|entertainment|cinema|drama|bollywood|hollywood|film|sitcom|soap|romance|action|horror|document|docs|science|nature|lifestyle|food|travel|history|wildlife|tv gold|tv plus|theatre|show|channel|plus\b""",
    )

    private val QUALITY_PREFIX = Regex("""(?i)^\((?:fhd|hd|4k|sd)\)\s*:\s*""")

    /** Order in which mixed-catalog channels are matched; first hit wins. */
    private val PRIORITY = listOf(
        LiveGroup.Cricket, LiveGroup.Formula1, LiveGroup.Football, LiveGroup.GeneralSports,
        LiveGroup.News, LiveGroup.Entertainment,
    )

    /** Raw catalog entry before grouping. */
    data class RawMeta(
        val id: String,
        val name: String,
        val source: String,
        val logo: String,
        val genres: String,
        val catalogId: String,
    )

    /** Which group a mixed-catalog channel belongs to (Other when nothing matches). */
    fun groupOf(text: String): LiveGroup {
        for (g in PRIORITY) {
            if (regexFor(g).containsMatchIn(text)) return g
        }
        return LiveGroup.Other
    }

    private fun regexFor(group: LiveGroup): Regex = when (group) {
        LiveGroup.Cricket -> CRICKET
        LiveGroup.Formula1 -> FORMULA1
        LiveGroup.Football -> FOOTBALL
        LiveGroup.GeneralSports -> GENERAL_SPORTS
        LiveGroup.News -> NEWS
        LiveGroup.Entertainment -> ENTERTAINMENT
        LiveGroup.Other -> Regex("(?s).*")
    }

    /** Last ` · <source>` segment of the add-on name ("Sky Sports Cricket · SportsFree"). */
    fun sourceOf(rawName: String): String {
        val idx = rawName.lastIndexOf(" · ")
        return if (idx > 0) rawName.substring(idx + 3).trim() else "PlavioLive"
    }

    private fun titleCaseIfShouting(s: String): String {
        val letters = s.filter { it.isLetter() }
        if (letters.length < 3 || letters.any { it.isLowerCase() }) return s
        // All-caps channel name: "SKY SPORTS CRICKET" -> "Sky Sports Cricket"; keep F1/UFC/NBA etc.
        return s.split(' ').joinToString(" ") { word ->
            val keep = word.length <= 3 && word.any { it.isDigit() } || word.uppercase() in setOf("UFC", "NBA", "NHL", "MLB", "WWE", "MMA", "AFL", "F1", "TV", "UK", "US", "AU", "CA", "IN", "HD", "MTV", "BET", "CBS", "NBC", "ABC", "CNN", "BBC", "ESPN", "TSN", "DW", "I")
            if (keep || word.isEmpty()) word else word.lowercase().replaceFirstChar { it.uppercase() }
        }
    }

    /** Display name: drops " · Source" and the "(FHD) : " quality prefix. */
    fun cleanName(rawName: String): String {
        val base = rawName.substringBefore(" · ").replace(QUALITY_PREFIX, "").trim()
        return titleCaseIfShouting(base.ifBlank { rawName })
    }

    /** Parse one catalog JSON (`/catalog/tv/{id}.json`). Pure; used by tests too. */
    fun parseCatalog(json: String?, catalogId: String): List<RawMeta> {
        if (json.isNullOrBlank()) return emptyList()
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("metas") ?: return emptyList()
        val out = ArrayList<RawMeta>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim()
            val name = o.optString("name", "").trim()
            if (id.isEmpty() || name.isEmpty()) continue
            out += RawMeta(
                id = id,
                name = name,
                source = sourceOf(name),
                logo = o.optString("logo", "").ifBlank { o.optString("poster", "") },
                genres = o.optString("genres", ""),
                catalogId = catalogId,
            )
        }
        return out
    }

    /** CricHD channels resolve to 0 streams on the add-on (stale), so they are hidden. */
    fun isDeadSource(meta: RawMeta): Boolean =
        meta.source.equals("CricHD", ignoreCase = true) || meta.id.startsWith("plaviohdtv-flix-")

    private fun toChannel(meta: RawMeta, group: LiveGroup): PlavioChannel =
        PlavioChannel(
            id = meta.id,
            name = cleanName(meta.name),
            source = meta.source,
            logo = meta.logo,
            group = group,
        )

    /**
     * Build a group list from raw metas: whole-catalog entries go straight in,
     * mixed-catalog entries are matched by name/genre. Dead sources are
     * dropped and ids are de-duplicated.
     */
    fun buildGroup(whole: List<RawMeta>, mixed: List<RawMeta>, group: LiveGroup): List<PlavioChannel> {
        val out = LinkedHashMap<String, PlavioChannel>()
        for (m in whole) {
            if (isDeadSource(m)) continue
            out.putIfAbsent(m.id, toChannel(m, group))
        }
        for (m in mixed) {
            if (isDeadSource(m) || out.containsKey(m.id)) continue
            val target = groupOf(m.name + " " + m.genres + " " + m.source)
            if (target == group) out.putIfAbsent(m.id, toChannel(m, group))
        }
        return out.values.toList()
    }

    /** Parse `/stream/tv/{id}.json` -> first playable URL, or null. */
    fun parseStreams(json: String?): List<Pair<String, Map<String, String>>> {
        if (json.isNullOrBlank()) return emptyList()
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("streams") ?: return emptyList()
        val out = ArrayList<Pair<String, Map<String, String>>>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url", "").trim()
            if (url.isEmpty() || !seen.add(url)) continue
            val headers = PlavioSource.headersOf(o.optJSONObject("behaviorHints"))
            out += url to headers
        }
        return out
    }

    // ---- network -----------------------------------------------------------

    private data class CacheEntry<T>(val at: Long, val value: T)
    private val catalogCache = ConcurrentHashMap<String, CacheEntry<List<RawMeta>>>()
    private val streamCache = ConcurrentHashMap<String, CacheEntry<List<Pair<String, Map<String, String>>>>>()

    private suspend fun httpGet(client: OkHttpClient, url: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", BROWSER_UA)
                .header("Accept", "application/json, */*")
                .get()
                .build()
            client.newCall(req).execute().use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
        }.getOrNull()
    }

    private suspend fun catalog(client: OkHttpClient, catalogId: String): List<RawMeta> {
        val now = System.currentTimeMillis()
        catalogCache[catalogId]?.let { if (now - it.at < CATALOG_TTL_MS) return it.value }
        val json = httpGet(client, "$BASE/catalog/tv/$catalogId.json")
        val parsed = parseCatalog(json, catalogId)
        if (parsed.isNotEmpty()) catalogCache[catalogId] = CacheEntry(now, parsed)
        return parsed
    }

    /** Channels for [group], fetched from the add-on (cached 10 minutes). */
    suspend fun channelsFor(client: OkHttpClient, group: LiveGroup): List<PlavioChannel> =
        withContext(Dispatchers.IO) {
            val wholeMetas = WHOLE[group].orEmpty().flatMap { catalog(client, it) }
            val mixedMetas = MIXED.flatMap { catalog(client, it) }
            buildGroup(wholeMetas, mixedMetas, group)
        }

    /** Fresh stream URL for a channel (cached < 1 minute). Null when it has no stream. */
    suspend fun resolve(client: OkHttpClient, channelId: String): Pair<String, Map<String, String>>? =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            streamCache[channelId]?.let { if (now - it.at < STREAM_TTL_MS) return@withContext it.value.firstOrNull() }
            // Ids may contain ':' (e.g. "...-leaf:now-sky-sports-..."); the add-on expects it as-is.
            val url = "$BASE/stream/tv/$channelId.json"
            val list = parseStreams(httpGet(client, url))
            if (list.isNotEmpty()) streamCache[channelId] = CacheEntry(now, list)
            list.firstOrNull()
        }
}
