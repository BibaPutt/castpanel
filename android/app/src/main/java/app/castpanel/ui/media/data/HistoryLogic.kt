package app.castpanel.ui.media.data

import app.castpanel.ui.media.ContinueItem
import app.castpanel.ui.media.MediaKind
import app.castpanel.ui.media.MediaTitle
import org.json.JSONArray
import org.json.JSONObject

/**
 * One stored watch-history record. [key] is the `historyKey(title.key, season, episode)`
 * of the exact episode/movie that was played.
 */
data class HistoryRecord(
    val key: String,
    val title: MediaTitle,
    val season: Int? = null,
    val episode: Int? = null,
    val episodeTitle: String = "",
    val positionSec: Double = 0.0,
    val durationSec: Double = 0.0,
    val updatedAt: Long = 0L,
    val target: String = "phone",
)

/**
 * Pure history logic shared by the SharedPreferences store and the JVM tests.
 * Nothing here touches Android.
 */
object HistoryLogic {

    const val MAX_ENTRIES = 60
    /** Entries within the last 15 seconds are treated as finished. */
    const val NEAR_END_SECONDS = 15.0
    /** Entries past 95 % of their duration are treated as finished. */
    const val NEAR_END_RATIO = 0.95
    const val DEFAULT_TARGET = "phone"

    /**
     * `"<titleKey>#s<season>e<episode>"` for series/anime, `"<titleKey>#w"` for
     * movies/demos, or whenever season/episode is null.
     */
    fun historyKey(titleKey: String, season: Int?, episode: Int?): String {
        val base = titleKey.trim()
        if (isMovieLikeKey(base) || season == null || episode == null) return "$base#w"
        return "$base#s${season}e${episode}"
    }

    /** True when the title key itself denotes a movie/demo (never uses season/episode keys). */
    fun isMovieLikeKey(titleKey: String): Boolean {
        val k = titleKey.trim().lowercase()
        return k.startsWith("movie:") || k.startsWith("demo:")
    }

    /** Canonical key for a title: movies/demos always use `#w`. */
    fun keyFor(titleKey: String, season: Int?, episode: Int?): String = historyKey(titleKey, season, episode)

    /**
     * Whether an entry should be shown in Continue Watching.
     *
     * Hidden when duration > 0 and the position is within the last 15 seconds
     * or past 95 % of the duration. Entries with unknown duration (0) stay
     * visible as long as position > 0.
     */
    fun isVisibleInContinue(positionSec: Double, durationSec: Double): Boolean {
        val pos = if (positionSec.isNaN() || positionSec.isInfinite()) 0.0 else positionSec.coerceAtLeast(0.0)
        val dur = if (durationSec.isNaN() || durationSec.isInfinite()) 0.0 else durationSec.coerceAtLeast(0.0)
        if (dur > 0.0) {
            if (pos >= dur - NEAR_END_SECONDS) return false
            if (pos / dur > NEAR_END_RATIO) return false
            // A finished item at 100 % is also caught above; a fresh start at 0 stays visible.
            return true
        }
        return pos > 0.0
    }

    /**
     * Maps stored records to Continue Watching items: NSFW-filtered, hidden when
     * effectively finished, newest first.
     */
    fun visibleItems(records: List<HistoryRecord>): List<ContinueItem> =
        records.asSequence()
            .filter { !NsfwFilter.isNsfwTitle(it.title) }
            .filter { isVisibleInContinue(it.positionSec, it.durationSec) }
            .sortedByDescending { it.updatedAt }
            .map {
                ContinueItem(
                    title = it.title,
                    season = it.season,
                    episode = it.episode,
                    episodeTitle = it.episodeTitle,
                    positionSec = it.positionSec,
                    durationSec = it.durationSec,
                    updatedAt = it.updatedAt,
                    target = it.target,
                )
            }
            .toList()

    /** Inserts or replaces the record with the same [HistoryRecord.key], newest first, capped at [max]. */
    fun upsert(existing: List<HistoryRecord>, record: HistoryRecord, max: Int = MAX_ENTRIES): List<HistoryRecord> {
        val out = ArrayList<HistoryRecord>(existing.size + 1)
        out.add(record)
        for (r in existing) {
            if (r.key != record.key) out.add(r)
        }
        out.sortByDescending { it.updatedAt }
        return if (out.size > max) ArrayList(out.subList(0, max)) else out
    }

    /** Updates position/duration/updatedAt of an existing entry only; returns the same list when absent. */
    fun updateProgress(
        existing: List<HistoryRecord>,
        recordKey: String,
        positionSec: Double,
        durationSec: Double,
        now: Long,
    ): List<HistoryRecord> {
        if (existing.none { it.key == recordKey }) return existing
        val pos = if (positionSec.isNaN() || positionSec.isInfinite()) 0.0 else positionSec.coerceAtLeast(0.0)
        val dur = if (durationSec.isNaN() || durationSec.isInfinite()) 0.0 else durationSec.coerceAtLeast(0.0)
        val out = existing.map { r ->
            if (r.key != recordKey) r
            else r.copy(
                positionSec = pos,
                durationSec = if (dur > 0.0) dur else r.durationSec,
                updatedAt = now,
            )
        }
        return out.sortedByDescending { it.updatedAt }
    }

