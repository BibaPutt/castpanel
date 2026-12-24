package app.castpanel.ui.media.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlavioLiveSourceTest {

    private fun meta(
        id: String,
        name: String,
        genres: String = "",
        catalogId: String = "plaviohd-live-tv",
    ) = PlavioLiveSource.RawMeta(
        id = id,
        name = name,
        source = PlavioLiveSource.sourceOf(name),
        logo = "",
        genres = genres,
        catalogId = catalogId,
    )

    @Test
    fun sourceOfTakesLastSegmentAndFallsBack() {
        assertEquals("SportsFree", PlavioLiveSource.sourceOf("(FHD) : SKY SPORTS CRICKET · SportsFree"))
        assertEquals("Pluto", PlavioLiveSource.sourceOf("Pluto News · Pluto"))
        assertEquals("PlavioLive", PlavioLiveSource.sourceOf("No separator here"))
    }

    @Test
    fun cleanNameStripsQualityPrefixSourceAndShouting() {
        assertEquals("Sky Sports Cricket", PlavioLiveSource.cleanName("(FHD) : SKY SPORTS CRICKET · SportsFree"))
        assertEquals("Star Sports 1 Hindi", PlavioLiveSource.cleanName("(HD) : STAR SPORTS 1 HINDI · Samsung IN"))
        // Mixed case is left alone.
        assertEquals("Pluto TV News", PlavioLiveSource.cleanName("Pluto TV News · Pluto"))
        // Short acronyms stay as-is.
        assertEquals("F1 Channel", PlavioLiveSource.cleanName("(FHD) : F1 CHANNEL · LG US"))
        // Blank base falls back to the raw name.
        assertEquals("· Source", PlavioLiveSource.cleanName(" · Source").trim())
    }

    @Test
    fun groupPriorityPutsCricketBeforeGeneralSports() {
        // "Sky Sports Cricket" would also hit GENERAL_SPORTS via "sport"; Cricket must win.
        assertEquals(LiveGroup.Cricket, PlavioLiveSource.groupOf("Sky Sports Cricket"))
        assertEquals(LiveGroup.Cricket, PlavioLiveSource.groupOf("Willow TV"))
        assertEquals(LiveGroup.Formula1, PlavioLiveSource.groupOf("F1 Channel"))
        assertEquals(LiveGroup.Formula1, PlavioLiveSource.groupOf("Sky Sports Racing"))
        assertEquals(LiveGroup.Football, PlavioLiveSource.groupOf("ESPN2"))
        assertEquals(LiveGroup.Football, PlavioLiveSource.groupOf("Premier League TV"))
        assertEquals(LiveGroup.GeneralSports, PlavioLiveSource.groupOf("NBA TV"))
        assertEquals(LiveGroup.GeneralSports, PlavioLiveSource.groupOf("Olympics Channel"))
        assertEquals(LiveGroup.News, PlavioLiveSource.groupOf("Aaj Tak"))
        assertEquals(LiveGroup.News, PlavioLiveSource.groupOf("Pluto TV News"))
        assertEquals(LiveGroup.Entertainment, PlavioLiveSource.groupOf("Pluto TV Comedy"))
        assertEquals(LiveGroup.Entertainment, PlavioLiveSource.groupOf("Bollywood Classics"))
        assertEquals(LiveGroup.Other, PlavioLiveSource.groupOf("Zee Cafe"))
    }

    @Test
    fun parseCatalogReadsMetasAndSkipsBrokenEntries() {
        val json = """
            {"metas":[
              {"id":"plaviohdtv-sportsfree-a","type":"tv","name":"(FHD) : SKY SPORTS CRICKET · SportsFree","logo":"http://l/a.png","genres":"['Cricket']"},
              {"id":"plaviohdtv-xumo-b","type":"tv","name":"Pluto TV News · Pluto","poster":"http://p/b.png"},
              {"id":"","name":"No id"},
              {"id":"no-name","name":""}
            ]}
        """.trimIndent()
        val list = PlavioLiveSource.parseCatalog(json, "plaviohd-live-tv")
        assertEquals(2, list.size)
        assertEquals("plaviohdtv-sportsfree-a", list[0].id)
        assertEquals("(FHD) : SKY SPORTS CRICKET · SportsFree", list[0].name)
        assertEquals("SportsFree", list[0].source)
        assertEquals("http://l/a.png", list[0].logo)
        assertEquals("['Cricket']", list[0].genres)
        assertEquals("plaviohd-live-tv", list[0].catalogId)
        // Falls back to poster when logo is missing.
        assertEquals("http://p/b.png", list[1].logo)
    }

    @Test
    fun parseCatalogHandlesGarbage() {
        assertTrue(PlavioLiveSource.parseCatalog(null, "x").isEmpty())
        assertTrue(PlavioLiveSource.parseCatalog("", "x").isEmpty())
        assertTrue(PlavioLiveSource.parseCatalog("not json", "x").isEmpty())
        assertTrue(PlavioLiveSource.parseCatalog("{\"metas\":null}", "x").isEmpty())
    }

    @Test
    fun deadSourcesAreCricHdAndFlixIds() {
        assertTrue(
            PlavioLiveSource.isDeadSource(
                meta("plaviohdtv-ssin-x", "(FHD) : STAR SPORTS · CricHD"),
            ),
        )
        assertTrue(
            PlavioLiveSource.isDeadSource(
                meta("plaviohdtv-flix-123", "Something · SportsFree"),
            ),
        )
        assertFalse(
            PlavioLiveSource.isDeadSource(
                meta("plaviohdtv-ssin-x", "(FHD) : STAR SPORTS · Samsung IN"),
            ),
        )
    }

    @Test
    fun buildGroupKeepsWholeCatalogMixesInMatchingMixedAndDedupes() {
        val whole = listOf(
            meta("whole-1", "(FHD) : F1 CHANNEL · LG US", catalogId = "plaviohd-live-motor-sports"),
            meta("whole-dead", "(FHD) : OLD · CricHD", catalogId = "plaviohd-live-motor-sports"),
            meta("shared", "(FHD) : SKY SPORTS RACING · LG US", catalogId = "plaviohd-live-motor-sports"),
        )
        val mixed = listOf(
            meta("shared", "(FHD) : SKY SPORTS RACING · LG US"),
            meta("mix-f1", "(FHD) : F1 TV · SportsFree"),
            meta("mix-cricket", "(FHD) : SKY SPORTS CRICKET · SportsFree"),
            meta("mix-other", "Zee Cafe · Pluto"),
        )
        val f1 = PlavioLiveSource.buildGroup(whole, mixed, LiveGroup.Formula1)
        assertEquals(listOf("whole-1", "shared", "mix-f1"), f1.map { it.id })
        assertEquals("F1 Channel", f1[0].name)
        assertEquals("LG US", f1[0].source)
        assertEquals(LiveGroup.Formula1, f1[0].group)

        val other = PlavioLiveSource.buildGroup(emptyList(), mixed, LiveGroup.Other)
        assertEquals(listOf("mix-other"), other.map { it.id })
        assertEquals("Zee Cafe", other[0].name)

        // Cricket has no whole-catalog list of its own, only mixed entries.
        val cricket = PlavioLiveSource.buildGroup(emptyList(), mixed, LiveGroup.Cricket)
        assertEquals(listOf("mix-cricket"), cricket.map { it.id })
        assertEquals("Sky Sports Cricket", cricket[0].name)
    }

    @Test
    fun parseStreamsDedupesAndReadsHeaders() {
        val json = """
            {"streams":[
              {"url":"https://cdn.example/live/a.m3u8","name":"PlavioLive"},
              {"url":"https://cdn.example/live/a.m3u8","name":"Dup"},
              {"url":"","name":"Empty"},
              {"url":"https://cdn.example/live/b.m3u8","name":"WithHeaders","behaviorHints":{"proxyHeaders":{"request":{"Referer":"https://ref.example/","User-Agent":"UA-L"}}}}
            ]}
        """.trimIndent()
        val list = PlavioLiveSource.parseStreams(json)
        assertEquals(2, list.size)
        assertEquals("https://cdn.example/live/a.m3u8", list[0].first)
        assertTrue(list[0].second.isEmpty())
        assertEquals("https://cdn.example/live/b.m3u8", list[1].first)
        assertEquals(mapOf("Referer" to "https://ref.example/", "User-Agent" to "UA-L"), list[1].second)
    }

    @Test
    fun parseStreamsHandlesGarbage() {
        assertTrue(PlavioLiveSource.parseStreams(null).isEmpty())
        assertTrue(PlavioLiveSource.parseStreams("not json").isEmpty())
        assertTrue(PlavioLiveSource.parseStreams("{\"streams\":[]}").isEmpty())
    }
}
