package app.castpanel.ui.media.data

import app.castpanel.ui.media.MediaKind
import app.castpanel.ui.media.MediaTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryLogicTest {

    private fun title(
        key: String,
        name: String = "Title $key",
        kind: MediaKind = if (key.startsWith("tv:")) MediaKind.Series else MediaKind.Movie,
        adult: Boolean = false,
    ) = MediaTitle(key = key, kind = kind, title = name, adult = adult)

    private fun record(
        titleKey: String = "movie:603",
        season: Int? = null,
        episode: Int? = null,
        position: Double = 100.0,
        duration: Double = 1000.0,
        updatedAt: Long = 1000L,
        target: String = "phone",
        name: String = "Title $titleKey",
        adult: Boolean = false,
    ) = HistoryRecord(
        key = HistoryLogic.historyKey(titleKey, season, episode),
        title = title(titleKey, name = name, adult = adult),
        season = season,
        episode = episode,
        episodeTitle = if (episode != null) "Episode $episode" else "",
        positionSec = position,
        durationSec = duration,
        updatedAt = updatedAt,
        target = target,
    )

    // ------------------------------------------------------------ keys

    @Test
    fun historyKeyShapes() {
        assertEquals("movie:603#w", HistoryLogic.historyKey("movie:603", 1, 2))
        assertEquals("demo:bbb#w", HistoryLogic.historyKey("demo:bbb", null, null))
        assertEquals("demo:bbb#w", HistoryLogic.historyKey("  demo:bbb  ", 2, 3))
        assertEquals("tv:1399#s1e2", HistoryLogic.historyKey("tv:1399", 1, 2))
        assertEquals("anime:21#s2e5", HistoryLogic.historyKey("anime:21", 2, 5))
        // Series/anime without a complete season/episode pair fall back to the movie-style key.
        assertEquals("tv:1399#w", HistoryLogic.historyKey("tv:1399", null, null))
        assertEquals("tv:1399#w", HistoryLogic.historyKey("tv:1399", 1, null))
        assertEquals("tv:1399#s1e2", HistoryLogic.keyFor("tv:1399", 1, 2))
    }

    @Test
    fun movieLikeKeys() {
        assertTrue(HistoryLogic.isMovieLikeKey("movie:603"))
        assertTrue(HistoryLogic.isMovieLikeKey("DEMO:bbb"))
        assertFalse(HistoryLogic.isMovieLikeKey("tv:1399"))
        assertFalse(HistoryLogic.isMovieLikeKey("anime:21"))
    }

    // ---------------------------------------------------- continue watching

    @Test
    fun visibleInContinueBoundaries() {
        assertTrue(HistoryLogic.isVisibleInContinue(50.0, 100.0))
        assertTrue(HistoryLogic.isVisibleInContinue(1.0, 100.0))
        // Starts are kept visible once a duration is known.
        assertTrue(HistoryLogic.isVisibleInContinue(0.0, 100.0))
        // Within the last 15 seconds -> finished.
        assertFalse(HistoryLogic.isVisibleInContinue(85.0, 100.0))
        assertFalse(HistoryLogic.isVisibleInContinue(90.0, 100.0))
        assertFalse(HistoryLogic.isVisibleInContinue(100.0, 100.0))
        // Unknown duration: visible only when position > 0.
        assertTrue(HistoryLogic.isVisibleInContinue(5.0, 0.0))
        assertFalse(HistoryLogic.isVisibleInContinue(0.0, 0.0))
        // Bad numbers are treated as zero: NaN position + known duration is a fresh start,
        // NaN/zero duration with a zero position is hidden.
        assertTrue(HistoryLogic.isVisibleInContinue(Double.NaN, 100.0))
        assertFalse(HistoryLogic.isVisibleInContinue(Double.NaN, 0.0))
        assertFalse(HistoryLogic.isVisibleInContinue(-10.0, 0.0))
    }

    @Test
    fun visibleItemsFiltersSortsAndMaps() {
        val finishedNearEnd = record(titleKey = "movie:2", position = 990.0, duration = 1000.0, updatedAt = 5000)
        val nsfw = record(titleKey = "movie:3", position = 50.0, duration = 1000.0, updatedAt = 6000, name = "Porn Star", adult = false)
        val fresh = record(titleKey = "movie:4", position = 100.0, duration = 1000.0, updatedAt = 3000, target = "tv")
        val older = record(titleKey = "tv:5", season = 1, episode = 2, position = 200.0, duration = 1000.0, updatedAt = 1000)

        val visible = HistoryLogic.visibleItems(listOf(finishedNearEnd, nsfw, fresh, older))
        assertEquals(listOf("movie:4", "tv:5"), visible.map { it.title.key })
        assertEquals("tv", visible[0].target)
        assertEquals(1, visible[1].season)
        assertEquals(2, visible[1].episode)
        assertEquals("Episode 2", visible[1].episodeTitle)
    }

    // ------------------------------------------------------------ mutations

    @Test
    fun upsertReplacesSameKeyAndKeepsNewestFirst() {
        val a = record(titleKey = "movie:1", updatedAt = 100)
        val b = record(titleKey = "movie:2", updatedAt = 200)
        val merged = HistoryLogic.upsert(listOf(a), b)
        assertEquals(listOf("movie:2#w", "movie:1#w"), merged.map { it.key })

        // Same key is replaced, not duplicated, and bubbles to the top.
        val aNewer = a.copy(positionSec = 500.0, updatedAt = 300)
        val replaced = HistoryLogic.upsert(merged, aNewer)
        assertEquals(listOf("movie:1#w", "movie:2#w"), replaced.map { it.key })
        assertEquals(500.0, replaced[0].positionSec, 0.0001)
        assertEquals(2, replaced.size)
    }

    @Test
    fun upsertCapsEntries() {
        val existing = (1..5).map { record(titleKey = "movie:$it", updatedAt = it.toLong()) }
        val fresh = record(titleKey = "movie:99", updatedAt = 999)
        val capped = HistoryLogic.upsert(existing, fresh, max = 3)
        assertEquals(3, capped.size)
        assertEquals(listOf("movie:99#w", "movie:5#w", "movie:4#w"), capped.map { it.key })
    }

    @Test
    fun updateProgressOnlyTouchesExistingEntries() {
        val a = record(titleKey = "movie:1", updatedAt = 100)
        val missing = HistoryLogic.updateProgress(listOf(a), "movie:999#w", 50.0, 100.0, 200)
        assertEquals(1, missing.size)
        assertSame("missing key keeps the same record untouched", a, missing[0])

        val updated = HistoryLogic.updateProgress(listOf(a), a.key, 250.0, 900.0, 500)
        assertEquals(250.0, updated[0].positionSec, 0.0001)
        assertEquals(900.0, updated[0].durationSec, 0.0001)
        assertEquals(500L, updated[0].updatedAt)

        // Unknown duration keeps the stored duration; non-finite positions clamp to 0.
        val kept = HistoryLogic.updateProgress(updated, a.key, Double.NaN, 0.0, 600)
        assertEquals(0.0, kept[0].positionSec, 0.0001)
        assertEquals(900.0, kept[0].durationSec, 0.0001)
    }

    @Test
    fun updateLatestProgressTargetsMostRecentEpisode() {
        val ep1 = record(titleKey = "tv:10", season = 1, episode = 1, position = 10.0, duration = 1000.0, updatedAt = 100)
        val ep2 = record(titleKey = "tv:10", season = 1, episode = 2, position = 20.0, duration = 1000.0, updatedAt = 200)
        val other = record(titleKey = "movie:1", updatedAt = 300)

        val updated = HistoryLogic.updateLatestProgress(listOf(ep1, ep2, other), "tv:10", 333.0, 1200.0, 500)
        val newEp2 = updated.first { it.key == ep2.key }
        val oldEp1 = updated.first { it.key == ep1.key }
        assertEquals(333.0, newEp2.positionSec, 0.0001)
        assertEquals(1200.0, newEp2.durationSec, 0.0001)
        assertEquals(500L, newEp2.updatedAt)
        assertEquals(10.0, oldEp1.positionSec, 0.0001)
        assertEquals(1, oldEp1.episode)

        // Unknown title -> same list instance.
        val none = HistoryLogic.updateLatestProgress(updated, "tv:404", 5.0, 10.0, 600)
        assertEquals(updated, none)
    }

    @Test
    fun removeTitleDropsAllEpisodesOfThatTitleOnly() {
        val ep1 = record(titleKey = "tv:10", season = 1, episode = 1, updatedAt = 100)
        val ep2 = record(titleKey = "tv:10", season = 2, episode = 1, updatedAt = 200)
        val movie = record(titleKey = "movie:1", updatedAt = 300)
        val left = HistoryLogic.removeTitle(listOf(ep1, ep2, movie), "tv:10")
        assertEquals(listOf("movie:1#w"), left.map { it.key })
    }

    // ------------------------------------------------------------- JSON

    @Test
    fun jsonRoundTripPreservesRecords() {
        val series = record(
            titleKey = "tv:1399",
            season = 1,
            episode = 2,
            position = 120.5,
            duration = 3000.0,
            updatedAt = 123456L,
            target = "tv",
            name = "Game of Thrones",
        )
        val demo = HistoryRecord(
            key = "demo:bbb#w",
            title = MediaTitle(key = "demo:bbb", kind = MediaKind.Movie, title = "Big Buck Bunny", directUrl = "https://example.com/bbb.m3u8"),
            positionSec = 42.0,
            durationSec = 0.0,
            updatedAt = 999L,
            target = "phone",
        )
        val json = HistoryLogic.toJson(listOf(series, demo))
        val back = HistoryLogic.fromJson(json)
        assertEquals(2, back.size)
        assertEquals(series.key, back[0].key)
        assertEquals(series.positionSec, back[0].positionSec, 0.0001)
        assertEquals(series.season, back[0].season)
        assertEquals(series.episode, back[0].episode)
        assertEquals("tv", back[0].target)
        assertEquals("Game of Thrones", back[0].title.title)
        assertEquals(MediaKind.Series, back[0].title.kind)
        assertEquals("https://example.com/bbb.m3u8", back[1].title.directUrl)
        assertEquals(42.0, back[1].positionSec, 0.0001)
    }

    @Test
    fun fromJsonDropsNsfwAndHandlesGarbage() {
        val good = record(titleKey = "movie:1", updatedAt = 10)
        val bad = record(titleKey = "movie:2", updatedAt = 20, name = "Hentai Club")
        val json = HistoryLogic.toJson(listOf(good, bad))
        val back = HistoryLogic.fromJson(json)
        assertEquals(listOf("movie:1#w"), back.map { it.key })

        assertTrue(HistoryLogic.fromJson(null).isEmpty())
        assertTrue(HistoryLogic.fromJson("").isEmpty())
        assertTrue(HistoryLogic.fromJson("not json").isEmpty())
        assertTrue(HistoryLogic.fromJson("{}").isEmpty())
        assertTrue(HistoryLogic.toJson(emptyList()).contains("\"entries\""))
    }
}
