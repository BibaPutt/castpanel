package app.castpanel.ui.media.data

import app.castpanel.ui.media.MediaKind
import app.castpanel.ui.media.MediaShelf
import app.castpanel.ui.media.MediaTitle
import org.json.JSONObject
import java.util.Locale

/**
 * Pure parser for the bundled `assets/media/seed.json` shelf. The returned
 * shelf is always present (possibly with zero items if the asset is missing
 * or malformed) so "Free to watch" can be pinned first on the home screen.
 */
object SeedParser {

    const val SHELF_ID = "free"
    const val SHELF_TITLE = "Free to watch"

    fun emptyShelf(): MediaShelf = MediaShelf(id = SHELF_ID, title = SHELF_TITLE, items = emptyList())

    fun parse(json: String?): MediaShelf {
        if (json.isNullOrBlank()) return emptyShelf()
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyShelf()
        val shelves = root.optJSONArray("shelves") ?: return emptyShelf()
        val shelfObj = shelves.optJSONObject(0) ?: return emptyShelf()
        val id = shelfObj.text("id").ifEmpty { SHELF_ID }
        val title = shelfObj.text("title").ifEmpty { SHELF_TITLE }
        val arr = shelfObj.optJSONArray("items") ?: return MediaShelf(id, title, emptyList())
        val items = ArrayList<MediaTitle>(arr.length())
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val item = parseItem(o) ?: continue
            if (seen.add(item.key)) items.add(item)
        }
        return MediaShelf(id = id, title = title, items = NsfwFilter.filterTitles(items))
    }

    private fun parseItem(o: JSONObject): MediaTitle? {
        val name = o.text("title")
        if (name.isEmpty()) return null
        val rawKey = o.text("key")
        val key = if (rawKey.startsWith("demo:")) rawKey else "demo:" + slug(name)
        val kind = when (o.text("kind").lowercase(Locale.ROOT)) {
            "series", "tv" -> MediaKind.Series
            "anime" -> MediaKind.Anime
            else -> MediaKind.Movie
        }
        val direct = o.text("directUrl").takeIf { it.startsWith("http") }
        return MediaTitle(
            key = key,
            kind = kind,
            title = name,
            overview = o.text("overview"),
            posterUrl = o.text("posterUrl").takeIf { it.startsWith("http") },
            backdropUrl = o.text("backdropUrl").takeIf { it.startsWith("http") },
            year = o.text("year"),
            rating = o.number("rating", 0.0),
            genres = o.optJSONArray("genres")?.let { arr ->
                val out = ArrayList<String>()
                for (i in 0 until arr.length()) {
                    val g = arr.optString(i, "").trim()
                    if (g.isNotEmpty()) out.add(g)
                }
                out
            } ?: emptyList(),
            language = o.text("language"),
            source = o.text("source").ifEmpty { "Public Domain" },
            adult = o.flag("adult", false),
            directUrl = direct,
        )
    }

    private fun slug(name: String): String {
        val sb = StringBuilder()
        var lastDash = false
        for (ch in name.lowercase(Locale.ROOT)) {
            if (ch.isLetterOrDigit()) {
                sb.append(ch)
                lastDash = false
            } else if (!lastDash && sb.isNotEmpty()) {
                sb.append('-')
                lastDash = true
            }
        }
        while (sb.isNotEmpty() && sb.last() == '-') sb.deleteCharAt(sb.length - 1)
        return sb.toString().ifEmpty { "title" }
    }
}
