package app.castpanel.ui.media.data

import app.castpanel.ui.media.GenreOption
import app.castpanel.ui.media.MediaDetail
import app.castpanel.ui.media.MediaEpisode
import app.castpanel.ui.media.MediaFilters
import app.castpanel.ui.media.MediaKind
import app.castpanel.ui.media.MediaSeason
import app.castpanel.ui.media.MediaTitle
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.round

/**
 * Pure-JVM AniList mapping + GraphQL query building. No Android or OkHttp
 * imports so it can be unit tested directly.
 *
 * AniList genres have no numeric id, so Anime [GenreOption]s use synthetic,
 * stable ids (1..13) that [animeGenreName] maps back to the AniList genre name.
 */
object AniListMapper {

    const val SOURCE = "AniList"

    val ANIME_GENRES: List<String> = listOf(
        "Action", "Adventure", "Comedy", "Drama", "Fantasy", "Horror", "Mystery",
        "Romance", "Sci-Fi", "Slice of Life", "Sports", "Supernatural", "Thriller"
    )

    /** AniList genre options with synthetic ids (1-based index into [ANIME_GENRES]). */
    fun animeGenreOptions(): List<GenreOption> =
        ANIME_GENRES.mapIndexed { index, name -> GenreOption(index + 1, name) }

    /** Maps a synthetic genre id back to the AniList genre name, or null when unknown. */
    fun animeGenreName(genreId: Int?): String? {
        if (genreId == null) return null
        return ANIME_GENRES.getOrNull(genreId - 1)
    }

    fun animeKey(id: Int): String = "anime:$id"

    private const val MEDIA_FIELDS =
        "id title { romaji english } description(asHtml: false) coverImage { extraLarge large } " +
            "bannerImage seasonYear startDate { year } averageScore isAdult episodes format status duration genres"

    private const val DETAIL_FIELDS = "$MEDIA_FIELDS streamingEpisodes { title thumbnail url } " +
        "studios { nodes { name } } characters(sort: [ROLE, RELEVANCE], perPage: 10) { nodes { name { full } } } " +
        "recommendations(perPage: 12) { nodes { mediaRecommendation { $MEDIA_FIELDS } } }"

    private val HTML_TAG = Regex("<[^>]*>")
    private val EPISODE_PREFIX = Regex("^\\s*(?:episode\\s*)?\\d+\\s*[-\\u2013\\u2014:.)]\\s*", RegexOption.IGNORE_CASE)

    // -----------------------------------------------------------------------
    // Text helpers
    // -----------------------------------------------------------------------

    /** Removes HTML tags and decodes the few entities AniList descriptions use. */
    fun stripHtml(input: String?): String {
        val raw = input?.trim().orEmpty()
        if (raw.isEmpty() || raw == "null") return ""
        var s = HTML_TAG.replace(raw, " ")
        s = s.replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&mdash;", "\u2014")
            .replace("&ndash;", "\u2013")
        return s.replace(Regex("\\s+"), " ").trim()
    }

    /** `"Episode 3 - Title"` -> `"Title"`. Anything that does not match the prefix is kept as is. */
    fun cleanEpisodeTitle(raw: String?, episode: Int): String {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return ""
        val stripped = EPISODE_PREFIX.replace(t, "").trim()
        return stripped.ifEmpty { "Episode $episode" }
    }

    private fun displayTitle(title: JSONObject?): String {
        if (title == null) return ""
        return title.text("english").ifEmpty { title.text("romaji") }.ifEmpty { title.text("native") }
    }

    private fun posterOf(cover: JSONObject?): String? {
        if (cover == null) return null
        val url = cover.text("extraLarge").ifEmpty { cover.text("large") }
        return url.takeIf { it.startsWith("http") }
    }

    private fun yearOf(media: JSONObject): String {
        val seasonYear = media.integer("seasonYear", 0)
        if (seasonYear > 0) return seasonYear.toString()
        val y = media.optJSONObject("startDate")?.integer("year", 0) ?: 0
        return if (y > 0) y.toString() else ""
    }

    private fun stringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    // -----------------------------------------------------------------------
    // Media mapping
    // -----------------------------------------------------------------------

    /**
     * Maps one AniList media object. Returns null when the id is missing, the
     * entry is flagged `isAdult`, or it has no usable title.
     */
    fun parseMedia(raw: JSONObject?): MediaTitle? {
        if (raw == null) return null
        val id = raw.integer("id", 0)
        if (id <= 0) return null
        if (raw.flag("isAdult", false)) return null
        val name = displayTitle(raw.optJSONObject("title"))
        if (name.isEmpty()) return null
        val score = raw.number("averageScore", 0.0)
        val rating = if (score > 0.0) round(score) / 10.0 else 0.0
        return MediaTitle(
            key = animeKey(id),
            kind = MediaKind.Anime,
            title = name,
            overview = stripHtml(raw.text("description")),
            posterUrl = posterOf(raw.optJSONObject("coverImage")),
            backdropUrl = raw.text("bannerImage").takeIf { it.startsWith("http") },
            year = yearOf(raw),
            rating = rating,
            genres = stringList(raw.optJSONArray("genres")),
            language = "ja",
            source = SOURCE,
            adult = false,
            directUrl = null,
        )
    }

