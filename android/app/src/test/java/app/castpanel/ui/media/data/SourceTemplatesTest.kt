package app.castpanel.ui.media.data

import app.castpanel.ui.media.MediaKind
import app.castpanel.ui.media.MediaTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceTemplatesTest {

    private fun title(key: String, kind: MediaKind, directUrl: String? = null) =
        MediaTitle(key = key, kind = kind, title = "Test", directUrl = directUrl)

    @Test
    fun directSourceIsMarkedDirect() {
        val sources = SourceTemplates.direct("https://example.com/video.m3u8")
        assertEquals(1, sources.size)
        val s = sources[0]
        assertTrue(s.isDirect)
        assertEquals("https://example.com/video.m3u8", s.directUrl)
        assertEquals(s.directUrl, s.url)
        assertEquals(SourceTemplates.SOURCE_DIRECT, s.id)
    }

    @Test
    fun movieSourcesStartWithVidriftAndAreAllEmbeds() {
        val sources = SourceTemplates.movie(603)
        assertTrue(sources.size >= 6)
        assertEquals("vidrift", sources.first().id)
        assertEquals("https://embed.vidrift.net/embed/movie/603", sources.first().embedUrl)
        assertTrue(sources.none { it.isDirect })
        assertEquals(sources.size, sources.map { it.id }.toSet().size)
        assertTrue(sources.all { it.embedUrl.startsWith("https://") && it.name.isNotBlank() })
    }

    @Test
    fun seriesSourcesUseSeasonAndEpisodeWithDefaults() {
        val explicit = SourceTemplates.series(1399, 2, 3)
        assertEquals("https://embed.vidrift.net/embed/tv/1399/2/3", explicit.first().embedUrl)
        assertTrue(explicit.all { it.embedUrl.contains("/tv/1399/2/3") })

        val defaults = SourceTemplates.series(1399, null, null)
        assertTrue(defaults.all { it.embedUrl.contains("/tv/1399/1/1") })

        val zeroes = SourceTemplates.series(1399, 0, -2)
        assertTrue(zeroes.all { it.embedUrl.contains("/tv/1399/1/1") })
    }

    @Test
    fun animeSourcesUseEpisodeWithDefault() {
        val explicit = SourceTemplates.anime(21, 5)
        assertEquals("https://embed.vidrift.net/embed/anilist/21/5", explicit.first().embedUrl)
        assertTrue(explicit.first().embedUrl.contains("/anilist/21/5"))
        assertTrue(explicit.all { it.embedUrl.contains("/5") })

        val defaults = SourceTemplates.anime(21, null)
        assertTrue(defaults.first().embedUrl.endsWith("/anilist/21/1"))
    }

    @Test
    fun forTitlePicksTemplateByKindAndDirectUrl() {
        val direct = title("demo:bbb", MediaKind.Movie, directUrl = "https://example.com/bbb.m3u8")
        val directSources = SourceTemplates.forTitle(direct, null, null)
        assertEquals(1, directSources.size)
        assertEquals("https://example.com/bbb.m3u8", directSources[0].directUrl)

        val movie = SourceTemplates.forTitle(title("movie:603", MediaKind.Movie), null, null)
        assertTrue(movie.isNotEmpty())
        assertTrue(movie.first().embedUrl.contains("/movie/603"))

        val series = SourceTemplates.forTitle(title("tv:1399", MediaKind.Series), 3, 4)
        assertTrue(series.isNotEmpty())
        assertTrue(series.first().embedUrl.contains("/tv/1399/3/4"))

        val anime = SourceTemplates.forTitle(title("anime:21", MediaKind.Anime), 1, 7)
        assertTrue(anime.isNotEmpty())
        assertTrue(anime.first().embedUrl.contains("/anilist/21/7"))

        // Unknown / malformed keys have no provider templates.
        assertTrue(SourceTemplates.forTitle(title("weird", MediaKind.Movie), null, null).isEmpty())
    }

    @Test
    fun idFromKeyValidatesPrefixAndValue() {
        assertEquals(603, SourceTemplates.idFromKey("movie:603"))
        assertEquals(1399, SourceTemplates.idFromKey("tv:1399", MediaKind.Series))
        assertNull(SourceTemplates.idFromKey("tv:1399", MediaKind.Movie))
        assertNull(SourceTemplates.idFromKey("movie:1399", MediaKind.Series))
        assertNull(SourceTemplates.idFromKey("anime:0", MediaKind.Anime))
        assertNull(SourceTemplates.idFromKey("anime:-3", MediaKind.Anime))
        assertNull(SourceTemplates.idFromKey("nocolon", MediaKind.Movie))
        assertNull(SourceTemplates.idFromKey(":603", MediaKind.Movie))
        assertNull(SourceTemplates.idFromKey(null, MediaKind.Movie))
        assertFalse(SourceTemplates.idFromKey("movie:603", MediaKind.Movie) == null)
    }
}
