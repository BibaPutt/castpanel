package app.castpanel.ui.media.data

import app.castpanel.ui.media.BrowsePage
import app.castpanel.ui.media.GenreOption
import app.castpanel.ui.media.MediaDetail
import app.castpanel.ui.media.MediaEpisode
import app.castpanel.ui.media.MediaKind
import app.castpanel.ui.media.MediaSeason
import app.castpanel.ui.media.MediaTitle
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

// ---------------------------------------------------------------------------
// Small org.json helpers (shared with AniListMapper). All of them are safe
// against JSON null, missing keys, wrong types and NaN/Infinity doubles.
// ---------------------------------------------------------------------------

/** Trimmed string value or "" when missing / JSON null. */
internal fun JSONObject.text(key: String): String {
    if (!has(key) || isNull(key)) return ""
    val raw = optString(key, "")
    return if (raw == "null") "" else raw.trim()
}

/** Double value with a finite fallback (optDouble returns NaN when missing or unparsable). */
internal fun JSONObject.number(key: String, fallback: Double = 0.0): Double {
    if (!has(key) || isNull(key)) return fallback
    val v = optDouble(key, fallback)
    return if (v.isNaN() || v.isInfinite()) fallback else v
}

/** Int value with a fallback (also accepts numeric strings). */
internal fun JSONObject.integer(key: String, fallback: Int = 0): Int {
    if (!has(key) || isNull(key)) return fallback
    return optInt(key, fallback)
}

/** Boolean value that also accepts "true"/1 style values. */
internal fun JSONObject.flag(key: String, fallback: Boolean = false): Boolean {
    if (!has(key) || isNull(key)) return fallback
    return optBoolean(key, fallback)
}

/** First element of a JSON array as a trimmed string, or "". */
internal fun JSONArray.textAt(index: Int): String {
    if (index < 0 || index >= length()) return ""
    return optString(index, "").trim()
}

/**
 * Pure mapping of TMDB (watchwave proxy) JSON to the shared media models.
 * Only org.json + Kotlin stdlib are used so this runs in plain JVM unit tests.
 */
object TmdbMapper {

    const val SOURCE = "TMDB"
    private const val POSTER_BASE = "https://image.tmdb.org/t/p/w500"
    private const val BACKDROP_BASE = "https://image.tmdb.org/t/p/w1280"
    private const val STILL_BASE = "https://image.tmdb.org/t/p/w500"

    fun movieKey(id: Int): String = "movie:$id"
    fun tvKey(id: Int): String = "tv:$id"
    fun keyFor(kind: MediaKind, id: Int): String =
        if (kind == MediaKind.Series) tvKey(id) else movieKey(id)

    /** Extracts the numeric TMDB id from a `"movie:603"` / `"tv:1399"` style key, or null. */
    fun idFromKey(key: String?): Int? {
        val k = key?.trim().orEmpty()
        val idx = k.indexOf(':')
        if (idx <= 0) return null
        return k.substring(idx + 1).toIntOrNull()?.takeIf { it > 0 }
    }

    fun kindForMediaType(mediaType: String?): MediaKind? = when (mediaType?.trim()?.lowercase(Locale.ROOT)) {
        "movie" -> MediaKind.Movie
        "tv" -> MediaKind.Series
        else -> null
    }

    /** `"/abc.jpg"` -> `https://image.tmdb.org/t/p/w500/abc.jpg`. Absolute URLs pass through. */
    fun posterUrl(path: String?): String? = imageUrl(POSTER_BASE, path)

    /** `"/abc.jpg"` -> `https://image.tmdb.org/t/p/w1280/abc.jpg`. Absolute URLs pass through. */
    fun backdropUrl(path: String?): String? = imageUrl(BACKDROP_BASE, path)

    fun stillUrl(path: String?): String? = imageUrl(STILL_BASE, path)

    private fun imageUrl(base: String, path: String?): String? {
        val p = path?.trim().orEmpty()
        if (p.isEmpty() || p == "null") return null
        if (p.startsWith("http://") || p.startsWith("https://")) return p
        return base + if (p.startsWith("/")) p else "/$p"
    }

    /** First four digits of a TMDB date (`"2024-05-01"` -> `"2024"`), or "". */
    fun yearOf(date: String?): String {
        val d = date?.trim().orEmpty()
        if (d.length < 4) return ""
        val y = d.substring(0, 4)
        return if (y.all { it.isDigit() }) y else ""
    }

    // -----------------------------------------------------------------------
    // Titles
    // -----------------------------------------------------------------------

