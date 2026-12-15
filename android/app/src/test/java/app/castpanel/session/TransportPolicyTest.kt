package app.castpanel.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** WH018 A1/A4: capability gating + toggle semantics (pure). */
class TransportPolicyTest {

    private val playPauseOnly = TransportPolicy.ACTION_PLAY_PAUSE.toLong()
    private val playOnly = TransportPolicy.ACTION_PLAY.toLong()
    private val pauseOnly = TransportPolicy.ACTION_PAUSE.toLong()
    private val full = (TransportPolicy.ACTION_PLAY or TransportPolicy.ACTION_PAUSE or
        TransportPolicy.ACTION_PLAY_PAUSE or TransportPolicy.ACTION_SKIP_TO_NEXT or
        TransportPolicy.ACTION_SKIP_TO_PREVIOUS or TransportPolicy.ACTION_SEEK_TO or
        TransportPolicy.ACTION_STOP).toLong()

    @Test
    fun `toggle follows current state`() {
        assertEquals(TransportPolicy.Call.PAUSE, TransportPolicy.decide("toggle", true, full))
        assertEquals(TransportPolicy.Call.PLAY, TransportPolicy.decide("toggle", false, full))
        assertEquals(TransportPolicy.Call.PAUSE, TransportPolicy.decide("play_pause", true, playPauseOnly))
        assertEquals(TransportPolicy.Call.PLAY, TransportPolicy.decide("play_pause", false, playPauseOnly))
    }

    @Test
    fun `play_pause bit alone satisfies both directions`() {
        assertEquals(TransportPolicy.Call.PLAY, TransportPolicy.decide("play", false, playPauseOnly))
        assertEquals(TransportPolicy.Call.PAUSE, TransportPolicy.decide("pause", true, playPauseOnly))
    }

    @Test
    fun `missing capability bit is UNSUPPORTED never a guess`() {
        assertEquals(TransportPolicy.Call.UNSUPPORTED, TransportPolicy.decide("play", false, pauseOnly))
        assertEquals(TransportPolicy.Call.UNSUPPORTED, TransportPolicy.decide("pause", true, playOnly))
        assertEquals(TransportPolicy.Call.UNSUPPORTED, TransportPolicy.decide("next", true, playPauseOnly))
        assertEquals(TransportPolicy.Call.UNSUPPORTED, TransportPolicy.decide("stop", true, playPauseOnly))
        assertEquals(TransportPolicy.Call.UNSUPPORTED, TransportPolicy.decide("bogus", true, full))
    }

    @Test
    fun `next previous stop map directly when advertised`() {
        assertEquals(TransportPolicy.Call.NEXT, TransportPolicy.decide("next", true, full))
        assertEquals(TransportPolicy.Call.PREVIOUS, TransportPolicy.decide("previous", true, full))
        assertEquals(TransportPolicy.Call.PREVIOUS, TransportPolicy.decide("prev", true, full))
        assertEquals(TransportPolicy.Call.STOP, TransportPolicy.decide("stop", true, full))
    }

    @Test
    fun `expectedIsPlaying only for play pause stop`() {
        assertEquals(true, TransportPolicy.expectedIsPlaying(TransportPolicy.Call.PLAY, false))
        assertEquals(false, TransportPolicy.expectedIsPlaying(TransportPolicy.Call.PAUSE, true))
        assertEquals(false, TransportPolicy.expectedIsPlaying(TransportPolicy.Call.STOP, true))
        assertNull(TransportPolicy.expectedIsPlaying(TransportPolicy.Call.NEXT, true))
        assertNull(TransportPolicy.expectedIsPlaying(TransportPolicy.Call.UNSUPPORTED, true))
    }
}
