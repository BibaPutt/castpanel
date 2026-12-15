package app.castpanel.capture

/**
 * WH015 §3 / WH016 A3 live-state machine (T-14).
 *
 * "Live" may be shown only when BOTH hold: the Pi answered RTSP PLAY with
 * 200 ([onPlayConfirmed]) AND at least one RTP packet was sent on that
 * session ([onPacketSent]). Any session loss ([onSessionLost]: connect
 * failure or dropped PLAY session) or teardown ([onCleanup]: stop,
 * projection onStop, service destroy) clears both facts, so a stale PLAY
 * ack can never re-light Live after a reconnect without a fresh packet.
 */
internal class LiveGate {

    private var playConfirmed = false
    private var packetSent = false

    var live = false
        private set

    @Synchronized
    fun onPlayConfirmed(): Boolean {
        playConfirmed = true
        return recompute()
    }

    @Synchronized
    fun onPacketSent(): Boolean {
        packetSent = true
        return recompute()
    }

    @Synchronized
    fun onSessionLost() {
        playConfirmed = false
        packetSent = false
        live = false
    }

    @Synchronized
    fun onCleanup() {
        playConfirmed = false
        packetSent = false
        live = false
    }

    private fun recompute(): Boolean {
        live = playConfirmed && packetSent
        return live
    }
}
