package app.castpanel.data

import android.content.Context

data class StoredReceiver(
    val token: String,
    val host: String,
    val port: Int,
    val name: String,
)

/**
 * Persists the pairing token + last receiver address across app restarts
 * (M1 acceptance: "token survives restart"). Plain private preferences in
 * M1; PLAN.md §5.1 puts encrypted storage in the M3 hardening pass.
 */
class TokenStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("castpanel_prefs", Context.MODE_PRIVATE)

    fun load(): StoredReceiver? {
        val token = prefs.getString(KEY_TOKEN, null) ?: return null
        val host = prefs.getString(KEY_HOST, null) ?: return null
        return StoredReceiver(
            token = token,
            host = host,
            port = prefs.getInt(KEY_PORT, 8787),
            name = prefs.getString(KEY_NAME, "Receiver") ?: "Receiver",
        )
    }

    fun save(receiver: StoredReceiver) {
        prefs.edit()
            .putString(KEY_TOKEN, receiver.token)
            .putString(KEY_HOST, receiver.host)
            .putInt(KEY_PORT, receiver.port)
            .putString(KEY_NAME, receiver.name)
            .apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val KEY_TOKEN = "token"
        const val KEY_HOST = "host"
        const val KEY_PORT = "port"
        const val KEY_NAME = "name"
    }
}
