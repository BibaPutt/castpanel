package app.castpanel.ui.media.data

import app.castpanel.ui.media.BrowsePage
import app.castpanel.ui.media.GenreOption
import app.castpanel.ui.media.MediaDetail
import app.castpanel.ui.media.MediaEpisode
import app.castpanel.ui.media.MediaKind
import app.castpanel.ui.media.MediaShelf
import app.castpanel.ui.media.MediaSeason
import app.castpanel.ui.media.MediaTitle
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JSON (de)serialisation for every cached/catalog model. Used by the
 * on-disk cache and safe to unit test on the JVM (org.json only).
 */
object MediaJson {

    // -----------------------------------------------------------------------
    // MediaTitle
    // -----------------------------------------------------------------------

    fun titleToJson(t: MediaTitle): JSONObject = JSONObject()
        .put("key", t.key)
        .put("kind", t.kind.name)
        .put("title", t.title)
        .put("overview", t.overview)
        .put("posterUrl", t.posterUrl ?: JSONObject.NULL)
        .put("backdropUrl", t.backdropUrl ?: JSONObject.NULL)
        .put("year", t.year)
        .put("rating", t.rating)
        .put("genres", JSONArray(t.genres))
        .put("language", t.language)
        .put("source", t.source)
        .put("adult", t.adult)
        .put("directUrl", t.directUrl ?: JSONObject.NULL)

