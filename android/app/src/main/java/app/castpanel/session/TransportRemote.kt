package app.castpanel.session

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * WH018 A1/A4 + WH019 T5: ONE live MediaController for the source app's
 * session (BitChord stays the media session — we never create our own),
 * rebuilt by [refresh] whenever the active-session set changes (poll +
 * NotificationListenerService.onActiveSessionsChanged), with registered
 * callbacks so [snapshot] tracks PlaybackState/Metadata immediately.
 *
 * Commands are decided by [TransportPolicy] and sent two ways, always
 * verified by re-reading PlaybackState: (1) the media-key route
 * (AudioManager.dispatchMediaKeyEvent — the headset-button path into the
 * system media-button session), then (2) TransportControls directly.
 * Device evidence (WH018 E03 probe, 2026-12-14): BitChord's Media3 session
 * silently ignores TransportControls play/pause/next yet flips correctly
 * on system media keys, while the even older per-controller
 * dispatchMediaButtonEvent was ignored by Media3 entirely. A command
 * neither path can verify yields [Result.Rejected] + the notice "This app
 * did not accept the command" instead of silently doing nothing (WH018 A4).
 */
object TransportRemote {  // public: CastPanelState.dispatchTransport returns Result

    private const val TAG = "CastTransport"
    /** Verify window per path (media-key, then direct) in milliseconds. */
    private const val VERIFY_MS = 3_000L

    data class QueueEntry(
        val id: Long,
        val title: String,
        val subtitle: String,
    )

    data class Snapshot(
        val pkg: String = "",
        val label: String = "",
        val title: String = "",
        val artist: String = "",
        val album: String = "",
        val isPlaying: Boolean = false,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val actionsMask: Long = 0,
        val hasSession: Boolean = false,
        /** Notification-listener grant present (getActiveSessions allowed). */
        val hasAccess: Boolean = false,
        /** Source app's media-session queue, when it publishes one. */
        val queue: List<QueueEntry> = emptyList(),
        val activeQueueId: Long = -1L,
    )

    enum class Result { Applied, Rejected, NoSession, NoAccess }

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    /** Transient user-facing transport outcome ("This app did not accept…"). */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    @Volatile
    private var controller: MediaController? = null

