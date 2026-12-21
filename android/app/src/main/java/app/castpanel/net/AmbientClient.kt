package app.castpanel.net

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class AmbientLink(
    val url: String,
    /** Owner-given album name (set when adding); null = use [title]. */
    val name: String?,
    /** Album title as reported by Google Photos, when known. */
    val title: String?,
    /** True when this is the album selected to play now on the TV. */
    val active: Boolean,
    val count: Int,
    val totalOnPage: Int?,
    val error: String?,
)

data class AmbientPhoto(
    val id: String,
    val dateMs: Long?,
    val width: Int?,
    val height: Int?,
)

data class AmbientStatus(
    val enabled: Boolean,
    /** Albums ticked to play now; empty = all albums mixed. */
    val activeUrls: List<String>,
    /** Smart face-detection auto-rotation of sideways photos. */
    val smartRotate: Boolean = false,
    val links: List<AmbientLink>,
    val photos: Int,
    val bytes: Long,
    val lastSyncEpochSec: Double?,
    val lastError: String?,
    val refreshing: Boolean,
    val progressDone: Int,
    val progressTotal: Int,
    /** Pi TV state: screen = ambient|idle|audio|playing|link|connecting. */
    val screen: String = "",
    val phase: String = "",
)

/** Whole-Pi snapshot from GET /health "piStats" (receiverd _pi_stats). */
data class PiStats(
    val cpuPercent: Double?,
    val cpuTempC: Double?,
    val load1: Double?,
    val cores: Int?,
    val memTotalKb: Long?,
    val memAvailableKb: Long?,
    val memUsedPercent: Double?,
    val swapTotalKb: Long?,
    val swapFreeKb: Long?,
    val diskTotalBytes: Long?,
    val diskUsedBytes: Long?,
    val diskUsedPercent: Double?,
    val netRxBytes: Long?,
    val netTxBytes: Long?,
    val netRxBps: Long?,
    val netTxBps: Long?,
    val uptimeSec: Long?,
    val throttled: Int?,
    val model: String?,
)

/**
 * WH026 ambient idle API on receiverd: GET /ambient, POST /ambient
 * {action: set_links|set_active|set_enabled|refresh} -> status JSON, plus
 * piTempC on GET /health. LAN-only, same posture as /pair.
 * Blocking calls — invoke off the main thread.
 */
class AmbientClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build(),
) {
    fun fetchStatus(host: String, port: Int): AmbientStatus? =
        runCatching {
            val request = Request.Builder()
                .url("http://$host:$port/ambient").get().build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null
                else response.body?.string()?.let { parseStatus(JSONObject(it)) }
            }
        }.onFailure { Log.w(TAG, "ambient status from $host:$port failed", it) }.getOrNull()

    fun postAmbient(host: String, port: Int, body: JSONObject): AmbientStatus? =
        runCatching {
            val request = Request.Builder()
                .url("http://$host:$port/ambient")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null
                else response.body?.string()?.let { parseStatus(JSONObject(it)) }
            }
        }.onFailure { Log.w(TAG, "ambient post to $host:$port failed", it) }.getOrNull()

    fun deletePhoto(host: String, port: Int, album: String, id: String): Boolean =
        runCatching {
            val body = JSONObject()
                .put("action", "delete_photo")
                .put("album", album)
                .put("id", id)
            val request = Request.Builder()
                .url("http://$host:$port/ambient")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(request).execute().use { it.isSuccessful }
        }.onFailure { Log.w(TAG, "ambient delete from $host:$port failed", it) }
            .getOrDefault(false)

    fun fetchAlbumPhotos(host: String, port: Int, album: String): List<AmbientPhoto>? =
        runCatching {
            val url = "http://$host:$port/ambient/photos?album=" +
                java.net.URLEncoder.encode(album, "UTF-8")
            val request = Request.Builder().url(url).get().build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val rows = JSONObject(response.body?.string().orEmpty())
                    .optJSONArray("photos") ?: JSONArray()
                (0 until rows.length()).mapNotNull { i ->
                    val row = rows.optJSONObject(i) ?: return@mapNotNull null
                    AmbientPhoto(
                        id = row.optString("id"),
                        dateMs = if (row.isNull("dateMs")) null else row.optLong("dateMs"),
                        width = if (row.isNull("width")) null else row.optInt("width"),
                        height = if (row.isNull("height")) null else row.optInt("height"),
                    )
                }
            }
        }.onFailure { Log.w(TAG, "ambient album photos from $host:$port failed", it) }
            .getOrNull()

    fun fetchPhotoThumbnail(host: String, port: Int, album: String, id: String): ByteArray? =
        fetchPhotoBytes(host, port, album, id, thumbnail = true)

    fun fetchPhotoOriginal(host: String, port: Int, album: String, id: String): ByteArray? =
        fetchPhotoBytes(host, port, album, id, thumbnail = false)

    private fun fetchPhotoBytes(host: String, port: Int, album: String, id: String,
                                thumbnail: Boolean): ByteArray? =
        runCatching {
            val enc = { s: String -> java.net.URLEncoder.encode(s, "UTF-8") }
            val path = if (thumbnail) "/ambient/photo.jpg" else "/ambient/photo-full.jpg"
            val url = "http://$host:$port$path?album=${enc(album)}&id=${enc(id)}"
            val request = Request.Builder().url(url).get().build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null
                else response.body?.bytes()?.takeIf {
                    it.size in 1..(if (thumbnail) 500_000 else 25_000_000)
                }
            }
        }.onFailure { Log.w(TAG, "ambient photo thumbnail failed", it) }.getOrNull()

    fun fetchPiStats(host: String, port: Int): PiStats? =
        runCatching {
            val request = Request.Builder()
                .url("http://$host:$port/health").get().build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null
                else response.body?.string()?.let { text ->
                    val s = JSONObject(text).optJSONObject("piStats")
                        ?: return@let null
                    fun JSONObject.num(key: String): Double? =
                        if (isNull(key)) null else optDouble(key)
                            .takeIf { !it.isNaN() }
                    fun JSONObject.lng(key: String): Long? =
                        num(key)?.toLong()
                    PiStats(
                        cpuPercent = s.num("cpuPercent"),
                        cpuTempC = s.num("cpuTempC"),
                        load1 = s.num("load1"),
                        cores = s.num("cores")?.toInt(),
                        memTotalKb = s.lng("memTotalKb"),
                        memAvailableKb = s.lng("memAvailableKb"),
                        memUsedPercent = s.num("memUsedPercent"),
                        swapTotalKb = s.lng("swapTotalKb"),
                        swapFreeKb = s.lng("swapFreeKb"),
                        diskTotalBytes = s.lng("diskTotalBytes"),
                        diskUsedBytes = s.lng("diskUsedBytes"),
                        diskUsedPercent = s.num("diskUsedPercent"),
                        netRxBytes = s.lng("netRxBytes"),
                        netTxBytes = s.lng("netTxBytes"),
                        netRxBps = s.lng("netRxBps"),
                        netTxBps = s.lng("netTxBps"),
                        uptimeSec = s.lng("uptimeSec"),
                        throttled = s.num("throttled")?.toInt(),
                        model = s.optStrOrNull("model"),
                    )
                }
            }
        }.onFailure { Log.w(TAG, "pi stats from $host:$port failed", it) }.getOrNull()

    /** TV frame preview JPEG (GET /screen.jpg), throttled on the Pi. */
    fun fetchScreenPreview(host: String, port: Int): ByteArray? =
        runCatching {
            val request = Request.Builder()
                .url("http://$host:$port/screen.jpg")
                .header("Cache-Control", "no-store")
                .get().build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null
                else response.body?.bytes()?.takeIf { it.isNotEmpty() && it.size < 2_000_000 }
            }
        }.onFailure { Log.w(TAG, "screen preview from $host:$port failed", it) }.getOrNull()

    fun fetchPiTemp(host: String, port: Int): Double? =
        runCatching {
            val request = Request.Builder()
                .url("http://$host:$port/health").get().build()
            http.newCall(request).execute().use { response ->
                val text = if (response.isSuccessful) response.body?.string() else null
                val json = text?.let { JSONObject(it) }
                if (json != null && !json.isNull("piTempC")) {
                    json.optDouble("piTempC").takeIf { !it.isNaN() }
                } else {
                    null
                }
            }
        }.onFailure { Log.w(TAG, "pi temp from $host:$port failed", it) }.getOrNull()

    private fun JSONObject.optStrOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).ifEmpty { null }

    /** "active" is a JSON array of ticked album urls (legacy: string/null). */
    private fun parseActiveUrls(json: JSONObject): List<String> {
        val v = json.opt("active") ?: return emptyList()
        if (v is JSONArray) {
            return (0 until v.length()).mapNotNull {
                v.optString(it).ifEmpty { null }
            }
        }
        val s = v.toString()
        return if (s.isEmpty() || s == "null") emptyList() else listOf(s)
    }

    private fun parseStatus(json: JSONObject): AmbientStatus {
        val links = mutableListOf<AmbientLink>()
        val arr = json.optJSONArray("links") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            links += AmbientLink(
                url = o.optString("url"),
                name = o.optStrOrNull("name"),
                title = o.optStrOrNull("title"),
                active = o.optBoolean("active"),
                count = o.optInt("count"),
                totalOnPage = if (o.isNull("totalOnPage")) null else o.optInt("totalOnPage"),
                error = o.optStrOrNull("error"),
            )
        }
        val progress = json.optJSONObject("progress")
        return AmbientStatus(
            enabled = json.optBoolean("enabled"),
            activeUrls = parseActiveUrls(json),
            smartRotate = json.optBoolean("smartRotate"),
            links = links,
            photos = json.optInt("photos"),
            bytes = json.optLong("bytes"),
            lastSyncEpochSec = if (json.isNull("lastSync")) null else json.optDouble("lastSync"),
            lastError = json.optStrOrNull("lastError"),
            refreshing = json.optBoolean("refreshing"),
            progressDone = progress?.optInt("done") ?: 0,
            progressTotal = progress?.optInt("total") ?: 0,
            screen = json.optString("screen"),
            phase = json.optString("phase"),
        )
    }

    private companion object {
        const val TAG = "CastPanelAmbient"
    }
}