    fun titleFromJson(o: JSONObject?): MediaTitle? {
        if (o == null) return null
        val key = o.text("key")
        val name = o.text("title")
        if (key.isEmpty() || name.isEmpty()) return null
        val kind = when (o.text("kind")) {
            "Series" -> MediaKind.Series
            "Anime" -> MediaKind.Anime
            "Movie" -> MediaKind.Movie
            else -> when {
                key.startsWith("tv:") -> MediaKind.Series
                key.startsWith("anime:") -> MediaKind.Anime
                else -> MediaKind.Movie
            }
        }
        val genres = o.optJSONArray("genres")?.let { arr ->
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val g = arr.optString(i, "").trim()
                if (g.isNotEmpty()) out.add(g)
            }
            out
        } ?: emptyList()
        return MediaTitle(
            key = key,
            kind = kind,
            title = name,
            overview = o.text("overview"),
            posterUrl = o.text("posterUrl").takeIf { it.isNotEmpty() },
            backdropUrl = o.text("backdropUrl").takeIf { it.isNotEmpty() },
            year = o.text("year"),
            rating = o.number("rating", 0.0),
            genres = genres,
            language = o.text("language"),
            source = o.text("source").ifEmpty { "TMDB" },
            adult = o.flag("adult", false),
            directUrl = o.text("directUrl").takeIf { it.isNotEmpty() },
        )
    }

    fun titlesToJson(items: List<MediaTitle>): JSONArray {
        val arr = JSONArray()
        for (t in items) arr.put(titleToJson(t))
        return arr
    }

    fun titlesFromJson(arr: JSONArray?): List<MediaTitle> {
        if (arr == null) return emptyList()
        val out = ArrayList<MediaTitle>(arr.length())
        for (i in 0 until arr.length()) {
            val t = titleFromJson(arr.optJSONObject(i)) ?: continue
            out.add(t)
        }
        return out
    }

    // -----------------------------------------------------------------------
    // MediaShelf
    // -----------------------------------------------------------------------

    fun shelfToJson(s: MediaShelf): JSONObject = JSONObject()
        .put("id", s.id)
        .put("title", s.title)
        .put("items", titlesToJson(s.items))

    fun shelfFromJson(o: JSONObject?): MediaShelf? {
        if (o == null) return null
        val id = o.text("id")
        if (id.isEmpty()) return null
        return MediaShelf(id = id, title = o.text("title").ifEmpty { id }, items = titlesFromJson(o.optJSONArray("items")))
    }

    // -----------------------------------------------------------------------
    // MediaEpisode / MediaSeason
    // -----------------------------------------------------------------------

    fun episodeToJson(e: MediaEpisode): JSONObject = JSONObject()
        .put("season", e.season)
        .put("episode", e.episode)
        .put("name", e.name)
        .put("overview", e.overview)
        .put("stillUrl", e.stillUrl ?: JSONObject.NULL)
        .put("airDate", e.airDate)
        .put("runtimeMin", e.runtimeMin)

    fun episodeFromJson(o: JSONObject?): MediaEpisode? {
        if (o == null) return null
        val episode = o.integer("episode", 0)
        if (episode <= 0) return null
        val season = o.integer("season", 1)
        return MediaEpisode(
            season = if (season > 0) season else 1,
            episode = episode,
            name = o.text("name").ifEmpty { "Episode $episode" },
            overview = o.text("overview"),
            stillUrl = o.text("stillUrl").takeIf { it.isNotEmpty() },
            airDate = o.text("airDate"),
            runtimeMin = o.integer("runtimeMin", 0).coerceAtLeast(0),
        )
    }

    fun seasonToJson(s: MediaSeason): JSONObject {
        val eps = JSONArray()
        for (e in s.episodes) eps.put(episodeToJson(e))
        return JSONObject().put("season", s.season).put("name", s.name).put("episodes", eps)
    }

    fun seasonFromJson(o: JSONObject?): MediaSeason? {
        if (o == null) return null
        val season = o.integer("season", 0)
        val arr = o.optJSONArray("episodes")
        val eps = ArrayList<MediaEpisode>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val e = episodeFromJson(arr.optJSONObject(i)) ?: continue
                eps.add(e)
            }
        }
        if (season <= 0 && eps.isEmpty()) return null
        return MediaSeason(
            season = if (season > 0) season else 1,
            name = o.text("name").ifEmpty { "Season ${if (season > 0) season else 1}" },
            episodes = eps.sortedBy { it.episode },
        )
    }

    // -----------------------------------------------------------------------
    // MediaDetail
    // -----------------------------------------------------------------------

    fun detailToJson(d: MediaDetail): JSONObject {
        val seasons = JSONArray()
        for (s in d.seasons) seasons.put(seasonToJson(s))
        return JSONObject()
            .put("title", titleToJson(d.title))
            .put("runtimeMin", d.runtimeMin)
            .put("seasons", seasons)
            .put("cast", JSONArray(d.cast))
            .put("similar", titlesToJson(d.similar))
            .put("status", d.status)
            .put("tagline", d.tagline)
    }

    fun detailFromJson(o: JSONObject?): MediaDetail? {
        if (o == null) return null
        val title = titleFromJson(o.optJSONObject("title")) ?: return null
        val seasons = ArrayList<MediaSeason>()
        val sArr = o.optJSONArray("seasons")
        if (sArr != null) {
            for (i in 0 until sArr.length()) {
                val s = seasonFromJson(sArr.optJSONObject(i)) ?: continue
                seasons.add(s)
            }
        }
        seasons.sortBy { it.season }
        val cast = ArrayList<String>()
        val cArr = o.optJSONArray("cast")
        if (cArr != null) {
            for (i in 0 until cArr.length()) {
                val c = cArr.optString(i, "").trim()
                if (c.isNotEmpty()) cast.add(c)
            }
        }
        return MediaDetail(
            title = title,
            runtimeMin = o.integer("runtimeMin", 0).coerceAtLeast(0),
            seasons = seasons,
            cast = cast,
            similar = titlesFromJson(o.optJSONArray("similar")),
            status = o.text("status"),
            tagline = o.text("tagline"),
        )
    }

    // -----------------------------------------------------------------------
    // BrowsePage
    // -----------------------------------------------------------------------

    fun pageToJson(p: BrowsePage): JSONObject = JSONObject()
        .put("items", titlesToJson(p.items))
        .put("page", p.page)
        .put("totalPages", p.totalPages)
        .put("source", p.source)

    fun pageFromJson(o: JSONObject?): BrowsePage? {
        if (o == null) return null
        val items = titlesFromJson(o.optJSONArray("items"))
        val page = o.integer("page", 1).let { if (it > 0) it else 1 }
        val total = o.integer("totalPages", page).coerceIn(1, 500)
        return BrowsePage(items = items, page = page, totalPages = total, source = o.text("source"))
    }

    // -----------------------------------------------------------------------
    // GenreOption
    // -----------------------------------------------------------------------

    fun genreToJson(g: GenreOption): JSONObject = JSONObject()
        .put("id", g.id ?: JSONObject.NULL)
        .put("name", g.name)

    fun genreFromJson(o: JSONObject?): GenreOption? {
        if (o == null) return null
        val name = o.text("name")
        if (name.isEmpty()) return null
        val id = if (o.has("id") && !o.isNull("id")) o.integer("id", -1).let { if (it > 0) it else null } else null
        return GenreOption(id = id, name = name)
    }

    fun genresToJson(list: List<GenreOption>): JSONArray {
        val arr = JSONArray()
        for (g in list) arr.put(genreToJson(g))
        return arr
    }

    fun genresFromJson(arr: JSONArray?): List<GenreOption> {
        if (arr == null) return emptyList()
        val out = ArrayList<GenreOption>(arr.length())
        for (i in 0 until arr.length()) {
            val g = genreFromJson(arr.optJSONObject(i)) ?: continue
            out.add(g)
        }
        return out
    }
}