    /** Resolves genre names: the detail-style `genres` array first, then `genre_ids` via [genreMap]. */
    fun genreNames(raw: JSONObject, genreMap: Map<Int, String>): List<String> {
        val explicit = raw.optJSONArray("genres")
        if (explicit != null && explicit.length() > 0) {
            val names = ArrayList<String>(explicit.length())
            for (i in 0 until explicit.length()) {
                val o = explicit.optJSONObject(i) ?: continue
                val n = o.text("name")
                if (n.isNotEmpty() && !names.contains(n)) names.add(n)
            }
            if (names.isNotEmpty()) return names
        }
        val ids = raw.optJSONArray("genre_ids") ?: return emptyList()
        val out = ArrayList<String>(ids.length())
        for (i in 0 until ids.length()) {
            val gid = ids.optInt(i, -1)
            val n = genreMap[gid] ?: continue
            if (n.isNotEmpty() && !out.contains(n)) out.add(n)
        }
        return out
    }

    /**
     * Maps one TMDB result to a [MediaTitle].
     *
     * Returns null (item dropped) when:
     *  - the id is missing/non-positive,
     *  - the media type is not movie/tv and [defaultKind] is null (e.g. `media_type == "person"`),
     *  - the item is flagged `adult` or `softcore`,
     *  - the display name is blank.
     *
     * Keyword-based NSFW filtering is applied separately by [NsfwFilter].
     */
    fun parseTitle(
        raw: JSONObject,
        defaultKind: MediaKind? = null,
        genreMap: Map<Int, String> = emptyMap(),
    ): MediaTitle? {
        val id = raw.integer("id", 0)
        if (id <= 0) return null
        val mediaType = raw.text("media_type")
        val kind = kindForMediaType(mediaType) ?: defaultKind ?: return null
        if (kind == MediaKind.Anime) return null
        if (raw.flag("adult", false) || raw.flag("softcore", false)) return null

        val isSeries = kind == MediaKind.Series
        val name = if (isSeries) {
            raw.text("name").ifEmpty { raw.text("original_name") }
        } else {
            raw.text("title").ifEmpty { raw.text("original_title") }
        }
        if (name.isEmpty()) return null

        val date = if (isSeries) raw.text("first_air_date") else raw.text("release_date")

        return MediaTitle(
            key = keyFor(kind, id),
            kind = kind,
            title = name,
            overview = raw.text("overview"),
            posterUrl = posterUrl(raw.text("poster_path")),
            backdropUrl = backdropUrl(raw.text("backdrop_path")),
            year = yearOf(date),
            rating = raw.number("vote_average", 0.0),
            genres = genreNames(raw, genreMap),
            language = raw.text("original_language"),
            source = SOURCE,
            adult = false,
            directUrl = null,
        )
    }

