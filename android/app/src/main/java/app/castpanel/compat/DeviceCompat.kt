package app.castpanel.compat

/**
 * Pure Android version compatibility matrix (JVM-testable).
 * minSdk is 26 (Android 8.0). Android 11 is API 30.
 *
 * Android 11 notes verified in the manifest/code:
 *  - cleartext LAN HTTP allowed (android:usesCleartextTraffic="true")
 *  - package visibility for the app whitelist declared via <queries>
 *  - PendingIntent uses FLAG_IMMUTABLE (required from API 31, ready)
 *  - foreground media-projection service type starts at API 29
 *  - notification runtime permission is only asked from API 33
 *  - MediaProjectionConfig is only used from API 34
 */
data class DeviceCompatReport(
    val apiLevel: Int,
    val release: String,
    val supported: Boolean,
    val audioCast: Boolean,
    val screenCast: Boolean,
    val liveTv: Boolean,
    val notificationsPermission: Boolean,
    val packageVisibilityQueries: Boolean,
    val notes: List<String>,
)

object DeviceCompat {
    const val MIN_SDK = 26
    const val ANDROID_11_API = 30
    const val ANDROID_13_API = 33

    fun check(apiLevel: Int, release: String = ""): DeviceCompatReport {
        val supported = apiLevel >= MIN_SDK
        val audio = apiLevel >= 29
        val screen = apiLevel >= 26
        val live = apiLevel >= 26
        val notifications = apiLevel >= ANDROID_13_API
        val queries = apiLevel >= ANDROID_11_API
        val notes = buildList {
            if (!supported) {
                add("This Android version is older than 8.0 (API 26) and is not supported.")
            }
            if (apiLevel == ANDROID_11_API) {
                add("Android 11 check: package visibility is enabled by the manifest <queries> entry, and LAN http:// control works.")
            }
            if (!audio) {
                add("Phone audio cast and system audio need Android 10 (API 29) or newer; pairing, links, Live TV and movies still work.")
            }
            if (notifications) {
                add("Android 13+: allow notifications when asked so casting status stays visible.")
            }
        }
        return DeviceCompatReport(
            apiLevel = apiLevel,
            release = release,
            supported = supported,
            audioCast = audio,
            screenCast = screen,
            liveTv = live,
            notificationsPermission = notifications,
            packageVisibilityQueries = queries,
            notes = notes,
        )
    }
}
