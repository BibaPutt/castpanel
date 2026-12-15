package app.castpanel.data

import android.content.Context

/**
 * WH018 B1/B3 persisted casting preferences (same private-preferences file
 * as the other settings; survives reinstalls that keep data):
 *  - the per-app cast whitelist ("Cast these apps only"),
 *  - the "mute phone media while casting" toggle,
 *  - the exact pre-cast STREAM_MUSIC index for crash-safe restore.
 *
 * First run (key absent): whitelist defaults to BitChord only. An explicitly
 * stored EMPTY set means the user picked nothing -> cast is refused.
 */
class WhitelistStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun whitelist(): Set<String> {
        if (!prefs.contains(KEY_WHITELIST)) return setOf(BITCHORD_PACKAGE)
        return prefs.getStringSet(KEY_WHITELIST, emptySet()) ?: emptySet()
    }

    fun setWhitelist(packages: Set<String>) {
        prefs.edit().putStringSet(KEY_WHITELIST, packages).apply()
    }

    var mutePhoneMediaWhileCasting: Boolean
        get() = prefs.getBoolean(KEY_MUTE_PHONE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_MUTE_PHONE, value).apply()
        }

    /** Exact STREAM_MUSIC index saved before muting; null when not saved. */
    var savedMusicVolume: Int?
        get() = if (prefs.contains(KEY_SAVED_VOLUME)) prefs.getInt(KEY_SAVED_VOLUME, -1) else null
        set(value) {
            val e = prefs.edit()
            if (value == null) e.remove(KEY_SAVED_VOLUME) else e.putInt(KEY_SAVED_VOLUME, value)
            e.apply()
        }

    companion object {
        const val PREFS_NAME = "castpanel_settings"
        const val BITCHORD_PACKAGE = "com.music.bitchord"

        private const val KEY_WHITELIST = "whitelist_packages"
        private const val KEY_MUTE_PHONE = "mute_phone_media"
        private const val KEY_SAVED_VOLUME = "saved_music_volume"
    }
}
