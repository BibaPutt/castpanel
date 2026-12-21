package app.castpanel.net

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class BtDevice(
    val address: String,
    val name: String,
    val paired: Boolean,
    val connected: Boolean,
)

data class BtStatus(
    val enabled: Boolean = false,
    val busy: String? = null,
    val scanning: Boolean = false,
    val error: String? = null,
    val route: String = "tv",
    val connected: String? = null,
    val battery: Int? = null,
    val adapterPresent: Boolean = false,
    val adapterPowered: Boolean = false,
    val devices: List<BtDevice> = emptyList(),
)

/**
 * Bluetooth audio API on receiverd: GET /bluetooth, POST /bluetooth
 * {action: set_enabled|scan|pair|connect|disconnect|reconnect|forget}.
 * The Pi owns the Bluetooth radio, pairing and audio routing; the phone is
 * only the remote control. Blocking calls — invoke off the main thread.
 */
class BluetoothClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build(),
) {
    fun fetchStatus(host: String, port: Int): BtStatus? =
        runCatching {
            val request = Request.Builder()
                .url("http://$host:$port/bluetooth").get().build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null
                else response.body?.string()?.let { parseStatus(JSONObject(it)) }
            }
        }.onFailure { Log.w(TAG, "bluetooth status from $host:$port failed", it) }.getOrNull()

    fun postAction(host: String, port: Int, body: JSONObject): BtStatus? =
        runCatching {
            val request = Request.Builder()
                .url("http://$host:$port/bluetooth")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null
                else response.body?.string()?.let { parseStatus(JSONObject(it)) }
            }
        }.onFailure { Log.w(TAG, "bluetooth post to $host:$port failed", it) }.getOrNull()

    fun shutdown() {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun JSONObject.optStrOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).ifEmpty { null }

    private fun parseStatus(json: JSONObject): BtStatus {
        val devices = mutableListOf<BtDevice>()
        val arr = json.optJSONArray("devices")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val address = o.optString("address")
                if (address.isBlank()) continue
                devices += BtDevice(
                    address = address,
                    name = o.optString("name").ifBlank { address },
                    paired = o.optBoolean("paired"),
                    connected = o.optBoolean("connected"),
                )
            }
        }
        val adapter = json.optJSONObject("adapter")
        return BtStatus(
            enabled = json.optBoolean("enabled"),
            busy = json.optStrOrNull("busy"),
            scanning = json.optBoolean("scanning"),
            error = json.optStrOrNull("error"),
            route = json.optString("route", "tv"),
            connected = json.optStrOrNull("connected"),
            battery = if (json.isNull("battery")) null else json.optInt("battery"),
            adapterPresent = adapter?.optBoolean("present") ?: false,
            adapterPowered = adapter?.optBoolean("powered") ?: false,
            devices = devices,
        )
    }

    private companion object {
        const val TAG = "CastPanelBluetooth"
    }
}
