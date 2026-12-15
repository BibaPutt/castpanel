package app.castpanel.session

/**
 * Pure transport decision logic (WH018 A1/A4): given the source session's
 * PlaybackState (state + supported-actions mask), decide the exact
 * MediaController.TransportControls call. Keeping it android-free lets JVM
 * tests cover capability gating + toggle semantics (U-policy); the live
 * TransportRemote applies the decision and verifies the state flip.
 *
 * Action bits mirror android.media.session.PlaybackState.ACTION_* values.
 */
internal object TransportPolicy {

    const val ACTION_STOP = 1 shl 0
    const val ACTION_PAUSE = 1 shl 1
    const val ACTION_PLAY = 1 shl 2
    const val ACTION_PLAY_PAUSE = 1 shl 3
    const val ACTION_SKIP_TO_NEXT = 1 shl 4
    const val ACTION_SKIP_TO_PREVIOUS = 1 shl 5
    const val ACTION_SEEK_TO = 1 shl 8

    enum class Call { PLAY, PAUSE, NEXT, PREVIOUS, STOP, UNSUPPORTED }

    // PlaybackState.actions is a Long bitmask on Android; keep Long end-to-end.
    fun canPlay(actionsMask: Long): Boolean =
        actionsMask and ACTION_PLAY.toLong() != 0L || actionsMask and ACTION_PLAY_PAUSE.toLong() != 0L

    fun canPause(actionsMask: Long): Boolean =
        actionsMask and ACTION_PAUSE.toLong() != 0L || actionsMask and ACTION_PLAY_PAUSE.toLong() != 0L

    fun canNext(actionsMask: Long): Boolean = actionsMask and ACTION_SKIP_TO_NEXT.toLong() != 0L

    fun canPrevious(actionsMask: Long): Boolean = actionsMask and ACTION_SKIP_TO_PREVIOUS.toLong() != 0L

    fun canSeek(actionsMask: Long): Boolean = actionsMask and ACTION_SEEK_TO.toLong() != 0L

    fun canStop(actionsMask: Long): Boolean = actionsMask and ACTION_STOP.toLong() != 0L

    /**
     * Decide the call for [action] ("play"/"pause"/"toggle"/"play_pause"/
     * "next"/"previous"/"prev"/"stop"). Toggle follows the CURRENT state:
     * playing -> PAUSE, otherwise PLAY (either bit satisfies the pair when
     * the session only advertises PLAY_PAUSE).
     */
    fun decide(action: String, isPlaying: Boolean, actionsMask: Long): Call = when (action.lowercase()) {
        "play" -> if (canPlay(actionsMask)) Call.PLAY else Call.UNSUPPORTED
        "pause" -> if (canPause(actionsMask)) Call.PAUSE else Call.UNSUPPORTED
        "toggle", "play_pause", "play/pause" ->
            if (isPlaying) {
                if (canPause(actionsMask)) Call.PAUSE else Call.UNSUPPORTED
            } else {
                if (canPlay(actionsMask)) Call.PLAY else Call.UNSUPPORTED
            }
        "next", "skip_to_next" -> if (canNext(actionsMask)) Call.NEXT else Call.UNSUPPORTED
        "previous", "prev", "skip_to_previous" ->
            if (canPrevious(actionsMask)) Call.PREVIOUS else Call.UNSUPPORTED
        "stop" -> if (canStop(actionsMask)) Call.STOP else Call.UNSUPPORTED
        else -> Call.UNSUPPORTED
    }

    /** Expected playback-state category after a call (for verify-by-reread). */
    fun expectedIsPlaying(call: Call, wasPlaying: Boolean): Boolean? = when (call) {
        Call.PLAY -> true
        Call.PAUSE, Call.STOP -> false
        else -> null // NEXT/PREVIOUS: state category is not a valid check
    }
}