    private val controllerCallback: MediaController.Callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            publishFrom(controller)
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            publishFrom(controller)
        }

        override fun onSessionDestroyed() {
            synchronized(this@TransportRemote) {
                val c: MediaController? = controller
                if (c != null) {
                    runCatching { c.unregisterCallback(controllerCallback) }
                    controller = null
                }
            }
            _snapshot.value = _snapshot.value.copy(hasSession = false)
        }
    }

    /**
     * Re-read the active sessions, keep the best controller, (re)register
     * callbacks, and publish a fresh snapshot. [preferredPkg] breaks ties
     * toward the session we already monitor (avoids flip-flopping).
     */
    @Synchronized
    fun refresh(context: Context, preferredPkg: String? = null) {
        val manager = context.getSystemService(MediaSessionManager::class.java)
        val sessions = try {
            manager?.getActiveSessions(ComponentName(context, NotificationAccess::class.java))
        } catch (e: SecurityException) {
            Log.i(TAG, "getActiveSessions denied (notification access not granted)")
            detachLocked()
            _snapshot.value = Snapshot(hasAccess = false)
            return
        } catch (t: Throwable) {
            Log.i(TAG, "getActiveSessions failed: ${t.message}")
            detachLocked()
            _snapshot.value = _snapshot.value.copy(hasSession = false)
            return
        }
        if (sessions.isNullOrEmpty()) {
            detachLocked()
            _snapshot.value = Snapshot(hasAccess = true)
            return
        }
        fun score(c: MediaController): Int {
            var s = 0
            if (c.playbackState?.state == PlaybackState.STATE_PLAYING) s += 4
            if (preferredPkg != null && c.packageName == preferredPkg) s += 2
            if (!c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank()) s += 1
            return s
        }
        val best = sessions.maxByOrNull { score(it) } ?: run {
            detachLocked()
            _snapshot.value = Snapshot(hasAccess = true)
            return
        }
        if (best !== controller) {
            detachLocked()
            controller = best
            runCatching { best.registerCallback(controllerCallback) }
            Log.i(TAG, "active session -> ${best.packageName}")
        }
        publishFrom(best, hasAccess = true)
    }

    private fun detachLocked() {
        controller?.let { runCatching { it.unregisterCallback(controllerCallback) } }
        controller = null
    }

    private fun publishFrom(c: MediaController?, hasAccess: Boolean = _snapshot.value.hasAccess) {
        if (c == null) return
        val meta = c.metadata
        val pb = c.playbackState
        val pkg = c.packageName
        fun metaText(vararg keys: String): String {
            if (meta == null) return ""
            for (k in keys) {
                val v = meta.getString(k)
                if (!v.isNullOrBlank()) return v
            }
            return ""
        }
        val queue = runCatching {
            c.queue.orEmpty().take(30).map { item ->
                val desc = item.description
                QueueEntry(
                    id = item.queueId,
                    title = desc?.title?.toString().orEmpty(),
                    subtitle = desc?.subtitle?.toString().orEmpty(),
                )
            }
        }.getOrDefault(emptyList())
        _snapshot.value = Snapshot(
            pkg = pkg,
            label = pkg, // label resolved by UI layer (needs PackageManager); pkg is stable identity
            title = metaText(
                MediaMetadata.METADATA_KEY_DISPLAY_TITLE,
                MediaMetadata.METADATA_KEY_TITLE,
            ),
            artist = metaText(
                MediaMetadata.METADATA_KEY_ARTIST,
                MediaMetadata.METADATA_KEY_AUTHOR,
                MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
                MediaMetadata.METADATA_KEY_WRITER,
            ),
            album = metaText(MediaMetadata.METADATA_KEY_ALBUM),
            isPlaying = pb?.state == PlaybackState.STATE_PLAYING,
            positionMs = pb?.position ?: 0L,
            durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
            actionsMask = pb?.actions ?: 0L,
            hasSession = true,
            hasAccess = hasAccess,
            queue = queue,
            activeQueueId = pb?.activeQueueItemId ?: -1L,
        )
    }

    /** Jump to an item from the source app's published media queue. */
    fun skipToQueueItem(context: Context, queueId: Long): Result {
        val snap = _snapshot.value
        if (!snap.hasAccess) {
            _notice.value = "Transport needs notification access"
            return Result.NoAccess
        }
        val c = controller ?: run {
            refresh(context)
            controller
        } ?: run {
            _notice.value = "No playing app found"
            return Result.NoSession
        }
        return try {
            c.transportControls.skipToQueueItem(queueId)
            _notice.value = null
            refresh(context, snap.pkg)
            Result.Applied
        } catch (t: Throwable) {
            Log.i(TAG, "skipToQueueItem failed: ${t.message}")
            _notice.value = "This app did not accept the command"
            Result.Rejected
        }
    }

    fun currentController(): MediaController? = controller

    /** Identity of the current artwork (URI + size + pixel-sample hash).
     *  Media3 updates title before artwork sometimes: without this in
     *  the poll key, a title change sends the OLD sleeve and the new
     *  artwork never re-sends (same title/artist key) — TV thumbnail
     *  stayed stale while the title updated. */
    fun currentArtKey(): String {
        val meta = controller?.metadata ?: return ""
        val uri = meta.getString(MediaMetadata.METADATA_KEY_ART_URI)
            ?: meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI) ?: ""
        val bmp = meta.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: return uri
        var h = 0
        val stepX = maxOf(1, bmp.width / 16)
        val stepY = maxOf(1, bmp.height / 16)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                h = h * 31 + bmp.getPixel(x, y)
                x += stepX
            }
            y += stepY
        }
        return "$uri|${bmp.width}x${bmp.height}|$h"
    }

    /** Album artwork as a small JPEG for the TV now-playing card.
     *  Called only on track change from the metadata poll (IO thread). */
    fun currentArtJpeg(): ByteArray? {
        val meta = controller?.metadata ?: return null
        val bmp = meta.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: return null
        return runCatching {
            val scaled = scaleArt(bmp, 320)
            val out = java.io.ByteArrayOutputStream()
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 72, out)
            out.toByteArray()
        }.getOrNull()
    }

    /** Artwork for the in-app player, scaled to [maxPx] (IO thread). */
    fun currentArtBitmap(maxPx: Int): android.graphics.Bitmap? {
        val meta = controller?.metadata ?: return null
        val bmp = meta.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: return null
        return runCatching { scaleArt(bmp, maxPx) }.getOrNull()
    }

    private fun scaleArt(bmp: android.graphics.Bitmap, maxPx: Int): android.graphics.Bitmap {
        if (bmp.width <= maxPx && bmp.height <= maxPx) return bmp
        val s = maxPx.toFloat() / maxOf(bmp.width, bmp.height)
        return android.graphics.Bitmap.createScaledBitmap(
            bmp, (bmp.width * s).toInt().coerceAtLeast(1),
            (bmp.height * s).toInt().coerceAtLeast(1), true,
        )
    }

    /**
     * Apply a transport action to the source session and VERIFY by
     * re-reading PlaybackState (within ~1 s for play/pause/stop).
     * Blocking: call off the main thread.
     */
    fun apply(context: Context, action: String, seekPositionMs: Long = 0L): Result {
        val snap = _snapshot.value
        if (!snap.hasAccess) {
            _notice.value = "Transport needs notification access"
            return Result.NoAccess
        }
        val c = controller ?: run {
            // One refresh chance: the poll may lag a just-started session.
            refresh(context)
            controller
        } ?: run {
            _notice.value = "No playing app found"
            return Result.NoSession
        }
        // Seek is handled before the button policy: seek_to is a valid
        // action even though TransportPolicy.Call only models buttons.
        if (action.equals("seek", true) || action.equals("seek_to", true)) {
            return applySeek(c, snap, seekPositionMs, context)
        }
        val call = TransportPolicy.decide(action, snap.isPlaying, snap.actionsMask)
        if (call == TransportPolicy.Call.UNSUPPORTED) {
            Log.i(TAG, "action '$action' unsupported by ${snap.pkg} (mask=${snap.actionsMask})")
            _notice.value = "This app did not accept the command"
            return Result.Rejected
        }
        val expected = TransportPolicy.expectedIsPlaying(call, snap.isPlaying)
        // Path 1: media-key dispatch (the headset-button route). Proven on
        // BitChord's Media3 session (WH018 E03 device probe): its
        // TransportControls commands are silently ignored, while system
        // media-key routing to the media-button session flips play/pause.
        // CANONICAL FIX documented for the report (WH018 A1/A4 deviation).
        if (dispatchViaMediaKey(context, call)) {
            if (verify(context, snap, call, expected)) return Result.Applied
            Log.i(TAG, "media-key $call did not verify on ${snap.pkg}; trying direct controls")
        }
        // Path 2: direct TransportControls on the bound controller.
        try {
            val controls = c.transportControls
            when (call) {
                TransportPolicy.Call.PLAY -> controls.play()
                TransportPolicy.Call.PAUSE -> controls.pause()
                TransportPolicy.Call.NEXT -> controls.skipToNext()
                TransportPolicy.Call.PREVIOUS -> controls.skipToPrevious()
                TransportPolicy.Call.STOP -> controls.stop()
                TransportPolicy.Call.UNSUPPORTED -> Unit
            }
        } catch (t: Throwable) {
            Log.i(TAG, "transportControls.${call.name} failed: ${t.message}")
            _notice.value = "This app did not accept the command"
            return Result.Rejected
        }
        Log.i(TAG, "dispatched $call (direct) to ${snap.pkg} (wasPlaying=${snap.isPlaying})")
        if (verify(context, snap, call, expected)) return Result.Applied
        refresh(context, snap.pkg)
        Log.i(TAG, "verify failed for $call on ${snap.pkg} (state still ${controller?.playbackState?.state})")
        _notice.value = "This app did not accept the command"
        return Result.Rejected
    }

    private fun applySeek(
        c: MediaController,
        snap: Snapshot,
        seekPositionMs: Long,
        context: Context,
    ): Result {
        if (!TransportPolicy.canSeek(snap.actionsMask)) {
            _notice.value = "This app did not accept the command"
            return Result.Rejected
        }
        return try {
            c.transportControls.seekTo(seekPositionMs)
            _notice.value = null
            refresh(context, snap.pkg)
            Result.Applied
        } catch (t: Throwable) {
            Log.i(TAG, "seekTo failed: ${t.message}")
            _notice.value = "This app did not accept the command"
            Result.Rejected
        }
    }

    /**
     * Verify-by-reread (WH018 A1): poll the live PlaybackState until it
     * matches the expected category. Media3 sources can take seconds to
     * flip, so poll up to [VERIFY_MS] before honestly reporting failure.
     * For NEXT/PREVIOUS the check is a changed title or a restarted
     * position instead of a play-state flip.
     */
    private fun verify(context: Context, before: Snapshot, call: TransportPolicy.Call, expected: Boolean?): Boolean {
        val deadline = SystemClock.uptimeMillis() + VERIFY_MS
        while (SystemClock.uptimeMillis() < deadline) {
            try { Thread.sleep(200) } catch (_: InterruptedException) { break }
            val pb = controller?.playbackState
            val nowPlaying = pb?.state == PlaybackState.STATE_PLAYING
            val ok = if (expected != null) {
                nowPlaying == expected
            } else {
                val meta = controller?.metadata
                val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
                val pos = pb?.position ?: 0L
                title != before.title || pos < before.positionMs
            }
            if (ok) {
                _notice.value = null
                refresh(context, before.pkg)
                return true
            }
        }
        return false
    }

    /** Headset-button path: AudioManager media-key dispatch to the
     *  system's media-button session (down+up pair, like a real key). */
    private fun dispatchViaMediaKey(context: Context, call: TransportPolicy.Call): Boolean {
        val code = when (call) {
            TransportPolicy.Call.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
            TransportPolicy.Call.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
            TransportPolicy.Call.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            TransportPolicy.Call.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            TransportPolicy.Call.STOP -> KeyEvent.KEYCODE_MEDIA_STOP
            TransportPolicy.Call.UNSUPPORTED -> return false
        }
        val am = context.getSystemService(android.media.AudioManager::class.java) ?: return false
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0)
        val up = KeyEvent(now, now + 50, KeyEvent.ACTION_UP, code, 0)
        return runCatching {
            am.dispatchMediaKeyEvent(down)
            am.dispatchMediaKeyEvent(up)
            true
        }.onFailure { Log.i(TAG, "dispatchMediaKeyEvent failed: ${it.message}") }.getOrDefault(false)
    }

    fun clearNotice() {
        _notice.value = null
    }
}