    fun parseMediaList(arr: JSONArray?): List<MediaTitle> {
        if (arr == null) return emptyList()
        val out = ArrayList<MediaTitle>(arr.length())
        for (i in 0 until arr.length()) {
            val m = parseMedia(arr.optJSONObject(i)) ?: continue
            out.add(m)
        }
        return out
    }

    /** Extracts `data.Page.media` from a GraphQL response. */
    fun pageMedia(root: JSONObject?): JSONArray? = root?.optJSONObject("data")?.optJSONObject("Page")?.optJSONArray("media")

    /** Maps a GraphQL Page response to `(items, currentPage, lastPage)`. */
    fun parsePage(root: JSONObject?, requestedPage: Int): Triple<List<MediaTitle>, Int, Int> {
        val page = root?.optJSONObject("data")?.optJSONObject("Page")
        val items = parseMediaList(page?.optJSONArray("media"))
        val info = page?.optJSONObject("pageInfo")
        val current = info?.integer("currentPage", requestedPage)?.takeIf { it > 0 } ?: requestedPage
        val last = info?.integer("lastPage", current)?.coerceAtLeast(1) ?: current
        return Triple(items, current, last)
    }

    /**
     * Synthesises season 1 episodes from the `episodes` count (capped at [cap])
     * and enriches titles/stills from `streamingEpisodes` when present.
     */
    fun synthesizeSeasons(raw: JSONObject, cap: Int = 200): List<MediaSeason> {
        val total = raw.integer("episodes", 0)
        val stream = raw.optJSONArray("streamingEpisodes")
        val streamCount = stream?.length() ?: 0
        val count = maxOf(total, streamCount).coerceIn(0, cap)
        if (count <= 0) return emptyList()
        val episodes = ArrayList<MediaEpisode>(count)
        for (n in 1..count) {
            val s = if (stream != null && n - 1 < streamCount) stream.optJSONObject(n - 1) else null
            val name = cleanEpisodeTitle(s?.text("title"), n).ifEmpty { "Episode $n" }
            val thumb = s?.text("thumbnail").orEmpty().takeIf { it.startsWith("http") }
            episodes.add(
                MediaEpisode(
                    season = 1,
                    episode = n,
                    name = name,
                    overview = "",
                    stillUrl = thumb,
                    airDate = "",
                    runtimeMin = 0,
                )
            )
        }
        return listOf(MediaSeason(season = 1, name = "Season 1", episodes = episodes))
    }

