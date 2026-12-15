package app.castpanel.capture

import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * RFC 3984 H.264 RTP packetizer (WH020 A2 / V03).
 * Pattern reference: RootEncoder H264Packet.kt (Apache-2.0) — see
 * third_party/NOTICE.md. Reimplemented here against RFC 3984, no files copied.
 *
 * One access unit in, NAL units out: a NAL that fits the MTU budget goes as a
 * single-NAL packet; larger NALs are fragmented with FU-A (S/E bits). The RTP
 * marker bit is set ONLY on the last packet of the access unit (which is the
 * last packet of its last NAL). Input NALs carry NO Annex-B start codes.
 */
internal class H264Packetizer(
    private val ssrcValue: Int,
    seqStart: Int = Random.nextInt(0, 0xFFFF),
) {
    private val seq = AtomicInteger(seqStart)

    /** Packetize one access unit; returns the number of RTP packets emitted. */
    fun packetizeAU(nals: List<ByteArray>, ts90k: Long, send: (ByteArray) -> Unit): Int {
        var sent = 0
        val total = nals.size
        nals.forEachIndexed { index, nal ->
            val isLastNal = index == total - 1
            if (nal.isEmpty()) return@forEachIndexed
            if (nal.size <= SINGLE_MAX) {
                send(packet(nal, 0, nal.size, ts90k, marker = isLastNal))
                sent++
            } else {
                // RFC 3984: NAL type is 5 bits (0x1F); the NAL header byte is
                // carried by the FU indicator + first FU header, so fragment
                // payloads start AFTER it (offset 1) and the depacketizer
                // reconstructs it. PPS is type 8 — masking with 0x07 breaks it.
                val type = nal[0].toInt() and 0x1F
                val fuIndicator = ((nal[0].toInt() and 0x60) or 28).toByte()
                var offset = 1
                var first = true
                while (offset < nal.size) {
                    val chunk = minOf(FU_PAYLOAD_MAX, nal.size - offset)
                    val isLast = offset + chunk >= nal.size
                    val header = byteArrayOf(
                        fuIndicator,
                        (((if (first) 0x80 else 0) or (if (isLast) 0x40 else 0)) or type).toByte(),
                    )
                    val frag = ByteArray(2 + chunk)
                    header.copyInto(frag)
                    System.arraycopy(nal, offset, frag, 2, chunk)
                    send(packet(frag, 0, frag.size, ts90k, marker = isLastNal && isLast))
                    sent++
                    offset += chunk
                    first = false
                }
            }
        }
        return sent
    }

    private fun packet(payload: ByteArray, off: Int, len: Int, ts90k: Long, marker: Boolean): ByteArray {
        val packet = ByteArray(12 + len)
        packet[0] = 0x80.toByte() // V=2,P=0,X=0,CC=0
        packet[1] = ((if (marker) 0x80 else 0) or RTP_PT).toByte()
        val s = seq.getAndIncrement() and 0xFFFF
        packet[2] = (s ushr 8).toByte()
        packet[3] = s.toByte()
        val ts = (ts90k and 0xFFFF_FFFFL).toInt()
        packet[4] = (ts ushr 24).toByte()
        packet[5] = (ts ushr 16).toByte()
        packet[6] = (ts ushr 8).toByte()
        packet[7] = ts.toByte()
        packet[8] = (ssrcValue ushr 24).toByte()
        packet[9] = (ssrcValue ushr 16).toByte()
        packet[10] = (ssrcValue ushr 8).toByte()
        packet[11] = ssrcValue.toByte()
        System.arraycopy(payload, off, packet, 12, len)
        return packet
    }

    companion object {
        internal const val RTP_PT = 96
        /** Whole RTP packet budget incl. the 12-byte header. */
        internal const val MAX_PACKET = 1400
        /** Largest NAL sent as a single-NAL packet (no FU headers). */
        internal const val SINGLE_MAX = MAX_PACKET - 12
        /** Largest FU-A fragment payload beside the 2-byte FU header. */
        internal const val FU_PAYLOAD_MAX = MAX_PACKET - 12 - 2
    }
}
