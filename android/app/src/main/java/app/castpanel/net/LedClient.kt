package app.castpanel.net

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class LedStatus(
    val enabled: Boolean = false,
    val mode: String = "manual",
    val channels: List<String> = listOf("red", "green", "blue"),
    val brightness: Int = 30,
    val speed: Int = 50,
    val sensitivity: Int = 50,
    val driverOK: Boolean = false,
    val soundActive: Boolean = false,
    val running: Boolean = false,
    val lastError: String? = null,
    val pins: Map<String, Int> = emptyMap(),
    val updatedAt: Double? = null,
    val colorR: Int = 100,
    val colorG: Int = 100,
    val colorB: Int = 100,
)

class LedClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build(),
) {
    fun fetchStatus(host: String, port: Int): LedStatus? =
        runCatching {
            val request = Request.Builder()
                .url("http://$host:$port/led").get().build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null
                else response.body?.string()?.let { parseStatus(JSONObject(it)) }
            }
        }.onFailure { Log.w(TAG, "led status from $host:$port failed", it) }.getOrNull()

    fun postLed(host: String, port: Int, body: JSONObject): LedStatus? =
        runCatching {
            val request = Request.Builder()
                .url("http://$host:$port/led")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null
                else response.body?.string()?.let { parseStatus(JSONObject(it)) }
            }
        }.onFailure { Log.w(TAG, "led post to $host:$port failed", it) }.getOrNull()

    private fun parseStatus(o: JSONObject): LedStatus {
        val channels = mutableListOf<String>()
        val arr = o.optJSONArray("channels") ?: JSONArray()
        for (i in 0 until arr.length()) channels.add(arr.optString(i))
        val pins = mutableMapOf<String, Int>()
        val po = o.optJSONObject("pins")
        po?.keys()?.forEach { k -> pins[k] = po.optInt(k) }
        return LedStatus(
            enabled = o.optBoolean("enabled"),
            mode = o.optString("mode", "manual"),
            channels = if (channels.isEmpty()) listOf("red", "green", "blue") else channels,
            brightness = o.optInt("brightness"),
            speed = o.optInt("speed"),
            sensitivity = o.optInt("sensitivity"),
            driverOK = o.optBoolean("driverOK"),
            soundActive = o.optBoolean("soundActive"),
            running = o.optBoolean("running"),
            lastError = if (o.isNull("lastError")) null else o.optString("lastError"),
            pins = pins,
            updatedAt = if (o.isNull("updatedAt")) null else o.optDouble("updatedAt"),
            colorR = o.optInt("colorR", 100),
            colorG = o.optInt("colorG", 100),
            colorB = o.optInt("colorB", 100),
        )
    }

    private companion object {
        const val TAG = "CastPanelLed"
    }
}
