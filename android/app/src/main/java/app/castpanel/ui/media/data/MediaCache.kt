package app.castpanel.ui.media.data

import android.content.Context
import android.content.SharedPreferences
import app.castpanel.ui.media.BrowsePage
import app.castpanel.ui.media.GenreOption
import app.castpanel.ui.media.MediaDetail
import app.castpanel.ui.media.MediaKind
import app.castpanel.ui.media.MediaShelf
import app.castpanel.ui.media.MediaTitle
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** One home shelf as stored on disk, with the time it was last fetched from the network. */
internal data class CachedShelf(
    val id: String,
    val title: String,
    val fetchedAt: Long,
    val items: List<MediaTitle>,
) {
    fun toShelf(): MediaShelf = MediaShelf(id = id, title = title, items = items)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("fetchedAt", fetchedAt)
        .put("items", MediaJson.titlesToJson(items))

    companion object {
        fun fromJson(o: JSONObject?): CachedShelf? {
            if (o == null) return null
            val id = o.text("id")
            if (id.isEmpty()) return null
            val items = NsfwFilter.filterTitles(MediaJson.titlesFromJson(o.optJSONArray("items")))
            return CachedShelf(
                id = id,
                title = o.text("title").ifEmpty { id },
                fetchedAt = o.optLong("fetchedAt", 0L),
                items = items,
            )
        }
    }
}

internal data class CachedShelves(val updatedAt: Long, val shelves: List<CachedShelf>)

/**
 * On-device storage for the media data layer.
 *
 *  - JSON cache files under `context.filesDir/media/` (shelves, detail, browse,
 *    search, genres). Every operation is wrapped in runCatching: a missing or
 *    corrupt file simply reads as `null` (cache miss).
 *  - Watch history (and only watch history) lives in SharedPreferences
 *    `media_history` as one JSON string.
 *
 * All methods do blocking I/O and must be called from `Dispatchers.IO`.
 */
internal class MediaCache(context: Context) {

