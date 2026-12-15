package app.castpanel.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WH015 T-05 (capability matrix) + T-06 (backoff sequence). */
class LaneCapabilityTest {

    @Test
    fun `API 26 and 28 - audio lane unavailable with reason`() {
        assertEquals("System audio (Lane B) requires Android 10+.", LaneCapability.audioLaneUnavailableReason(26))
        assertEquals("System audio (Lane B) requires Android 10+.", LaneCapability.audioLaneUnavailableReason(28))
        assertFalse(LaneCapability.audioLaneAvailable(28))
    }

    @Test
    fun `API 29 to 36 - audio lane available`() {
        assertNull(LaneCapability.audioLaneUnavailableReason(29))
        assertNull(LaneCapability.audioLaneUnavailableReason(30))
        assertNull(LaneCapability.audioLaneUnavailableReason(35))
        assertNull(LaneCapability.audioLaneUnavailableReason(36))
        assertTrue(LaneCapability.audioLaneAvailable(29))
        assertTrue(LaneCapability.audioLaneAvailable(36))
    }

    @Test
    fun `notification permission required from API 33`() {
        assertFalse(LaneCapability.notificationsRequired(26))
        assertFalse(LaneCapability.notificationsRequired(32))
        assertTrue(LaneCapability.notificationsRequired(33))
        assertTrue(LaneCapability.notificationsRequired(36))
    }

    @Test
    fun `backoff sequence 1,2,4,8,16,30,30 seconds`() {
        val expected = listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L, 30000L)
        expected.forEachIndexed { i, ms ->
            assertEquals("failure #${i + 1}", ms, LaneCapability.backoffMs(i + 1))
        }
    }
}
