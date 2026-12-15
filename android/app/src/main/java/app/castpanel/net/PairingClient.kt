package app.castpanel.net

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

sealed class PairResult {
    data class Success(val token: String) : PairResult()
    /** Wrong code, attempts remain. */
    data class WrongCode(val attemptsLeft: Int) : PairResult()
    /** Locked out after 3 wrong codes (receiverd side, PLAN.md §5.2). */
    data class Locked(val retryAfterSec: Int) : PairResult()
    data class Failed(val message: String) : PairResult()
}

/** HTTP pairing against receiverd: POST /pair {code} -> {token} (PLAN.md §7.2). */
class PairingClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build(),
) {
    fun pair(host: String, port: Int, code: String): PairResult {
        return try {
            val body = JSONObject().put("code", code).toString()
                .toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("http://$host:$port/pair")
                .post(body)
                .build()
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(text) }.getOrNull()
                when {
                    response.isSuccessful -> {
                        val token = json?.optString("token").orEmpty()
                        if (token.isNotEmpty()) PairResult.Success(token)
                        else PairResult.Failed("Receiver replied without a token.")
                    }
                    response.code == 429 -> PairResult.Locked(
                        json?.optInt("retryAfterSec", 60) ?: 60,
                    )
                    response.code == 401 -> PairResult.WrongCode(
                        json?.optInt("attemptsLeft", 2) ?: 2,
                    )
                    else -> PairResult.Failed("Pairing failed (HTTP ${response.code}).")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "pair to $host:$port failed", e)
            PairResult.Failed("Could not reach receiver at $host:$port.")
        }
    }

    private companion object {
        const val TAG = "CastPanelPairing"
    }
}
