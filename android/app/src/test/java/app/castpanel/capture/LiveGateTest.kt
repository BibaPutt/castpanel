package app.castpanel.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WH016 A3 / T-14: live only after PLAY ack AND first RTP; cleared on drop/cleanup. */
class LiveGateTest {

    @Test
    fun `starts not live`() {
        assertFalse(LiveGate().live)
    }

    @Test
    fun `PLAY ack alone is not live`() {
        val gate = LiveGate()
        assertFalse(gate.onPlayConfirmed())
        assertFalse(gate.live)
    }

    @Test
    fun `packet alone is not live`() {
        val gate = LiveGate()
        assertFalse(gate.onPacketSent())
        assertFalse(gate.live)
    }

    @Test
    fun `PLAY ack then packet goes live`() {
        val gate = LiveGate()
        gate.onPlayConfirmed()
        assertTrue(gate.onPacketSent())
        assertTrue(gate.live)
    }

    @Test
    fun `packet then PLAY ack goes live`() {
        val gate = LiveGate()
        gate.onPacketSent()
        assertTrue(gate.onPlayConfirmed())
        assertTrue(gate.live)
    }

    @Test
    fun `session lost clears live and both facts`() {
        val gate = LiveGate()
        gate.onPlayConfirmed()
        gate.onPacketSent()
        assertTrue(gate.live)
        gate.onSessionLost()
        assertFalse(gate.live)
        // A fresh packet without a fresh PLAY ack must NOT relight live.
        assertFalse(gate.onPacketSent())
        // Fresh PLAY ack + fresh packet relights (reconnect path).
        assertTrue(gate.onPlayConfirmed())
        assertTrue(gate.live)
    }

    @Test
    fun `cleanup clears live and both facts`() {
        val gate = LiveGate()
        gate.onPlayConfirmed()
        gate.onPacketSent()
        gate.onCleanup()
        assertFalse(gate.live)
        assertFalse(gate.onPlayConfirmed())
        assertTrue(gate.onPacketSent())
    }

    @Test
    fun `repeated packets stay live without new PLAY ack`() {
        val gate = LiveGate()
        gate.onPlayConfirmed()
        gate.onPacketSent()
        repeat(100) { assertTrue(gate.onPacketSent()) }
        assertTrue(gate.live)
    }
}
