package app.castpanel.capture

import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * RFC 3640 (MPEG-4 AAC) RTP packetizer, mode=AAC-hbr, one access unit per
 * packet when it fits under the MTU, fragmented otherwise (continuation
 * packets carry AU-headers-length 0). PTS is in 48 kHz ticks.
 *
 * Extracted from AudioCaptureService (WH015 T-02) so JVM unit tests can
 * exercise it without a device. Logic unchanged.
 */
internal class RtpPacketizer(
    ssrc: Int,
    seqStart: Int = Random.nextInt(0, 0xFFFF),
) {
    private val seq = AtomicInteger(seqStart)
    private val ssrcValue = ssrc

    fun packetize(frame: ByteArray, ptsUs: Long, sampleRateHz: Int, send: (ByteArray) -> Unit) {
        val timestamp = ((ptsUs * sampleRateHz / 1_000_000L) and 0xFFFF_FFFFL).toInt()
        var offset = 0
        var first = true
        while (offset < frame.size || first) {
            val withHeader = if (first) 4 else 0
            val capacity = MAX_PAYLOAD - withHeader
            val chunk = minOf(capacity, frame.size - offset)
            val isLast = offset + chunk >= frame.size
            val payloadSize = withHeader + chunk
            val packet = ByteArray(12 + payloadSize)
            packet[0] = 0x80.toByte() // V=2,P=0,X=0,CC=0
            packet[1] = ((if (isLast) 0x80 else 0x00) or RTP_PT).toByte() // M + PT=96
            val s = seq.getAndIncrement() and 0xFFFF
            packet[2] = (s ushr 8).toByte()
            packet[3] = s.toByte()
            packet[4] = (timestamp ushr 24).toByte()
            packet[5] = (timestamp ushr 16).toByte()
            packet[6] = (timestamp ushr 8).toByte()
            packet[7] = timestamp.toByte()
            packet[8] = (ssrcValue ushr 24).toByte()
            packet[9] = (ssrcValue ushr 16).toByte()
            packet[10] = (ssrcValue ushr 8).toByte()
            packet[11] = ssrcValue.toByte()
            var p = 12
            if (first) {
                // AU-headers-length = 16 bits (one AU header follows).
                packet[p++] = 0.toByte()
                packet[p++] = 16.toByte()
                // AU header: AU-index(3)=0, AU-size(13)=frame size.
                val auSize = frame.size and 0x1FFF
                packet[p++] = (auSize ushr 8).toByte() // index bits are the top 3, size low 13
                packet[p++] = auSize.toByte()
            }
            System.arraycopy(frame, offset, packet, p, chunk)
            send(packet)
            offset += chunk
            first = false
            if (isLast) break
        }
    }

    companion object {
        internal const val RTP_PT = 96
        internal const val MAX_PAYLOAD = 1400
    }
}