    /**
     * Updates position/duration of the most recently updated entry for [titleKey]
     * (the episode/movie currently being played), keeping its season/episode key.
     * Returns the same list when the title has no stored entry.
     */
    fun updateLatestProgress(
        existing: List<HistoryRecord>,
        titleKey: String,
        positionSec: Double,
        durationSec: Double,
        now: Long,
    ): List<HistoryRecord> {
        val base = titleKey.trim()
        if (base.isEmpty()) return existing
        val latest = existing.filter { it.title.key == base }.maxByOrNull { it.updatedAt } ?: return existing
        return updateProgress(existing, latest.key, positionSec, durationSec, now)
    }

    /** Removes every entry belonging to [titleKey] (all episodes / seasons of that title). */
    fun removeTitle(existing: List<HistoryRecord>, titleKey: String): List<HistoryRecord> {
        val base = titleKey.trim()
        if (base.isEmpty()) return existing
        return existing.filter { it.title.key != base && it.key != base && !it.key.startsWith("$base#") }
    }

    fun find(existing: List<HistoryRecord>, recordKey: String): HistoryRecord? =
        existing.firstOrNull { it.key == recordKey }

    // -----------------------------------------------------------------------
    // JSON (de)serialisation for SharedPreferences
    // -----------------------------------------------------------------------

    fun toJson(records: List<HistoryRecord>): String {
        val arr = JSONArray()
        for (r in records) {
            val t = r.title
            val o = JSONObject()
                .put("key", r.key)
                .put("titleKey", t.key)
                .put("kind", t.kind.name)
                .put("title", t.title)
                .put("overview", t.overview)
                .put("posterUrl", t.posterUrl ?: JSONObject.NULL)
                .put("backdropUrl", t.backdropUrl ?: JSONObject.NULL)
                .put("year", t.year)
                .put("rating", t.rating)
                .put("genres", JSONArray(t.genres))
                .put("language", t.language)
                .put("source", t.source)
                .put("adult", t.adult)
                .put("directUrl", t.directUrl ?: JSONObject.NULL)
                .put("season", r.season ?: JSONObject.NULL)
                .put("episode", r.episode ?: JSONObject.NULL)
                .put("episodeTitle", r.episodeTitle)
                .put("positionSec", r.positionSec)
                .put("durationSec", r.durationSec)
                .put("updatedAt", r.updatedAt)
                .put("target", r.target)
            arr.put(o)
        }
        return JSONObject().put("version", 1).put("entries", arr).toString()
    }

    fun fromJson(json: String?): List<HistoryRecord> {
        if (json.isNullOrBlank()) return emptyList()
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("entries") ?: return emptyList()
        val out = ArrayList<HistoryRecord>(arr.length())
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rec = recordFromJson(o) ?: continue
            if (!seen.add(rec.key)) continue
            if (NsfwFilter.isNsfwTitle(rec.title)) continue
            out.add(rec)
        }
        out.sortByDescending { it.updatedAt }
        return out
    }

    private fun recordFromJson(o: JSONObject): HistoryRecord? {
        val titleKey = o.text("titleKey")
        val name = o.text("title")
        if (titleKey.isEmpty() || name.isEmpty()) return null
        val kind = when (o.text("kind")) {
            "Series" -> MediaKind.Series
            "Anime" -> MediaKind.Anime
            "Movie" -> MediaKind.Movie
            else -> when {
                titleKey.startsWith("tv:") -> MediaKind.Series
                titleKey.startsWith("anime:") -> MediaKind.Anime
                else -> MediaKind.Movie
            }
        }
        val genres = o.optJSONArray("genres")?.let { a ->
            val g = ArrayList<String>()
            for (j in 0 until a.length()) {
                val s = a.optString(j, "").trim()
                if (s.isNotEmpty()) g.add(s)
            }
            g
        } ?: emptyList()
        val season = if (o.has("season") && !o.isNull("season")) o.integer("season", 0) else null
        val episode = if (o.has("episode") && !o.isNull("episode")) o.integer("episode", 0) else null
        val title = MediaTitle(
            key = titleKey,
            kind = kind,
            title = name,
            overview = o.text("overview"),
            posterUrl = o.text("posterUrl").takeIf { it.isNotEmpty() },
            backdropUrl = o.text("backdropUrl").takeIf { it.isNotEmpty() },
            year = o.text("year"),
            rating = o.number("rating", 0.0),
            genres = genres,
            language = o.text("language"),
            source = o.text("source").ifEmpty { "TMDB" },
            adult = o.flag("adult", false),
            directUrl = o.text("directUrl").takeIf { it.isNotEmpty() },
        )
        val rawKey = o.text("key").ifEmpty { keyFor(titleKey, season, episode) }
        return HistoryRecord(
            key = rawKey,
            title = title,
            season = season,
            episode = episode,
            episodeTitle = o.text("episodeTitle"),
            positionSec = o.number("positionSec", 0.0),
            durationSec = o.number("durationSec", 0.0),
            updatedAt = o.optLong("updatedAt", 0L),
            target = o.text("target").ifEmpty { DEFAULT_TARGET },
        )
    }
}
