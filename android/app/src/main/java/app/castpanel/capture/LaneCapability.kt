package app.castpanel.capture

/**
 * Pure capability/backoff rules for Lane B (WH015 T-05 / T-06), extracted so
 * JVM unit tests can assert the matrix without a device. Call sites keep
 * their existing user-facing text where it differs from [audioLaneUnavailableReason].
 */
internal object LaneCapability {

    /** Exact service error shown when Lane B is unavailable on [api], or null when available. */
    fun audioLaneUnavailableReason(api: Int): String? =
        if (api < 29) "System audio (Lane B) requires Android 10+." else null

    fun audioLaneAvailable(api: Int): Boolean = api >= 29

    /** POST_NOTIFICATIONS must be requested at runtime from API 33. */
    fun notificationsRequired(api: Int): Boolean = api >= 33

    /**
     * Reconnect backoff in ms for the [failureCount]-th consecutive failure
     * (1-based): 1s, 2s, 4s, 8s, 16s, 30s, 30s, … Reset to 0 on success.
     */
    fun backoffMs(failureCount: Int): Long {
        require(failureCount >= 1) { "failureCount is 1-based" }
        val seconds = BACKOFF_SECONDS[minOf(failureCount - 1, BACKOFF_SECONDS.lastIndex)]
        return seconds * 1000L
    }

    private val BACKOFF_SECONDS = intArrayOf(1, 2, 4, 8, 16, 30)
}
