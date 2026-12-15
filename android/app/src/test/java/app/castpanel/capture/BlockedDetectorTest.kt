package app.castpanel.capture

import org.junit.Assert.assertEquals
import org.junit.Test

/** WH019 T7 / I07: playing-but-silent becomes BLOCKED after 3 s (pure). */
class BlockedDetectorTest {

    @Test
    fun `silent while playing - SILENT then BLOCKED at limit`() {
        val d = BlockedDetector()
        assertEquals(BlockedDetector.Verdict.SILENT, d.onSample(0, true, 1000))
        assertEquals(BlockedDetector.Verdict.SILENT, d.onSample(0, true, 3999))
        assertEquals(BlockedDetector.Verdict.BLOCKED, d.onSample(0, true, 4000))
        assertEquals(BlockedDetector.Verdict.BLOCKED, d.onSample(2, true, 9000))
    }

    @Test
    fun `loud sample clears verdict and restarts timer`() {
        val d = BlockedDetector()
        d.onSample(0, true, 0)
        assertEquals(BlockedDetector.Verdict.BLOCKED, d.onSample(0, true, 3000))
        assertEquals(BlockedDetector.Verdict.OK, d.onSample(5000, true, 3100))
        assertEquals(BlockedDetector.Verdict.SILENT, d.onSample(0, true, 3200))
        assertEquals(BlockedDetector.Verdict.BLOCKED, d.onSample(0, true, 6200))
    }

    @Test
    fun `paused session is legitimately silent and resets`() {
        val d = BlockedDetector()
        d.onSample(0, true, 0)
        assertEquals(BlockedDetector.Verdict.OK, d.onSample(0, false, 5000))
        // after resume, the 3 s window starts fresh
        assertEquals(BlockedDetector.Verdict.SILENT, d.onSample(0, true, 6000))
        assertEquals(BlockedDetector.Verdict.BLOCKED, d.onSample(0, true, 9000))
    }

    @Test
    fun `peak at threshold counts as loud`() {
        val d = BlockedDetector()
        assertEquals(
            BlockedDetector.Verdict.OK,
            d.onSample(BlockedDetector.DEFAULT_PEAK_THRESHOLD, true, 0),
        )
        assertEquals(BlockedDetector.DEFAULT_PEAK_THRESHOLD, d.lastPeak)
    }
}
