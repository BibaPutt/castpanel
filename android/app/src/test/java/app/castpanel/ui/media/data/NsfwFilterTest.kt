package app.castpanel.ui.media.data

import app.castpanel.ui.media.MediaKind
import app.castpanel.ui.media.MediaTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NsfwFilterTest {

    private fun title(
        name: String,
        overview: String = "",
        adult: Boolean = false,
        genres: List<String> = emptyList(),
        key: String = "movie:1",
    ) = MediaTitle(
        key = key,
        kind = MediaKind.Movie,
        title = name,
        overview = overview,
        adult = adult,
        genres = genres,
    )

    @Test
    fun cleanTitlesPass() {
        assertFalse(NsfwFilter.isNsfwTitle(title("The Shawshank Redemption", "Two imprisoned men bond over years.")))
        assertFalse(NsfwFilter.isNsfwTitle(title("Interstellar", "A team travels through a wormhole.", genres = listOf("Science Fiction"))))
        assertFalse(NsfwFilter.containsBlockedKeyword(""))
        assertFalse(NsfwFilter.containsBlockedKeyword("The Adventures of Milo and Otis"))
    }

    @Test
    fun adultFlagAlwaysBlocks() {
        assertTrue(NsfwFilter.isNsfw("A Perfectly Normal Title", "", adult = true))
        assertTrue(NsfwFilter.isNsfwTitle(title("Family Movie", adult = true)))
    }

    @Test
    fun substringKeywordsBlock() {
        assertTrue(NsfwFilter.containsBlockedKeyword("Hot Porn Star"))
        assertTrue(NsfwFilter.containsBlockedKeyword("Hentai Club"))
        assertTrue(NsfwFilter.containsBlockedKeyword("OnlyFans Diary"))
        assertTrue(NsfwFilter.containsBlockedKeyword("Late Night Erotica"))
        assertTrue(NsfwFilter.isNsfwTitle(title("Normal Name", "An explicit sextape leaked.")))
    }

    @Test
    fun wordKeywordsNeedWordBoundaries() {
        // Whole word hits.
        assertTrue(NsfwFilter.containsBlockedKeyword("Sex and the City"))
        assertTrue(NsfwFilter.containsBlockedKeyword("Naked Lunch"))
        assertTrue(NsfwFilter.isNsfw("Normal Title", "A story about lust and revenge.", adult = false))
        // Inside other words -> no hit.
        assertFalse(NsfwFilter.containsBlockedKeyword("Essex Boys"))
        assertFalse(NsfwFilter.containsBlockedKeyword("Sussex Drive"))
        assertFalse(NsfwFilter.containsBlockedKeyword("Middlesex"))
        assertFalse(NsfwFilter.containsBlockedKeyword("A Sextant for Navigation"))
    }

    @Test
    fun rawEighteenPlusIsBlocked() {
        assertTrue(NsfwFilter.containsBlockedKeyword("18+ Party"))
        assertTrue(NsfwFilter.containsBlockedKeyword("Only 18+ allowed"))
    }

    @Test
    fun genresAreScreened() {
        assertTrue(NsfwFilter.isNsfwTitle(title("Party Night", genres = listOf("Comedy", "Erotic"))))
        assertTrue(NsfwFilter.isNsfw("Normal", "", adult = false, extraKeywords = listOf("BDSM")))
        assertFalse(NsfwFilter.isNsfw("Normal", "", adult = false, extraKeywords = listOf("Action", "Thriller")))
    }

    @Test
    fun normalizeCollapsesPunctuation() {
        assertEquals("a b c", NsfwFilter.normalize("  A.B--C! "))
        assertEquals("", NsfwFilter.normalize("---"))
    }

    @Test
    fun filterTitlesDropsNsfwAndKeepsOrder() {
        val items = listOf(
            title("First", key = "movie:1"),
            title("Adult One", adult = true, key = "movie:2"),
            title("Porn Star", key = "movie:3"),
            title("Second", key = "movie:4"),
        )
        val kept = NsfwFilter.filterTitles(items)
        assertEquals(listOf("movie:1", "movie:4"), kept.map { it.key })
    }
}
