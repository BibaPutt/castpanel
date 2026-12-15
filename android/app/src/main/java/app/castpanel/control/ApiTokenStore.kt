package app.castpanel.control

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import java.security.SecureRandom

private val Context.phoneApiDataStore: DataStore<Preferences> by preferencesDataStore(name = "phone_api")

/** 32 random bytes as lowercase hex (64 chars). Pure; unit-tested (T-04). */
internal fun generateApiToken(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
}

/**
 * Per-install bearer token for the loopback phone API (WH016 B1), stored in
 * DataStore. Generated once on first use. The harness reads it (debug build)
 * via run-as from files/datastore/phone_api.preferences_pb.
 */
internal class ApiTokenStore(context: Context) {

    private val dataStore = context.applicationContext.phoneApiDataStore

    suspend fun getOrCreate(): String {
        val existing = dataStore.data.first()[KEY_TOKEN]
        if (!existing.isNullOrBlank()) return existing
        val created = generateApiToken()
        dataStore.edit { it[KEY_TOKEN] = created }
        return created
    }

    companion object {
        private val KEY_TOKEN = stringPreferencesKey("api_token")
    }
}

/** Constant-time bearer check (T-04). [header] is the raw Authorization value. */
internal fun authorized(header: String?, token: String): Boolean {
    if (header.isNullOrBlank() || token.isBlank()) return false
    val expected = "Bearer $token".toByteArray(Charsets.UTF_8)
    val actual = header.toByteArray(Charsets.UTF_8)
    return java.security.MessageDigest.isEqual(actual, expected)
}
