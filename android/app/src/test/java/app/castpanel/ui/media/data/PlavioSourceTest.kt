package app.castpanel.ui.media.data

import app.castpanel.ui.media.MediaKind
import app.castpanel.ui.media.MediaTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlavioSourceTest {

    private val movie = MediaTitle(key = "movie:550", kind = MediaKind.Movie, title = "Fight Club")
    private val show = MediaTitle(key = "tv:1399", kind = MediaKind.Series, title = "Game of Thrones")
    private val anime = MediaTitle(key = "anime:21", kind = MediaKind.Anime, title = "One Piece")

    @Test
    fun endpointBuildsTmdbMovieAndSeriesUrls() {
        assertEquals(
            "https://hd.plavio.site/stream/movie/tmdb:550.json",
            PlavioSource.endpoint("movie", "550", null, null),
        )
        assertEquals(
            "https://hd.plavio.site/stream/series/tmdb:1399:2:3.json",
            PlavioSource.endpoint("tv", "1399", 2, 3),
        )
        // Series with no season/episode defaults to S1 E1.
        assertEquals(
            "https://hd.plavio.site/stream/series/tmdb:1399:1:1.json",
            PlavioSource.endpoint("series", "1399", null, null),
        )
        // Already-qualified ids are kept as-is.
        assertEquals(
            "https://hd.plavio.site/stream/movie/tt0137523.json",
            PlavioSource.endpoint("movie", "tt0137523", null, null),
        )
        assertEquals(
            "https://hd.plavio.site/stream/movie/tmdb:550.json",
            PlavioSource.endpoint("movie", "tmdb:550", null, null),
        )
        assertNull(PlavioSource.endpoint("anime", "21", null, 1))
        assertNull(PlavioSource.endpoint("movie", "", null, null))
    }

    @Test
    fun endpointsForTitleHandlesMovieSeriesAnimeAndDemo() {
        assertEquals(
            listOf("https://hd.plavio.site/stream/movie/tmdb:550.json"),
            PlavioSource.endpoints(movie, null, null),
        )
        assertEquals(
            listOf("https://hd.plavio.site/stream/series/tmdb:1399:1:2.json"),
            PlavioSource.endpoints(show, 1, 2),
        )
        assertTrue(PlavioSource.endpoints(anime, null, 1).isEmpty())
        assertTrue(PlavioSource.endpoints(MediaTitle("demo:big-buck", MediaKind.Movie, "x"), null, null).isEmpty())
    }

    @Test
    fun classifyKeepsPlayableStreamsAndSkipsArchivesAndPages() {
        assertEquals("HLS", PlavioSource.classify("https://img1.hscow.com/hls/78164859/720/index_287.m3u8?Expires=1&KeyName=x"))
        assertEquals("DASH", PlavioSource.classify("https://proxy.yenime.net/manifest.mpd?url=https%3A%2F%2Fsbcdnw.hakunaymatata.com%2Fdash%2F"))
        assertEquals("FILE", PlavioSource.classify("https://pixeldrain.dev/api/file/t4J6VfMd?download"))
        assertEquals("FILE", PlavioSource.classify("https://cdn.example.com/movie/1080p.mkv?token=abc"))
        assertEquals("FILE", PlavioSource.classify("https://627377.r2.cloudflarestorage.com/hub/4e591385f4dc1b61d79d"))

        assertNull(PlavioSource.classify("https://cdn.example.com/movie.zip"))
        assertNull(PlavioSource.classify("https://cdn.example.com/movie.RAR?x=1"))
        assertNull(PlavioSource.classify("https://cdn.example.com/file?response-content-disposition=attachment"))
        assertNull(PlavioSource.classify("https://cdn.example.com/file?filename=movie.mkv"))
        assertNull(PlavioSource.classify("https://player.example.com/embed/abc123"))
        assertNull(PlavioSource.classify(""))
    }

    @Test
    fun qualityParsingAndRanking() {
        assertEquals("1080p", PlavioSource.qualityOf("Fight Club 1999 KmMovies 1080p"))
        assertEquals("720p", PlavioSource.qualityOf("720p · Hindi, English · 1.2 GB"))
        assertEquals("4K", PlavioSource.qualityOf("Movie 4K HDR"))
        assertEquals("", PlavioSource.qualityOf("Movie HDRip"))
        assertTrue(PlavioSource.qualityRank("4K") > PlavioSource.qualityRank("1080p"))
        assertTrue(PlavioSource.qualityRank("1080p") > PlavioSource.qualityRank("720p"))
        assertTrue(PlavioSource.qualityRank("720p") > PlavioSource.qualityRank("480p"))
        assertTrue(PlavioSource.qualityRank("480p") > PlavioSource.qualityRank(""))
    }

    @Test
    fun providerIsTokenBeforeQuality() {
        assertEquals("VegaMovies", PlavioSource.providerOf("Fight Club 1999 VegaMovies 1080p", "1080p"))
        assertEquals("MultiMovies", PlavioSource.providerOf("Fight Club 1999 MultiMovies 720p", "720p"))
        assertEquals("Punkflix", PlavioSource.providerOf("Punkflix", ""))
        assertEquals("MoviesHunt", PlavioSource.providerOf("Game of Thrones 2011 MoviesHunt 480p", "480p"))
    }

    @Test
    fun languagesAndSizeAreExtracted() {
        val langs = PlavioSource.languagesOf("1080p · Hindi, English · 15.1 GB")
        assertEquals(listOf("Hindi", "English"), langs)
        assertEquals(listOf("English"), PlavioSource.languagesOf("720p · English"))
        assertTrue(PlavioSource.languagesOf("1080p · 2 GB").isEmpty())
    }

    @Test
    fun parseOrdersByQualityThenKindAndCarriesHeaders() {
        val json = """
        {
          "streams": [
            {
              "name": "Fight Club 1999 KmMovies 1080p",
              "title": "1080p · Hindi, English · 15.1 GB",
              "url": "https://pixeldrain.dev/api/file/t4J6VfMd?download",
              "behaviorHints": {"proxyHeaders": {"request": {"User-Agent": "UA-X", "Referer": "https://ref.example/"}}}
            },
            {
              "name": "Fight Club 1999 MultiMovies 720p",
              "title": "720p · English",
              "url": "https://img1.hscow.com/hls/1/720/index.m3u8?Expires=1",
              "behaviorHints": {"proxyHeaders": {"request": {"User-Agent": "UA-H", "Origin": "https://o.example"}}}
            },
            {
              "name": "Fight Club 1999 Pack 1080p",
              "title": "1080p · 5 GB",
              "url": "https://cdn.example.com/pack.zip"
            },
            {
              "name": "Fight Club 1999 Cinezo 1080p",
              "title": "1080p",
              "url": "https://proxy.yenime.net/manifest.mpd?url=x"
            },
            {
              "name": "Dup 1080p",
              "title": "1080p",
              "url": "https://pixeldrain.dev/api/file/t4J6VfMd?download"
            }
          ]
        }
        """.trimIndent()

        val list = PlavioSource.parse(json)
        assertEquals(3, list.size)

        // 1080p first; within 1080p DASH beats the direct file; archive skipped; duplicate removed.
        assertEquals("Cinezo · 1080p", list[0].name)
        assertEquals("DASH", list[0].subtitle.split(" · ").first())
        assertTrue(list[0].isDirect)
        assertEquals("KmMovies · 1080p", list[1].name)
        assertEquals(mapOf("User-Agent" to "UA-X", "Referer" to "https://ref.example/"), list[1].headers)
        assertTrue(list[1].subtitle.contains("Hindi, English"))
        assertTrue(list[1].subtitle.contains("15.1 GB"))
        // 720p HLS last.
        assertEquals("MultiMovies · 720p", list[2].name)
        assertEquals("https://img1.hscow.com/hls/1/720/index.m3u8?Expires=1", list[2].directUrl)
        assertEquals(listOf("HLS", "English"), list[2].subtitle.split(" · ").dropLast(0).take(2))
        assertEquals(mapOf("User-Agent" to "UA-H", "Origin" to "https://o.example"), list[2].headers)
    }

    @Test
    fun parseToleratesBadJsonAndEmptyStreams() {
        assertTrue(PlavioSource.parse(null).isEmpty())
        assertTrue(PlavioSource.parse("").isEmpty())
        assertTrue(PlavioSource.parse("not json").isEmpty())
        assertTrue(PlavioSource.parse("{}").isEmpty())
        assertTrue(PlavioSource.parse("{\"streams\":[]}").isEmpty())
        assertTrue(PlavioSource.parse("{\"streams\":[{\"url\":\"https://x.example/a.zip\"}]}").isEmpty())
    }
}
