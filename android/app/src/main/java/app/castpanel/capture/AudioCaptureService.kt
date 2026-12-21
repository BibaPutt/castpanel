package app.castpanel.capture

import android.annotation.SuppressLint
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import app.castpanel.BuildConfig
import app.castpanel.control.AppLog
import app.castpanel.data.WhitelistStore
import app.castpanel.session.CastTransportActions
import app.castpanel.session.TransportRemote
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Shared observable state for Lane B (M2). The UI collects [casting] /
 * [packetsSent] / [error]; the session poller in CastPanelState drives
 * [sessionPlaying] for the silence detector.
 *
 * [casting] means the service pipeline is running (local intent only).
 * [live] is the Pi-confirmed state required by WH015 §3: it flips true only
 * after the Pi answers RTSP PLAY with 200 AND at least one RTP packet has
 * been sent on that session. The UI must show "Live"/"Casting" from [live]
 * alone, never from [casting].
 */
object AudioCaptureState {
    val casting = MutableStateFlow(false)
    val live = MutableStateFlow(false)
    val packetsSent = MutableStateFlow(0L)
    val error = MutableStateFlow<String?>(null)
    val sessionPlaying = MutableStateFlow(false)
    val bitrateKbps = MutableStateFlow(128)

    /** WH019 T1 capture diagnostics: negotiated rate, peak/RMS, errors, frames. */
    data class Diag(
        val requestedRate: Int = 48_000,
        val actualRate: Int = 48_000,
        val peak: Int = 0,
        val rms: Int = 0,
        val errors: Int = 0,
        val frames: Long = 0L,
    )
    val diag = MutableStateFlow(Diag())
}

/**
 * Lane B audio capture service (M2, PLAN.md §7.3):
 * projection consent -> AudioPlaybackCapture (USAGE_MEDIA/GAME/UNKNOWN)
 * -> AudioRecord 48 kHz stereo PCM16 -> MediaCodec AAC-LC -> RFC 3640 RTP
 * over an audio-only RTSP session to the Pi.
 *
 * HARD RULE (M2 spec): this service must NEVER call
 * createVirtualDisplay(). A VirtualDisplay is what makes capture stop when
 * the phone locks (Android 15 QPR2+); pure AudioPlaybackCapture has no
 * display surface at all, so audio survives lock. Verified by grep audit:
 * no VirtualDisplay reference exists in this file.
 */
class AudioCaptureService : Service() {

