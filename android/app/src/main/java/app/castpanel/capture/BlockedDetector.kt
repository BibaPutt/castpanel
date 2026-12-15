package app.castpanel.capture

/**
 * Silence-vs-blocked state machine (WH019 T7 / I07).
 *
 * The monitored app claims PLAYING but captured PCM stays at peak ~0:
 * after [silenceLimitMs] of that, the app is reported BLOCKED ("does not
 * allow capture" — ALLOW_CAPTURE_BY_SYSTEM denial, DRM, FLAG_SECURE) and
 * the cast must never show green. A paused session is legitimately silent
 * and resets the timer; any loud sample clears the verdict.
 *
 * Pure and clock-injected so JVM tests can drive it deterministically.
 */
internal class BlockedDetector(
    private val silenceLimitMs: Long = DEFAULT_SILENCE_MS,
    private val peakThreshold: Int = DEFAULT_PEAK_THRESHOLD,
) {
    enum class Verdict { OK, SILENT, BLOCKED }

    private var lastLoudMs: Long = -1L
    private var trackingSinceMs: Long = -1L

    /** Latest observed peak (surfaced in the diag line / /status). */
    var lastPeak: Int = 0
        private set

    fun onSample(peak: Int, sessionPlaying: Boolean, nowMs: Long): Verdict {
        lastPeak = peak
        if (!sessionPlaying) {
            lastLoudMs = -1L
            trackingSinceMs = -1L
            return Verdict.OK
        }
        if (peak >= peakThreshold) {
            lastLoudMs = nowMs
            trackingSinceMs = -1L
            return Verdict.OK
        }
        if (trackingSinceMs < 0L) trackingSinceMs = nowMs
        val quietFor = nowMs - trackingSinceMs
        return if (quietFor >= silenceLimitMs) Verdict.BLOCKED else Verdict.SILENT
    }

    fun reset() {
        lastLoudMs = -1L
        trackingSinceMs = -1L
        lastPeak = 0
    }

    companion object {
        const val DEFAULT_SILENCE_MS = 3_000L
        const val DEFAULT_PEAK_THRESHOLD = 24
    }
}
