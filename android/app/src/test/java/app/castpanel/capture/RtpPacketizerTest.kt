package app.castpanel.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** WH015 T-02: RFC 3640 packetizer slicing, marker bit, sequence wrap, property reassembly. */
class RtpPacketizerTest {

    private fun packetize(
        p: RtpPacketizer,
        frame: ByteArray,
        ptsUs: Long = 0,
        rate: Int = 48_000,
    ): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        p.packetize(frame, ptsUs, rate) { out.add(it) }
        return out
    }

    private fun seqOf(pkt: ByteArray): Int = ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)
    private fun markerOf(pkt: ByteArray): Boolean = pkt[1].toInt() and 0x80 != 0

    @Test
    fun `1000-byte payload slicing - first packet carries 4-byte AU header`() {
        val pkts = packetize(RtpPacketizer(ssrc = 7, seqStart = 100), ByteArray(1000) { 0xAB.toByte() })
        // MAX_PAYLOAD=1400 total RTP payload; first chunk = 1400-4 header.
        assertEquals(1, pkts.size)
        assertEquals(12 + 4 + 1000, pkts[0].size)
        assertEquals(0, pkts[0][12].toInt()) // AU-headers-length high byte
        assertEquals(16, pkts[0][13].toInt()) // AU-headers-length = 16
        assertTrue(markerOf(pkts[0]))
        assertEquals(RtpPacketizer.RTP_PT, pkts[0][1].toInt() and 0x7F)
    }

    @Test
    fun `frame larger than MTU fragments with marker only on last`() {
        val pkts = packetize(RtpPacketizer(ssrc = 7, seqStart = 0), ByteArray(5000) { 0x11 })
        assertEquals(4, pkts.size) // 1396 + 1400 + 1400 + 804
        pkts.forEachIndexed { i, pkt ->
            assertEquals("marker[$i]", i == pkts.lastIndex, markerOf(pkt))
        }
        assertEquals(listOf(1400, 1400, 1400, 804), pkts.map { it.size - 12 })
        // continuation packets have no AU header: payload starts right at offset 12
        assertEquals(12 + 1400, pkts[1].size)
    }

    @Test
    fun `sequence numbers contiguous and wrap at 65535 without loss`() {
        val pkts = packetize(RtpPacketizer(ssrc = 1, seqStart = 65534), ByteArray(5000) { 0x22 })
        assertEquals(listOf(65534, 65535, 0, 1), pkts.map { seqOf(it) })
    }

    @Test
    fun `timestamp derived from pts and sample rate`() {
        val pkts = packetize(RtpPacketizer(ssrc = 1, seqStart = 0), ByteArray(10), ptsUs = 250_000, rate = 48_000)
        // 250_000us * 48000 / 1e6 = 12000 ticks
        val ts = ((pkts[0][4].toInt() and 0xFF) shl 24) or ((pkts[0][5].toInt() and 0xFF) shl 16) or
            ((pkts[0][6].toInt() and 0xFF) shl 8) or (pkts[0][7].toInt() and 0xFF)
        assertEquals(12000, ts)
    }

    @Test
    fun `property - random frame sizes 1-to-200000 reassemble byte-identical`() {
        val rnd = Random(42)
        repeat(60) { iter ->
            val size = rnd.nextInt(1, 200_001)
            val frame = ByteArray(size) { rnd.nextInt(256).toByte() }
            val pkts = packetize(RtpPacketizer(ssrc = 9, seqStart = rnd.nextInt(0, 0xFFFF)), frame)
            // sequence contiguous (mod 65536)
            for (i in 1 until pkts.size) {
                assertEquals((seqOf(pkts[i - 1]) + 1) and 0xFFFF, seqOf(pkts[i]))
            }
            assertTrue("last has marker (iter=$iter size=$size)", markerOf(pkts.last()))
            assertTrue("non-last lacks marker (iter=$iter size=$size)", pkts.dropLast(1).none { markerOf(it) })
            // reassemble: strip 12-byte RTP header; strip 4-byte AU header on first packet
            val joined = mutableListOf<Byte>()
            pkts.forEachIndexed { i, pkt ->
                val from = if (i == 0) 16 else 12
                for (b in from until pkt.size) joined.add(pkt[b])
                assertTrue("packet payload <= 1400 (iter=$iter)", pkt.size - 12 <= RtpPacketizer.MAX_PAYLOAD)
            }
            assertArrayEquals("iter=$iter size=$size", frame, joined.toByteArray())
        }
    }
}
