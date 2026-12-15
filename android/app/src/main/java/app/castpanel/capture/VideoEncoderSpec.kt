package app.castpanel.capture

/**
 * Pure video-encoder contract (WH020 A1 / V05). Values mirror the platform
 * constants (kept as literals so JVM unit tests stay android-free):
 * COLOR_FormatSurface = 0x7F000789, AVCProfileBaseline = 1,
 * AVCProfileMain = 2, AVCLevel41 = 4096 (MediaCodecInfo.CodecProfileLevel bit flag,
 * not the H.264 level_idc value 41).
 */
internal data class VideoEncoderSpec(
    val width: Int,
    val height: Int,
    val fps: Int = DEFAULT_FPS,
    val bitrateBps: Int = DEFAULT_BITRATE_BPS,
    val maxBitrateBps: Int = MAX_BITRATE_BPS,
    val iFrameIntervalSec: Int = 2, // WH025: IDR every 2 s
    /** Baseline (1): no B-frames — the Pi 3B+ hardware decoder envelope. */
    val profile: Int = PROFILE_BASELINE,
    val level: Int = LEVEL_41,
    val colorFormat: Int = COLOR_FORMAT_SURFACE,
    val mime: String = MIME_AVC,
) {
    companion object {
        const val MIME_AVC = "video/avc"
        const val COLOR_FORMAT_SURFACE = 0x7F000789
        const val PROFILE_BASELINE = 1
        const val PROFILE_MAIN = 2
        const val LEVEL_41 = 4096 // AVCLevel41 bit flag (4096), NOT level_idc 41
        const val DEFAULT_FPS = 30
        const val DEFAULT_BITRATE_BPS = 6_000_000
        const val MAX_BITRATE_BPS = 8_000_000
        const val MAX_WIDTH = 1280 // landscape long-edge cap (field finding: 1920-wide motion frames smeared from wlan burst loss; 1280 cuts frame bytes ~3x)
        const val MAX_HEIGHT = 1080

        /** Fit (w,h) inside the 1280x1080 cap preserving aspect; even dims. */
        fun capSize(w: Int, h: Int): Pair<Int, Int> {
            if (w <= 0 || h <= 0) return 320 to 240
            val scale = minOf(1.0, MAX_WIDTH.toDouble() / w, MAX_HEIGHT.toDouble() / h)
            val cw = ((w * scale).toInt() and 1.inv()).coerceAtLeast(320)
            val ch = ((h * scale).toInt() and 1.inv()).coerceAtLeast(240)
            return cw to ch
        }

        fun specFor(w: Int, h: Int, bitrateBps: Int = DEFAULT_BITRATE_BPS): VideoEncoderSpec {
            val (cw, ch) = capSize(w, h)
            return VideoEncoderSpec(
                width = cw, height = ch,
                bitrateBps = bitrateBps.coerceIn(1_000_000, MAX_BITRATE_BPS),
            )
        }

        /** MediaCodec presentationTimeUs -> 90 kHz RTP timestamp (V05). */
        fun ptsUsTo90k(ptsUs: Long): Long = ptsUs * 90L / 1000L
    }
}