    /** Maps a TMDB `results` array, dropping nulls (adult/softcore/invalid entries). */
    fun parseTitles(
        arr: JSONArray?,
        defaultKind: MediaKind? = null,
        genreMap: Map<Int, String> = emptyMap(),
    ): List<MediaTitle> {
        if (arr == null) return emptyList()
        val out = ArrayList<MediaTitle>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val parsed = parseTitle(o, defaultKind, genreMap) ?: continue
            out.add(parsed)
        }
        return out
    }

    fun parseTitlesFrom(raw: JSONObject, key: String, defaultKind: MediaKind? = null, genreMap: Map<Int, String> = emptyMap()): List<MediaTitle> =
        parseTitles(raw.optJSONArray(key), defaultKind, genreMap)

    // -----------------------------------------------------------------------
    // Genres
    // -----------------------------------------------------------------------

    fun parseGenres(arr: JSONArray?): List<GenreOption> {
        if (arr == null) return emptyList()
        val out = ArrayList<GenreOption>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.integer("id", -1)
            val name = o.text("name")
            if (name.isNotEmpty()) out.add(GenreOption(if (id > 0) id else null, name))
        }
        return out
    }

    // -----------------------------------------------------------------------
    // Browse page
    // -----------------------------------------------------------------------

    fun parsePage(
        raw: JSONObject,
        kind: MediaKind,
        genreMap: Map<Int, String>,
        requestedPage: Int,
        source: String = SOURCE,
    ): BrowsePage {
        val items = parseTitles(raw.optJSONArray("results"), kind, genreMap)
        val current = raw.integer("page", requestedPage).let { if (it > 0) it else requestedPage }
        val total = raw.integer("total_pages", current).coerceIn(1, 500)
        return BrowsePage(items = items, page = current, totalPages = total, source = source)
    }

    // -----------------------------------------------------------------------
    // Detail
    // -----------------------------------------------------------------------

    fun parseCast(credits: JSONObject?, limit: Int = 12): List<String> {
        val cast = credits?.optJSONArray("cast") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until cast.length()) {
            if (out.size >= limit) break
            val o = cast.optJSONObject(i) ?: continue
            val name = o.text("name")
            if (name.isNotEmpty() && !out.contains(name)) out.add(name)
        }
        return out
    }

    /** Recommendations (or `similar` as fallback), mapped with the parent's kind and capped at [limit]. */
    fun parseRelated(raw: JSONObject, kind: MediaKind, genreMap: Map<Int, String>, limit: Int = 12): List<MediaTitle> {
        val rec = parseTitles(raw.optJSONObject("recommendations")?.optJSONArray("results"), kind, genreMap)
        val combined = if (rec.isNotEmpty()) rec else parseTitles(raw.optJSONObject("similar")?.optJSONArray("results"), kind, genreMap)
        return combined.distinctBy { it.key }.take(limit)
    }

    fun runtimeOf(raw: JSONObject, kind: MediaKind): Int {
        if (kind == MediaKind.Series) {
            val arr = raw.optJSONArray("episode_run_time")
            if (arr != null && arr.length() > 0) {
                val first = arr.optInt(0, 0)
                if (first > 0) return first
            }
            val last = raw.optJSONObject("last_episode_to_air")
            val lastRuntime = last?.integer("runtime", 0) ?: 0
            if (lastRuntime > 0) return lastRuntime
            return 0
        }
        return raw.integer("runtime", 0).coerceAtLeast(0)
    }

    /**
     * Maps a TMDB detail response (with `append_to_response=credits,recommendations,external_ids`).
     * [seasons] is filled by the repository from the separate season endpoints.
     */
    fun parseDetail(
        raw: JSONObject,
        kind: MediaKind,
        fallback: MediaTitle,
        genreMap: Map<Int, String> = emptyMap(),
        related: List<MediaTitle> = emptyList(),
        seasons: List<MediaSeason> = emptyList(),
    ): MediaDetail {
        val mapped = parseTitle(raw, kind, genreMap) ?: fallback.copy(key = fallback.key, kind = kind)
        // Keep the richer detail genres (overrides any genre_ids resolution).
        val title = mapped.copy(
            key = fallback.key,
            kind = kind,
            adult = false,
            source = fallback.source.ifEmpty { SOURCE },
        )
        return MediaDetail(
            title = title,
            runtimeMin = runtimeOf(raw, kind),
            seasons = seasons,
            cast = parseCast(raw.optJSONObject("credits")),
            similar = related,
            status = raw.text("status"),
            tagline = raw.text("tagline"),
        )
    }

    /** Season numbers listed on a TV detail response (specials season 0 excluded, ordered). */
    fun seasonNumbers(raw: JSONObject): List<Int> {
        val arr = raw.optJSONArray("seasons") ?: return emptyList()
        val out = ArrayList<Int>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val n = o.integer("season_number", -1)
            val count = o.integer("episode_count", 0)
            if (n > 0 && count > 0 && !out.contains(n)) out.add(n)
        }
        out.sort()
        return out
    }

    /**
     * Maps `/tv/{id}/season/{n}` JSON to a [MediaSeason]. Episode numbers <= 0 are skipped,
     * episodes are sorted by number and never duplicated.
     */
    fun parseSeason(raw: JSONObject, fallbackSeason: Int): MediaSeason {
        val number = raw.integer("season_number", fallbackSeason).let { if (it > 0) it else fallbackSeason }
        val name = raw.text("name").ifEmpty { "Season $number" }
        val arr = raw.optJSONArray("episodes")
        val episodes = ArrayList<MediaEpisode>()
        if (arr != null) {
            val seen = HashSet<Int>()
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val ep = e.integer("episode_number", 0)
                if (ep <= 0 || !seen.add(ep)) continue
                val runtime = e.integer("runtime", 0)
                episodes.add(
                    MediaEpisode(
                        season = number,
                        episode = ep,
                        name = e.text("name").ifEmpty { "Episode $ep" },
                        overview = e.text("overview"),
                        stillUrl = stillUrl(e.text("still_path")),
                        airDate = e.text("air_date"),
                        runtimeMin = if (runtime > 0) runtime else 0,
                    )
                )
            }
        }
        episodes.sortBy { it.episode }
        return MediaSeason(season = number, name = name, episodes = episodes)
    }
}
