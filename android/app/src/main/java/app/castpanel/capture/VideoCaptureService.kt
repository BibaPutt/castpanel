package app.castpanel.capture

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import app.castpanel.session.CastTransportActions
import app.castpanel.session.TransportRemote
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/** Shared observable state for Lane C video (WH020). LiveGate-gated like Lane B. */
object VideoCaptureState {
    val casting = kotlinx.coroutines.flow.MutableStateFlow(false)
    val live = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** Access units packetized+s sent (one AU = one frame). */
    val packetsSent = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val error = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val width = kotlinx.coroutines.flow.MutableStateFlow(0)
    val height = kotlinx.coroutines.flow.MutableStateFlow(0)
    val droppedFrames = kotlinx.coroutines.flow.MutableStateFlow(0L)
}

/**
 * Lane C video capture service (WH020 Phase A): MediaProjection ->
 * VirtualDisplay (AUTO_MIRROR) -> MediaCodec.createInputSurface() H.264
 * (Baseline, ≤1080p30, 6 Mbit/s) -> RFC 3984 RTP over its own RTSP track
 * (trackID=1, DESCRIBE X-CastPanel-Media: v) to the Pi.
 *
 * Pattern references (AndroidScreenCaster / vitRemote, MIT; RootEncoder
 * H264Packetizer, Apache-2.0) — see third_party/NOTICE.md; reimplemented.
 *
 * Lock behaviour (platform): the projection stops on lock -> onStop tears
 * the session down cleanly with a named banner (V08). Resize restarts only
 * the encoder (V07). Near-black sustained output is treated as protected
 * content and stopped (V09).
 */
class VideoCaptureService : Service() {

    private val running = AtomicBoolean(false)
    private val liveGate = LiveGate()
    @Volatile private var projection: MediaProjection? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var encoder: MediaCodec? = null
    @Volatile private var publisher: RtspPublisher? = null
    private var drainThread: Thread? = null
    private var rtspThread: Thread? = null
    private val packetizer = H264Packetizer(Random.nextInt())
    @Volatile private var cleanedUp = false
    @Volatile private var spec: VideoEncoderSpec? = null
    @Volatile private var densityDpi: Int = 160

    private var screenOffReceiver: BroadcastReceiver? = null
    @Volatile private var lastSyncReqMs: Long = 0L
    @Volatile private var firstPtsUs: Long = -1L
    @Volatile private var firstWallUs: Long = 0L
    @Volatile private var lastPtsUs: Long = -1L
    @Volatile private var lastAgeUs: Long = 0L
    @Volatile private var lastSentWallUs: Long = 0L
    @Volatile private var lastEncoderRestartMs: Long = 0L
    @Volatile private var lastNudgeMs: Long = 0L
    @Volatile private var stallNudges: Int = 0
    // Sender pacing (field finding): unpaced 6 Mbps IDR bursts over wlan
    // tail-dropped in the phone TX queue (~45% AU completion at the Pi).
    // Token bucket refilled at 10 Mbps, burst credit 128 KB, slept on the
    // drain thread — backpressure lands on the encoder input (clean
    // capture-side frame drops) instead of corrupting slices mid-flight.
    // (Rate/burst retuned after field reports of pixelation + A/V lag:
    // 16 Mbps sustained, 32 KB credit — smaller instant bursts, less
    // drain-thread stall per IDR.)
    private var paceCreditBytes: Double = PACE_BURST_BYTES
    @Volatile private var lastAuUptimeMs: Long = 0L
    @Volatile private var lastStallRestartMs: Long = 0L
    private var paceLastNs: Long = System.nanoTime()
    @Volatile private var spsNal: ByteArray? = null
    @Volatile private var ppsNal: ByteArray? = null
    @Volatile private var csdLatch = CountDownLatch(1)

    override fun onBind(intent: Intent?): IBinder? = null

    @Volatile private var idrRequested = false
    /** WH025: true while dropping late AUs awaiting the next IDR. */
    @Volatile private var dropUntilIdr = false