    private val appContext: Context = context.applicationContext ?: context
    private val dir: File = File(appContext.filesDir, "media")
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_HISTORY, Context.MODE_PRIVATE)

    // -----------------------------------------------------------------------
    // Low-level file helpers
    // -----------------------------------------------------------------------

    private fun readText(name: String): String? = runCatching {
        val f = File(dir, name)
        if (f.isFile) f.readText() else null
    }.getOrNull()

    private fun writeText(name: String, text: String) {
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val target = File(dir, name)
            val tmp = File(dir, "$name.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(target)) {
                target.writeText(text)
                tmp.delete()
            }
        }
    }

    private fun deleteFile(name: String) {
        runCatching {
            val f = File(dir, name)
            if (f.exists()) f.delete()
        }
    }

    private fun readObject(name: String): JSONObject? {
        val raw = readText(name) ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    private fun isFresh(fetchedAt: Long, ttlMs: Long, now: Long): Boolean {
        if (fetchedAt <= 0L) return false
        if (ttlMs < 0L) return true
        val age = now - fetchedAt
        return age in 0..ttlMs
    }

    // -----------------------------------------------------------------------
    // Shelves
    // -----------------------------------------------------------------------

    fun readShelves(): CachedShelves? {
        val root = readObject(FILE_SHELVES) ?: return null
        val arr = root.optJSONArray("shelves") ?: return null
        val shelves = ArrayList<CachedShelf>(arr.length())
        for (i in 0 until arr.length()) {
            val s = CachedShelf.fromJson(arr.optJSONObject(i)) ?: continue
            shelves.add(s)
        }
        if (shelves.isEmpty()) return null
        return CachedShelves(updatedAt = root.optLong("updatedAt", 0L), shelves = shelves)
    }

    fun writeShelves(updatedAt: Long, shelves: List<CachedShelf>) {
        val arr = JSONArray()
        for (s in shelves) arr.put(s.toJson())
        val root = JSONObject().put("updatedAt", updatedAt).put("shelves", arr)
        writeText(FILE_SHELVES, root.toString())
    }

    // -----------------------------------------------------------------------
    // Detail
    // -----------------------------------------------------------------------

    private fun detailFile(key: String): String = "detail_${safeName(key)}.json"

    fun readDetail(key: String, ttlMs: Long = Long.MAX_VALUE, now: Long = System.currentTimeMillis()): MediaDetail? {
        val root = readObject(detailFile(key)) ?: return null
        if (!isFresh(root.optLong("fetchedAt", 0L), ttlMs, now)) return null
        return MediaJson.detailFromJson(root.optJSONObject("detail"))
    }

    fun writeDetail(key: String, detail: MediaDetail, now: Long = System.currentTimeMillis()) {
        runCatching {
            val root = JSONObject().put("fetchedAt", now).put("detail", MediaJson.detailToJson(detail))
            writeText(detailFile(key), root.toString())
        }
    }

    fun deleteDetail(key: String) {
        deleteFile(detailFile(key))
    }

    // -----------------------------------------------------------------------
    // Browse pages
    // -----------------------------------------------------------------------

    private fun browseFile(hash: String): String = "browse_$hash.json"

    fun readBrowse(hash: String, ttlMs: Long, now: Long = System.currentTimeMillis()): BrowsePage? {
        val root = readObject(browseFile(hash)) ?: return null
        if (!isFresh(root.optLong("fetchedAt", 0L), ttlMs, now)) return null
        return MediaJson.pageFromJson(root.optJSONObject("page"))
    }

    fun writeBrowse(hash: String, page: BrowsePage, now: Long = System.currentTimeMillis()) {
        runCatching {
            val root = JSONObject().put("fetchedAt", now).put("page", MediaJson.pageToJson(page))
            writeText(browseFile(hash), root.toString())
        }
    }

    // -----------------------------------------------------------------------
    // Search results
    // -----------------------------------------------------------------------

    private fun searchFile(hash: String): String = "search_$hash.json"

    fun readSearch(hash: String, ttlMs: Long, now: Long = System.currentTimeMillis()): List<MediaTitle>? {
        val root = readObject(searchFile(hash)) ?: return null
        if (!isFresh(root.optLong("fetchedAt", 0L), ttlMs, now)) return null
        // An empty result list is a valid cached value (distinct from a miss).
        if (!root.has("items")) return null
        return MediaJson.titlesFromJson(root.optJSONArray("items"))
    }

    fun writeSearch(hash: String, items: List<MediaTitle>, now: Long = System.currentTimeMillis()) {
        runCatching {
            val root = JSONObject().put("fetchedAt", now).put("items", MediaJson.titlesToJson(items))
            writeText(searchFile(hash), root.toString())
        }
    }

    // -----------------------------------------------------------------------
    // Genres (stored per kind inside genres.json)
    // -----------------------------------------------------------------------

    private fun genreKey(kind: MediaKind): String = if (kind == MediaKind.Anime) "anime" else if (kind == MediaKind.Series) "tv" else "movie"

    fun readGenres(kind: MediaKind, ttlMs: Long, now: Long = System.currentTimeMillis()): List<GenreOption>? {
        val root = readObject(FILE_GENRES) ?: return null
        val entry = root.optJSONObject(genreKey(kind)) ?: return null
        if (!isFresh(entry.optLong("fetchedAt", 0L), ttlMs, now)) return null
        val list = MediaJson.genresFromJson(entry.optJSONArray("genres"))
        return list.ifEmpty { null }
    }

    fun writeGenres(kind: MediaKind, genres: List<GenreOption>, now: Long = System.currentTimeMillis()) {
        runCatching {
            val root = readObject(FILE_GENRES) ?: JSONObject()
            root.put(
                genreKey(kind),
                JSONObject().put("fetchedAt", now).put("genres", MediaJson.genresToJson(genres))
            )
            writeText(FILE_GENRES, root.toString())
        }
    }

    // -----------------------------------------------------------------------
    // Watch history (SharedPreferences "media_history")
    // -----------------------------------------------------------------------

    fun readHistory(): List<HistoryRecord> {
        val raw = runCatching { prefs.getString(PREFS_HISTORY_KEY, null) }.getOrNull()
        return HistoryLogic.fromJson(raw)
    }

    fun writeHistory(records: List<HistoryRecord>) {
        runCatching {
            prefs.edit().putString(PREFS_HISTORY_KEY, HistoryLogic.toJson(records)).apply()
        }
    }

    companion object {
        const val PREFS_HISTORY = "media_history"
        const val PREFS_HISTORY_KEY = "entries"
        const val FILE_SHELVES = "shelves.json"
        const val FILE_GENRES = "genres.json"

        /** Filesystem-safe version of a title key (`"movie:603"` -> `"movie_603"`). */
        fun safeName(key: String): String {
            val sb = StringBuilder()
            for (ch in key.trim()) {
                sb.append(if (ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.') ch else '_')
            }
            val cleaned = sb.toString().ifEmpty { "item" }
            if (cleaned.length > 80) {
                return cleaned.substring(0, 64) + "_" + stableHash(listOf(key))
            }
            return cleaned
        }

        /** Stable 32-char hex hash of the given parts (used for browse/search cache file names). */
        fun stableHash(parts: List<String>): String {
            val joined = parts.joinToString("\u001f")
            val digest = runCatching {
                MessageDigest.getInstance("SHA-256").digest(joined.toByteArray(Charsets.UTF_8))
            }.getOrNull() ?: return joined.hashCode().toUInt().toString(16).padStart(8, '0')
            val hex = "0123456789abcdef"
            val sb = StringBuilder(32)
            for (i in 0 until minOf(16, digest.size)) {
                val v = digest[i].toInt() and 0xFF
                sb.append(hex[v ushr 4]).append(hex[v and 0x0F])
            }
            return sb.toString()
        }
    }
}