    private val running = AtomicBoolean(false)
    /** WH016 A3/T-14: PLAY-ack + first-packet gate behind AudioCaptureState.live. */
    private val liveGate = LiveGate()
    @Volatile private var bitrateKbps = 128
    @Volatile private var projection: MediaProjection? = null
    @Volatile private var record: AudioRecord? = null
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var encodeThread: Thread? = null
    @Volatile private var rtspThread: Thread? = null
    private var rtspClient: RtspPublisher? = null
    private val packetizer = RtpPacketizer(Random.nextInt())
    @Volatile private var cleanedUp = false
    private var startElapsedMs = 0L
    /** Rate the record actually initialized at (native preferred, 48k fallback). */
    @Volatile private var activeSampleRate = PREFERRED_SAMPLE_RATE
    /** WH018 B2: whitelisted UIDs resolved at cast start (empty = refuse). */
    @Volatile private var activeWhitelistUids: List<Int> = emptyList()
    private val blockedDetector = BlockedDetector()
    private val whitelistStore by lazy { WhitelistStore(applicationContext) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // WH018 B3 crash safety: a previous process died while the mute
        // toggle was on -> restore the saved index on cold start (only a
        // saved index is ever restored, and only when not casting).
        if (!AudioCaptureState.casting.value) restoreMusicVolume()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // WH018 A2: shade-notification transport actions drive the SOURCE
        // app via TransportRemote (same path as panel buttons / TV keys).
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
                // API 26-28: AudioPlaybackCapture does not exist. Fail visibly,
                // never crash and never produce silence.
                val laneReason = LaneCapability.audioLaneUnavailableReason(Build.VERSION.SDK_INT)
                if (laneReason != null) {
                    Log.i(TAG, "Lane B unavailable: Android 10+ required (API ${Build.VERSION.SDK_INT})")
                    AudioCaptureState.error.value = laneReason
                    stopSelf()
                    return START_NOT_STICKY
                }
                val kbps = intent?.getIntExtra(EXTRA_BITRATE_KBPS, bitrateKbps) ?: bitrateKbps
                if (running.get()) {
                    if (kbps != bitrateKbps) {
                        Log.i(TAG, "bitrate change while casting: $bitrateKbps -> $kbps kbps, restarting encoder")
                        bitrateKbps = kbps
                        AudioCaptureState.bitrateKbps.value = kbps
                        try {
                            restartCapturePipeline()
                        } catch (t: Throwable) {
                            Log.e(TAG, "encoder restart failed", t)
                            AudioCaptureState.error.value = "Could not restart encoder: ${t.message}"
                            cleanup(notifyPi = true)
                            stopSelf()
                        }
                    }
                    return START_NOT_STICKY
                }
                val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
                @Suppress("DEPRECATION")
                val data: Intent? = intent?.getParcelableExtra(EXTRA_PROJECTION_DATA)
                val host = intent?.getStringExtra(EXTRA_HOST) ?: ""
                val rtspPort = intent?.getIntExtra(EXTRA_RTSP_PORT, 8654) ?: 8654
                bitrateKbps = kbps
                AudioCaptureState.bitrateKbps.value = kbps
                AudioCaptureState.error.value = null
                try {
                    startPipeline(resultCode, data, host, rtspPort)
                } catch (t: Throwable) {
                    Log.e(TAG, "startPipeline failed", t)
                    AudioCaptureState.error.value = "Could not start audio capture: ${t.message}"
                    cleanup(notifyPi = false)
                    stopSelf()
                }
            }
        }
        // Never auto-restart: a projection token is single-use per session.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cleanup(notifyPi = true)
        super.onDestroy()
    }

    // ---------------------------------------------------------------- pipeline

    // RECORD_AUDIO is a runtime permission and playback capture needs it on
    // every API level (op 27). AudioRecord only fails later, in AudioFlinger,
    // so check up front and fail with an actionable message.
    @SuppressLint("MissingPermission", "NewApi")
    private fun startPipeline(resultCode: Int, data: Intent?, host: String, rtspPort: Int) {
        cleanedUp = false
        startForegroundNotification()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw IllegalStateException("RECORD_AUDIO not granted — playback capture requires it")
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        val consentData = data ?: throw IllegalStateException("missing projection consent data")
        val proj = mpm.getMediaProjection(resultCode, consentData)
            ?: throw IllegalStateException("getMediaProjection returned null (consent missing or expired)")
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                // Consent revoked / projection stopped (also fires when we
                // call projection.stop() ourselves during cleanup).
                Log.i(TAG, "projection onStop callback")
                if (running.get()) {
                    AudioCaptureState.error.value = "Screen capture stopped."
                    cleanup(notifyPi = true)
                    stopSelf()
                }
            }
        }, android.os.Handler(Looper.getMainLooper()))

        // WH018 B1/B2: per-app whitelist. Empty resolution refuses the cast
        // with a clear message; uninstalled apps are dropped and logged.
        val resolution = WhitelistResolver.resolve(whitelistStore.whitelist().toList()) { pkg ->
            try {
                packageManager.getApplicationInfo(pkg, 0).uid
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
        }
        if (resolution.dropped.isNotEmpty()) {
            Log.i(TAG, "whitelist apps not installed, dropped: ${resolution.dropped}")
        }
        Log.i(TAG, "whitelist UIDs: ${resolution.entries}")
        if (resolution.isEmpty) {
            AudioCaptureState.error.value = "Pick at least one app to cast"
            cleanup(notifyPi = false)
            stopSelf()
            return
        }
        activeWhitelistUids = resolution.uids

        // AudioPlaybackCapture only. NO createVirtualDisplay() — see class doc.
        // Created after startForeground() above, while the casting Activity is
        // visible (Android 10-11 reject background creation even with the grant).
        record = buildCaptureRecordWithFallback(proj)
        initEncoder(bitrateKbps)

        // WH018 B3: optional whole-media-stream mute while casting (exact
        // index saved first; restored in cleanup() and on cold start).
        if (whitelistStore.mutePhoneMediaWhileCasting) muteMusicStream()
        rtspClient = RtspPublisher(host, rtspPort, "laneb", 0, "a")
        startElapsedMs = System.currentTimeMillis()
        running.set(true)
        AudioCaptureState.casting.value = true
        AudioCaptureState.packetsSent.value = 0

        rtspThread = Thread({ rtspLoop() }, "castpanel-rtsp").apply { isDaemon = true; start() }
        startCaptureThreads()
        Log.i(TAG, "Lane B pipeline up: host=$host rtsp=$rtspPort bitrate=${bitrateKbps}k (no VirtualDisplay)")
    }

    @SuppressLint("MissingPermission", "NewApi")
    private fun buildCaptureRecord(proj: MediaProjection, rate: Int): AudioRecord {
        val cfgBuilder = AudioPlaybackCaptureConfiguration.Builder(proj)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
        // WH018 B2: only whitelisted apps' audio is captured; every other
        // app's audio stays on the phone exactly as before. (Never mix
        // addMatchingUid with excludeUid — the platform rejects that.)
        activeWhitelistUids.forEach { cfgBuilder.addMatchingUid(it) }
        val captureConfig = cfgBuilder.build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT,
        )
        Log.i(TAG, "AudioRecord minBuf=$minBuf rate=$rate")
        return AudioRecord.Builder()
            .setAudioFormat(format)
            // Keep the ring small (~85 ms at 48 kHz stereo): the capture
            // thread reads every 4096 B (~21 ms), so 64 KB only added ~341 ms
            // of stall backlog and memory without improving throughput.
            .setBufferSizeInBytes(maxOf(minBuf * 4, 32768))
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()
    }

    /**
     * WH019 T1: build at the device native output rate first (PROPERTY_
     * OUTPUT_SAMPLE_RATE); if that will not initialize, retry 48 kHz. The
     * record's ACTUAL rate (never the requested one) drives the AAC encoder,
     * RTP timestamps and the SDP clock-rate, and is published to diag.
     */
    @SuppressLint("MissingPermission", "NewApi")
    private fun buildCaptureRecordWithFallback(proj: MediaProjection): AudioRecord {
        val audioManager = getSystemService(AudioManager::class.java)
        val nativeRate = audioManager
            ?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0
        val candidates = listOf(nativeRate, PREFERRED_SAMPLE_RATE).filter { it > 0 }.distinct()
        for (rate in candidates) {
            val rec = buildCaptureRecord(proj, rate)
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                activeSampleRate = rec.sampleRate
                AudioCaptureState.diag.value = AudioCaptureState.diag.value.copy(
                    requestedRate = rate, actualRate = rec.sampleRate,
                )
                Log.i(TAG, "AudioRecord requested=${rate}Hz actual=${rec.sampleRate}Hz (native=$nativeRate)")
                return rec
            }
            rec.release()
        }
        throw IllegalStateException(
            "AudioRecord init failed at native ${nativeRate}Hz and 48kHz; capture may be blocked by policy",
        )
    }

    @SuppressLint("MissingPermission", "NewApi")
    private fun restartCapturePipeline() {
        // Stop record+encoder, rebuild with the new bitrate. RTSP session and
        // projection token are kept (AAC-LC config in SDP is bitrate-independent).
        captureThread?.interrupt()
        encodeThread?.interrupt()
        runCatching { record?.stop() }
        runCatching { record?.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        record = null
        codec = null
        val proj = projection ?: return
        val rec = buildCaptureRecord(proj, activeSampleRate)
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("AudioRecord re-init failed (state=${rec.state})")
        }
        record = rec
        initEncoder(bitrateKbps)
        startCaptureThreads()
        Log.i(TAG, "encoder restarted at $bitrateKbps kbps; RTSP session kept")
    }

    private fun initEncoder(kbps: Int) {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, activeSampleRate, CHANNELS,
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, kbps * 1000)
            setInteger(MediaFormat.KEY_CHANNEL_MASK, AudioFormat.CHANNEL_OUT_STEREO)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        codec = enc
        Log.i(TAG, "AAC encoder configured: AAC-LC ${kbps}kbps ${activeSampleRate}Hz stereo")
    }

    private fun startCaptureThreads() {
        val rec = record ?: return
        blockedDetector.reset()
        rec.startRecording()
        captureThread = Thread({ captureLoop(rec) }, "castpanel-capture").apply {
            isDaemon = true; start()
        }
        encodeThread = Thread({ encodeLoop() }, "castpanel-encode").apply {
            isDaemon = true; start()
        }
    }

    private fun captureLoop(rec: AudioRecord) {
        val buf = ByteArray(4096)
        var sampleCount = 0L
        var rmsSumSq = 0.0
        var rmsCount = 0L
        var lastRmsLogMs = 0L
        var firstPacketLogged = false
        while (running.get() && !Thread.currentThread().isInterrupted) {
            val enc = codec ?: continue
            val read = try {
                rec.read(buf, 0, buf.size)
            } catch (t: Throwable) {
                Log.e(TAG, "AudioRecord.read failed", t); break
            }
            if (read < 0) {
                AudioCaptureState.diag.value =
                    AudioCaptureState.diag.value.copy(errors = AudioCaptureState.diag.value.errors + 1)
                continue
            }
            if (read == 0) continue
            // Peak + RMS accumulation (WH018 E13: captured-PCM RMS logged
            // once per second in debug builds -> /logs evidence) and the
            // BlockedDetector (WH019 T7): PLAYING claim but peak ~0 for >3 s
            // means the app blocks capture — stop with a named state.
            var peak = 0
            var sumSq = 0.0
            var i = 0
            while (i + 1 < read) {
                val s = (buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)
                val v = s.toShort().toInt()
                val a = abs(v)
                if (a > peak) peak = a
                sumSq += (v * v).toDouble()
                i += 2
            }
            rmsSumSq += sumSq
            rmsCount += (read / 2).toLong()
            val now = System.currentTimeMillis()
            val verdict = blockedDetector.onSample(peak, AudioCaptureState.sessionPlaying.value, now)
            if (verdict == BlockedDetector.Verdict.BLOCKED) {
                val pkg = TransportRemote.snapshot.value.pkg
                val label = pkg.ifBlank { "the playing app" }
                Log.i(TAG, "blocked: session PLAYING but captured peak~0 >3s (peak=$peak pkg=$pkg)")
                AudioCaptureState.error.value =
                    "Blocked — $label does not allow capture. " +
                        "No audio captured yet — the app may be silent, buffering, or blocking capture."
                AppLog.log("blocked detector fired (pkg=$pkg peak=$peak); cast stopped")
                cleanup(notifyPi = true)
                stopSelf()
                return
            }
            if (now - lastRmsLogMs >= 1000) {
                val rms = if (rmsCount > 0) sqrt(rmsSumSq / rmsCount) else 0.0
                if (BuildConfig.DEBUG) {
                    val line = "capture-rms rms=${"%.1f".format(rms)} peak=$peak uids=$activeWhitelistUids"
                    Log.i(TAG, line)
                    AppLog.log(line)
                }
                AudioCaptureState.diag.value = AudioCaptureState.diag.value.copy(
                    peak = peak, rms = rms.toInt(), frames = sampleCount,
                )
                rmsSumSq = 0.0
                rmsCount = 0
                lastRmsLogMs = now
            }
            val ptsUs = sampleCount * 1_000_000L / activeSampleRate
            sampleCount += read / BYTES_PER_FRAME
            try {
                val idx = enc.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    val input = enc.getInputBuffer(idx)!!
                    input.clear()
                    input.put(buf, 0, read)
                    enc.queueInputBuffer(idx, 0, read, ptsUs, 0)
                }
            } catch (t: Throwable) {
                if (running.get()) Log.e(TAG, "encoder input failed", t)
                break
            }
            if (!firstPacketLogged && AudioCaptureState.packetsSent.value > 0) {
                firstPacketLogged = true
                Log.i(TAG, "first RTP packet sent ${now - startElapsedMs}ms after cast start")
            }
        }
    }

    private fun encodeLoop() {
        val info = MediaCodec.BufferInfo()
        // Sample-count PTS from the encoder advances at exact audio cadence;
        // anchor it once to the shared elapsedRealtime epoch at the first
        // sent frame. Removes wall-clock scheduling jitter from RTP stamps
        // while preserving the common phone clock used by the video track.
        var rtpEpochUs = -1L
        while (running.get() && !Thread.currentThread().isInterrupted) {
            val enc = codec ?: continue
            val outIdx = try {
                enc.dequeueOutputBuffer(info, 10_000)
            } catch (t: Throwable) {
                if (running.get()) Log.e(TAG, "encoder output failed", t); break
            }
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                    Log.i(TAG, "encoder output format: ${enc.outputFormat}")
                outIdx >= 0 -> {
                    val out = enc.getOutputBuffer(outIdx)!!
                    if (info.size > 0 && rtspClient?.playing() == true) {
                        val frame = ByteArray(info.size)
                        out.position(info.offset)
                        out.get(frame)
                        val packetCountBefore = AudioCaptureState.packetsSent.value
                        // WH021 common capture clock (§6.2.14): same
                        // elapsedRealtime epoch as the video track's RTP
                        // stamps. Anchor the sample-count PTS to that epoch
                        // once; each later timestamp follows audio cadence.
                        val ptsUs = info.presentationTimeUs
                        if (rtpEpochUs < 0L) {
                            rtpEpochUs = SystemClock.elapsedRealtime() * 1000L - ptsUs
                        }
                        packetizer.packetize(frame, rtpEpochUs + ptsUs, activeSampleRate) { bytes ->
                            rtspClient?.sendRtp(bytes)
                        }
                        AudioCaptureState.packetsSent.value = packetCountBefore + 1
                        if (liveGate.onPacketSent() && !AudioCaptureState.live.value) {
                            AudioCaptureState.live.value = true
                            Log.i(TAG, "Pi-confirmed LIVE (PLAY ack + RTP advancing)")
                            AppLog.log("Pi-confirmed LIVE")
                        }
                        if (packetCountBefore == 0L) {
                            Log.i(TAG, "first AAC frame packetized ${System.currentTimeMillis() - startElapsedMs}ms after cast start")
                        }
                    }
                    enc.releaseOutputBuffer(outIdx, false)
                }
            }
        }
    }

    // ---------------------------------------------------------------- RTSP

    private fun rtspLoop() {
        val client = rtspClient ?: return
        var failCount = 0
        while (running.get() && !Thread.currentThread().isInterrupted) {
            val startedAt = System.currentTimeMillis()
            client.sampleRate = activeSampleRate
            val ok = try {
                client.connectAndPlay()
            } catch (t: Throwable) {
                Log.i(TAG, "RTSP connect failed: ${t.message}")
                if (running.get()) {
                    liveGate.onSessionLost()
                    AudioCaptureState.live.value = false
                    AudioCaptureState.error.value =
                        "Could not reach the Pi (RTSP): ${t.message} — retrying"
                    AppLog.log("RTSP connect failed: ${t.message}")
                }
                false
            }
            if (!ok) {
                client.teardownQuietly()
                failCount += 1
                try { Thread.sleep(LaneCapability.backoffMs(failCount)) } catch (_: InterruptedException) { break }
                continue
            }
            Log.i(TAG, "RTSP PLAY established")
            failCount = 0
            liveGate.onPlayConfirmed()
            AudioCaptureState.error.value = null
            // Keepalive + liveness: acknowledged OPTIONS every 10 s (WH016
            // T-15: 45 s cadence + 8 s read timeout meant up to ~53 s where
            // UI claimed live over a dead Pi; 10 s bounds it to ~18 s).
            // A failed read-back flips playing=false (broken), dropping us
            // back into the reconnect loop with the real error shown.
            while (running.get() && client.playing() && !Thread.currentThread().isInterrupted) {
                try { Thread.sleep(10_000) } catch (_: InterruptedException) { break }
                if (running.get() && client.playing()) client.keepalive()
            }
            if (running.get()) {
                liveGate.onSessionLost()
                AudioCaptureState.live.value = false
                AudioCaptureState.error.value = "Connection to the Pi lost — reconnecting…"
                AppLog.log("RTSP session dropped; reconnecting")
                Log.i(TAG, "RTSP session dropped after ${System.currentTimeMillis() - startedAt}ms, reconnecting (Wi-Fi recovery path)")
                client.teardownQuietly()
                try { Thread.sleep(500) } catch (_: InterruptedException) { break }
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
        // WH025 field fix: audio-lane death (e.g. BlockedDetector firing
        // on a capture-blocking app like Morphe YouTube) must NEVER tear
        // down a live video mirror. An explicit RTSP TEARDOWN ends the
        // whole Pi session (all tracks), so while Lane C is up this lane
        // exits quietly (socket close); the Pi treats an audio-only
        // close as lane-local when video is live (muted continues).
        // Video teardown / the combined stop still ends the session.
        val videoLive = VideoCaptureState.live.value || VideoCaptureState.casting.value
        val effectiveNotify = notifyPi && !videoLive
        liveGate.onCleanup()
        AudioCaptureState.live.value = false
        AudioCaptureState.casting.value = false
        rtspClient?.let { if (effectiveNotify) it.teardown() else it.teardownQuietly() }
        if (notifyPi && videoLive) {
            Log.i(TAG, "audio lane stopping while video live: quiet RTSP close (video survives on Pi)")
        }
        rtspClient = null
        captureThread?.interrupt()
        encodeThread?.interrupt()
        rtspThread?.interrupt()
        runCatching { record?.stop() }
        runCatching { record?.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        record = null
        codec = null
        // NOTE: projection.stop() fires our own onStop callback; running is
        // already false so the callback becomes a no-op. Projection token is
        // single-use per session — the next cast requests fresh consent.
        // WH025 field fix 2: stop() is TOKEN-wide — it also fires the
        // video lane's onStop, which ended the mirror 3 s after this
        // lane-local death (field 2026-12-15 23:26:33). While video is
        // live, leave the shared projection running.
        if (!videoLive) {
            runCatching { projection?.stop() }
        }
        projection = null
        restoreMusicVolume()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        Log.i(TAG, "capture pipeline stopped (packetsSent=${AudioCaptureState.packetsSent.value})")
    }

    /** Save the exact STREAM_MUSIC index, then mute it (WH018 B3). */
    private fun muteMusicStream() {
        val am = getSystemService(AudioManager::class.java) ?: return
        if (whitelistStore.savedMusicVolume == null) {
            whitelistStore.savedMusicVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        }
        am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        Log.i(TAG, "phone media muted while casting (saved=${whitelistStore.savedMusicVolume})")
    }

    /** Restore ONLY a previously saved index; never invent a volume. */
    private fun restoreMusicVolume() {
        val saved = whitelistStore.savedMusicVolume ?: return
        val am = getSystemService(AudioManager::class.java) ?: return
        am.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0)
        whitelistStore.savedMusicVolume = null
        Log.i(TAG, "phone media volume restored to $saved")
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Audio casting", NotificationManager.IMPORTANCE_LOW),
        )
        // WH018 A2: media-style shade notification (prev / play-pause /
        // next / stop) driving the SOURCE app via TransportRemote.
        val snap = TransportRemote.snapshot.value
        val trackText = listOf(snap.title, snap.artist).filter { it.isNotBlank() }.joinToString(" · ")
        val notif: Notification = CastTransportActions.build(
            context = this,
            channelId = CHANNEL_ID,
            serviceClass = AudioCaptureService::class.java,
            stopAction = ACTION_STOP,
            title = "CastPanel is casting audio",
            text = if (trackText.isNotBlank()) trackText else "Lane B · AAC ${bitrateKbps}k → TV",
            isPlaying = snap.isPlaying,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    companion object {
        const val ACTION_START = "app.castpanel.capture.START"
        const val ACTION_STOP = "app.castpanel.capture.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        const val EXTRA_HOST = "host"
        const val EXTRA_RTSP_PORT = "rtsp_port"
        const val EXTRA_BITRATE_KBPS = "bitrate_kbps"

        private const val TAG = "CastPanelAudio"
        private const val CHANNEL_ID = "cast_capture"
        private const val NOTIF_ID = 42
        private const val PREFERRED_SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        private const val BYTES_PER_FRAME = 4 // stereo PCM16

        fun startIntent(
            context: Context,
            resultCode: Int,
            data: Intent,
            host: String,
            rtspPort: Int,
            bitrateKbps: Int,
        ): Intent = Intent(context, AudioCaptureService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_PROJECTION_DATA, data)
            putExtra(EXTRA_HOST, host)
            putExtra(EXTRA_RTSP_PORT, rtspPort)
            putExtra(EXTRA_BITRATE_KBPS, bitrateKbps)
        }

        fun stopIntent(context: Context): Intent =
            Intent(context, AudioCaptureService::class.java).apply { action = ACTION_STOP }

        fun restartBitrateIntent(context: Context, bitrateKbps: Int): Intent =
            Intent(context, AudioCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_BITRATE_KBPS, bitrateKbps)
            }
    }
}

/* RtpPacketizer moved to RtpPacketizer.kt (WH015 T-02). */
