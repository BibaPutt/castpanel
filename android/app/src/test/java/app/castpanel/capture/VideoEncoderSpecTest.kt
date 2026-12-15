package app.castpanel.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WH020 V05: cap math (even dims, 1280x1080 bound) + ptsUs -> 90kHz. */
class VideoEncoderSpecTest {

    @Test
    fun `portrait phone capped by height preserving aspect`() {
        // 1080x2400: scale = 1080/2400 = 0.45 -> 486x1080
        assertEquals(486 to 1080, VideoEncoderSpec.capSize(1080, 2400))
    }

    @Test
    fun `within-cap size passes through with even dims`() {
        assertEquals(1280 to 720, VideoEncoderSpec.capSize(1280, 720))
        val (w, h) = VideoEncoderSpec.capSize(1279, 719)
        assertEquals(0, w % 2)
        assertEquals(0, h % 2)
        assertTrue(w <= 1279 && h <= 719)
    }

    @Test
    fun `oversize landscape capped by width`() {
        val (w, h) = VideoEncoderSpec.capSize(2560, 1440)
        assertEquals(1280, w) // MAX_WIDTH landscape cap (field retune)
        assertTrue(h <= 1080)
        assertEquals(0, h % 2)
    }

    @Test
    fun `degenerate input falls back to 320x240`() {
        assertEquals(320 to 240, VideoEncoderSpec.capSize(0, 0))
        assertEquals(320 to 240, VideoEncoderSpec.capSize(-5, 100))
    }

    @Test
    fun `ptsUsTo90k converts microseconds to 90kHz ticks`() {
        assertEquals(0L, VideoEncoderSpec.ptsUsTo90k(0))
        assertEquals(90L, VideoEncoderSpec.ptsUsTo90k(1000))
        assertEquals(90000L, VideoEncoderSpec.ptsUsTo90k(1_000_000))
        assertEquals(2999L, VideoEncoderSpec.ptsUsTo90k(33_333)) // floor(33333*90/1000)
    }

    @Test
    fun `specFor clamps bitrate and defaults to baseline 30fps`() {
        val spec = VideoEncoderSpec.specFor(1080, 2400)
        assertEquals(486, spec.width)
        assertEquals(1080, spec.height)
        assertEquals(30, spec.fps)
        assertEquals(1, spec.profile)
        assertEquals(VideoEncoderSpec.MAX_BITRATE_BPS, VideoEncoderSpec.specFor(800, 600, Int.MAX_VALUE).bitrateBps)
        assertEquals(1_000_000, VideoEncoderSpec.specFor(800, 600, 5).bitrateBps)
    }
}