    fun parseStudios(raw: JSONObject?): List<String> {
        val nodes = raw?.optJSONObject("studios")?.optJSONArray("nodes") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until nodes.length()) {
            val n = nodes.optJSONObject(i)?.text("name").orEmpty()
            if (n.isNotEmpty() && !out.contains(n)) out.add(n)
        }
        return out
    }

    fun parseCharacters(raw: JSONObject?): List<String> {
        val nodes = raw?.optJSONObject("characters")?.optJSONArray("nodes") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until nodes.length()) {
            val n = nodes.optJSONObject(i)?.optJSONObject("name")?.text("full").orEmpty()
            if (n.isNotEmpty() && !out.contains(n)) out.add(n)
        }
        return out
    }

    fun parseRelated(raw: JSONObject?): List<MediaTitle> {
        val nodes = raw?.optJSONObject("recommendations")?.optJSONArray("nodes") ?: return emptyList()
        val out = ArrayList<MediaTitle>()
        val seen = HashSet<String>()
        for (i in 0 until nodes.length()) {
            val rec = nodes.optJSONObject(i)?.optJSONObject("mediaRecommendation") ?: continue
            val m = parseMedia(rec) ?: continue
            if (seen.add(m.key)) out.add(m)
        }
        return out.take(12)
    }

    /**
     * Maps `data.Media` of the detail query. [seasons] is synthesised from the
     * episode count; [related] comes from recommendations.
     */
    fun parseDetail(media: JSONObject, fallback: MediaTitle): MediaDetail {
        val mapped = parseMedia(media)
        val title = (mapped ?: fallback).copy(
            key = fallback.key,
            kind = MediaKind.Anime,
            source = SOURCE,
            adult = false,
        )
        val cast = (parseCharacters(media) + parseStudios(media)).distinct().take(12)
        return MediaDetail(
            title = title,
            runtimeMin = media.integer("duration", 0).coerceAtLeast(0),
            seasons = synthesizeSeasons(media),
            cast = cast,
            similar = parseRelated(media),
            status = media.text("status"),
            tagline = media.text("format"),
        )
    }

    // -----------------------------------------------------------------------
    // Query builders
    // -----------------------------------------------------------------------

    data class AniListRequest(val query: String, val variables: JSONObject)

    private fun request(query: String, variables: JSONObject): AniListRequest = AniListRequest(query, variables)

    private fun mediaQuery(filterArgs: String, fields: String = MEDIA_FIELDS, vars: String = ""): String {
        val varDecl = if (vars.isEmpty()) "" else ", $vars"
        val args = "type: ANIME, isAdult: false" + if (filterArgs.isEmpty()) "" else ", $filterArgs"
        return "query (\$page: Int, \$perPage: Int$varDecl) { Page(page: \$page, perPage: \$perPage) { " +
            "pageInfo { total currentPage lastPage hasNextPage } media($args) { $fields } } }"
    }

    fun trendingRequest(page: Int = 1, perPage: Int = 20): AniListRequest = request(
        mediaQuery("sort: TRENDING_DESC"),
        JSONObject().put("page", page).put("perPage", perPage)
    )

    fun popularRequest(season: String?, seasonYear: Int?, page: Int = 1, perPage: Int = 20): AniListRequest {
        val query = if (season != null && seasonYear != null) {
            mediaQuery(
                "sort: POPULARITY_DESC, season: \$season, seasonYear: \$seasonYear",
                vars = "\$season: MediaSeason, \$seasonYear: Int"
            )
        } else {
            mediaQuery("sort: POPULARITY_DESC")
        }
        val variables = JSONObject().put("page", page).put("perPage", perPage)
        if (season != null && seasonYear != null) variables.put("season", season).put("seasonYear", seasonYear)
        return request(query, variables)
    }

    fun searchRequest(query: String, page: Int = 1, perPage: Int = 12): AniListRequest = request(
        mediaQuery("sort: SEARCH_MATCH, search: \$search", vars = "\$search: String"),
        JSONObject().put("search", query).put("page", page).put("perPage", perPage)
    )

    fun detailRequest(id: Int): AniListRequest = request(
        "query (\$id: Int) { Media(id: \$id, type: ANIME) { $DETAIL_FIELDS } }",
        JSONObject().put("id", id)
    )

    /**
     * Builds a filtered browse query. Only provided filters are added to the
     * GraphQL arguments, so absent filters never send `null` variables.
     */
    fun browseRequest(filters: MediaFilters, page: Int = 1, perPage: Int = 20): AniListRequest {
        val args = ArrayList<String>()
        val varDecl = ArrayList<String>()
        val variables = JSONObject().put("page", page).put("perPage", perPage)

        args.add("sort: POPULARITY_DESC")
        val genre = animeGenreName(filters.genreId)
        if (genre != null) {
            args.add("genre_in: \$genre")
            varDecl.add("\$genre: [String]")
            variables.put("genre", JSONArray().put(genre))
        }
        if (filters.yearFrom != null) {
            args.add("seasonYear_greater: \$yearFrom")
            varDecl.add("\$yearFrom: Int")
            variables.put("yearFrom", filters.yearFrom - 1)
        }
        if (filters.yearTo != null) {
            args.add("seasonYear_lesser: \$yearTo")
            varDecl.add("\$yearTo: Int")
            variables.put("yearTo", filters.yearTo + 1)
        }
        val minRating = filters.minRating
        if (minRating != null && minRating > 0.0) {
            args.add("averageScore_greater: \$minScore")
            varDecl.add("\$minScore: Int")
            variables.put("minScore", (minRating * 10.0).toInt() - 1)
        }
        val query = mediaQuery(args.joinToString(", "), vars = varDecl.joinToString(", "))
        return request(query, variables)
    }

    /**
     * AniList is Japanese animation only, so a language filter for anything
     * other than "ja" can never match. The repository returns an empty page
     * without calling the network in that case.
     */
    fun isImpossibleBrowse(filters: MediaFilters): Boolean {
        val lang = filters.language?.trim()?.lowercase()
        return !lang.isNullOrEmpty() && lang != "ja"
    }

    /** Current anime season for a month (1..12): WINTER/SPRING/SUMMER/FALL. */
    fun seasonForMonth(month: Int): String = when (month) {
        12, 1, 2 -> "WINTER"
        3, 4, 5 -> "SPRING"
        6, 7, 8 -> "SUMMER"
        else -> "FALL"
    }
}
