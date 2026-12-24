package app.castpanel.ui.media.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class SourcesCatalogTest {

    private val sampleJson = """
        {
          "version": 1,
          "apps": [
            {
              "id": "provider-vidking", "name": "VidKing",
              "description": "Embed player for movies and TV.",
              "icon": "", "category": "Embed provider", "platform": "Web embed",
              "repo": "", "download": "", "package": "",
              "group": "provider", "origin": "watchwave",
              "kinds": ["movie", "tv"],
              "templates": {
                "movie": "https://www.vidking.net/embed/movie/{id}",
                "tv": "https://www.vidking.net/embed/tv/{id}/{season}/{episode}"
              }
            },
            {
              "id": "research-michaelbel-movies", "name": "Movies (michaelbel)",
              "description": "TMDB discovery app for movies and TV across Android, iOS and desktop.",
              "icon": "", "category": "Movies catalog", "platform": "Android / iOS / PC",
              "repo": "https://github.com/michaelbel/movies", "download": "", "package": "",
              "group": "streaming", "origin": "research",
              "stars": 347, "stack": "Kotlin/Compose", "license": "Apache-2.0"
            },
            {
              "id": "cloudstream", "name": "CloudStream",
              "description": "Open-source Android app for streaming and downloading media.",
              "icon": "https://example.com/cs.png", "category": "Media", "platform": "Android",
              "repo": "https://github.com/recloudstream/cloudstream", "download": "#",
              "package": "com.lagradost.cloudstream3",
              "group": "streaming", "origin": "orion"
            },
            {
              "id": "cubie", "name": "Cubie",
              "description": "Live TV player for M3U playlists.",
              "icon": "", "category": "Media", "platform": "Android",
              "repo": "https://github.com/example/cubie", "download": "https://example.com/cubie.apk",
              "package": "", "group": "iptv", "origin": "orion"
            },
            {
              "id": "anime-shell", "name": "Anime Shell",
              "description": "Anime tracker and catalog.", "icon": "", "category": "Anime",
              "platform": "Android", "repo": "", "download": "", "package": "",
              "group": "anime", "origin": "orion"
            },
            {"id": "bad-no-name", "description": "missing name"},
            {"id": "", "name": "No id", "description": "missing id"},
            {"id": "cloudstream", "name": "CloudStream Duplicate", "description": "dup"},
            {
              "id": "weird", "name": "Weird Groupy", "description": "desc",
              "group": "SomethingNew", "origin": "", "stars": -4
            }
          ]
        }
    """.trimIndent()

    private fun apps() = SourcesCatalog.parse(sampleJson)

    // -----------------------------------------------------------------------
    // parse
    // -----------------------------------------------------------------------

    @Test
    fun parsesEntriesAndSkipsBlankIdsNamesAndDuplicates() {
        val list = apps()
        assertEquals(
            listOf("provider-vidking", "research-michaelbel-movies", "cloudstream", "cubie", "anime-shell", "weird"),
            list.map { it.id },
        )
        assertEquals("CloudStream", list.first { it.id == "cloudstream" }.name)
    }

    @Test
    fun parsesProviderKindsAndTemplates() {
        val p = apps().first()
        assertTrue(p.isProvider)
        assertEquals("WatchWave", SourcesCatalog.groupLabel(p.group))
        assertEquals("watchwave", p.origin)
        assertEquals(listOf("movie", "tv"), p.kinds)
        assertEquals("https://www.vidking.net/embed/movie/{id}", p.templates["movie"])
        assertEquals(
            "https://www.vidking.net/embed/tv/{id}/{season}/{episode}",
            p.templates["tv"],
        )
        assertFalse(p.hasLinks)
        assertNull(p.primaryUrl)
    }

    @Test
    fun parsesResearchFields() {
        val r = apps().first { it.id == "research-michaelbel-movies" }
        assertEquals("research", r.origin)
        assertEquals(347, r.stars)
        assertEquals("Kotlin/Compose", r.stack)
        assertEquals("Apache-2.0", r.license)
        assertFalse(r.isProvider)
        assertTrue(r.kinds.isEmpty())
        assertTrue(r.templates.isEmpty())
        assertTrue(r.hasRepo)
        assertFalse(r.hasDownload)
        assertEquals("https://github.com/michaelbel/movies", r.primaryUrl)
    }

    @Test
    fun defaultsAndLinkRules() {
        val cs = apps().first { it.id == "cloudstream" }
        assertEquals("https://example.com/cs.png", cs.icon)
        assertEquals("com.lagradost.cloudstream3", cs.packageName)
        assertEquals(0, cs.stars)
        assertEquals("orion", cs.origin)
        // "#" is not a usable download link.
        assertFalse(cs.hasDownload)
        assertTrue(cs.hasRepo)
        assertEquals(cs.repo, cs.primaryUrl)

        val cubie = apps().first { it.id == "cubie" }
        assertTrue(cubie.hasRepo)
        assertTrue(cubie.hasDownload)
        // Repo wins as the primary link.
        assertEquals("https://github.com/example/cubie", cubie.primaryUrl)

        val weird = apps().first { it.id == "weird" }
        assertEquals("somethingnew", weird.group)
        assertEquals("orion", weird.origin)
        assertEquals(0, weird.stars)
    }

    @Test
    fun entryWithoutRepoFallsBackToDownloadElseNull() {
        val json = """
            {"apps":[
              {"id":"a","name":"Only Download","download":"https://example.com/a.apk"},
              {"id":"b","name":"Ftp Download","download":"ftp://example.com/b.apk"},
              {"id":"c","name":"Nothing","repo":"","download":""}
            ]}
        """.trimIndent()
        val list = SourcesCatalog.parse(json)
        assertEquals("https://example.com/a.apk", list[0].primaryUrl)
        assertNull(list[1].primaryUrl)
        assertNull(list[2].primaryUrl)
        assertFalse(list[1].hasDownload)
    }

    @Test
    fun missingOrMalformedJsonReturnsEmpty() {
        for (raw in listOf(null, "", "   ", "not json", "{}", """{"apps":[]}""", """{"apps":"nope"}""")) {
            assertTrue(SourcesCatalog.parse(raw).isEmpty())
        }
    }

    // -----------------------------------------------------------------------
    // search
    // -----------------------------------------------------------------------

    @Test
    fun blankQueryAndAllGroupReturnEverythingInOrder() {
        val list = apps()
        assertEquals(list.map { it.id }, SourcesCatalog.search(list, "").map { it.id })
        assertEquals(list.map { it.id }, SourcesCatalog.search(list, "   ", "all").map { it.id })
        assertEquals(list.map { it.id }, SourcesCatalog.search(list, "", "").map { it.id })
    }

    @Test
    fun searchIsCaseInsensitiveSubstringOnName() {
        val hits = SourcesCatalog.search(apps(), "cloud")
        assertEquals(listOf("cloudstream"), hits.map { it.id })
    }

    @Test
    fun multiTokenQueryRequiresEveryToken() {
        val list = apps()
        assertEquals(listOf("cloudstream"), SourcesCatalog.search(list, "CLOUDSTREAM android").map { it.id })
        assertEquals(emptyList<String>(), SourcesCatalog.search(list, "cloudstream ios").map { it.id })
        assertEquals(
            listOf("research-michaelbel-movies"),
            SourcesCatalog.search(list, "kotlin compose").map { it.id },
        )
    }

    @Test
    fun searchCoversDescriptionPackageCategoryAndRepo() {
        val list = apps()
        assertEquals(listOf("cubie"), SourcesCatalog.search(list, "m3u live").map { it.id })
        assertEquals(listOf("cloudstream"), SourcesCatalog.search(list, "lagradost").map { it.id })
        assertEquals(listOf("cloudstream"), SourcesCatalog.search(list, "recloudstream").map { it.id })
        assertEquals(listOf("research-michaelbel-movies"), SourcesCatalog.search(list, "discovery").map { it.id })
    }

    @Test
    fun searchCoversGroupKeyAndGroupLabel() {
        val list = apps()
        assertEquals(listOf("provider-vidking"), SourcesCatalog.search(list, "watchwave").map { it.id })
        assertEquals(listOf("cubie"), SourcesCatalog.search(list, "live tv").map { it.id })
        assertEquals(emptyList<String>(), SourcesCatalog.search(list, "vidking movie").map { it.id }.filter { it != "provider-vidking" })
    }

    @Test
    fun searchPreservesCatalogOrderAcrossGroups() {
        val hits = SourcesCatalog.search(apps(), "android")
        assertEquals(
            listOf("research-michaelbel-movies", "cloudstream", "cubie", "anime-shell"),
            hits.map { it.id },
        )
    }

    @Test
    fun groupFilterAppliesBeforeAndTogetherWithQuery() {
        val list = apps()
        assertEquals(listOf("cubie"), SourcesCatalog.search(list, "", "iptv").map { it.id })
        assertEquals(listOf("provider-vidking"), SourcesCatalog.search(list, "", "provider").map { it.id })
        // Both streaming entries match "stream" via the group label "Streaming".
        assertEquals(
            listOf("research-michaelbel-movies", "cloudstream"),
            SourcesCatalog.search(list, "stream", "streaming").map { it.id },
        )
        assertEquals(emptyList<String>(), SourcesCatalog.search(list, "cubie", "streaming").map { it.id })
        assertEquals(emptyList<String>(), SourcesCatalog.search(list, "", "not-a-group").map { it.id })
        // Unknown group + blank query is not treated as "all".
        assertTrue(SourcesCatalog.search(list, "", "nope").isEmpty())
    }

    @Test
    fun haystackIsLowercaseAndIncludesGroupLabel() {
        val p = apps().first()
        val hay = SourcesCatalog.haystack(p)
        assertEquals(hay.lowercase(), hay)
        assertTrue(hay.contains("vidking"))
        assertTrue(hay.contains("watchwave"))
        assertTrue(hay.contains("movie"))
        assertTrue(hay.contains("tv"))
    }

    // -----------------------------------------------------------------------
    // labels
    // -----------------------------------------------------------------------

    @Test
    fun groupLabelsAndOrder() {
        assertEquals(
            listOf("all", "provider", "streaming", "anime", "iptv", "media", "other"),
            SourcesCatalog.GROUPS.map { it.first },
        )
        assertEquals("All", SourcesCatalog.groupLabel(SourcesCatalog.GROUP_ALL))
        assertEquals("WatchWave", SourcesCatalog.groupLabel(SourcesCatalog.GROUP_PROVIDER))
        assertEquals("Streaming", SourcesCatalog.groupLabel(SourcesCatalog.GROUP_STREAMING))
        assertEquals("Anime", SourcesCatalog.groupLabel(SourcesCatalog.GROUP_ANIME))
        assertEquals("Live TV", SourcesCatalog.groupLabel(SourcesCatalog.GROUP_IPTV))
        assertEquals("Media", SourcesCatalog.groupLabel(SourcesCatalog.GROUP_MEDIA))
        assertEquals("Other", SourcesCatalog.groupLabel(SourcesCatalog.GROUP_OTHER))
        assertEquals("Other", SourcesCatalog.groupLabel("something-new"))
    }

    @Test
    fun originLabels() {
        assertEquals("WatchWave", SourcesCatalog.originLabel("watchwave"))
        assertEquals("Research list", SourcesCatalog.originLabel("research"))
        assertEquals("Orion-Data", SourcesCatalog.originLabel("orion"))
        assertEquals("Orion-Data", SourcesCatalog.originLabel("ORION"))
        assertEquals("custom", SourcesCatalog.originLabel("custom"))
    }

    // -----------------------------------------------------------------------
    // real bundled asset (skipped if the test working dir has no assets)
    // -----------------------------------------------------------------------

    @Test
    fun bundledCatalogAssetParsesAndSearches() {
        val candidates = listOf(
            File("src/main/assets/${SourcesCatalog.ASSET_PATH}"),
            File("app/src/main/assets/${SourcesCatalog.ASSET_PATH}"),
        )
        val file = candidates.firstOrNull { it.isFile }
        assumeTrue("bundled catalog asset not found from test working dir", file != null)
        val list = SourcesCatalog.parse(file!!.readText(Charsets.UTF_8))

        assertTrue("expected 2200+ apps, got ${list.size}", list.size >= 2200)
        assertEquals("ids must be unique", list.size, list.map { it.id }.toSet().size)
        assertTrue(list.all { it.id.isNotBlank() && it.name.isNotBlank() })
        // 220 characters, counted as code points (emoji are 2 UTF-16 units).
        assertTrue(list.all { it.description.codePointCount(0, it.description.length) <= 220 })

        val byGroup = list.groupingBy { it.group }.eachCount()
        for (g in listOf("provider", "streaming", "anime", "iptv", "media", "other")) {
            assertTrue("group $g missing", (byGroup[g] ?: 0) > 0)
        }
        assertEquals(15, byGroup["provider"])
        assertEquals(15, list.count { it.origin == "watchwave" })
        assertEquals(13, list.count { it.origin == "research" })

        // Every provider carries at least one http embed template.
        for (p in list.filter { it.isProvider }) {
            assertTrue("${p.id} has no templates", p.templates.isNotEmpty())
            assertTrue("${p.id} template not http", p.templates.values.all { it.startsWith("https://") })
        }

        // Known research entries kept their metadata.
        val cloudstream = list.firstOrNull { it.name == "CloudStream" }
        assertTrue(cloudstream != null && cloudstream!!.group == "streaming")
        val nuvio = SourcesCatalog.search(list, "nuvio")
        assertTrue(nuvio.any { it.name == "Nuvio" })

        // Multi-token search over the real data.
        val liveTv = SourcesCatalog.search(list, "iptv", "iptv")
        assertTrue(liveTv.isNotEmpty())
        assertTrue(liveTv.all { it.group == "iptv" })
        assertEquals(list, SourcesCatalog.search(list, "", SourcesCatalog.GROUP_ALL))
    }
}
