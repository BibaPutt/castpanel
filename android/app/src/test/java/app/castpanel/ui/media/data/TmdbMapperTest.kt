package app.castpanel.ui.media.data

import app.castpanel.ui.media.MediaKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TmdbMapperTest {

    private fun movieJson(
        id: Int = 603,
        title: String = "The Matrix",
        adult: Boolean = false,
    ) = JSONObject()
        .put("id", id)
        .put("media_type", "movie")
        .put("title", title)
        .put("overview", "A hacker learns the truth.")
        .put("release_date", "1999-03-30")
        .put("poster_path", "/poster.jpg")
        .put("backdrop_path", "/backdrop.jpg")
        .put("vote_average", 8.2)
        .put("original_language", "en")
        .put("genre_ids", JSONArray(listOf(28, 878)))
        .put("adult", adult)

    private val genreMap = mapOf(28 to "Action", 878 to "Science Fiction")

    @Test
    fun parseMovieMapsAllFields() {
        val t = TmdbMapper.parseTitle(movieJson(), genreMap = genreMap)
        assertNotNull(t)
        t!!
        assertEquals("movie:603", t.key)
        assertEquals(MediaKind.Movie, t.kind)
        assertEquals("The Matrix", t.title)
        assertEquals("1999", t.year)
        assertEquals(8.2, t.rating, 0.0001)
        assertEquals("en", t.language)
        assertEquals(listOf("Action", "Science Fiction"), t.genres)
        assertEquals("https://image.tmdb.org/t/p/w500/poster.jpg", t.posterUrl)
        assertEquals("https://image.tmdb.org/t/p/w1280/backdrop.jpg", t.backdropUrl)
        assertEquals("TMDB", t.source)
        assertFalse(t.adult)
        assertNull(t.directUrl)
    }

    @Test
    fun parseSeriesUsesNameAndFirstAirDate() {
        val raw = JSONObject()
            .put("id", 1399)
            .put("media_type", "tv")
            .put("name", "Game of Thrones")
            .put("first_air_date", "2011-04-17")
            .put("vote_average", 8.4)
        val t = TmdbMapper.parseTitle(raw)
        assertNotNull(t)
        assertEquals("tv:1399", t!!.key)
        assertEquals(MediaKind.Series, t.kind)
        assertEquals("Game of Thrones", t.title)
        assertEquals("2011", t.year)
    }

    @Test
    fun defaultKindIsUsedWhenMediaTypeMissing() {
        val raw = movieJson().apply { remove("media_type") }
        val t = TmdbMapper.parseTitle(raw, defaultKind = MediaKind.Movie)
        assertEquals("movie:603", t?.key)
        assertNull(TmdbMapper.parseTitle(raw, defaultKind = null))
        assertNull(TmdbMapper.parseTitle(movieJson().apply { put("media_type", "person") }))
    }

    @Test
    fun adultAndSoftcoreEntriesAreDropped() {
        assertNull(TmdbMapper.parseTitle(movieJson(adult = true)))
        val softcore = movieJson().put("softcore", true)
        assertNull(TmdbMapper.parseTitle(softcore))
    }

    @Test
    fun invalidEntriesAreDropped() {
        assertNull(TmdbMapper.parseTitle(movieJson(id = 0)))
        assertNull(TmdbMapper.parseTitle(movieJson(id = -5)))
        assertNull(TmdbMapper.parseTitle(movieJson(title = "   ")))
        assertNull(TmdbMapper.parseTitle(JSONObject()))
    }

    @Test
    fun parseTitlesDropsBadEntriesAndKeepsOrder() {
        val arr = JSONArray()
            .put(movieJson(id = 1, title = "One"))
            .put(movieJson(id = 2, title = "Bad", adult = true))
            .put(movieJson(id = 3, title = "Three"))
            .put("not an object")
        val items = TmdbMapper.parseTitles(arr, MediaKind.Movie)
        assertEquals(listOf("movie:1", "movie:3"), items.map { it.key })
    }

    @Test
    fun parsePageReadsPageAndCapsTotalPages() {
        val raw = JSONObject()
            .put("page", 2)
            .put("total_pages", 9999)
            .put("results", JSONArray().put(movieJson()))
        val page = TmdbMapper.parsePage(raw, MediaKind.Movie, genreMap, requestedPage = 1)
        assertEquals(2, page.page)
        assertEquals(500, page.totalPages)
        assertEquals(1, page.items.size)
        assertEquals("TMDB", page.source)

        val fallback = TmdbMapper.parsePage(JSONObject(), MediaKind.Movie, genreMap, requestedPage = 4)
        assertEquals(4, fallback.page)
        assertEquals(4, fallback.totalPages)
        assertTrue(fallback.items.isEmpty())
    }

    @Test
    fun parseSeasonSortsDedupesAndSkipsInvalidEpisodes() {
        val eps = JSONArray()
            .put(JSONObject().put("episode_number", 2).put("name", "Second").put("still_path", "/s2.jpg").put("runtime", 52))
            .put(JSONObject().put("episode_number", 1).put("name", "First"))
            .put(JSONObject().put("episode_number", 2).put("name", "Second Duplicate"))
            .put(JSONObject().put("episode_number", 0).put("name", "Bad"))
        val raw = JSONObject()
            .put("season_number", 1)
            .put("name", "Season 1")
            .put("episodes", eps)
        val season = TmdbMapper.parseSeason(raw, fallbackSeason = 7)
        assertEquals(1, season.season)
        assertEquals(listOf(1, 2), season.episodes.map { it.episode })
        assertEquals("First", season.episodes[0].name)
        assertEquals("Second", season.episodes[1].name)
        assertEquals(52, season.episodes[1].runtimeMin)
        assertEquals("https://image.tmdb.org/t/p/w500/s2.jpg", season.episodes[1].stillUrl)
    }

    @Test
    fun parseSeasonUsesFallbacksWhenFieldsMissing() {
        val season = TmdbMapper.parseSeason(JSONObject(), fallbackSeason = 3)
        assertEquals(3, season.season)
        assertEquals("Season 3", season.name)
        assertTrue(season.episodes.isEmpty())
    }

    @Test
    fun seasonNumbersExcludeSpecialsAndEmptySeasons() {
        val seasons = JSONArray()
            .put(JSONObject().put("season_number", 0).put("episode_count", 10))
            .put(JSONObject().put("season_number", 2).put("episode_count", 10))
            .put(JSONObject().put("season_number", 1).put("episode_count", 8))
            .put(JSONObject().put("season_number", 3).put("episode_count", 0))
        val raw = JSONObject().put("seasons", seasons)
        assertEquals(listOf(1, 2), TmdbMapper.seasonNumbers(raw))
        assertTrue(TmdbMapper.seasonNumbers(JSONObject()).isEmpty())
    }

    @Test
    fun parseDetailKeepsFallbackIdentityAndReadsExtras() {
        val raw = movieJson().apply {
            put("runtime", 136)
            put("tagline", "Welcome to the Real World.")
            put("status", "Released")
            put(
                "credits",
                JSONObject().put(
                    "cast",
                    JSONArray()
                        .put(JSONObject().put("name", "Keanu Reeves"))
                        .put(JSONObject().put("name", "Carrie-Anne Moss"))
                        .put(JSONObject().put("name", "Keanu Reeves")),
                ),
            )
        }
        val fallback = TmdbMapper.parseTitle(raw)!!
        val detail = TmdbMapper.parseDetail(raw, MediaKind.Movie, fallback, genreMap)
        assertEquals("movie:603", detail.title.key)
        assertEquals(136, detail.runtimeMin)
        assertEquals("Welcome to the Real World.", detail.tagline)
        assertEquals("Released", detail.status)
        assertEquals(listOf("Keanu Reeves", "Carrie-Anne Moss"), detail.cast)
        assertTrue(detail.seasons.isEmpty())
    }

    @Test
    fun keyAndImageHelpers() {
        assertEquals(603, TmdbMapper.idFromKey("movie:603"))
        assertEquals(1399, TmdbMapper.idFromKey("tv:1399"))
        assertNull(TmdbMapper.idFromKey("movie:abc"))
        assertNull(TmdbMapper.idFromKey("nocolon"))
        assertEquals(MediaKind.Series, TmdbMapper.kindForMediaType("TV"))
        assertNull(TmdbMapper.kindForMediaType("person"))
        assertEquals("2024", TmdbMapper.yearOf("2024-05-01"))
        assertEquals("", TmdbMapper.yearOf(null))
        assertEquals("https://image.tmdb.org/t/p/w500/abc.jpg", TmdbMapper.posterUrl("/abc.jpg"))
        assertEquals("https://image.tmdb.org/t/p/w500/abc.jpg", TmdbMapper.posterUrl("abc.jpg"))
        assertNull(TmdbMapper.posterUrl(null))
        assertEquals("https://cdn.example/x.jpg", TmdbMapper.posterUrl("https://cdn.example/x.jpg"))
    }
}
