package app.castpanel.ui

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.util.Log
import androidx.core.content.ContextCompat
import app.castpanel.capture.AudioCaptureService
import app.castpanel.capture.AudioCaptureState
import app.castpanel.capture.VideoCaptureService
import app.castpanel.capture.VideoCaptureState
import app.castpanel.data.StoredReceiver
import app.castpanel.data.TokenStore
import app.castpanel.data.WhitelistStore
import app.castpanel.adfree.AdFreeResolver
import app.castpanel.adfree.ResolveResult
import app.castpanel.control.AppLog
import app.castpanel.control.PhoneApiServer
import app.castpanel.net.AmbientClient
import app.castpanel.net.AmbientStatus
import app.castpanel.net.PiStats
import app.castpanel.net.ControlClient
import app.castpanel.net.ControlStatus
import app.castpanel.net.DiscoveredReceiver
import app.castpanel.net.PairResult
import app.castpanel.net.PairingClient
import app.castpanel.net.ReceiverDiscovery
import app.castpanel.net.WsProtocol
import app.castpanel.session.TransportRemote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

sealed interface PairUiState {
    data object Idle : PairUiState
    data object Pairing : PairUiState
    data class WrongCode(val attemptsLeft: Int) : PairUiState
    data class Locked(val retryAfterSec: Int) : PairUiState
    data class Failed(val message: String) : PairUiState
}

/** Lane AF-2 link-cast UI state; Playing only ever comes from a Pi ack (WH015 SS3). */
sealed interface LinkUiState {
    data object Idle : LinkUiState
    data object Resolving : LinkUiState
    data object WaitingPiAck : LinkUiState
    data class Playing(val title: String) : LinkUiState
    data class Failed(val message: String) : LinkUiState
}

/** WH025 PATCH: who the transport bar drives — exactly one, never both. */
enum class ControlTarget { Phone, Pi }

/** WH025: latest Pi watch.status snapshot (null = not synced yet). */
data class WatchStatusUi(
    val positionSec: Double?,
    val durationSec: Double,
    val paused: Boolean,
    val speed: Float,
    val sid: Int?,
    val title: String,
)

/** Playing app's media session (M2 MediaSessionMonitor poll). */
data class NowPlaying(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val appLabel: String = "",
    val appPackage: String = "",
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val hasSession: Boolean = false,
)

data class ReceiverRow(
    val name: String,
    val host: String,
    val port: Int,
    val paired: Boolean,
    val online: Boolean,
    val statusText: String,
)

/**
 * Owns M1 runtime state: discovery results, pairing, stored token, and the
 * control connection. Created once by CastPanelApp; discovery starts on
 * [start] and the control client auto-reconnects while a token is stored.
 */
