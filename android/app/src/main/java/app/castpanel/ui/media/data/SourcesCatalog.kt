package app.castpanel.ui.media.data

import app.castpanel.ui.media.SourceApp
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Pure parser + search over the bundled "Sources & apps" catalog
 * (`assets/media/sources_apps.json`): Orion-Data apps + the researched
 * open-source list + WatchWave's embed providers, merged by
 * `tools/build_media_sources_catalog.py`. Only org.json + stdlib, so it runs
 * in plain JVM unit tests. No network, no disk.
 */
object SourcesCatalog {

    const val ASSET_PATH = "media/sources_apps.json"

    const val GROUP_ALL = "all"
    const val GROUP_PROVIDER = "provider"
    const val GROUP_STREAMING = "streaming"
    const val GROUP_ANIME = "anime"
    const val GROUP_IPTV = "iptv"
    const val GROUP_MEDIA = "media"
    const val GROUP_OTHER = "other"

    /** Filter chips in display order: catalog group key -> label. */
    val GROUPS: List<Pair<String, String>> = listOf(
        GROUP_ALL to "All",
        GROUP_PROVIDER to "WatchWave",
        GROUP_STREAMING to "Streaming",
        GROUP_ANIME to "Anime",
        GROUP_IPTV to "Live TV",
        GROUP_MEDIA to "Media",
        GROUP_OTHER to "Other",
    )

    private val WHITESPACE = Regex("\\s+")

    fun groupLabel(key: String): String =
        GROUPS.firstOrNull { it.first == key }?.second ?: "Other"

    /** Human name for where an entry came from. */
    fun originLabel(origin: String): String = when (origin.lowercase(Locale.ROOT)) {
        "watchwave" -> "WatchWave"
        "research" -> "Research list"
        "orion" -> "Orion-Data"
        else -> origin
    }

    /**
     * Parses the catalog JSON. Missing / blank / malformed input yields an
     * empty list. Entries without an id or name are skipped; duplicate ids
     * keep the first one. Catalog order is preserved.
     */
    fun parse(json: String?): List<SourceApp> {
        if (json.isNullOrBlank()) return emptyList()
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("apps") ?: return emptyList()
        val out = ArrayList<SourceApp>(arr.length())
        val seen = HashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val app = parseApp(o) ?: continue
            if (seen.add(app.id)) out.add(app)
        }
        return out
    }

    private fun parseApp(o: JSONObject): SourceApp? {
        val id = o.text("id")
        val name = o.text("name")
        if (id.isEmpty() || name.isEmpty()) return null
        return SourceApp(
            id = id,
            name = name,
            description = o.text("description"),
            icon = o.text("icon"),
            category = o.text("category"),
            platform = o.text("platform"),
            repo = o.text("repo"),
            download = o.text("download"),
            packageName = o.text("package"),
            group = o.text("group").lowercase(Locale.ROOT).ifEmpty { GROUP_OTHER },
            origin = o.text("origin").lowercase(Locale.ROOT).ifEmpty { "orion" },
            stars = o.integer("stars", 0).coerceAtLeast(0),
            stack = o.text("stack"),
            license = o.text("license"),
            kinds = stringList(o.optJSONArray("kinds")),
            templates = stringMap(o.optJSONObject("templates")),
        )
    }

    private fun stringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optString(i, "").trim()
            if (v.isNotEmpty()) out.add(v)
        }
        return out
    }

    private fun stringMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next().trim()
            val v = obj.text(k)
            if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
        }
        return out
    }

    /**
     * Filters [apps] by group ([GROUP_ALL] or a group key such as
     * "streaming") and a free-text query. The query is split on whitespace
     * and EVERY token must appear (case-insensitive substring) in the entry's
     * searchable text ([haystack]). Catalog order is preserved; a blank query
     * with [GROUP_ALL] returns [apps] unchanged.
     */
    fun search(apps: List<SourceApp>, query: String, group: String = GROUP_ALL): List<SourceApp> {
        val g = group.trim().lowercase(Locale.ROOT).ifEmpty { GROUP_ALL }
        val byGroup = if (g == GROUP_ALL) apps else apps.filter { it.group == g }
        val tokens = query.trim().lowercase(Locale.ROOT).split(WHITESPACE).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return byGroup
        return byGroup.filter { app ->
            val hay = haystack(app)
            tokens.all { hay.contains(it) }
        }
    }

    /** Everything an entry can be found by, joined and lowercased. */
    fun haystack(app: SourceApp): String = buildString {
        append(app.name).append('\n')
        append(app.description).append('\n')
        append(app.category).append('\n')
        append(app.platform).append('\n')
        append(app.stack).append('\n')
        append(app.license).append('\n')
        append(app.packageName).append('\n')
        append(app.repo).append('\n')
        append(app.group).append('\n')
        append(groupLabel(app.group)).append('\n')
        append(app.origin).append('\n')
        if (app.kinds.isNotEmpty()) append(app.kinds.joinToString(" ")).append('\n')
    }.lowercase(Locale.ROOT)
}