    /** WH022: invoked via ControlClient when the Pi reports RTP loss;
     * the encoder loop turns this into a sync-frame request at the
     * next AU (whole-GOP clean recovery, bitrate untouched). */
    fun requestIdrNow() {
        idrRequested = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        CastTransportActions.remoteAction(intent?.action)?.let { remoteAction ->
            Thread({ TransportRemote.apply(applicationContext, remoteAction) }, "castpanel-tp")
                .apply { isDaemon = true; start() }
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                Log.i(TAG, "ACTION_STOP received")
                cleanup(notifyPi = true)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                if (running.get()) return START_NOT_STICKY
                val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
                @Suppress("DEPRECATION")
                val data: Intent? = intent?.getParcelableExtra(EXTRA_PROJECTION_DATA)
                val host = intent?.getStringExtra(EXTRA_HOST) ?: ""
                val rtspPort = intent?.getIntExtra(EXTRA_RTSP_PORT, 8654) ?: 8654
                VideoCaptureState.error.value = null
                try {
                    startPipeline(resultCode, data, host, rtspPort)
                } catch (t: Throwable) {
                    Log.e(TAG, "startPipeline failed", t)
                    VideoCaptureState.error.value = "Could not start video capture: ${t.message}"
                    cleanup(notifyPi = false)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        cleanup(notifyPi = true)
        super.onDestroy()
    }

    // ---------------------------------------------------------------- pipeline

    @SuppressLint("MissingPermission")
    private fun startPipeline(resultCode: Int, data: Intent?, host: String, rtspPort: Int) {
        cleanedUp = false
        startForegroundNotification()
        // Video-only Phase A never touches audio; RECORD_AUDIO (needed by
        // Lane B's AudioPlaybackCapture) must not block video.
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        val consentData = data ?: throw IllegalStateException("missing projection consent data")
        val proj = mpm.getMediaProjection(resultCode, consentData)
            ?: throw IllegalStateException("getMediaProjection returned null (consent missing or expired)")
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            @SuppressLint("NewApi")
            override fun onCapturedContentResize(capturedWidth: Int, capturedHeight: Int) {
                // V07 (API 34+): restart ONLY the encoder at the new size;
                // the RTSP session, VirtualDisplay and consent token survive.
                // A fresh encoder emits SPS/PPS + IDR; the in-band SPS/PPS
                // burst before the next IDR re-points the Pi demuxer.
                Log.i(TAG, "captured content resized ${capturedWidth}x${capturedHeight}")
                Handler(Looper.getMainLooper()).post { restartEncoder(capturedWidth, capturedHeight) }
            }
            override fun onStop() {
                // V08: lock / consent revoked. Video cannot survive lock on
                // this platform — stop cleanly and say so.
                Log.i(TAG, "projection onStop (lock/revoke)")
                if (running.get()) {
                    VideoCaptureState.error.value =
                        "Video stops when the phone locks — unlock and cast again, or switch to audio-only."
                    cleanup(notifyPi = true)
                    stopSelf()
                }
            }
        }, Handler(Looper.getMainLooper()))

        // V08 lock handling: MediaProjection.Callback.onStop does NOT fire
        // on screen-off/lock on Android 11 (field finding: cast kept
        // streaming black frames through a lock while the UI promised
        // "video stops when the phone locks"). Watch ACTION_SCREEN_OFF
        // ourselves and end the cast the same way onStop does.
        screenOffReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                Log.i(TAG, "screen off — ending video cast (lock)")
                if (running.get()) {
                    VideoCaptureState.error.value =
                        "Video stops when the phone locks — unlock and cast again, or switch to audio-only."
                    cleanup(notifyPi = true)
                    stopSelf()
                }
            }
        }
        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))

        val metrics = resources.displayMetrics
        densityDpi = metrics.densityDpi
        val wantedSpec = VideoEncoderSpec.specFor(metrics.widthPixels, metrics.heightPixels)

        csdLatch = CountDownLatch(1)
        // Effective spec may be 16-aligned by pickAndStartEncoder (some
        // hardware encoders reject unaligned sizes); the VirtualDisplay
        // MUST match the encoder's configured size.
        val (enc, encoderSpec, surface) = pickAndStartEncoder(wantedSpec)
        spec = encoderSpec
        VideoCaptureState.width.value = encoderSpec.width
        VideoCaptureState.height.value = encoderSpec.height
        encoder = enc
        virtualDisplay = proj.createVirtualDisplay(
            "castpanel-video", encoderSpec.width, encoderSpec.height, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, resizeCallback, null,
        )

        publisher = RtspPublisher(host, rtspPort, "lanec", 1, "v")
        running.set(true)
        VideoCaptureState.casting.value = true
        VideoCaptureState.packetsSent.value = 0
        VideoCaptureState.droppedFrames.value = 0

        drainThread = Thread({ drainLoop(enc) }, "castpanel-video-enc").apply {
            isDaemon = true; start()
        }
        rtspThread = Thread({ rtspLoop() }, "castpanel-video-rtsp").apply {
            isDaemon = true; start()
        }
        Thread({ stallWatchdog() }, "castpanel-video-watchdog").apply {
            isDaemon = true; start()
        }
        Log.i(TAG, "Lane C pipeline up: ${encoderSpec.width}x${encoderSpec.height}@${encoderSpec.fps} ${encoderSpec.bitrateBps}bps -> $host:$rtspPort")
    }

    private val resizeCallback = object : VirtualDisplay.Callback() {
        override fun onResumed() {
            Log.i(TAG, "virtual display resumed")
        }
    }

    // Stall watchdog (field 2026-12-15: encoder went silent mid-cast —
    // picture froze, Pi timed the session out, phone reconnect-looped).
    // If AUs stop while PLAY is up, restart the encoder in place.
    private fun stallWatchdog() {
        while (running.get() && !Thread.currentThread().isInterrupted) {
            try {
                Thread.sleep(2_000)
            } catch (_: InterruptedException) {
                break
            }
            if (!running.get() || publisher?.playing() != true) continue
            val last = lastAuUptimeMs
            val now = SystemClock.uptimeMillis()
            if (last <= 0L || now - last <= 3_500L) continue
            if (stallNudges < 3 && now - lastNudgeMs > 3_000L) {
                // Field fix 6: the MTK c2 encoder ignores
                // KEY_REPEAT_PREVIOUS_FRAME_AFTER — a static screen
                // emits nothing after the first frame and the Pi's 10 s
                // RTP timeout ends the cast. Before restarting the
                // encoder, nudge it: sync-frame request + same-size VD
                // resize to force HWC to recompose one frame into the
                // encoder surface. Up to 3 nudges, then restart below.
                lastNudgeMs = now
                stallNudges++
                lastAuUptimeMs = now // grace window for the nudged AU
                Log.w(TAG, "stall nudge #$stallNudges: sync-frame request + same-size VD resize")
                runCatching {
                    encoder?.setParameters(android.os.Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    })
                }
                runCatching {
                    val s = spec
                    if (s != null) virtualDisplay?.resize(s.width, s.height, densityDpi)
                }
            } else if (now - lastStallRestartMs > 8_000L) {
                lastStallRestartMs = now
                stallNudges = 0
                lastAuUptimeMs = now // grace window for the new encoder's first AU
                val m = resources.displayMetrics
                Log.e(TAG, "stall watchdog: no encoder AU for ${(now - last) / 1000}s — restarting encoder at ${m.widthPixels}x${m.heightPixels}")
                Handler(Looper.getMainLooper()).post { restartEncoder(m.widthPixels, m.heightPixels) }
            }
        }
    }

    @Synchronized
    private fun restartEncoder(w: Int, h: Int) {
        if (!running.get()) return
        val restartNowMs = SystemClock.uptimeMillis()
        if (restartNowMs - lastEncoderRestartMs < 1_500L) return // rotation-flap debounce
        lastEncoderRestartMs = restartNowMs
        val newSpec = VideoEncoderSpec.specFor(w, h)
        val old = encoder ?: return
        // WH025 field fix 3: pick the new encoder BEFORE stopping the old
        // one, and never let a failed pick escape (callers are
        // Handler.post: an uncaught throw here killed the process
        // mid-cast, field 2026-12-15 ~23:49). On failure the old
        // encoder keeps running and the watchdog retries later.
        val (enc, effectiveSpec, surface) = try {
            pickAndStartEncoder(newSpec)
        } catch (t: Throwable) {
            Log.e(TAG, "encoder restart: pick failed, keeping old encoder", t)
            return
        }
        try {
            old.stop()
        } catch (_: IllegalStateException) {
        }
        runCatching { old.release() }
        csdLatch = CountDownLatch(1)
        firstPtsUs = -1L
        lastPtsUs = -1L
        lastAgeUs = 0L
        lastSentWallUs = 0L
        paceCreditBytes = PACE_BURST_BYTES
        paceLastNs = System.nanoTime()
        lastSyncReqMs = 0L
        lastAuUptimeMs = SystemClock.uptimeMillis() // grace for first AU
        spsNal = null
        ppsNal = null
        publisher?.spsB64 = null
        publisher?.ppsB64 = null
        encoder = enc
        spec = effectiveSpec
        VideoCaptureState.width.value = effectiveSpec.width
        VideoCaptureState.height.value = effectiveSpec.height
        // Field fix 5: REUSE the single VirtualDisplay — calling
        // createVirtualDisplay twice on one MediaProjection throws
        // SecurityException on Android 16 (fix 4 crashed the process
        // on rotation, field 2026-12-16 01:00). Order: setSurface(new)
        // FIRST, then resize — resize-then-setSurface (fix <=3) left
        // the display bound to the released codec's surface and it
        // never produced frames again (TV frozen, watchdog loop).
        try {
            val vd = virtualDisplay ?: throw IllegalStateException("virtual display gone")
            vd.setSurface(surface)
            vd.resize(effectiveSpec.width, effectiveSpec.height, densityDpi)
        } catch (t: Throwable) {
            Log.e(TAG, "encoder restart: virtual display retarget failed", t)
        }
        drainThread?.interrupt()
        drainThread = Thread({ drainLoop(enc) }, "castpanel-video-enc").apply {
            isDaemon = true; start()
        }
        Log.i(TAG, "encoder restarted at ${newSpec.width}x${newSpec.height}; RTSP session kept")
    }

    // ---------------------------------------------------------------- encoder

    private fun formatFor(s: VideoEncoderSpec, withProfile: Boolean, minimal: Boolean = false, vendor: Boolean = true): MediaFormat =
        MediaFormat.createVideoFormat(s.mime, s.width, s.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, s.colorFormat)
            if (!minimal) {
                setInteger(MediaFormat.KEY_BIT_RATE, s.bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, s.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, s.iFrameIntervalSec)
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                // WH025: encoder latency hint ("latency" key, API 31+;
                // literal so older stubs compile, ignored where unsupported).
                if (vendor) runCatching { setInteger("latency", 1) }
                // scrcpy SurfaceEncoder patterns (Apache-2.0; see
                // third_party/NOTICE.md): KEY_FRAME_RATE does not throttle
                // surface-input emission (per-vsync ~60/s on qcom) — the
                // private "max-fps-to-encoder" cap does. Plus realtime
                // priority and repeat-previous-frame-after one frame
                // interval so slow surfaces still emit at s.fps
                // (scrcpy REPEAT_FRAME_DELAY_US pattern).
                if (vendor) setFloat("max-fps-to-encoder", s.fps.toFloat())
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                // Task C lag fix (2026-12-15): field SPS carries NO VUI
                // timing info, so the Pi demuxer assumes 25 fps and
                // stream time runs at emission/25 (0.80x at ~20/s
                // emission). Repeat-previous at one frame interval
                // (33 ms at 30 fps) pads emission to a steady s.fps
                // even when the surface delivers slower; the 100 ms
                // value left gaps unpadded at 19-24/s emission. Pi-side
                // framerate hint follows once emission is field-verified
                // steady (hinting 30 at 20/s emission would lag worse).
                setLong(
                    MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                    (1_000_000L / s.fps),
                )
                // WH021 fps contract (§6.2.12): OPERATING_RATE advertises
                // the true rate so the driver does not throttle emission;
                // KEY_BITRATE_MODE VBR (§6.2.3) gives scene cuts the bits
                // CBR mush would deny them (motion pixelation fix).
                setInteger(MediaFormat.KEY_OPERATING_RATE, s.fps)
                setInteger(MediaFormat.KEY_BITRATE_MODE, 1) // BITRATE_MODE_VBR (literal: constant unresolved in this SDK stub)
            }
            if (minimal) {
                // Field fix 3: minimal must still repeat the last frame on
                // a static screen (standard keys only, no vendor keys).
                // Minimal winning the variant race is the prime suspect
                // for field "1 frame sent" on a still home screen.
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, (1_000_000L / s.fps))
            }
            if (withProfile) {
                setInteger(MediaFormat.KEY_PROFILE, s.profile)
                setInteger(MediaFormat.KEY_LEVEL, s.level)
            }
        }

    /**
     * Encoder selected from MediaCodecList by MIME + COLOR_FormatSurface
     * capability (WH020 A1). Tries profile-pinned configure first, then
     * unpinned. Fails LOUDLY when nothing works — never silent black.
     */
    private fun pickAndStartEncoder(wanted: VideoEncoderSpec): Triple<MediaCodec, VideoEncoderSpec, android.view.Surface> {
        // Field finding (2026-12-14, motorola one fusion+ / API 30): filtering
        // by caps.colorFormats containing COLOR_FormatSurface DROPPED the
        // working hardware encoder (OMX.qcom.video.encoder.avc never became
        // a candidate and __default__ configure failed BAD_VALUE at an
        // unaligned 526px width). So: try every AVC encoder, hardware
        // first, over format variants including 16-aligned dimensions.
        val names = mutableListOf<String>()
        try {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
                it.isEncoder && it.supportedTypes.contains(wanted.mime)
            }
            val ordered = infos.sortedBy {
                if (it.name.contains("google") || it.name.contains("android")) 1 else 0
            }
            names += ordered.map { it.name }
            Log.i(TAG, "avc encoders: ${ordered.map { it.name }}")
        } catch (t: Throwable) {
            Log.w(TAG, "MediaCodecList scan failed: ${t.message}")
        }
        names += "__default__"
        fun align16(v: Int) = (v + 15) / 16 * 16
        val aligned = wanted.copy(width = align16(wanted.width), height = align16(wanted.height))
        // (spec, withProfile, minimal) — minimal isolates a poison format key
        // (field finding 2026-12-14: full formats failed on ALL THREE encoders
        // of the moto phone incl. OMX.qcom role error -1010; probing which key).
        // Field fix 3: "safe" variants (vendor=false) drop only the
        // private/vendor keys ("latency", "max-fps-to-encoder") that can
        // poison configure with BAD_VALUE on non-qcom encoders, while
        // keeping every standard key incl. REPEAT_PREVIOUS_FRAME_AFTER.
        data class Variant(val spec: VideoEncoderSpec, val profile: Boolean, val minimal: Boolean, val vendor: Boolean)
        val variants = listOf(
            Variant(wanted, true, false, true),
            Variant(wanted, false, false, true),
            Variant(wanted, true, false, false),
            Variant(aligned, false, false, true),
            Variant(aligned, false, false, false),
            Variant(aligned.copy(bitrateBps = 2_000_000), false, false, false),
            Variant(wanted, false, true, false),
            Variant(aligned, false, true, false),
        )
        var lastError: Throwable? = null
        for (name in names) {
            for (v in variants) {
                var codec: MediaCodec? = null
                try {
                    codec = if (name == "__default__") {
                        MediaCodec.createEncoderByType(wanted.mime)
                    } else {
                        MediaCodec.createByCodecName(name)
                    }
                    // Canonical order: configure -> createInputSurface -> start.
                    // CONFIGURE_FLAG_ENCODE is required: flags=0 made ACodec
                    // request decoder role 'video_decoder.avc' and every
                    // encoder on the moto failed configure (field finding).
                    codec.configure(formatFor(v.spec, v.profile, v.minimal, v.vendor), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    val surface = codec.createInputSurface()
                    codec.start()
                    Log.i(TAG, "encoder $name profile=${v.profile} minimal=${v.minimal} vendor=${v.vendor} ${v.spec.width}x${v.spec.height}@${v.spec.bitrateBps}")
                    return Triple(codec, v.spec, surface)
                } catch (t: Throwable) {
                    lastError = t
                    Log.w(TAG, "encoder $name ${v.spec.width}x${v.spec.height} profile=${v.profile} minimal=${v.minimal} vendor=${v.vendor} failed: ${t.message}")
                    runCatching { codec?.release() }
                }
            }
        }
        throw IllegalStateException(
            "No H.264 surface encoder works on this device (tried ${names.size} codecs; last: ${lastError?.message})",
        )
    }

    // ---------------------------------------------------------------- drain

    private fun drainLoop(enc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var firstAuLogged = false
        var auCount = 0L
        var blackSinceMs = -1L
        while (running.get() && !Thread.currentThread().isInterrupted && encoder === enc) {
            val outIdx = try {
                enc.dequeueOutputBuffer(info, 10_000)
            } catch (t: Throwable) {
                if (running.get()) Log.e(TAG, "encoder output failed", t)
                break
            }
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                    Log.i(TAG, "encoder output format: ${runCatching { enc.outputFormat }.getOrNull()}")
                outIdx >= 0 -> {
                    val out = try {
                        enc.getOutputBuffer(outIdx)
                    } catch (t: Throwable) {
                        // Codec released under us by an encoder restart:
                        // exit this drain loop quietly (the new drain
                        // thread owns the new codec). Unguarded, this
                        // threw on the drain thread and killed the whole
                        // process (field 2026-12-16 01:03 crash).
                        Log.w(TAG, "getOutputBuffer failed, drain loop exiting", t)
                        break
                    }
                    if (out != null && info.size > 0) {
                        val bytes = ByteArray(info.size)
                        out.position(info.offset)
                        out.get(bytes)
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val nals = splitAnnexB(bytes)
                        if (isConfig) {
                            nals.forEach { nal ->
                                when (nal.firstOrNull()?.toInt()?.and(0x1F)) {
                                    7 -> spsNal = nal
                                    8 -> ppsNal = nal
                                }
                            }
                            val pub = publisher
                            spsNal?.let { pub?.spsB64 = Base64.encodeToString(it, Base64.NO_WRAP) }
                            ppsNal?.let { pub?.ppsB64 = Base64.encodeToString(it, Base64.NO_WRAP) }
                            if (spsNal != null && ppsNal != null) csdLatch.countDown()
                            Log.i(TAG, "csd: sps=${spsNal?.size} pps=${ppsNal?.size}")
                        } else {
                            handleAu(nals, info.presentationTimeUs, bytes)
                            lastAuUptimeMs = SystemClock.uptimeMillis()
                            stallNudges = 0
                            auCount++
                            if (!firstAuLogged) {
                                firstAuLogged = true
                                Log.i(TAG, "first video AU drained")
                            }
                            // Rotation follow (API<34 has no resize callback):
                            // a portrait encoder letterboxes landscape video
                            // into ~526x228 px — owner-visible pixelation.
                            // Poll orientation every 30 AUs; restart encoder
                            // only (RTSP session kept) when it flips.
                            if (auCount % 30L == 0L && running.get()) {
                                val m = resources.displayMetrics
                                val landscapeNow = m.widthPixels > m.heightPixels
                                val landscapeSpec = (spec?.width ?: 0) > (spec?.height ?: 0)
                                if (landscapeNow != landscapeSpec) {
                                    Handler(Looper.getMainLooper()).post {
                                        restartEncoder(m.widthPixels, m.heightPixels)
                                    }
                                }
                            }
                            // V09 near-black guard: LOG-ONLY. The probe sumarizes
                            // compressed AU bytes, which are near-zero for any
                            // static/dark UI (skip-macroblock P-frames) — field
                            // finding: it false-fired on a paused dark music UI
                            // and killed healthy casts 2 s in. Protected content
                            // still renders black on the TV (user-visible); the
                            // guard must never stop a cast on this heuristic.
                            if (auCount >= 5 && sampledMeanDark(bytes)) {
                                if (blackSinceMs < 0) {
                                    blackSinceMs = SystemClock.uptimeMillis()
                                    Log.i(TAG, "near-black output (probe) — static/dark frame?")
                                }
                            } else {
                                blackSinceMs = -1L
                            }
                        }
                    }
                    runCatching { enc.releaseOutputBuffer(outIdx, false) }
                }
            }
        }
    }

    private fun handleAu(nals: List<ByteArray>, presentationTimeUs: Long, raw: ByteArray) {
        // WH021 → WH025 mirror rule: the encoder owns pacing
        // (max-fps-to-encoder + repeat-previous-frame-after 33 ms emits
        // a steady s.fps AU/s; the Pi TS muxer presents by real PTS).
        // WH025 backlog rule (mirror lane only, supersedes WH021's
        // never-drop): if this path falls >200 ms behind realtime,
        // DROP late AUs (counted in droppedFrames) until the next IDR
        // instead of queueing — unbounded send-everything was the
        // growing glass-to-glass lag. The encoder thread never blocks.
        // The >500 ms sync-request below remains as a backstop.
        // RTP PTS uses the common wall clock (elapsedRealtime) shared
        // with the audio track (§6.2.14, one clock for A/V offset):
        // codec pts origins differ per codec and raced ~2x wall on
        // qcom surface encoders. The Pi muxer normalizes the epoch.
        val wallUs = SystemClock.elapsedRealtime() * 1000L
        if (firstPtsUs < 0L) {
            firstPtsUs = presentationTimeUs
            firstWallUs = wallUs
        }
        // Repeat-previous frames (static screen) may carry a
        // non-advancing codec PTS on some encoders: PTS-based age would
        // grow unboundedly and drop-on-lag would bin every repeated
        // frame until the next IDR ("1 frame sent" on a still screen).
        // Repeated-PTS AUs reuse the last real age instead.
        val repeatedPts = lastPtsUs >= 0L && presentationTimeUs <= lastPtsUs
        val ageUs = if (repeatedPts) {
            lastAgeUs
        } else {
            lastPtsUs = presentationTimeUs
            ((wallUs - firstWallUs) - (presentationTimeUs - firstPtsUs)).also { lastAgeUs = it }
        }
        val hasIdrEarly = nals.any { (it.firstOrNull()?.toInt()?.and(0x1F)) == 5 }
        // WH025 drop-on-lag: bounded latency beats late frames.
        if (dropUntilIdr && !hasIdrEarly) {
            VideoCaptureState.droppedFrames.value = VideoCaptureState.droppedFrames.value + 1
            return
        }
        if (dropUntilIdr) dropUntilIdr = false
        if (ageUs > 200_000L && !hasIdrEarly) {
            dropUntilIdr = true
            VideoCaptureState.droppedFrames.value = VideoCaptureState.droppedFrames.value + 1
            runCatching {
                encoder?.setParameters(android.os.Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                })
            }
            Log.w(TAG, "encoder lag ${ageUs / 1000}ms >200ms: dropping AUs until IDR (WH025)")
            return
        }
        if (idrRequested) {
            idrRequested = false
            runCatching {
                encoder?.setParameters(android.os.Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                })
            }
            Log.w(TAG, "IDR requested by Pi (packet-loss recovery), sync frame sent")
        }
        if (ageUs > 500_000L) {
            val nowMs = SystemClock.uptimeMillis()
            if (nowMs - lastSyncReqMs > 2_000L) {
                lastSyncReqMs = nowMs
                runCatching {
                    encoder?.setParameters(android.os.Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    })
                }
                Log.w(TAG, "encoder lag ${ageUs / 1000}ms >500ms: sync frame requested, all AUs still sent")
            }
        }
        // Field fix 4: the MTK c2 encoder ignores max-fps-to-encoder
        // (field: ~47 AU/s emitted at a 30 fps spec, Pi flooded). Pace
        // here: never send non-IDR AUs closer than one frame interval.
        val specNow = spec
        if (specNow != null && !hasIdrEarly) {
            val intervalUs = 1_000_000L / specNow.fps
            if (wallUs - lastSentWallUs < intervalUs) {
                VideoCaptureState.droppedFrames.value = VideoCaptureState.droppedFrames.value + 1
                return
            }
        }
        val pub = publisher ?: return
        lastSentWallUs = wallUs
        // In-band SPS/PPS before every IDR (PLAN §6.2.4) when not already there.
        val hasIdr = nals.any { (it.firstOrNull()?.toInt()?.and(0x1F)) == 5 }
        // NOTE (field finding 2026-12-14): do NOT skip duplicate frames
        // here. They keep emission at the fps the SPS signals; skipping
        // them made Pi stream time advance at 0.81x wall (lag growing
        // ~0.19s per second). The <800B dup-skip was removed for this.
        val hasSps = nals.any { (it.firstOrNull()?.toInt()?.and(0x1F)) == 7 }
        val sps = spsNal
        val pps = ppsNal
        val toSend = if (hasIdr && !hasSps && sps != null && pps != null) {
            listOf(sps, pps) + nals
        } else {
            nals
        }
        val sent = packetizer.packetizeAU(toSend, VideoEncoderSpec.ptsUsTo90k(wallUs)) { bytes ->
            paceSend(pub, bytes)
        }
        if (sent > 0 && pub.playing()) {
            VideoCaptureState.packetsSent.value = VideoCaptureState.packetsSent.value + 1
            if (liveGate.onPacketSent() && !VideoCaptureState.live.value) {
                VideoCaptureState.live.value = true
                Log.i(TAG, "Pi-confirmed LIVE (video PLAY ack + RTP advancing)")
            }
        }
    }

    private fun paceSend(pub: RtspPublisher, bytes: ByteArray) {
        val nowNs = System.nanoTime()
        paceCreditBytes = minOf(
            PACE_BURST_BYTES,
            paceCreditBytes + (nowNs - paceLastNs) * PACE_BYTES_PER_NS,
        )
        paceLastNs = nowNs
        paceCreditBytes -= bytes.size
        if (paceCreditBytes < 0.0) {
            val sleepNs = (-paceCreditBytes / PACE_BYTES_PER_NS).toLong()
            try {
                Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            // The sleep earned back the deficit: reset credit to 0.
            // (Field finding: leaving it negative re-slept the whole
            // historical deficit on EVERY following packet, collapsing
            // the send rate to ~0 after the first IDR burst — Pi saw a
            // 10 s RTP timeout while the phone sat pacing.)
            paceCreditBytes = 0.0
            paceLastNs = System.nanoTime()
        }
        pub.sendRtp(bytes)
    }

    /** Cheap luma probe: mean of the first bytes of the YUV output plane. */
    private fun sampledMeanDark(bytes: ByteArray): Boolean {
        if (bytes.size < 64) return false
        val probe = minOf(1024, bytes.size)
        var sum = 0L
        for (i in 0 until probe) sum += bytes[i].toInt() and 0xFF
        return sum / probe < 3
    }

    /** Split Annex-B (0x000001 / 0x00000001 start codes) into bare NAL units. */
    internal fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var start = -1
        var i = 0
        while (i + 2 < data.size) {
            val isStart3 = data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()
            val isStart4 = i + 3 < data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
            if (isStart3 || isStart4) {
                if (start >= 0) {
                    out += data.copyOfRange(start, i)
                }
                i += if (isStart4) 4 else 3
                start = i
                continue
            }
            i++
        }
        if (start >= 0 && start < data.size) out += data.copyOfRange(start, data.size)
        return out.filter { it.isNotEmpty() }
    }

    // ---------------------------------------------------------------- RTSP

    private fun rtspLoop() {
        val client = publisher ?: return
        var failCount = 0
        var csdWarned = false
        while (running.get() && !Thread.currentThread().isInterrupted) {
            if (client.spsB64 == null || client.ppsB64 == null) {
                val got = csdLatch.await(3, TimeUnit.SECONDS)
                if (!got && !csdWarned) {
                    csdWarned = true
                    Log.i(TAG, "no SPS/PPS from encoder yet; DESCRIBE will carry empty sprop until csd arrives")
                }
            }
            // (Re)publish latest csd in case it arrived during PLAY.
            spsNal?.let { client.spsB64 = Base64.encodeToString(it, Base64.NO_WRAP) }
            ppsNal?.let { client.ppsB64 = Base64.encodeToString(it, Base64.NO_WRAP) }
            val ok = try {
                client.connectAndPlay()
            } catch (t: Throwable) {
                Log.i(TAG, "RTSP connect failed: ${t.message}")
                if (running.get()) {
                    liveGate.onSessionLost()
                    VideoCaptureState.live.value = false
                    VideoCaptureState.error.value =
                        "Could not reach the Pi (RTSP): ${t.message} — retrying"
                }
                false
            }
            if (!ok) {
                client.teardownQuietly()
                failCount += 1
                try {
                    Thread.sleep(LaneCapability.backoffMs(failCount))
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }
            Log.i(TAG, "video RTSP PLAY established")
            failCount = 0
            liveGate.onPlayConfirmed()
            VideoCaptureState.error.value = null
            while (running.get() && client.playing() && !Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(10_000)
                } catch (_: InterruptedException) {
                    break
                }
                if (running.get() && client.playing()) client.keepalive()
            }
            if (running.get()) {
                liveGate.onSessionLost()
                VideoCaptureState.live.value = false
                VideoCaptureState.error.value = "Connection to the Pi lost — reconnecting…"
                client.teardownQuietly()
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle

    private fun cleanup(notifyPi: Boolean) {
        synchronized(this) {
            if (cleanedUp) return
            cleanedUp = true
        }
        running.set(false)
        screenOffReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenOffReceiver = null
        liveGate.onCleanup()
        VideoCaptureState.live.value = false
        VideoCaptureState.casting.value = false
        publisher?.let { if (notifyPi) it.teardown() else it.teardownQuietly() }
        publisher = null
        drainThread?.interrupt()
        rtspThread?.interrupt()
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        Log.i(TAG, "video pipeline stopped (frames=${VideoCaptureState.packetsSent.value} dropped=${VideoCaptureState.droppedFrames.value})")
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Video casting", NotificationManager.IMPORTANCE_LOW),
        )
        val snap = TransportRemote.snapshot.value
        val sizeText = spec?.let { "${it.width}×${it.height}" } ?: "H.264"
        val notif: Notification = CastTransportActions.build(
            context = this,
            channelId = CHANNEL_ID,
            serviceClass = VideoCaptureService::class.java,
            stopAction = ACTION_STOP,
            title = "CastPanel is casting video",
            text = "$sizeText → TV",
            isPlaying = snap.isPlaying,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    companion object {
        const val ACTION_START = "app.castpanel.video.START"
        const val ACTION_STOP = "app.castpanel.video.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        const val EXTRA_HOST = "host"
        const val EXTRA_RTSP_PORT = "rtsp_port"

        private const val TAG = "CastPanelVideo"

        private var instance: VideoCaptureService? = null

        /** WH022 entry point for ControlClient's request_idr callback. */
        fun requestIdrNow() {
            instance?.requestIdrNow()
        }
        /** 10 Mbps sustained pacing (1.25 MB/s), 128 KB burst credit. */
        private const val PACE_BYTES_PER_NS = 32_000_000.0 / 8.0 / 1_000_000_000.0
        private const val PACE_BURST_BYTES = 64_000.0
        private const val CHANNEL_ID = "cast_video"
        private const val NOTIF_ID = 43

        fun startIntent(
            context: Context,
            resultCode: Int,
            data: Intent,
            host: String,
            rtspPort: Int,
        ): Intent = Intent(context, VideoCaptureService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_PROJECTION_DATA, data)
            putExtra(EXTRA_HOST, host)
            putExtra(EXTRA_RTSP_PORT, rtspPort)
        }

        fun stopIntent(context: Context): Intent =
            Intent(context, VideoCaptureService::class.java).apply { action = ACTION_STOP }
    }
}