class CastPanelState(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val tokenStore = TokenStore(context)
    private val settingsPrefs = appContext.getSharedPreferences("castpanel_settings", Context.MODE_PRIVATE)
    private val discovery = ReceiverDiscovery(context)
    private val pairingClient = PairingClient()
    private val control = ControlClient()

    val discovered: StateFlow<List<DiscoveredReceiver>> = discovery.receivers
    val discovering: StateFlow<Boolean> = discovery.discovering
    val controlStatus: StateFlow<ControlStatus> = control.status
    val lastRttMs: StateFlow<Int?> = control.lastRttMs

    private val _stored = MutableStateFlow<StoredReceiver?>(tokenStore.load())
    private val _pairState = MutableStateFlow<PairUiState>(PairUiState.Idle)
    val pairState: StateFlow<PairUiState> = _pairState

    private val _selectedHost = MutableStateFlow<String?>(null)
    val selectedHost: StateFlow<String?> = _selectedHost

    // ---- M2: media session monitor, cast control, audio bitrate ----
    private val _nowPlaying = MutableStateFlow(NowPlaying())
    val nowPlaying: StateFlow<NowPlaying> = _nowPlaying.asStateFlow()

    private val _mediaAccess = MutableStateFlow(false)
    /** True once the notification-listener grant lets us read other apps' sessions. */
    val mediaAccess: StateFlow<Boolean> = _mediaAccess.asStateFlow()

    private val _audioBitrateKbps = MutableStateFlow(
        settingsPrefs.getInt(KEY_AUDIO_BITRATE_KBPS, 128).coerceIn(96, 192),
    )
    val audioBitrateKbps: StateFlow<Int> = _audioBitrateKbps.asStateFlow()

    // WH018 B1/B3: persisted whitelist + mute toggle (WhitelistStore is the
    // source of truth; these flows mirror it for Compose).
    private val whitelistStore = WhitelistStore(appContext)
    private val _whitelist = MutableStateFlow(whitelistStore.whitelist())
    val whitelist: StateFlow<Set<String>> = _whitelist.asStateFlow()
    private val _mutePhoneMedia = MutableStateFlow(whitelistStore.mutePhoneMediaWhileCasting)
    val mutePhoneMedia: StateFlow<Boolean> = _mutePhoneMedia.asStateFlow()
    /** Transient transport outcome from TransportRemote (WH018 A4). */
    val transportNotice: StateFlow<String?> = TransportRemote.notice

    // Lane AF-2 (link casting, PLAN SS6.5): Pi-ack-gated link session state.
    private val _linkState = MutableStateFlow<LinkUiState>(LinkUiState.Idle)
    val linkState: StateFlow<LinkUiState> = _linkState.asStateFlow()

    // WH026 ambient idle: Pi-downloaded Google Photos slideshow shown
    // on the TV when idle (receiverd /ambient). The Settings screen
    // polls refreshAmbient() every 10 s while visible.
    private val ambientClient = AmbientClient()
    private val _ambientStatus = MutableStateFlow<AmbientStatus?>(null)
    val ambientStatus: StateFlow<AmbientStatus?> = _ambientStatus.asStateFlow()
    private val _piTempC = MutableStateFlow<Double?>(null)
    val piTempC: StateFlow<Double?> = _piTempC.asStateFlow()
    private val _piStats = MutableStateFlow<PiStats?>(null)
    val piStats: StateFlow<PiStats?> = _piStats.asStateFlow()
    private val _ambientError = MutableStateFlow<String?>(null)
    val ambientError: StateFlow<String?> = _ambientError.asStateFlow()

    private fun ambientTarget(): Pair<String, Int>? =
        _stored.value?.let { it.host to it.port }
            ?: rows.value.firstOrNull { it.paired }?.let { it.host to it.port }

    fun refreshAmbient() {
        val (host, port) = ambientTarget() ?: return
        scope.launch(Dispatchers.IO) {
            ambientClient.fetchStatus(host, port)?.let { _ambientStatus.value = it }
            ambientClient.fetchPiTemp(host, port)?.let { _piTempC.value = it }
            ambientClient.fetchPiStats(host, port)?.let { _piStats.value = it }
        }
    }

    private fun postAmbient(body: JSONObject) {
        val target = ambientTarget()
        if (target == null) {
            _ambientError.value = "No paired receiver."
            return
        }
        val (host, port) = target
        _ambientError.value = null
        scope.launch(Dispatchers.IO) {
            val status = ambientClient.postAmbient(host, port, body)
            if (status != null) {
                _ambientStatus.value = status
            } else {
                _ambientError.value = "Could not reach the Pi. Check Wi-Fi and try again."
            }
        }
    }

    fun setAmbientEnabled(on: Boolean) =
        postAmbient(JSONObject().put("action", "set_enabled").put("enabled", on))

    private fun postAmbientLinks(albums: List<Pair<String, String>>) {
        val arr = org.json.JSONArray()
        albums.forEach { (url, name) ->
            arr.put(JSONObject().put("url", url).put("name", name))
        }
        postAmbient(JSONObject().put("action", "set_links").put("links", arr))
    }

    /** Add an album under an owner-given [name] (blank = Google's title). */
    fun addAmbientAlbum(name: String, url: String) {
        val cur = _ambientStatus.value?.links.orEmpty()
            .map { it.url to (it.name ?: "") }
        if (cur.any { it.first == url.trim() }) return
        postAmbientLinks(cur + (url.trim() to name.trim()))
    }

    /** Rename one album (owner-given name); blank clears to Google's title. */
    fun renameAmbientAlbum(url: String, name: String) =
        postAmbient(
            JSONObject().put("action", "set_name")
                .put("url", url).put("name", name.trim()))

    fun removeAmbientAlbum(url: String) {
        val cur = _ambientStatus.value?.links.orEmpty()
            .filter { it.url != url }
            .map { it.url to (it.name ?: "") }
        postAmbientLinks(cur)
    }

    /** Play the ticked albums now on the TV (shuffled when 2+);
     * empty list = all albums mixed. */
    fun setAmbientActiveAlbums(urls: List<String>) =
        postAmbient(
            JSONObject().put("action", "set_active")
                .put("urls", JSONArray(urls)))

    /** Smart face-detection auto-rotation of sideways ambient photos. */
    fun setAmbientSmartRotate(enabled: Boolean) =
        postAmbient(
            JSONObject().put("action", "set_smart_rotate")
                .put("enabled", enabled))

    fun refreshAmbientPhotos() =
        postAmbient(JSONObject().put("action", "refresh"))

    // WH025 PATCH: explicit control target. Pi iff a Watch link session
    // is active on the Pi (WaitingPiAck counts: the Pi owns playback
    // from session.start and commands land there immediately). The
    // bar then drives the Pi ONLY and renders watch.status; the phone
    // source path is untouched. Cleared outside Playing/WaitingPiAck.
    private val _controlTarget = MutableStateFlow(ControlTarget.Phone)
    val controlTarget: StateFlow<ControlTarget> = _controlTarget.asStateFlow()
    private val _watchStatus = MutableStateFlow<WatchStatusUi?>(null)
    val watchStatus: StateFlow<WatchStatusUi?> = _watchStatus.asStateFlow()
    @Volatile private var lastSubSid: Int? = null

    // WH024: last link source text + bookmark key (the bookmark is the
    // Pi position at session end; the next cast of the same link resumes).
    @Volatile private var lastLinkText = ""
    @Volatile private var lastLinkKey = ""
    private val _sharedLink = MutableStateFlow<String?>(null)
    /** Pending ACTION_SEND text from another app; HomeScreen consumes it. */
    val sharedLink: StateFlow<String?> = _sharedLink.asStateFlow()
    private var linkAckJob: Job? = null

    private var labelCachePkg: String? = null
    private var labelCache: String = ""
    private var lastSentMetadataKey: String? = null

    /** Rows for the Receivers screen: stored receiver first, then discovered. */
    val rows: StateFlow<List<ReceiverRow>> = combine(
        discovered, _stored, controlStatus,
    ) { found, stored, status ->
        val rows = mutableListOf<ReceiverRow>()
        if (stored != null) {
            val onlineNow = found.any { it.host == stored.host } ||
                status == ControlStatus.Connected
            rows += ReceiverRow(
                name = stored.name,
                host = stored.host,
                port = stored.port,
                paired = true,
                online = onlineNow,
                statusText = when {
                    status == ControlStatus.Connected -> "Paired · connected"
                    onlineNow -> "Paired · ${stored.host}"
                    else -> "Paired · last seen at ${stored.host}"
                },
            )
        }
        found.filterNot { it.host == stored?.host }.forEach { receiver ->
            rows += ReceiverRow(
                name = receiver.name,
                host = receiver.host,
                port = receiver.port,
                paired = false,
                online = true,
                statusText = receiver.host,
            )
        }
        rows
    }.stateIn(scope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        // WH018 B3 crash safety: a previous process died mid-cast with the
        // mute toggle on -> restore the saved index at app launch. Only a
        // saved index is restored; never invent a volume.
        if (!AudioCaptureState.casting.value) {
            whitelistStore.savedMusicVolume?.let { saved ->
                runCatching {
                    appContext.getSystemService(AudioManager::class.java)
                        ?.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0)
                    whitelistStore.savedMusicVolume = null
                    Log.i(TAG, "restored phone media volume $saved after crash-interrupted cast")
                }
            }
        }
        AudioCaptureState.bitrateKbps.value = _audioBitrateKbps.value
        // Pi-relayed remote keys (TV side) drive the same MediaController path.
        control.onMediaKey = { key -> dispatchMediaKey(key) }
        control.onSessionState = { state, error, title, position, duration ->
            onLinkSessionState(state, error, title, position, duration)
        }
        control.onWatchStatus = { position, duration, paused, speed, sid, title, _ ->
            if (sid != null) lastSubSid = sid
            _watchStatus.value =
                WatchStatusUi(position, duration, paused, speed.toFloat(), sid, title)
        }
        // WH025 PATCH: the target follows the Pi-acked link state only.
        scope.launch {
            _linkState.collect { ls ->
                val pi = ls is LinkUiState.Playing || ls is LinkUiState.WaitingPiAck
                val target = if (pi) ControlTarget.Pi else ControlTarget.Phone
                if (_controlTarget.value != target) {
                    _controlTarget.value = target
                    Log.i(TAG, "control target -> $target (link=${ls::class.simpleName})")
                }
                if (!pi) _watchStatus.value = null
            }
        }
        control.onWatchReresolve = { rung, reason, position ->
            onWatchReresolve(rung, reason, position)
        }
        control.onRequestIdr = { VideoCaptureService.requestIdrNow() }
        scope.launch {
            while (true) {
                pollMediaSession()
                delay(1500)
            }
        }
        _stored.value?.let { stored ->
            Log.i(TAG, "restored paired receiver ${stored.name} at ${stored.host}")
            control.start(stored.host, stored.port, stored.token)
        }
        scope.launch {
            _stored.collect { stored ->
                _selectedHost.value = stored?.host ?: _selectedHost.value
            }
        }
        // WH016 B1: embedded loopback control API (127.0.0.1:8790). Failure
        // to bind must never crash the app; it is logged and /status stays
        // unavailable until the next process start.
        scope.launch(Dispatchers.IO) {
            runCatching { PhoneApiServer(appContext, this@CastPanelState).apply { start() } }
                .onSuccess {
                    AppLog.log("phone-api listening 127.0.0.1:8790")
                    Log.i(TAG, "phone API listening on 127.0.0.1:8790")
                }
                .onFailure { t ->
                    AppLog.log("phone-api start failed: ${t.message}")
                    Log.e(TAG, "phone API failed to start", t)
                }
        }
    }

    // ---- WH016 B1: phone control API surface -------------------------------

    private val _pendingCastRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Emitted by POST /start/audio; HomeScreen collects and runs the consent chain. */
    val pendingCastRequests: SharedFlow<Unit> = _pendingCastRequests.asSharedFlow()

    /** Resolve a receiver by host or name (case-insensitive) for the control API. */
    fun receiverById(id: String): ReceiverRow? =
        rows.value.firstOrNull {
            it.host.equals(id, ignoreCase = true) || it.name.equals(id, ignoreCase = true)
        }

    /**
     * Blocking pair used by POST /pair (runs on the API worker thread).
     * Applies exactly the same side effects as the UI pairing path.
     */
    fun pairBlocking(host: String, port: Int, code: String): PairResult {
        val result = pairingClient.pair(host, port, code)
        if (result is PairResult.Success) {
            val name = rows.value.firstOrNull { it.host == host }?.name ?: "Receiver"
            applyPairSuccess(result.token, host, port, name)
        }
        return result
    }

    private fun applyPairSuccess(token: String, host: String, port: Int, name: String) {
        val stored = StoredReceiver(token, host, port, name)
        tokenStore.save(stored)
        _stored.value = stored
        _selectedHost.value = host
        control.start(host, port, token)
    }

    /**
     * Entry point for POST /start/audio. MediaProjection consent cannot be
     * granted programmatically: when no cast is running this only signals
     * HomeScreen to run the existing permission+consent chain (one tap).
     * Returns true when a cast was already running (no consent needed).
     */
    fun requestStartAudioFromApi(): Boolean {
        if (AudioCaptureState.casting.value) return true
        _pendingCastRequests.tryEmit(Unit)
        return false
    }

    private val _pendingVideoRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Emitted by POST /start/video; HomeScreen runs the Lane C consent chain. */
    val pendingVideoRequests: SharedFlow<Unit> = _pendingVideoRequests.asSharedFlow()

    /** Entry point for POST /start/video (mirrors requestStartAudioFromApi). */
    fun requestStartVideoFromApi(): Boolean {
        if (VideoCaptureState.casting.value) return true
        _pendingVideoRequests.tryEmit(Unit)
        return false
    }

    fun setWhitelistPackage(pkg: String, included: Boolean) {
        val next = _whitelist.value.toMutableSet().apply { if (included) add(pkg) else remove(pkg) }
        whitelistStore.setWhitelist(next)
        _whitelist.value = next
        Log.i(TAG, "whitelist -> $next")
        if (AudioCaptureState.casting.value) {
            // WH019 T6: changing the whitelist mid-cast restarts capture so
            // the new UID filter applies (fresh consent chain via HomeScreen).
            AppLog.log("whitelist changed mid-cast; restarting capture")
            stopCast()
            _pendingCastRequests.tryEmit(Unit)
        }
    }

    fun setMutePhoneMedia(enabled: Boolean) {
        whitelistStore.mutePhoneMediaWhileCasting = enabled
        _mutePhoneMedia.value = enabled
        Log.i(TAG, "mute phone media while casting -> $enabled")
    }

    fun start() {
        discovery.start()
    }

    fun stop() {
        discovery.stop()
    }

    fun restartDiscovery() {
        discovery.stop()
        discovery.start()
    }

    fun select(host: String) {
        _selectedHost.value = host
    }

    /**
     * Pair with the 6-digit code shown on the TV. [manualIp] overrides the
     * discovered address when the user typed one (discovery fallback, S2).
     */
    fun pair(code: String, manualIp: String? = null) {
        val targetHost = manualIp?.takeIf { it.isNotBlank() }
            ?: _selectedHost.value
            ?: rows.value.firstOrNull()?.host
            ?: _stored.value?.host
            ?: run {
                _pairState.value =
                    PairUiState.Failed("No receiver selected. Wait for discovery or enter its IP.")
                return
            }
        val targetPort = rows.value.firstOrNull { it.host == targetHost }?.port ?: 8787
        val targetName = rows.value.firstOrNull { it.host == targetHost }?.name ?: "Receiver"
        _pairState.value = PairUiState.Pairing
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                pairingClient.pair(targetHost, targetPort, code)
            }
            when (result) {
                is PairResult.Success -> {
                    applyPairSuccess(result.token, targetHost, targetPort, targetName)
                    _pairState.value = PairUiState.Idle
                    Log.i(TAG, "paired with $targetName at $targetHost")
                }
                is PairResult.WrongCode ->
                    _pairState.value = PairUiState.WrongCode(result.attemptsLeft)
                is PairResult.Locked ->
                    _pairState.value = PairUiState.Locked(result.retryAfterSec)
                is PairResult.Failed ->
                    _pairState.value = PairUiState.Failed(result.message)
            }
        }
    }

    /** Forget the stored receiver/token (Settings "Reset pairing token"). Also unpairs on the Pi. */
    fun forget() {
        if (AudioCaptureState.casting.value) stopCast()
        // Best-effort unpair so the Pi rotates its token and clears paired state.
        control.sendJson(WsProtocol.unpair())
        tokenStore.clear()
        _stored.value = null
        _pairState.value = PairUiState.Idle
        control.stop()
        Log.i(TAG, "forgot stored receiver (unpair sent to Pi)")
    }

    // ---------------------------------------------------------------- M2 cast

    fun setCastError(message: String?) {
        AudioCaptureState.error.value = message
    }

    /** Persist + apply the audio bitrate; restarts the encoder live if casting. */
    fun setAudioBitrate(kbps: Int) {
        val clamped = when (kbps) {
            96, 192 -> kbps
            else -> 128
        }
        _audioBitrateKbps.value = clamped
        AudioCaptureState.bitrateKbps.value = clamped
        settingsPrefs.edit().putInt(KEY_AUDIO_BITRATE_KBPS, clamped).apply()
        Log.i(TAG, "audio bitrate set to ${clamped}kbps (casting=${AudioCaptureState.casting.value})")
        if (AudioCaptureState.casting.value) {
            appContext.startService(AudioCaptureService.restartBitrateIntent(appContext, clamped))
        }
    }

    /** Start Lane B from a granted projection-consent activity result. */
    fun startCast(resultCode: Int, data: Intent) {
        val stored = _stored.value ?: run {
            AudioCaptureState.error.value = "Pair a receiver first."
            return
        }
        AudioCaptureState.error.value = null
        val intent = AudioCaptureService.startIntent(
            appContext, resultCode, data, stored.host, RTSP_PORT, _audioBitrateKbps.value,
        )
        ContextCompat.startForegroundService(appContext, intent)
        control.sendJson(WsProtocol.castState("casting", "B", _audioBitrateKbps.value * 1000))
        // Push current metadata immediately so the TV OSD is right from frame one.
        lastSentMetadataKey = null
        scope.launch { pollMediaSession(forceSend = true) }
        Log.i(TAG, "cast requested -> ${stored.host}:$RTSP_PORT @ ${_audioBitrateKbps.value}kbps")
    }

    /** Start Lane C (video) from a granted projection-consent result (WH020). */
    fun startCastVideo(resultCode: Int, data: Intent) {
        val stored = _stored.value ?: run {
            VideoCaptureState.error.value = "Pair a receiver first."
            return
        }
        VideoCaptureState.error.value = null
        val intent = VideoCaptureService.startIntent(
            appContext, resultCode, data, stored.host, RTSP_PORT,
        )
        ContextCompat.startForegroundService(appContext, intent)
        control.sendJson(WsProtocol.castState("casting", "C", 6_000_000))
        Log.i(TAG, "video cast requested -> ${stored.host}:$RTSP_PORT")
        // WH025 honest framing: a screen cast whose video track never
        // reaches the Pi must fail loudly, not masquerade as casting.
        scope.launch {
            delay(10_000)
            if (VideoCaptureState.casting.value && !VideoCaptureState.live.value &&
                VideoCaptureState.error.value == null) {
                VideoCaptureState.error.value =
                    "Video didn't start on the TV within 10s \u2014 check the screen-capture prompt and try again."
                Log.w(TAG, "video cast: Pi never confirmed LIVE within 10s")
            }
        }
    }

    fun stopCast() {
        appContext.startService(AudioCaptureService.stopIntent(appContext))
        appContext.startService(VideoCaptureService.stopIntent(appContext))
        control.sendJson(WsProtocol.castState("idle"))
        Log.i(TAG, "cast stop requested")
    }

    // ---- Lane AF-2: link casting (resolve on phone, Pi plays direct URLs) ----

    fun setSharedLink(text: String) {
        _sharedLink.value = text
    }

    fun consumeSharedLink() {
        _sharedLink.value = null
    }

    fun castLink(text: String) {
        scope.launch { castLinkInternal(text) }
    }

    private suspend fun castLinkInternal(text: String) {
        linkAckJob?.cancel()
        AudioCaptureState.error.value = null
        // One TV owner: a link cast replaces capture lanes (and any old link).
        if (AudioCaptureState.casting.value || VideoCaptureState.casting.value) stopCast()
        if (_linkState.value is LinkUiState.Playing || _linkState.value is LinkUiState.WaitingPiAck) {
            control.sendJson(WsProtocol.sessionStop())
        }
        if (controlStatus.value != ControlStatus.Connected) {
            _linkState.value = LinkUiState.Failed(
                "Receiver is not connected \u2014 pair/connect first, then send the link again.",
            )
            return
        }
        _linkState.value = LinkUiState.Resolving
        val result = withContext(Dispatchers.IO) {
            // WH024: watch mode starts at <=720p30; ABR-lite climbs later.
            withTimeoutOrNull(LINK_RESOLVE_TIMEOUT_MS) { AdFreeResolver.resolve(text, 720) }
        } ?: ResolveResult.Failed("timed out after 20 s")
        when (result) {
            is ResolveResult.Failed -> {
                _linkState.value = LinkUiState.Failed("resolve_failed: ${result.reason}")
                Log.i(TAG, "link resolve_failed: ${result.reason}")
            }
            is ResolveResult.Success -> {
                if (controlStatus.value != ControlStatus.Connected) {
                    _linkState.value = LinkUiState.Failed(
                        "Receiver disconnected before the link was sent.",
                    )
                    return
                }
                val link = result.link
                _linkState.value = LinkUiState.WaitingPiAck
                lastLinkText = text
                lastLinkKey = text.trim().take(120)
                control.sendJson(
                    WsProtocol.sessionStartLink(
                        link.videoUrl, link.audioUrl, link.title, link.vcodec, link.acodec,
                        link.skipSegments,
                        rung = rungLabel(link.rungHeight),
                        bitrateKbps = link.bitrateKbps,
                        resumePos = bookmarkPos(lastLinkKey),
                    ),
                )
                linkAckJob = scope.launch {
                    delay(LINK_ACK_TIMEOUT_MS)
                    if (_linkState.value is LinkUiState.WaitingPiAck) {
                        _linkState.value = LinkUiState.Failed(
                            "TV did not confirm playback (no Pi acknowledgement).",
                        )
                    }
                }
                Log.i(TAG, "link sent to Pi: '${link.title}' muxed=${link.muxed}")
            }
        }
    }

    fun stopLink() {
        control.sendJson(WsProtocol.sessionStop())
        linkAckJob?.cancel()
        linkAckJob = scope.launch {
            delay(LINK_STOP_TIMEOUT_MS)
            if (_linkState.value is LinkUiState.Playing ||
                _linkState.value is LinkUiState.WaitingPiAck
            ) {
                _linkState.value = LinkUiState.Idle
            }
        }
    }

    /** Blocking resolve for the loopback API (must not run on the main thread). */
    fun resolveLinkBlocking(text: String): ResolveResult = AdFreeResolver.resolve(text)

    private fun onLinkSessionState(
        state: String, error: String?, title: String?,
        position: Double = 0.0, duration: Double = 0.0,
    ) {
        when (state) {
            "playing" -> {
                linkAckJob?.cancel()
                val prev = (_linkState.value as? LinkUiState.Playing)?.title
                _linkState.value = LinkUiState.Playing(title ?: prev ?: "")
            }
            "paused" -> Unit // command echo only; the cast itself is unchanged
            "idle" -> {
                linkAckJob?.cancel()
                saveBookmarkOnEnd(position, duration)
                if (_linkState.value !is LinkUiState.Failed) {
                    _linkState.value = LinkUiState.Idle
                }
            }
            "error" -> {
                linkAckJob?.cancel()
                _linkState.value = LinkUiState.Failed(
                    "TV could not play this link (${error ?: "unknown error"}).",
                )
            }
        }
    }

    // WH024 watch-mode helpers: rung label, resume bookmark, reresolve.
    private fun watchPrefs() = appContext.getSharedPreferences(
        "watch_bookmarks", android.content.Context.MODE_PRIVATE,
    )

    private fun rungLabel(height: Int): String = when {
        height >= 1000 -> "1080p"
        height >= 600 -> "720p"
        height > 0 -> "480p"
        else -> ""
    }

    private fun bookmarkPos(key: String): Double {
        if (key.isBlank()) return 0.0
        val v = watchPrefs().getString(key, null) ?: return 0.0
        val pos = v.substringBefore("|").toDoubleOrNull() ?: return 0.0
        return if (pos > 10.0) pos else 0.0
    }

    private fun saveBookmarkOnEnd(position: Double, duration: Double) {
        val key = lastLinkKey
        if (key.isBlank()) return
        val prefs = watchPrefs()
        if (position > 10.0 && duration > 0.0 && duration - position > 30.0) {
            prefs.edit().putString(key, "$position|$duration").apply()
            Log.i(TAG, "watch bookmark saved @${position}s")
        } else {
            prefs.edit().remove(key).apply()
        }
    }

    /**
     * WH024: the Pi watcher asked for a rung re-pick (ABR step/climb or
     * an expired URL). Re-pick from cached candidates (instant) or
     * re-resolve the source text (fresh URLs), then hand the Pi the new
     * stream with the resume position \u2014 it reloads in the same mpv and
     * never re-shows the full-screen buffer.
     */
    private fun onWatchReresolve(rung: String, reason: String, position: Double) {
        if (_linkState.value !is LinkUiState.Playing &&
            _linkState.value !is LinkUiState.WaitingPiAck
        ) return
        scope.launch {
            val target = when (rung) {
                "480p" -> 480
                "1080p" -> 1080
                else -> 720
            }
            val result = withContext(Dispatchers.IO) {
                AdFreeResolver.repick(target)
                    ?: AdFreeResolver.resolve(lastLinkText, target)
            }
            when (result) {
                is ResolveResult.Success -> {
                    val link = result.link
                    control.sendJson(
                        WsProtocol.sessionStartLink(
                            link.videoUrl, link.audioUrl, link.title, link.vcodec, link.acodec,
                            link.skipSegments,
                            rung = rung, bitrateKbps = link.bitrateKbps,
                            resumePos = position, reresolve = true,
                        ),
                    )
                    Log.i(TAG, "watch reresolve ($reason) -> $rung @${position}s sent")
                }
                is ResolveResult.Failed ->
                    Log.w(TAG, "watch reresolve ($reason) failed: ${result.reason}")
            }
        }
    }

    fun transportToggle() = applyTransport("toggle")
    fun transportNext() = applyTransport("next")
    fun transportPrevious() = applyTransport("previous")

    /**
     * WH018 A1: panel buttons drive the SOURCE app's session through
     * TransportRemote's direct TransportControls calls. (The previous
     * dispatchMediaButtonEvent path was ignored by Media3 sessions — the
     * buttons looked dead.) The outcome lands in [transportNotice].
     */
    // WH025 PATCH: Pi-routed transport. Rendered status comes only
    // from Pi watch.status (WH015 §3) — no optimistic flips here.
    fun watchTogglePlay() {
        val paused = _watchStatus.value?.paused ?: false
        control.sendJson(WsProtocol.sessionCommand(if (paused) "play" else "pause"))
        Log.i(TAG, "control target=pi: ${if (paused) "play" else "pause"}")
    }

    fun watchSeekRel(deltaSec: Double) {
        control.sendJson(WsProtocol.commandSeekRel(deltaSec))
        Log.i(TAG, "control target=pi: seek_rel $deltaSec")
    }

    fun watchSeekTo(positionSec: Double) {
        control.sendJson(WsProtocol.commandSeek(positionSec))
        Log.i(TAG, "control target=pi: seek ${positionSec}s")
    }

    fun watchCycleSpeed() {
        val cur = _watchStatus.value?.speed ?: 1f
        val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)
        val next = speeds[((speeds.indexOfFirst { it == cur } + 1).coerceAtLeast(0)) % speeds.size]
        control.sendJson(WsProtocol.commandSpeed(next.toDouble()))
        Log.i(TAG, "control target=pi: speed $cur -> $next")
    }

    fun watchToggleCaptions() {
        val sid = _watchStatus.value?.sid
        val next = if (sid != null) null else (lastSubSid ?: 1)
        control.sendJson(WsProtocol.commandSid(next))
        Log.i(TAG, "control target=pi: captions sid=$sid -> $next")
    }

    fun watchSetVolume(value: Int) {
        control.sendJson(WsProtocol.commandVolume(value.coerceIn(0, 100)))
    }

    private fun applyTransport(action: String) {
        // WH025 PATCH: with a Watch session on the Pi the bar drives
        // the Pi ONLY — the phone source session is never touched.
        if (_controlTarget.value == ControlTarget.Pi) {
            when (action) {
                "toggle" -> watchTogglePlay()
                "next" -> watchSeekRel(30.0)
                "previous" -> watchSeekRel(-30.0)
                "stop" -> stopLink()
                else -> Log.w(TAG, "control target=pi: ignore transport '$action'")
            }
            return
        }
        scope.launch(Dispatchers.Default) {
            val result = TransportRemote.apply(appContext, action)
            Log.i(TAG, "transport '$action' -> $result (${TransportRemote.snapshot.value.pkg})")
            pollMediaSession()
        }
    }

    /** Pi-relayed TV remote keys (WH018 A3): same TransportRemote path. */
    fun dispatchMediaKey(key: String) {
        val action = when (key) {
            "toggle", "play_pause", "play/pause" -> "toggle"
            "next" -> "next"
            "previous", "prev" -> "previous"
            "stop" -> "stop"
            else -> return
        }
        applyTransport(action)
    }

    private suspend fun pollMediaSession(forceSend: Boolean = false) {
        // WH018 A1: TransportRemote owns the live MediaController (its
        // callbacks keep the snapshot fresh between polls); refresh
        // re-targets it when the session set changed and detects lost
        // notification access.
        withContext(Dispatchers.IO) {
            TransportRemote.refresh(
                appContext, _nowPlaying.value.appPackage.takeIf { it.isNotBlank() },
            )
        }
        val snap = TransportRemote.snapshot.value
        _mediaAccess.value = snap.hasAccess
        AudioCaptureState.sessionPlaying.value = snap.isPlaying && snap.hasSession
        if (!snap.hasSession) {
            val empty = NowPlaying()
            if (_nowPlaying.value.hasSession) _nowPlaying.value = empty
            return
        }
        val np = NowPlaying(
            title = snap.title, artist = snap.artist, album = snap.album,
            appLabel = labelFor(snap.pkg), appPackage = snap.pkg,
            isPlaying = snap.isPlaying, positionMs = snap.positionMs,
            durationMs = snap.durationMs, hasSession = true,
        )
        if (np != _nowPlaying.value) _nowPlaying.value = np
        // WH025 PATCH: never both — while the Pi owns playback, phone
        // source metadata is not pushed to the Pi.
        if (AudioCaptureState.casting.value && _controlTarget.value == ControlTarget.Phone) {
            val key = listOf(np.title, np.artist, np.album, np.appPackage, np.isPlaying, TransportRemote.currentArtKey()).joinToString("|")
            if (forceSend || key != lastSentMetadataKey) {
                lastSentMetadataKey = key
                control.sendJson(
                    WsProtocol.metadata(
                        title = np.title, artist = np.artist, album = np.album,
                        app = np.appLabel, pkg = np.appPackage, playing = np.isPlaying,
                        positionMs = np.positionMs, durationMs = np.durationMs,
                        bitrateBps = _audioBitrateKbps.value * 1000,
                        artworkB64 = TransportRemote.currentArtJpeg()?.let {
                            android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)
                        },
                    ),
                )
                Log.i(TAG, "metadata -> Pi: '${np.title}' / '${np.artist}' (${np.appPackage}, playing=${np.isPlaying})")
            }
        }
    }

    private fun labelFor(pkg: String): String {
        if (pkg == labelCachePkg) return labelCache
        val label = runCatching {
            appContext.packageManager.getApplicationLabel(
                appContext.packageManager.getApplicationInfo(pkg, 0),
            ).toString()
        }.getOrDefault(pkg)
        labelCachePkg = pkg
        labelCache = label
        return label
    }

    /**
     * WH018 A1: transport for POST /transport on the loopback API — direct
     * TransportControls via TransportRemote, verified by state re-read.
     * Blocking (~1 s); the API worker thread calls it.
     */
    fun dispatchTransport(action: String): TransportRemote.Result {
        // WH025 PATCH: the loopback API follows the same single target.
        if (_controlTarget.value == ControlTarget.Pi) {
            applyTransport(action)
            return TransportRemote.Result.Applied
        }
        return TransportRemote.apply(appContext, action)
    }

    fun reconnectNow() {
        _stored.value?.let { control.start(it.host, it.port, it.token) }
    }

    fun clearPairMessage() {
        if (_pairState.value !is PairUiState.Pairing) {
            _pairState.value = PairUiState.Idle
        }
    }

    private companion object {
        const val TAG = "CastPanelState"
        const val KEY_AUDIO_BITRATE_KBPS = "audio_bitrate_kbps"
        const val RTSP_PORT = 8654
        const val LINK_RESOLVE_TIMEOUT_MS = 20_000L
        // WH024: first playback now waits for mpv's native initial
        // buffer (watchInitialWait=30 s ahead), so the honest ack can
        // legitimately take ~a minute on a slow link.
        const val LINK_ACK_TIMEOUT_MS = 120_000L
        const val LINK_STOP_TIMEOUT_MS = 3_000L
        const val BITCHORD_PACKAGE = "com.music.bitchord"
    }
}
