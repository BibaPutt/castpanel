package app.castpanel.ui.media.data

import app.castpanel.ui.media.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeedParserTest {

    private val sampleJson = """
        {
          "shelves": [
            {
              "id": "free",
              "title": "Free to watch",
              "items": [
                {
                  "key": "demo:bbb-hls",
                  "kind": "movie",
                  "title": "Big Buck Bunny",
                  "overview": "A giant rabbit.",
                  "posterUrl": "https://example.com/bbb.jpg",
                  "backdropUrl": "https://example.com/bbb-bg.jpg",
                  "year": "2008",
                  "rating": 8.1,
                  "genres": ["Animation", "Comedy"],
                  "language": "en",
                  "directUrl": "https://example.com/bbb.m3u8"
                },
                {
                  "key": "demo:sin",
                  "kind": "series",
                  "title": "Sintel",
                  "directUrl": "https://example.com/sintel.mp4"
                },
                {
                  "key": "demo:bad-url",
                  "title": "No Stream",
                  "directUrl": "ftp://example.com/nope"
                },
                {
                  "key": "demo:sin",
                  "title": "Sintel Duplicate",
                  "directUrl": "https://example.com/dup.mp4"
                },
                {
                  "key": "demo:nsfw",
                  "title": "Hentai Club",
                  "directUrl": "https://example.com/nsfw.mp4"
                },
                {
                  "key": "demo:adult",
                  "title": "Normal Name",
                  "adult": true,
                  "directUrl": "https://example.com/adult.mp4"
                }
              ]
            }
          ]
        }
    """.trimIndent()

    @Test
    fun parsesShelfItemsAndDropsBadEntries() {
        val shelf = SeedParser.parse(sampleJson)
        assertEquals("free", shelf.id)
        assertEquals("Free to watch", shelf.title)
        assertEquals(listOf("demo:bbb-hls", "demo:sin", "demo:bad-url"), shelf.items.map { it.key })
    }

    @Test
    fun parsesItemFields() {
        val first = SeedParser.parse(sampleJson).items.first()
        assertEquals(MediaKind.Movie, first.kind)
        assertEquals("Big Buck Bunny", first.title)
        assertEquals("A giant rabbit.", first.overview)
        assertEquals("https://example.com/bbb.jpg", first.posterUrl)
        assertEquals("https://example.com/bbb-bg.jpg", first.backdropUrl)
        assertEquals("2008", first.year)
        assertEquals(8.1, first.rating, 0.0001)
        assertEquals(listOf("Animation", "Comedy"), first.genres)
        assertEquals("en", first.language)
        assertEquals("https://example.com/bbb.m3u8", first.directUrl)
        assertEquals("Public Domain", first.source)
        assertFalse(first.adult)

        val series = SeedParser.parse(sampleJson).items[1]
        assertEquals(MediaKind.Series, series.kind)
        assertEquals("https://example.com/sintel.mp4", series.directUrl)
    }

    @Test
    fun nonHttpDirectUrlsAreDropped() {
        val item = SeedParser.parse(sampleJson).items.first { it.key == "demo:bad-url" }
        assertNull(item.directUrl)
    }

    @Test
    fun missingOrMalformedJsonReturnsEmptyShelf() {
        for (raw in listOf(null, "", "   ", "not json", "{}", """{"shelves":[]}""")) {
            val shelf = SeedParser.parse(raw)
            assertEquals(SeedParser.SHELF_ID, shelf.id)
            assertEquals(SeedParser.SHELF_TITLE, shelf.title)
            assertTrue(shelf.items.isEmpty())
        }
    }

    @Test
    fun namesWithoutDemoKeyGetASlug() {
        val json = """
            {"shelves":[{"id":"free","title":"Free to watch","items":[
              {"title":"Tears of Steel!","directUrl":"https://example.com/tos.mp4"}
            ]}]}
        """.trimIndent()
        val item = SeedParser.parse(json).items.single()
        assertEquals("demo:tears-of-steel", item.key)
        assertEquals(MediaKind.Movie, item.kind)
    }
}
