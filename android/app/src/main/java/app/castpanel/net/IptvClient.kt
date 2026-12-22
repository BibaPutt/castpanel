package app.castpanel.net

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** One channel row from GET /iptv/catalogue. */
data class IptvChannel(
    val id: String,
    val name: String,
    val country: String,
    val countryName: String,
    val categories: List<String>,
    val logo: String,
    val group: String,
    val source: String,
    val website: String,
    val streamCount: Int,
    val languages: List<String>,
    val isMy: Boolean,
)

data class IptvFacet(val id: String, val name: String, val count: Int)

data class IptvSource(
    val source: String,
    val name: String,
    val kind: String,
    val url: String,
    val channels: Int,
)

data class IptvSourceOption(
    val index: Int,
    val label: String,
    val quality: String = "",
)

data class IptvNow(
    val active: Boolean,
    val kind: String,
    val id: String,
    val title: String,
    val state: String,
    val error: String?,
    val codecWarning: String,
    val mediaPath: String,
    val message: String = "",
    val source: String = "",
    val sourceIndex: Int = 0,
    val sourceCount: Int = 0,
    val auto: Boolean = true,
    val sources: List<IptvSourceOption> = emptyList(),
)

fun parseIptvSources(arr: JSONArray?): List<IptvSourceOption> {
    if (arr == null) return emptyList()
    val out = mutableListOf<IptvSourceOption>()
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val label = o.optString("label").ifBlank { o.optString("quality") }
            .ifBlank { "Stream ${o.optInt("index", i) + 1}" }
        out += IptvSourceOption(
            index = o.optInt("index", i),
            label = label,
            quality = o.optString("quality"),
        )
    }
    return out
}

data class IptvMeta(
    val channelCount: Int,
    val refreshing: Boolean,
    val lastRefreshSec: Double?,
    val lastError: String?,
    val countries: List<IptvFacet>,
    val categories: List<IptvFacet>,
    val languages: List<IptvFacet>,
    val sources: List<IptvSource>,
    val myIds: List<String>,
    val now: IptvNow?,
)

data class IptvCatalogue(
    val items: List<IptvChannel>,
    val total: Int,
    val offset: Int = 0,
    val refreshing: Boolean,
    val lastError: String?,
)

/** Search filters: OR inside each set, AND across them (same as the Pi). */
data class IptvFilters(
    val countries: Set<String> = emptySet(),
    val categories: Set<String> = emptySet(),
    val languages: Set<String> = emptySet(),
    val q: String = "",
    val my: Boolean = false,
    val source: String = "",
)

data class MediaEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val kind: String,
)

data class MediaListing(
    val dir: String,
    val root: String = "",
    val items: List<MediaEntry>,
    val now: IptvNow?,
)

data class ScaleState(
    val globalPercent: Int = 0,
    val channelPercent: Int = 0,
    val hasChannelOverride: Boolean = false,
    val effectivePercent: Int = 0,
    val activeKind: String = "",
    val activeId: String = "",
)

data class SimpleResult(
    val ok: Boolean,
    val error: String? = null,
    val message: String? = null,
    val method: String? = null,
    val channels: Int = 0,
    val source: String? = null,
)

/**
 * REST client for the Pi's Live TV features: /iptv, /iptv/catalogue,
 * /media and /cec on port 8787 (same LAN posture as /ambient).
 * Blocking calls — invoke off the main thread.
 */
class IptvClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build(),
) {
    fun fetchMeta(host: String, port: Int): IptvMeta? = runCatching {
        val request = Request.Builder().url("http://$host:$port/iptv").get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null
            else response.body?.string()?.let { parseMeta(JSONObject(it)) }
        }
    }.onFailure { Log.w(TAG, "iptv meta from $host:$port failed", it) }.getOrNull()

    fun search(
        host: String,
        port: Int,
        filters: IptvFilters,
        limit: Int = 50,
        offset: Int = 0,
    ): IptvCatalogue? = runCatching {
        val qs = StringBuilder()
        fun add(key: String, value: String) {
            qs.append(if (qs.isEmpty()) "?" else "&")
            qs.append(key).append("=").append(URLEncoder.encode(value, "UTF-8"))
        }
        if (filters.countries.isNotEmpty()) add("country", filters.countries.joinToString(","))
        if (filters.categories.isNotEmpty()) add("category", filters.categories.joinToString(","))
        if (filters.languages.isNotEmpty()) add("language", filters.languages.joinToString(","))
        if (filters.q.isNotBlank()) add("q", filters.q.trim())
        if (filters.my) add("my", "1")
        if (filters.source.isNotBlank()) add("source", filters.source)
        add("limit", limit.toString())
        add("offset", offset.toString())
        val request = Request.Builder()
            .url("http://$host:$port/iptv/catalogue$qs").get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null
            else response.body?.string()?.let { text ->
                val o = JSONObject(text)
                val items = mutableListOf<IptvChannel>()
                val arr = o.optJSONArray("items") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { items += parseChannel(it) }
                }
                IptvCatalogue(
                    items = items,
                    total = o.optInt("total", items.size),
                    offset = o.optInt("offset", 0),
                    refreshing = o.optBoolean("refreshing"),
                    lastError = o.optStrOrNull("lastError"),
                )
            }
        }
    }.onFailure { Log.w(TAG, "iptv search from $host:$port failed", it) }.getOrNull()

    private fun post(host: String, port: Int, path: String, body: JSONObject): JSONObject? =
        runCatching {
            val request = Request.Builder()
                .url("http://$host:$port$path")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(text) }.getOrNull()
                if (json == null && !response.isSuccessful) {
                    JSONObject().put("ok", false).put("error", "HTTP ${response.code}")
                } else json
            }
        }.onFailure { Log.w(TAG, "iptv post $path to $host:$port failed", it) }.getOrNull()

    fun playChannel(host: String, port: Int, id: String): SimpleResult? =
        post(host, port, "/iptv",
            JSONObject().put("action", "play").put("id", id))?.toSimple()

    fun playUrl(host: String, port: Int, url: String, title: String = ""): SimpleResult? =
        post(host, port, "/iptv",
            JSONObject().put("action", "play").put("url", url).put("title", title))?.toSimple()

    fun stopIptv(host: String, port: Int): SimpleResult? =
        post(host, port, "/iptv", JSONObject().put("action", "stop"))?.toSimple()

    fun nextSource(host: String, port: Int): SimpleResult? =
        post(host, port, "/iptv", JSONObject().put("action", "source_next"))?.toSimple()

    fun prevSource(host: String, port: Int): SimpleResult? =
        post(host, port, "/iptv", JSONObject().put("action", "source_prev"))?.toSimple()

    fun selectSource(host: String, port: Int, index: Int): SimpleResult? =
        post(host, port, "/iptv",
            JSONObject().put("action", "source_select").put("index", index))?.toSimple()

    fun setAuto(host: String, port: Int, enabled: Boolean): SimpleResult? =
        post(host, port, "/iptv",
            JSONObject().put("action", "set_auto").put("enabled", enabled))?.toSimple()

    fun setPlayerVolume(host: String, port: Int, value: Int): SimpleResult? =
        post(host, port, "/remote",
            JSONObject().put("action", "volume").put("value", value.coerceIn(0, 100)))?.toSimple()

    fun refreshCatalogue(host: String, port: Int): SimpleResult? =
        post(host, port, "/iptv", JSONObject().put("action", "refresh"))?.toSimple()

    fun myTv(host: String, port: Int, id: String, add: Boolean): SimpleResult? =
        post(host, port, "/iptv",
            JSONObject().put("action", if (add) "my_add" else "my_remove").put("id", id))?.toSimple()

    fun addM3u(host: String, port: Int, url: String, name: String): SimpleResult? =
        post(host, port, "/iptv",
            JSONObject().put("action", "add_m3u").put("url", url).put("name", name))?.toSimple()

    fun removeSource(host: String, port: Int, source: String): SimpleResult? =
        post(host, port, "/iptv",
            JSONObject().put("action", "remove_source").put("source", source))?.toSimple()

    fun fetchMedia(host: String, port: Int, dir: String): MediaListing? = runCatching {
        val q = if (dir.isBlank()) "" else "?dir=" + URLEncoder.encode(dir, "UTF-8")
        val request = Request.Builder().url("http://$host:$port/media$q").get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null
            else response.body?.string()?.let { text ->
                val o = JSONObject(text)
                val items = mutableListOf<MediaEntry>()
                val arr = o.optJSONArray("items") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    items += MediaEntry(
                        name = e.optString("name"),
                        path = e.optString("path"),
                        isDir = e.optBoolean("isDir"),
                        size = e.optLong("size"),
                        kind = e.optString("kind"),
                    )
                }
                MediaListing(
                    dir = o.optString("dir"),
                    root = o.optString("root"),
                    items = items,
                    now = o.optJSONObject("now")?.let { parseNow(it) },
                )
            }
        }
    }.onFailure { Log.w(TAG, "media list from $host:$port failed", it) }.getOrNull()

    fun playMedia(host: String, port: Int, path: String): SimpleResult? =
        post(host, port, "/media",
            JSONObject().put("action", "play").put("path", path))?.toSimple()

    fun stopMedia(host: String, port: Int): SimpleResult? =
        post(host, port, "/media", JSONObject().put("action", "stop"))?.toSimple()

    fun deleteMedia(host: String, port: Int, path: String): SimpleResult? =
        post(host, port, "/media", JSONObject().put("action", "delete").put("path", path))?.toSimple()

    fun renameMedia(host: String, port: Int, path: String, newName: String): SimpleResult? =
        post(host, port, "/media", JSONObject().put("action", "rename")
            .put("path", path).put("newName", newName))?.toSimple()

    fun mkdirMedia(host: String, port: Int, path: String): SimpleResult? =
        post(host, port, "/media", JSONObject().put("action", "mkdir").put("path", path))?.toSimple()

    fun setMediaRoot(host: String, port: Int, path: String): SimpleResult? =
        post(host, port, "/media", JSONObject().put("action", "set_root").put("path", path))?.toSimple()

    fun cec(host: String, port: Int, action: String): SimpleResult? =
        post(host, port, "/cec", JSONObject().put("action", action))?.toSimple()

    fun fetchScale(host: String, port: Int, id: String = ""): ScaleState? = runCatching {
        val q = if (id.isBlank()) "" else "?id=" + URLEncoder.encode(id, "UTF-8")
        val request = Request.Builder().url("http://$host:$port/scale$q").get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null
            else response.body?.string()?.let { parseScale(JSONObject(it)) }
        }
    }.onFailure { Log.w(TAG, "scale fetch from $host:$port failed", it) }.getOrNull()

    fun setScale(host: String, port: Int, target: String, percent: Int, id: String = ""): ScaleState? =
        post(host, port, "/scale", JSONObject()
            .put("action", "set").put("target", target)
            .put("percent", percent).put("id", id))?.let { parseScale(it) }

    fun adjustScale(host: String, port: Int, target: String, delta: Int, id: String = ""): ScaleState? =
        post(host, port, "/scale", JSONObject()
            .put("action", "adjust").put("target", target)
            .put("delta", delta).put("id", id))?.let { parseScale(it) }

    fun resetScale(host: String, port: Int, target: String, id: String = ""): ScaleState? =
        post(host, port, "/scale", JSONObject()
            .put("action", "reset").put("target", target).put("id", id))?.let { parseScale(it) }

    private fun parseScale(o: JSONObject): ScaleState = ScaleState(
        globalPercent = o.optInt("globalZoom", 0),
        channelPercent = o.optInt("channelZoom", 0),
        hasChannelOverride = o.optBoolean("hasChannelOverride"),
        effectivePercent = o.optInt("effectiveZoom", 0),
        activeKind = o.optString("activeKind", ""),
        activeId = o.optString("activeId", ""),
    )

    /** JSON null must read as null, not as the text "null". */
    private fun JSONObject.optStrOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).ifBlank { null }

    private fun JSONObject.toSimple(): SimpleResult = SimpleResult(
        ok = optBoolean("ok", true),
        error = optStrOrNull("error"),
        message = optStrOrNull("message"),
        method = optStrOrNull("method"),
        channels = optInt("channels", 0),
        source = optStrOrNull("source"),
    )

    private fun parseNow(o: JSONObject): IptvNow = IptvNow(
        active = o.optBoolean("active"),
        kind = o.optString("kind"),
        id = o.optString("id"),
        title = o.optString("title"),
        state = o.optString("state", "idle"),
        error = o.optStrOrNull("error"),
        codecWarning = o.optString("codecWarning"),
        mediaPath = o.optString("mediaPath"),
        message = o.optString("message"),
        source = o.optString("source"),
        sourceIndex = o.optInt("sourceIndex"),
        sourceCount = o.optInt("sourceCount"),
        auto = o.optBoolean("auto", true),
        sources = parseIptvSources(o.optJSONArray("sources")),
    )

    private fun parseChannel(o: JSONObject): IptvChannel {
        fun list(key: String): List<String> {
            val arr = o.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { arr.optString(it).ifBlank { null } }
        }
        return IptvChannel(
            id = o.optString("id"),
            name = o.optString("name"),
            country = o.optString("country"),
            countryName = o.optString("countryName"),
            categories = list("categories"),
            logo = o.optString("logo"),
            group = o.optString("group"),
            source = o.optString("source"),
            website = o.optString("website"),
            streamCount = o.optInt("streamCount"),
            languages = list("languages"),
            isMy = o.optBoolean("isMy"),
        )
    }

    private fun parseFacets(o: JSONObject, key: String): List<IptvFacet> {
        val arr = o.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val e = arr.optJSONObject(i) ?: return@mapNotNull null
            IptvFacet(e.optString("id"), e.optString("name"), e.optInt("count"))
        }
    }

    private fun parseMeta(o: JSONObject): IptvMeta {
        val sources = mutableListOf<IptvSource>()
        val sarr = o.optJSONArray("sources") ?: JSONArray()
        for (i in 0 until sarr.length()) {
            val s = sarr.optJSONObject(i) ?: continue
            sources += IptvSource(
                source = s.optString("source"),
                name = s.optString("name"),
                kind = s.optString("kind"),
                url = s.optString("url"),
                channels = s.optInt("channels"),
            )
        }
        val myIds = mutableListOf<String>()
        o.optJSONArray("myIds")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { myIds += it }
        }
        val lastRefresh = if (o.isNull("lastRefresh")) null else o.optDouble("lastRefresh")
            .takeIf { !it.isNaN() && it > 0 }
        return IptvMeta(
            channelCount = o.optInt("channelCount"),
            refreshing = o.optBoolean("refreshing"),
            lastRefreshSec = lastRefresh,
            lastError = o.optStrOrNull("lastError"),
            countries = parseFacets(o, "countries"),
            categories = parseFacets(o, "categories"),
            languages = parseFacets(o, "languages"),
            sources = sources,
            myIds = myIds,
            now = o.optJSONObject("now")?.let { parseNow(it) },
        )
    }

    private companion object {
        const val TAG = "CastPanelIptv"
    }
}
