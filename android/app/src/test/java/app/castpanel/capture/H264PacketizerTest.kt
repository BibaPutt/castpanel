package app.castpanel.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WH020 V03: RFC 3984 single-NAL / FU-A packetization, marker semantics. */
class H264PacketizerTest {

    private fun packetize(
        p: H264Packetizer,
        nals: List<ByteArray>,
        ts90k: Long = 9000,
    ): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        p.packetizeAU(nals, ts90k) { out.add(it) }
        return out
    }

    private fun seqOf(pkt: ByteArray): Int = ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)
    private fun markerOf(pkt: ByteArray): Boolean = pkt[1].toInt() and 0x80 != 0
    private fun ptOf(pkt: ByteArray): Int = pkt[1].toInt() and 0x7F

    @Test
    fun `small NAL sent as single packet with PT96 and marker on last NAL`() {
        val sps = byteArrayOf(0x67, 1, 2, 3)
        val slice = byteArrayOf(0x41, 9, 9)
        val pkts = packetize(H264Packetizer(7, seqStart = 100), listOf(sps, slice))
        assertEquals(2, pkts.size)
        assertEquals(96, ptOf(pkts[0]))
        assertEquals(96, ptOf(pkts[1]))
        assertTrue(!markerOf(pkts[0]))
        assertTrue(markerOf(pkts[1]))
        assertEquals(100, seqOf(pkts[0]))
        assertEquals(101, seqOf(pkts[1]))
        // single-NAL payload is the NAL verbatim after the 12-byte header
        assertArrayEquals(sps, pkts[0].copyOfRange(12, pkts[0].size))
        assertArrayEquals(slice, pkts[1].copyOfRange(12, pkts[1].size))
    }

    @Test
    fun `large IDR fragmented as FU-A with start end bits and single marker at end`() {
        val idr = ByteArray(5000) { (it % 251).toByte() }
        idr[0] = 0x65 // forbidden=0, nal_ref_idc=3 (011), type=5
        val pkts = packetize(H264Packetizer(7, seqStart = 0), listOf(idr))
        // payload after header byte: 4999 bytes, FU payload max 1386
        assertEquals(4, pkts.size)
        pkts.forEachIndexed { i, pkt ->
            val fuInd = pkt[12].toInt() and 0xFF
            val fuHdr = pkt[13].toInt() and 0xFF
            assertEquals(28, fuInd and 0x1F)
            assertEquals(0x60, fuInd and 0x60)
            assertEquals(5, fuHdr and 0x1F)
            if (i == 0) assertTrue("first fragment S bit", fuHdr and 0x80 != 0)
            if (i == pkts.lastIndex) assertTrue("last fragment E bit", fuHdr and 0x40 != 0)
            assertEquals("marker only on final packet", i == pkts.lastIndex, markerOf(pkt))
            assertTrue("packet within budget", pkt.size <= H264Packetizer.MAX_PACKET)
        }
        // reassembled payload (skip NAL header byte, carried by FU headers)
        val reassembled = pkts.fold(ByteArray(0)) { acc, pkt -> acc + pkt.copyOfRange(14, pkt.size) }
        assertArrayEquals(idr.copyOfRange(1, idr.size), reassembled)
    }

    @Test
    fun `PPS type 8 survives FU-A type masking`() {
        val pps = ByteArray(3000) { 0x55 }
        pps[0] = 0x68 // type 8
        val pkts = packetize(H264Packetizer(7, seqStart = 0), listOf(pps))
        assertTrue(pkts.size > 1)
        val fuHdr = pkts[0][13].toInt() and 0xFF
        assertEquals(8, fuHdr and 0x1F)
    }

    @Test
    fun `timestamp bytes are big-endian 90kHz`() {
        val pkts = packetize(H264Packetizer(7, seqStart = 0), listOf(byteArrayOf(0x41, 1)), ts90k = 0x01020304)
        val ts = pkts[0]
        assertEquals(0x01, ts[4].toInt() and 0xFF)
        assertEquals(0x02, ts[5].toInt() and 0xFF)
        assertEquals(0x03, ts[6].toInt() and 0xFF)
        assertEquals(0x04, ts[7].toInt() and 0xFF)
    }

    @Test
    fun `empty NALs are skipped without marker`() {
        val pkts = packetize(H264Packetizer(7, seqStart = 0), listOf(ByteArray(0)))
        assertTrue(pkts.isEmpty())
    }
}
