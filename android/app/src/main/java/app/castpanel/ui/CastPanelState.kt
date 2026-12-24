package app.castpanel.ui

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import app.castpanel.capture.AudioCaptureService
import app.castpanel.capture.AudioCaptureState
import app.castpanel.capture.VideoCaptureService
import app.castpanel.capture.VideoCaptureState
import app.castpanel.data.StoredReceiver
import app.castpanel.data.TokenStore
import app.castpanel.data.WhitelistStore
import app.castpanel.adfree.AdFreeResolver
import app.castpanel.adfree.LinkStreamPicker
import app.castpanel.adfree.ResolveResult
import app.castpanel.adfree.extractUrl
import app.castpanel.control.AppLog
import app.castpanel.control.PhoneApiServer
import app.castpanel.net.AmbientClient
import app.castpanel.net.AmbientStatus
import app.castpanel.net.AmbientPhoto
import app.castpanel.net.BluetoothClient
import app.castpanel.net.BtStatus
import app.castpanel.net.PiStats
import app.castpanel.net.ControlClient
import app.castpanel.net.ControlStatus
import app.castpanel.net.DiscoveredReceiver
import app.castpanel.net.IptvChannel
import app.castpanel.net.IptvClient
import app.castpanel.net.IptvFilters
import app.castpanel.net.IptvMeta
import app.castpanel.net.LedClient
import app.castpanel.net.LedStatus
import app.castpanel.net.ScaleState
import app.castpanel.net.IptvNow
import app.castpanel.net.parseIptvSources
import app.castpanel.net.MediaEntry
import app.castpanel.net.MediaListing
import app.castpanel.net.PairResult
import app.castpanel.net.PairingClient
import app.castpanel.net.ReceiverDiscovery
import app.castpanel.net.WsProtocol
import app.castpanel.session.TransportPolicy
import app.castpanel.session.TransportRemote
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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

/** One selectable subtitle or audio track offered by the TV stream. */
data class MediaTrackUi(
    val id: Int,
    val label: String,
    val lang: String = "",
    val codec: String = "",
    val selected: Boolean = false,
    val external: Boolean = false,
)

private fun parseMediaTracks(arr: JSONArray?): List<MediaTrackUi> {
    if (arr == null) return emptyList()
    val out = ArrayList<MediaTrackUi>(arr.length())
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val id = o.optInt("id", -1)
        if (id <= 0) continue
        out += MediaTrackUi(
            id = id,
            label = o.optString("label").ifBlank { "Track $id" },
            lang = o.optString("lang"),
            codec = o.optString("codec"),
            selected = o.optBoolean("selected", false),
            external = o.optBoolean("external", false),
        )
    }
    return out
}

/** WH025: latest Pi watch.status snapshot (null = not synced yet). */
data class WatchStatusUi(
    val positionSec: Double?,
    val durationSec: Double,
    val paused: Boolean,
    val speed: Float,
    val sid: Int?,
    val title: String,
    val aid: Int? = null,
    val subtitles: List<MediaTrackUi> = emptyList(),
    val audioTracks: List<MediaTrackUi> = emptyList(),
    val stats: Boolean = false,
    /** youtube | link | iptv | cast | audio */
    val kind: String = PiNow.KIND_LINK,
    val isLive: Boolean = false,
    val canSeek: Boolean = true,
    val canSpeed: Boolean = true,
    val canPause: Boolean = true,
    val canVolume: Boolean = true,
)

/** One item from the source app's published playback queue. */
data class UpNextItem(val id: Long, val title: String, val subtitle: String)

/** Saved link cast the user can send again from Home. */
data class RecentLink(val text: String, val title: String, val savedAtMs: Long)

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
    val canSeek: Boolean = false,
    val upNext: List<UpNextItem> = emptyList(),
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
    private val scopeGuard = CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "uncaught coroutine error", t)
    }
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + scopeGuard,
    )
    private val tokenStore = TokenStore(context)
    private val settingsPrefs = appContext.getSharedPreferences("castpanel_settings", Context.MODE_PRIVATE)
    private val _recentLinks = MutableStateFlow(loadRecentLinks())
    val recentLinks: StateFlow<List<RecentLink>> = _recentLinks.asStateFlow()
    private val discovery = ReceiverDiscovery(context)
    private val pairingClient = PairingClient()
    private val control = ControlClient()
    private val lifecycleLock = Any()
    @Volatile private var shutDown = false
    private var phoneApi: PhoneApiServer? = null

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

    // Player artwork for the app UI (decoded off main, scaled to 640 px).
    private val _artwork = MutableStateFlow<ImageBitmap?>(null)
    val artwork: StateFlow<ImageBitmap?> = _artwork.asStateFlow()
    private val artUiLock = Mutex()
    private var uiArtKey: String? = null
    /** Last Pi link thumbnail URL loaded into [_artwork] (dedupe). */
    @Volatile private var lastThumbUrl: String? = null

    private val _mediaAccess = MutableStateFlow(false)
    /** True once the notification-listener grant lets us read other apps' sessions. */
    val mediaAccess: StateFlow<Boolean> = _mediaAccess.asStateFlow()

    private val _audioBitrateKbps = MutableStateFlow(
        settingsPrefs.getInt(KEY_AUDIO_BITRATE_KBPS, 128).coerceIn(96, 192),
    )
    val audioBitrateKbps: StateFlow<Int> = _audioBitrateKbps.asStateFlow()

    // TV debug stats overlay: off by default; Settings switch or hidden
    // long-press on the Home wordmark toggles it and syncs to the Pi.
    private val _videoStatsOverlay = MutableStateFlow(
        settingsPrefs.getBoolean(KEY_VIDEO_STATS_OVERLAY, false),
    )
    val videoStatsOverlay: StateFlow<Boolean> = _videoStatsOverlay.asStateFlow()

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
    private val ledClient = LedClient()
    private val bluetoothClient = BluetoothClient()
    private val iptvClient = IptvClient()
    private val _iptvMeta = MutableStateFlow<IptvMeta?>(null)
    val iptvMeta: StateFlow<IptvMeta?> = _iptvMeta.asStateFlow()
    private val _iptvFilters = MutableStateFlow(IptvFilters())
    val iptvFilters: StateFlow<IptvFilters> = _iptvFilters.asStateFlow()
    private val _iptvItems = MutableStateFlow<List<IptvChannel>>(emptyList())
    val iptvItems: StateFlow<List<IptvChannel>> = _iptvItems.asStateFlow()
    private val _iptvTotal = MutableStateFlow(0)
    val iptvTotal: StateFlow<Int> = _iptvTotal.asStateFlow()
    private val _iptvNextOffset = MutableStateFlow(0)
    private val _iptvLoading = MutableStateFlow(false)
    val iptvLoading: StateFlow<Boolean> = _iptvLoading.asStateFlow()
    private val _iptvError = MutableStateFlow<String?>(null)
    val iptvError: StateFlow<String?> = _iptvError.asStateFlow()
    private val _iptvNow = MutableStateFlow<IptvNow?>(null)
    val iptvNow: StateFlow<IptvNow?> = _iptvNow.asStateFlow()
    private val _mediaListing = MutableStateFlow<MediaListing?>(null)
    val mediaListing: StateFlow<MediaListing?> = _mediaListing.asStateFlow()
    private val _mediaError = MutableStateFlow<String?>(null)
    val mediaError: StateFlow<String?> = _mediaError.asStateFlow()
    private val _mediaNow = MutableStateFlow<IptvNow?>(null)
    val mediaNow: StateFlow<IptvNow?> = _mediaNow.asStateFlow()
    private val _cecNotice = MutableStateFlow<String?>(null)
    val cecNotice: StateFlow<String?> = _cecNotice.asStateFlow()
    private val _scaleState = MutableStateFlow<ScaleState?>(null)
    val scaleState: StateFlow<ScaleState?> = _scaleState.asStateFlow()
    private val _playlistBusy = MutableStateFlow(false)
    val playlistBusy: StateFlow<Boolean> = _playlistBusy.asStateFlow()
    private val _playlistMessage = MutableStateFlow<String?>(null)
    val playlistMessage: StateFlow<String?> = _playlistMessage.asStateFlow()
    private val _linkQuality = MutableStateFlow("")
    val linkQuality: StateFlow<String> = _linkQuality.asStateFlow()
    private val _linkIsWeb = MutableStateFlow(false)
    val linkIsWeb: StateFlow<Boolean> = _linkIsWeb.asStateFlow()
    private var iptvSearchSeq = 0
    private var liveVolumeJob: Job? = null
    private val _btStatus = MutableStateFlow<BtStatus?>(null)
    val btStatus: StateFlow<BtStatus?> = _btStatus.asStateFlow()
    private val _btError = MutableStateFlow<String?>(null)
    val btError: StateFlow<String?> = _btError.asStateFlow()
    private val _ambientStatus = MutableStateFlow<AmbientStatus?>(null)
    val ambientStatus: StateFlow<AmbientStatus?> = _ambientStatus.asStateFlow()
    private val _piTempC = MutableStateFlow<Double?>(null)
    val piTempC: StateFlow<Double?> = _piTempC.asStateFlow()
    private val _piStats = MutableStateFlow<PiStats?>(null)
    val piStats: StateFlow<PiStats?> = _piStats.asStateFlow()
    private val _ambientError = MutableStateFlow<String?>(null)
    val ambientError: StateFlow<String?> = _ambientError.asStateFlow()
    private val _ledStatus = MutableStateFlow<LedStatus?>(null)
    val ledStatus: StateFlow<LedStatus?> = _ledStatus.asStateFlow()
    private val _ledError = MutableStateFlow<String?>(null)
    val ledError: StateFlow<String?> = _ledError.asStateFlow()
    private val _ambientPhotos = MutableStateFlow<List<AmbientPhoto>>(emptyList())
    val ambientPhotos: StateFlow<List<AmbientPhoto>> = _ambientPhotos.asStateFlow()
    private val _ambientPhotosAlbum = MutableStateFlow<String?>(null)
    val ambientPhotosAlbum: StateFlow<String?> = _ambientPhotosAlbum.asStateFlow()
    private val _photoRotation = MutableStateFlow<Map<String, Int>>(emptyMap())
    val photoRotation: StateFlow<Map<String, Int>> = _photoRotation.asStateFlow()
    private val _photoThumbVersion = MutableStateFlow(0)
    val photoThumbVersion: StateFlow<Int> = _photoThumbVersion.asStateFlow()
    private val _photoItemVersions = MutableStateFlow<Map<String, Int>>(emptyMap())
    val photoItemVersions: StateFlow<Map<String, Int>> = _photoItemVersions.asStateFlow()

    data class AmbientUndo(val album: String, val photos: List<AmbientPhoto>)
    private val _ambientUndoDelete = MutableStateFlow<AmbientUndo?>(null)
    val ambientUndoDelete: StateFlow<AmbientUndo?> = _ambientUndoDelete.asStateFlow()
    private val ambientDeletedKeys = mutableSetOf<String>()
    private var ambientUndoJob: Job? = null
    private val photoRotationJobs = mutableMapOf<String, Job>()
    private val photoThumbnailSlots = Semaphore(2)

    // TV frame preview for the connection dashboard (GET /screen.jpg).
    private val _tvPreview = MutableStateFlow<ImageBitmap?>(null)
    val tvPreview: StateFlow<ImageBitmap?> = _tvPreview.asStateFlow()
    private val _tvPreviewError = MutableStateFlow<String?>(null)
    val tvPreviewError: StateFlow<String?> = _tvPreviewError.asStateFlow()
    @Volatile private var tvPreviewLoading = false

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

    fun refreshLed() {
        val (host, port) = ambientTarget() ?: return
        scope.launch(Dispatchers.IO) {
            val st = ledClient.fetchStatus(host, port)
            if (st != null) {
                _ledStatus.value = st
                _ledError.value = null
            }
        }
    }

    private fun postLed(body: org.json.JSONObject) {
        val target = ambientTarget()
        if (target == null) {
            _ledError.value = "No paired receiver."
            return
        }
        val (host, port) = target
        _ledError.value = null
        scope.launch(Dispatchers.IO) {
            val status = ledClient.postLed(host, port, body)
            if (status != null) {
                _ledStatus.value = status
            } else {
                _ledError.value = "Could not reach the Pi. Check Wi-Fi and try again."
            }
        }
    }

    fun setLedEnabled(on: Boolean) = postLed(org.json.JSONObject().put("action", "set_enabled").put("enabled", on))
    fun setLedMode(mode: String) = postLed(org.json.JSONObject().put("action", "set_mode").put("mode", mode))
    fun setLedChannels(channels: List<String>) = postLed(org.json.JSONObject().put("action", "set_channels").put("channels", org.json.JSONArray(channels)))
    fun setLedBrightness(v: Int) = postLed(org.json.JSONObject().put("action", "set_brightness").put("brightness", v))
    fun setLedSpeed(v: Int) = postLed(org.json.JSONObject().put("action", "set_speed").put("speed", v))
    fun setLedSensitivity(v: Int) = postLed(org.json.JSONObject().put("action", "set_sensitivity").put("sensitivity", v))
    fun setLedColor(r: Int, g: Int, b: Int) = postLed(org.json.JSONObject().put("action", "set_color").put("r", r).put("g", g).put("b", b))
    fun setLedPins(pins: Map<String, Int>) = postLed(org.json.JSONObject().put("action", "set_pins").put("pins", org.json.JSONObject(pins)))
    fun sendLedAudioFrame(level: Double) = postLed(org.json.JSONObject().put("action", "audio_frame").put("level", level))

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

    // ---- Bluetooth headphone audio (Pi owns pairing + routing) ----

    fun refreshBluetooth() {
        val (host, port) = ambientTarget() ?: return
        scope.launch(Dispatchers.IO) {
            val st = bluetoothClient.fetchStatus(host, port)
            if (st != null) {
                _btStatus.value = st
                _btError.value = null
            } else if (_btStatus.value == null) {
                _btError.value = "Could not reach the TV. Check Wi-Fi and try again."
            }
        }
    }

    private fun postBluetooth(body: JSONObject) {
        val target = ambientTarget()
        if (target == null) {
            _btError.value = "No paired receiver."
            return
        }
        val (host, port) = target
        _btError.value = null
        scope.launch(Dispatchers.IO) {
            val st = bluetoothClient.postAction(host, port, body)
            if (st != null) {
                _btStatus.value = st
            } else {
                _btError.value = "Could not reach the TV. Check Wi-Fi and try again."
            }
        }
    }

    fun setBluetoothEnabled(on: Boolean) =
        postBluetooth(JSONObject().put("action", "set_enabled").put("enabled", on))

    fun btScan(on: Boolean) =
        postBluetooth(JSONObject().put("action", "scan").put("enabled", on))

    fun btPair(address: String) =
        postBluetooth(JSONObject().put("action", "pair").put("address", address))

    fun btConnect(address: String) =
        postBluetooth(JSONObject().put("action", "connect").put("address", address))

    fun btDisconnect(address: String) =
        postBluetooth(JSONObject().put("action", "disconnect").put("address", address))

    fun btReconnect(address: String) =
        postBluetooth(JSONObject().put("action", "reconnect").put("address", address))

    fun btForget(address: String) =
        postBluetooth(JSONObject().put("action", "forget").put("address", address))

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

    fun resyncAmbientAlbum(url: String) {
        ambientDeletedKeys.removeAll { it.startsWith("$url|") }
        _ambientUndoDelete.value = null
        ambientUndoJob?.cancel()
        postAmbient(JSONObject().put("action", "resync_album").put("url", url))
    }

    fun loadAmbientAlbumPhotos(url: String) {
        _ambientPhotosAlbum.value = url
        _ambientPhotos.value = emptyList()
        val (host, port) = ambientTarget() ?: run {
            _ambientError.value = "No paired receiver."
            return
        }
        scope.launch(Dispatchers.IO) {
            val photos = ambientClient.fetchAlbumPhotos(host, port, url)
            if (_ambientPhotosAlbum.value == url) {
                if (photos == null) _ambientError.value = "Could not load album photos."
                else {
                    _ambientPhotos.value = photos.filter { "$url|${it.id}" !in ambientDeletedKeys }
                    _ambientError.value = null
                }
            }
        }
    }

    fun clearAmbientPhotoAlbum() {
        _ambientPhotosAlbum.value = null
        _ambientPhotos.value = emptyList()
    }

    fun rotateAmbientPhoto(album: String, photoId: String, degrees: Int = 90) {
        val key = "$album|$photoId"
        val turn = if (degrees < 0) -90 else 90
        _photoRotation.value = _photoRotation.value +
            (key to ((_photoRotation.value[key] ?: 0) + turn).mod(360))
        photoRotationJobs.remove(key)?.cancel()
        photoRotationJobs[key] = scope.launch {
            delay(2_500)
            val delta = ((photoRotation.value[key] ?: 0) % 360 + 360) % 360
            if (delta == 0) {
                _photoRotation.value = _photoRotation.value - key
                return@launch
            }
            val target = ambientTarget() ?: return@launch
            val status = withContext(Dispatchers.IO) {
                ambientClient.postAmbient(
                    target.first, target.second,
                    JSONObject().put("action", "rotate_photo")
                        .put("album", album).put("id", photoId).put("degrees", delta))
            }
            if (status == null) {
                _ambientError.value = "Photo rotation did not sync to the Pi yet."
            } else {
                _ambientStatus.value = status
                _ambientError.value = null
                _photoRotation.value = _photoRotation.value - key
                _photoItemVersions.value = _photoItemVersions.value +
                    (key to ((_photoItemVersions.value[key] ?: 0) + 1))
            }
        }
    }

        fun deleteAmbientPhotos(album: String, photoIds: List<String>) {
        if (photoIds.isEmpty()) return
        val current = _ambientPhotos.value
        val toDelete = current.filter { it.id in photoIds }
        if (toDelete.isEmpty()) return
        // Cancel any previous pending undo.
        ambientUndoJob?.cancel()
        // Remove locally immediately and mark as deleted (tombstone).
        toDelete.forEach { ambientDeletedKeys.add("$album|${it.id}") }
        _ambientPhotos.value = current.filter { it.id !in photoIds }
        _photoItemVersions.value = _photoItemVersions.value.filterKeys { k ->
            !photoIds.contains(k.substringAfter("|"))
        }
        _ambientUndoDelete.value = AmbientUndo(album, toDelete)
        ambientUndoJob = scope.launch {
            delay(8_000)
            val target = ambientTarget() ?: return@launch
            var ok = true
            for (id in photoIds) {
                if (!ambientClient.deletePhoto(target.first, target.second, album, id)) ok = false
            }
            if (!ok) _ambientError.value = "Some photos could not be deleted."
            _ambientUndoDelete.value = null
        }
    }

    fun deleteAmbientPhoto(album: String, photoId: String) =
        deleteAmbientPhotos(album, listOf(photoId))

    fun undoAmbientDelete() {
        val pending = _ambientUndoDelete.value ?: return
        ambientUndoJob?.cancel()
        // Restore photos to the list.
        pending.photos.forEach { ambientDeletedKeys.remove("$pending.album|${it.id}") }
        val current = _ambientPhotos.value.toMutableList()
        pending.photos.forEach { p ->
            if (current.none { it.id == p.id }) current.add(p)
        }
        _ambientPhotos.value = current
        _ambientUndoDelete.value = null
    }

    fun showAmbientPhoto(album: String, photoId: String, durationSeconds: Int) {
        val target = ambientTarget() ?: return
        scope.launch(Dispatchers.IO) {
            val status = ambientClient.postAmbient(
                target.first, target.second,
                JSONObject().put("action", "show_photo").put("album", album)
                    .put("id", photoId).put("durationSeconds", durationSeconds))
            if (status == null) _ambientError.value =
                "The TV is busy or could not display this photo."
            else {
                _ambientStatus.value = status
                _ambientError.value = "Showing on TV for $durationSeconds seconds."
            }
        }
    }

    suspend fun ambientPhotoThumbnail(album: String, photoId: String): ImageBitmap? {
        val (host, port) = ambientTarget() ?: return null
        return photoThumbnailSlots.withPermit {
            withContext(Dispatchers.IO) {
                ambientClient.fetchPhotoThumbnail(host, port, album, photoId)
                    ?.let { decodePreview(it) }
            }
        }
    }

    suspend fun ambientAlbumCover(album: String): ImageBitmap? {
        val (host, port) = ambientTarget() ?: return null
        return photoThumbnailSlots.withPermit {
            withContext(Dispatchers.IO) {
                val first = ambientClient.fetchAlbumPhotos(host, port, album)?.firstOrNull()
                    ?: return@withContext null
                ambientClient.fetchPhotoThumbnail(host, port, album, first.id)
                    ?.let { decodePreview(it) }
            }
        }
    }

    suspend fun ambientPhotoOriginal(album: String, photoId: String): ImageBitmap? {
        val (host, port) = ambientTarget() ?: return null
        return withContext(Dispatchers.IO) {
            ambientClient.fetchPhotoOriginal(host, port, album, photoId)
                ?.let { decodePreview(it) }
        }
    }

    /** Skip the ambient slideshow to the next / previous photo. */
    fun ambientNext() = postAmbient(JSONObject().put("action", "next"))
    fun ambientPrev() = postAmbient(JSONObject().put("action", "prev"))

    /** Fetch one small TV preview frame off main (called while visible). */
    fun refreshTvPreview() {
        val target = ambientTarget() ?: return
        if (tvPreviewLoading) return
        tvPreviewLoading = true
        val (host, port) = target
        scope.launch(Dispatchers.IO) {
            try {
                val bytes = ambientClient.fetchScreenPreview(host, port)
                val bmp = bytes?.let { decodePreview(it) }
                if (bmp != null) {
                    _tvPreview.value = bmp
                    _tvPreviewError.value = null
                } else if (_tvPreview.value == null) {
                    _tvPreviewError.value = "TV preview unavailable"
                }
            } finally {
                tvPreviewLoading = false
            }
        }
    }

    private fun decodePreview(bytes: ByteArray): ImageBitmap? = runCatching {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 960 || bounds.outHeight / sample > 960) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?.asImageBitmap()
    }.getOrNull()

    // WH025 PATCH: explicit control target. Pi iff a Watch link session
    // is active on the Pi (WaitingPiAck counts: the Pi owns playback
    // from session.start and commands land there immediately). The
    // bar then drives the Pi ONLY and renders watch.status; the phone
    // source path is untouched. Cleared outside Playing/WaitingPiAck.
    private val _controlTarget = MutableStateFlow(ControlTarget.Phone)
    val controlTarget: StateFlow<ControlTarget> = _controlTarget.asStateFlow()
    private val _watchStatus = MutableStateFlow<WatchStatusUi?>(null)
    val watchStatus: StateFlow<WatchStatusUi?> = _watchStatus.asStateFlow()
    // Multi-phone sync: what the Pi is playing right now, from state.snapshot.
    // Non-null for every active kind (link, iptv, cast, audio, ambient) so a
    // second phone sees and controls what the first phone cast.
    private val _piNow = MutableStateFlow<PiNow?>(null)
    val piNow: StateFlow<PiNow?> = _piNow.asStateFlow()
    @Volatile private var lastSubSid: Int? = null

    // WH024: last link source text + bookmark key (the bookmark is the
    // Pi position at session end; the next cast of the same link resumes).
    @Volatile private var lastLinkText = ""
    @Volatile private var lastLinkKey = ""
    private val _sharedLink = MutableStateFlow<String?>(null)
    /** Pending ACTION_SEND text from another app; HomeScreen consumes it. */
    val sharedLink: StateFlow<String?> = _sharedLink.asStateFlow()
    private var linkAckJob: Job? = null

    // Remote Pi system actions (clean unused memory / reboot TV).
    private val _systemNotice = MutableStateFlow<String?>(null)
    val systemNotice: StateFlow<String?> = _systemNotice.asStateFlow()
    private val _systemBusy = MutableStateFlow<String?>(null)
    val systemBusy: StateFlow<String?> = _systemBusy.asStateFlow()

    private var labelCachePkg: String? = null
    private var labelCache: String = ""
    private var lastSentMetadataKey: String? = null
    private var lastSentPosMs: Long = 0L
    private var lastSentPosAt: Long = 0L
    private var lastSentPlaying: Boolean = false
    private val metadataPushLock = Mutex()
    private var lastArtKey: String = ""
    private var lastArtB64: String? = null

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
        control.onWatchStatus = { position, duration, paused, speed, sid, aid, title, raw ->
            if (sid != null) lastSubSid = sid
            val kind = raw.optString("kind").ifBlank { PiNow.KIND_LINK }
            val caps = raw.optJSONObject("capabilities")
            val live = raw.optBoolean("isLive", false) || kind == PiNow.KIND_IPTV
            _watchStatus.value = WatchStatusUi(
                positionSec = position,
                durationSec = duration,
                paused = paused,
                speed = speed.toFloat(),
                sid = sid,
                title = title,
                aid = aid,
                subtitles = parseMediaTracks(raw.optJSONArray("subtitles")),
                audioTracks = parseMediaTracks(raw.optJSONArray("audio")),
                stats = _videoStatsOverlay.value,
                kind = kind,
                isLive = live,
                canSeek = (caps?.optBoolean("canSeek", !live) ?: !live) && !live &&
                    kind != PiNow.KIND_CAST && kind != PiNow.KIND_AUDIO &&
                    kind != PiNow.KIND_AMBIENT,
                canSpeed = caps?.optBoolean("canSpeed", kind == PiNow.KIND_LINK || kind == PiNow.KIND_YOUTUBE)
                    ?: (kind == PiNow.KIND_LINK || kind == PiNow.KIND_YOUTUBE),
                canPause = caps?.optBoolean("canPause", true) ?: true,
                canVolume = caps?.optBoolean("canVolume", true) ?: true,
            )
        }
        // Re-sync the TV stats overlay preference whenever the control link
        // comes up (welcome -> Connected), so the Pi matches this phone.
        // On disconnect drop the Pi mirror so stale TV controls never linger.
        scope.launch {
            controlStatus.collect { st ->
                if (st == ControlStatus.Connected) {
                    control.sendJson(WsProtocol.commandStats(_videoStatsOverlay.value))
                } else if (st == ControlStatus.Disconnected) {
                    if (_piNow.value != null) {
                        _piNow.value = null
                        if (_linkState.value !is LinkUiState.Playing &&
                            _linkState.value !is LinkUiState.WaitingPiAck
                        ) {
                            _watchStatus.value = null
                        }
                        refreshControlTarget()
                    }
                }
            }
        }
        // Multi-device sync: the Pi pushes the authoritative snapshot on
        // connect and on every change, so a second phone mirrors the first.
        var lastSnapshotRev = -1L
        control.onStateSnapshot = { snap ->
            val rev = snap.optLong("revision", 0L)
            if (rev >= lastSnapshotRev) {
                lastSnapshotRev = rev
                val now = PiNow.fromSnapshot(snap)
                _piNow.value = now
                if (now == null) {
                    _watchStatus.value = null
                    // Pi says idle: drop a stale local "Playing" link state
                    // (e.g. the other phone stopped the stream).
                    if (_linkState.value is LinkUiState.Playing) {
                        _linkState.value = LinkUiState.Idle
                    }
                } else if (now.isVideoLink || now.kind == PiNow.KIND_IPTV) {
                    val thumb = snap.optString("thumbnail")
                        .ifBlank { snap.optString("thumb") }
                    if (thumb.isNotBlank() && thumb != lastThumbUrl) {
                        lastThumbUrl = thumb
                        scope.launch(Dispatchers.IO) {
                            val bmp = runCatching {
                                java.net.URL(thumb).openStream().use {
                                    android.graphics.BitmapFactory.decodeStream(it)
                                }
                            }.getOrNull()
                            if (bmp != null) {
                                _artwork.value = bmp.asImageBitmap()
                            }
                        }
                    }
                    val prev = _watchStatus.value?.takeIf { it.kind == now.kind }
                    _watchStatus.value = WatchStatusUi(
                        positionSec = now.positionSec,
                        durationSec = now.durationSec,
                        paused = now.paused,
                        speed = now.speed,
                        sid = prev?.sid,
                        title = now.title,
                        aid = prev?.aid,
                        subtitles = prev?.subtitles.orEmpty(),
                        audioTracks = prev?.audioTracks.orEmpty(),
                        stats = _videoStatsOverlay.value,
                        kind = now.kind,
                        isLive = now.isLive,
                        canSeek = now.canSeek,
                        canSpeed = now.canSpeed,
                        canPause = now.canPause,
                        canVolume = now.canVolume,
                    )
                } else if (now.kind == PiNow.KIND_CAST || now.kind == PiNow.KIND_AUDIO) {
                    // Screen mirror / music cast: pause + volume only, no seek.
                    _watchStatus.value = WatchStatusUi(
                        positionSec = now.positionSec,
                        durationSec = now.durationSec,
                        paused = now.paused,
                        speed = 1f,
                        sid = null,
                        title = now.title,
                        aid = null,
                        stats = false,
                        kind = now.kind,
                        isLive = false,
                        canSeek = false,
                        canSpeed = false,
                        canPause = now.canPause,
                        canVolume = now.canVolume,
                    )
                } else {
                    // Ambient photos: the Home "TV idle screen" card drives it.
                    _watchStatus.value = null
                }
                refreshControlTarget()
            }
        }
        // WH025 PATCH (multi-phone): the target follows this phone's own link
        // session OR whatever the Pi reports it is playing, unless this phone
        // is itself casting audio/video (then its local source bar stays).
        scope.launch {
            _linkState.collect { refreshControlTarget() }
        }
        scope.launch {
            AudioCaptureState.casting.collect { refreshControlTarget() }
        }
        scope.launch {
            VideoCaptureState.casting.collect { refreshControlTarget() }
        }
        control.onWatchReresolve = { rung, reason, position ->
            onWatchReresolve(rung, reason, position)
        }
        control.onRequestIdr = { VideoCaptureService.requestIdrNow() }
        control.onSystemResult = { action, ok, message ->
            _systemBusy.value = null
            _systemNotice.value = message.ifBlank {
                if (ok) "Done" else "Failed"
            }
            Log.i(TAG, "pi system $action ok=$ok: $message")
        }
        control.onIptvState = { json ->
            val st = json.optString("state")
            val incomingSource = json.optString("source")
            val incomingIndex = json.optInt("sourceIndex")
            val incomingCount = json.optInt("sourceCount")
            val prev = _iptvNow.value
            // Keep a non-blank source name and a sensible index/count when
            // the Pi sends a blank/stale value, so the source row does not
            // flicker off during starting or source switching.
            val mergedSource = if (incomingSource.isNotBlank()) incomingSource
                else prev?.source.orEmpty()
            val mergedIndex = if (incomingCount > 0) incomingIndex else (prev?.sourceIndex ?: 0)
            val mergedCount = if (incomingCount > 0) incomingCount else (prev?.sourceCount ?: 0)
            val incomingSources = parseIptvSources(json.optJSONArray("sources"))
            val sameChannel = prev != null &&
                json.optString("channelId").ifBlank { prev.id } == prev.id
            val mergedSources = if (incomingSources.isNotEmpty()) incomingSources
                else if (sameChannel) prev?.sources.orEmpty() else emptyList()
            val mergedAuto = if (json.has("auto")) json.optBoolean("auto", true)
                else if (sameChannel) (prev?.auto ?: true) else true
            val hasSession = json.optString("channelId").isNotBlank() ||
                json.optString("title").isNotBlank() || mergedSources.isNotEmpty()
            val active = st == "starting" || st == "playing" ||
                (st == "error" && hasSession)
            _iptvNow.value = IptvNow(
                active = active,
                kind = "live",
                id = json.optString("channelId").ifBlank { prev?.id.orEmpty() },
                title = json.optString("title").ifBlank { prev?.title.orEmpty() },
                state = st,
                error = if (json.isNull("error")) null else json.optString("error").ifBlank { null },
                codecWarning = json.optString("codecWarning"),
                mediaPath = "",
                message = json.optString("message"),
                source = mergedSource,
                sourceIndex = mergedIndex,
                sourceCount = mergedCount,
                auto = mergedAuto,
                sources = mergedSources,
            )
            if (st == "playing") _iptvError.value = null
            if (st == "error") {
                _iptvError.value = json.optString("message").ifBlank { "The channel did not play." }
            }
        }
        control.onMediaState = { json ->
            val st = json.optString("state")
            _mediaNow.value = IptvNow(
                active = st == "starting" || st == "playing",
                kind = "movie",
                id = "",
                title = json.optString("title"),
                state = st,
                error = if (json.isNull("error")) null else json.optString("error").ifBlank { null },
                codecWarning = json.optString("codecWarning"),
                mediaPath = json.optString("path"),
                message = json.optString("message"),
            )
            if (st == "playing") _mediaError.value = null
            if (st == "error") {
                _mediaError.value = json.optString("message").ifBlank { "The file did not play." }
            }
        }
        // Event-driven metadata: MediaController callbacks publish snapshot
        // changes immediately; a 5 s reconciliation poll still catches
        // permission/session-list changes. This replaces the old 1.5 s poll.
        scope.launch {
            TransportRemote.snapshot.collect { snap ->
                applySnapshot(snap)
                refreshArtwork()
                pushMetadataIfNeeded()
            }
        }
        scope.launch {
            while (true) {
                pollMediaSession()
                delay(5000)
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
            runCatching { startPhoneApi() }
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

    /** Start the loopback server once, under the same lock as [shutdown]. */
    private fun startPhoneApi() {
        synchronized(lifecycleLock) {
            if (shutDown || phoneApi != null) return
            val server = PhoneApiServer(appContext, this@CastPanelState)
            server.start()
            phoneApi = server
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

    /**
     * Release everything owned by this state instance. Compose calls this
     * when the Activity is destroyed; a recreated Activity gets a new state.
     * Old pollers, WebSocket schedulers and the HTTP server must not survive.
     */
    fun shutdown() {
        val server: PhoneApiServer?
        synchronized(lifecycleLock) {
            if (shutDown) return
            shutDown = true
            server = phoneApi
            phoneApi = null
        }
        control.shutdown()
        bluetoothClient.shutdown()
        discovery.stop()
        scope.cancel()
        server?.let { runCatching { it.stop() } }
        Log.i(TAG, "state shutdown complete")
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
        scope.launch {
            try {
                castLinkInternal(text)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "cast link failed", t)
                val detail = (t.message ?: "").take(100).ifBlank { t.javaClass.simpleName }
                _linkState.value = LinkUiState.Failed("Could not open this link: $detail")
            }
        }
    }

    private suspend fun castLinkInternal(text: String) {
        linkAckJob?.cancel()
        _linkQuality.value = ""
        _linkIsWeb.value = false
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
            // Auto starts at the Pi's 1080p30 ceiling; the Pi's watch
            // controller steps down only if measured playback drops or
            // rebuffering require it, then resumes at the saved position.
            withTimeoutOrNull(LINK_RESOLVE_TIMEOUT_MS) {
                AdFreeResolver.resolve(text, LinkStreamPicker.MAX_HEIGHT)
            }
        } ?: ResolveResult.Failed("timed out after 20 s")
        when (result) {
            is ResolveResult.Failed -> {
                val webUrl = extractUrl(text)
                if (webUrl != null) {
                    // Website / direct URL fallback: the TV resolves the page
                    // (yt-dlp) or plays a direct media URL, then answers with
                    // session.state playing or a clear error.
                    _linkIsWeb.value = true
                    _linkState.value = LinkUiState.WaitingPiAck
                    lastLinkText = webUrl
                    lastLinkKey = webUrl.take(120)
                    control.sendJson(WsProtocol.webPlay(webUrl))
                    linkAckJob = scope.launch {
                        delay(LINK_WEB_ACK_TIMEOUT_MS)
                        if (_linkState.value is LinkUiState.WaitingPiAck) {
                            _linkState.value = LinkUiState.Failed(
                                "The TV did not answer for this link.",
                            )
                        }
                    }
                    Log.i(TAG, "link resolve failed on phone; sent web fallback to Pi")
                } else {
                    _linkState.value = LinkUiState.Failed("resolve_failed: ${result.reason}")
                    Log.i(TAG, "link resolve_failed: ${result.reason}")
                }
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
                        isLive = link.isLive,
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

    /**
     * Start a direct URL or embed page on the TV through the existing link
     * lane (no phone-side resolve). The Pi plays direct media URLs (HLS/MP4)
     * directly and runs its web_resolve for embed pages. Used by the
     * WatchWave-style Movies & TV section's "Play on TV".
     */
    fun playOnTvDirect(
        url: String,
        title: String,
        isLive: Boolean = false,
        referer: String = "",
        userAgent: String = "",
        headers: Map<String, String> = emptyMap(),
    ) {
        linkAckJob?.cancel()
        _linkQuality.value = ""
        if (controlStatus.value != ControlStatus.Connected) {
            _linkState.value = LinkUiState.Failed(
                "Receiver is not connected \u2014 pair/connect first, then try again.",
            )
            return
        }
        _linkState.value = LinkUiState.WaitingPiAck
        lastLinkText = url
        lastLinkKey = url.take(120)
        control.sendJson(
            WsProtocol.sessionStartLink(
                url, null, title, "", "", isLive = isLive,
                referer = referer, userAgent = userAgent, headers = headers,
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
        Log.i(TAG, "direct play sent to Pi: '$title' live=$isLive headers=${referer.isNotBlank() || userAgent.isNotBlank()}")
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

    /**
     * Multi-phone sync: pick the one control target. Pi when this phone's
     * own link is active OR the Pi reports something playing and this phone
     * is not itself casting audio/video here (then the local bar stays).
     */
    private fun refreshControlTarget() {
        val ls = _linkState.value
        val linkLocal = ls is LinkUiState.Playing || ls is LinkUiState.WaitingPiAck
        val localCast = AudioCaptureState.casting.value || VideoCaptureState.casting.value
        val pi = linkLocal || (_piNow.value != null && !localCast)
        val target = if (pi) ControlTarget.Pi else ControlTarget.Phone
        if (_controlTarget.value != target) {
            _controlTarget.value = target
            Log.i(
                TAG,
                "control target -> $target (link=${ls::class.simpleName}, " +
                    "pi=${_piNow.value?.kind}, localCast=$localCast)",
            )
        }
        if (!pi) _watchStatus.value = null
    }

    private fun onLinkSessionState(
        state: String, error: String?, title: String?,
        position: Double = 0.0, duration: Double = 0.0,
    ) {
        when (state) {
            "playing" -> {
                linkAckJob?.cancel()
                val prev = (_linkState.value as? LinkUiState.Playing)?.title
                val resolved = title ?: prev ?: ""
                _linkState.value = LinkUiState.Playing(resolved)
                if (lastLinkText.isNotBlank()) recordRecentLink(lastLinkText, resolved)
            }
            "paused" -> Unit // command echo only; the cast itself is unchanged
            "idle" -> {
                linkAckJob?.cancel()
                saveBookmarkOnEnd(position, duration)
                _linkQuality.value = ""
                _linkIsWeb.value = false
                if (_linkState.value !is LinkUiState.Failed) {
                    _linkState.value = LinkUiState.Idle
                }
            }
            "error" -> {
                linkAckJob?.cancel()
                val raw = error ?: "unknown error"
                val friendly = when {
                    raw.startsWith("incompatible:") ->
                        "The TV cannot play this link: " + raw.removePrefix("incompatible:").trim()
                    raw.startsWith("timeout:") ->
                        "The TV timed out on this link. Check Wi-Fi and try again."
                    raw == "web_unplayable" -> "The TV could not play this link."
                    else -> "TV could not play this link ($raw)."
                }
                _linkState.value = LinkUiState.Failed(friendly)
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
                            isLive = link.isLive,
                        ),
                    )
                    Log.i(TAG, "watch reresolve ($reason) -> $rung @${position}s sent")
                }
                is ResolveResult.Failed ->
                    Log.w(TAG, "watch reresolve ($reason) failed: ${result.reason}")
            }
        }
    }

    // ---- Live TV / movies / web link quality / TV volume (Phases 1-7) ----

    fun refreshIptvMeta() {
        val target = ambientTarget() ?: return
        val (host, port) = target
        scope.launch(Dispatchers.IO) {
            val meta = iptvClient.fetchMeta(host, port)
            if (meta != null) {
                _iptvMeta.value = meta
                val now = meta.now
                if (now != null) {
                    if (now.kind == "movie") {
                        val cur = _mediaNow.value
                        // Do not clobber an active movie session with an
                        // inactive Pi summary (e.g. while starting).
                        if (now.active || cur == null || !cur.active) {
                            _mediaNow.value = now
                        }
                    } else {
                        val cur = _iptvNow.value
                        // Do not clobber an active live session with an
                        // inactive Pi summary (link_active is false until
                        // commit), otherwise the NowCard and source row
                        // vanish between WS events.
                        if (now.active || cur == null || !cur.active) {
                            val prev = cur
                            val merged = if (now.active && prev != null && prev.id == now.id) {
                                now.copy(
                                    source = if (now.source.isBlank()) prev.source else now.source,
                                    sourceIndex = if (now.sourceCount <= 0) prev.sourceIndex else now.sourceIndex,
                                    sourceCount = if (now.sourceCount <= 0) prev.sourceCount else now.sourceCount,
                                    sources = if (now.sources.isEmpty()) prev.sources else now.sources,
                                )
                            } else now
                            _iptvNow.value = merged
                            if (!merged.active) {
                                _mediaNow.value = IptvNow(false, "", "", "", "idle", null, "", "")
                            }
                        }
                    }
                }
            } else if (_iptvMeta.value == null) {
                _iptvError.value = "Could not reach the TV. Check Wi-Fi and try again."
            }
        }
    }

    fun loadIptv(append: Boolean = false) {
        val target = ambientTarget()
        if (target == null) {
            _iptvError.value = "No paired receiver."
            return
        }
        val (host, port) = target
        val filters = _iptvFilters.value
        val offset = if (append) _iptvNextOffset.value else 0
        if (append) {
            if (_iptvLoading.value) return
            if (_iptvTotal.value > 0 && _iptvItems.value.size >= _iptvTotal.value) return
        }
        val seq = ++iptvSearchSeq
        _iptvLoading.value = true
        if (!append) {
            _iptvError.value = null
            _iptvNextOffset.value = 0
        }
        scope.launch(Dispatchers.IO) {
            try {
                val res = iptvClient.search(host, port, filters, limit = 50, offset = offset)
                if (seq != iptvSearchSeq) return@launch
                if (res == null) {
                    _iptvError.value = "Could not load channels. Check the TV is on."
                } else {
                    val merged = if (append) {
                        val seen = _iptvItems.value.map { it.id }.toHashSet()
                        _iptvItems.value + res.items.filter { it.id !in seen }
                    } else {
                        res.items
                    }
                    _iptvItems.value = merged
                    _iptvTotal.value = res.total
                    _iptvNextOffset.value = res.offset + res.items.size
                    _iptvError.value = res.lastError
                }
            } catch (t: Throwable) {
                if (seq == iptvSearchSeq) {
                    _iptvError.value = "Could not load channels. Check the TV is on."
                }
            } finally {
                if (seq == iptvSearchSeq) {
                    _iptvLoading.value = false
                }
            }
        }
    }

    fun updateIptvFilters(transform: (IptvFilters) -> IptvFilters) {
        _iptvFilters.value = transform(_iptvFilters.value)
        _iptvNextOffset.value = 0
        loadIptv(append = false)
    }

    fun setIptvQuery(q: String) = updateIptvFilters { it.copy(q = q) }
    fun toggleIptvMy() = updateIptvFilters { it.copy(my = !it.my) }

    fun toggleIptvCountry(id: String) = updateIptvFilters { f ->
        f.copy(countries = if (id in f.countries) f.countries - id else f.countries + id)
    }

    fun toggleIptvCategory(id: String) = updateIptvFilters { f ->
        f.copy(categories = if (id in f.categories) f.categories - id else f.categories + id)
    }

    fun toggleIptvLanguage(id: String) = updateIptvFilters { f ->
        f.copy(languages = if (id in f.languages) f.languages - id else f.languages + id)
    }

    fun clearIptvFilters() = updateIptvFilters { IptvFilters(q = it.q) }

    fun refreshIptvCatalogue() {
        val target = ambientTarget() ?: return
        val (host, port) = target
        scope.launch(Dispatchers.IO) {
            iptvClient.refreshCatalogue(host, port)
            val meta = iptvClient.fetchMeta(host, port)
            if (meta != null) _iptvMeta.value = meta
        }
    }

    fun toggleMyTv(channel: IptvChannel) {
        val target = ambientTarget() ?: return
        val (host, port) = target
        val add = !channel.isMy
        _iptvItems.value = _iptvItems.value.map {
            if (it.id == channel.id) it.copy(isMy = add) else it
        }
        _iptvMeta.value = _iptvMeta.value?.let { m ->
            m.copy(myIds = if (add) (m.myIds + channel.id).distinct() else m.myIds - channel.id)
        }
        scope.launch(Dispatchers.IO) {
            val res = iptvClient.myTv(host, port, channel.id, add)
            if (res == null || !res.ok) {
                _iptvError.value = "Could not update My TV."
                _iptvItems.value = _iptvItems.value.map {
                    if (it.id == channel.id) it.copy(isMy = !add) else it
                }
            } else if (_iptvFilters.value.my && !add) {
                loadIptv(append = false)
            }
        }
    }

    fun playIptv(channel: IptvChannel) = playIptvById(channel.id, channel.name)

    fun playIptvById(id: String, title: String) {
        val target = ambientTarget()
        if (target == null) {
            _iptvError.value = "No paired receiver."
            return
        }
        val (host, port) = target
        _iptvError.value = null
        _iptvNow.value = IptvNow(true, "live", id, title, "starting", null, "", "")
        scope.launch(Dispatchers.IO) {
            val res = iptvClient.playChannel(host, port, id)
            if (res == null || !res.ok) {
                _iptvNow.value = IptvNow(
                    false, "live", id, title, "error", res?.error ?: "no_answer", "", "",
                    "Could not start this channel on the TV.",
                )
                _iptvError.value = "Could not start this channel on the TV."
            }
        }
    }

    fun stopIptv() {
        val target = ambientTarget() ?: return
        val (host, port) = target
        val n = _iptvNow.value
        scope.launch(Dispatchers.IO) { iptvClient.stopIptv(host, port) }
        _iptvNow.value = IptvNow(false, "live", n?.id ?: "", n?.title ?: "", "idle", null, "", "")
    }

    fun nextSource() {
        val target = ambientTarget() ?: return
        val (host, port) = target
        _iptvNow.value = _iptvNow.value?.copy(auto = false)
        scope.launch(Dispatchers.IO) { iptvClient.nextSource(host, port) }
    }

    fun prevSource() {
        val target = ambientTarget() ?: return
        val (host, port) = target
        _iptvNow.value = _iptvNow.value?.copy(auto = false)
        scope.launch(Dispatchers.IO) { iptvClient.prevSource(host, port) }
    }

    /** Pick an exact stream/quality manually; the Pi turns Auto off. */
    fun selectIptvSource(index: Int) {
        val target = ambientTarget() ?: return
        val (host, port) = target
        _iptvNow.value = _iptvNow.value?.copy(auto = false, state = "starting")
        scope.launch(Dispatchers.IO) { iptvClient.selectSource(host, port, index) }
    }

    fun setIptvAuto(enabled: Boolean) {
        val target = ambientTarget() ?: return
        val (host, port) = target
        _iptvNow.value = _iptvNow.value?.copy(auto = enabled)
        scope.launch(Dispatchers.IO) { iptvClient.setAuto(host, port, enabled) }
    }

    /** Fast absolute player-volume slider (0..100); coalesces drag events. */
    fun setPlayerVolume(value: Int) {
        val target = ambientTarget() ?: return
        val (host, port) = target
        val v = value.coerceIn(0, 100)
        liveVolumeJob?.cancel()
        liveVolumeJob = scope.launch {
            delay(60)
            withContext(Dispatchers.IO) { iptvClient.setPlayerVolume(host, port, v) }
        }
    }

    fun refreshScale() {
        val target = ambientTarget() ?: return
        val (host, port) = target
        scope.launch(Dispatchers.IO) {
            val st = iptvClient.fetchScale(host, port, _iptvNow.value?.id.orEmpty())
            if (st != null) _scaleState.value = st
        }
    }

    fun adjustScale(target: String, delta: Int, id: String = _iptvNow.value?.id.orEmpty()) {
        val t = ambientTarget() ?: return
        val (host, port) = t
        scope.launch(Dispatchers.IO) {
            val st = iptvClient.adjustScale(host, port, target, delta, id)
            if (st != null) _scaleState.value = st
        }
    }

    fun resetScale(target: String, id: String = _iptvNow.value?.id.orEmpty()) {
        val t = ambientTarget() ?: return
        val (host, port) = t
        scope.launch(Dispatchers.IO) {
            val st = iptvClient.resetScale(host, port, target, id)
            if (st != null) _scaleState.value = st
        }
    }

    fun setScaleGlobal(percent: Int) {
        val t = ambientTarget() ?: return
        val (host, port) = t
        scope.launch(Dispatchers.IO) {
            val st = iptvClient.setScale(host, port, "global", percent)
            if (st != null) _scaleState.value = st
        }
    }

    fun refreshMedia(dir: String = "") {
        val target = ambientTarget()
        if (target == null) {
            _mediaError.value = "No paired receiver."
            return
        }
        val (host, port) = target
        scope.launch(Dispatchers.IO) {
            val res = iptvClient.fetchMedia(host, port, dir)
            if (res != null) {
                _mediaListing.value = res
                _mediaError.value = null
                res.now?.let { n ->
                    if (n.kind == "movie" || !n.active) _mediaNow.value = n
                }
            } else {
                _mediaError.value = "Could not open the TV media folder."
            }
        }
    }

    fun playMedia(entry: MediaEntry) {
        val target = ambientTarget()
        if (target == null) {
            _mediaError.value = "No paired receiver."
            return
        }
        val (host, port) = target
        val title = entry.name
        _mediaNow.value = IptvNow(true, "movie", "", title, "starting", null, "", entry.path)
        scope.launch(Dispatchers.IO) {
            val res = iptvClient.playMedia(host, port, entry.path)
            if (res == null || !res.ok) {
                _mediaNow.value = IptvNow(
                    false, "movie", "", title, "error", res?.error ?: "no_answer", "",
                    entry.path, "The TV could not play this file.",
                )
                _mediaError.value = "The TV could not play this file."
            }
        }
    }

    fun stopMedia() {
        val target = ambientTarget() ?: return
        val (host, port) = target
        val m = _mediaNow.value
        scope.launch(Dispatchers.IO) { iptvClient.stopMedia(host, port) }
        _mediaNow.value = IptvNow(false, "movie", "", m?.title ?: "", "idle", null, "", "")
    }

    fun deleteMedia(entry: MediaEntry) {
        val target = ambientTarget() ?: return
        val (host, port) = target
        scope.launch(Dispatchers.IO) {
            val res = iptvClient.deleteMedia(host, port, entry.path)
            if (res == null || !res.ok) {
                _mediaError.value = res?.error ?: "Could not delete."
            } else {
                refreshMedia(_mediaListing.value?.dir.orEmpty())
            }
        }
    }

    fun renameMedia(entry: MediaEntry, newName: String) {
        val target = ambientTarget() ?: return
        val (host, port) = target
        scope.launch(Dispatchers.IO) {
            val res = iptvClient.renameMedia(host, port, entry.path, newName)
            if (res == null || !res.ok) {
                _mediaError.value = res?.error ?: "Could not rename."
            } else {
                refreshMedia(_mediaListing.value?.dir.orEmpty())
            }
        }
    }

    fun setMediaRoot(path: String) {
        val target = ambientTarget() ?: return
        val (host, port) = target
        scope.launch(Dispatchers.IO) {
            val res = iptvClient.setMediaRoot(host, port, path)
            if (res == null || !res.ok) {
                _mediaError.value = res?.error ?: "Could not set folder."
            } else {
                refreshMedia("")
            }
        }
    }

    // TV volume taps can come much faster than the TV can take CEC steps,
    // so they are coalesced here: one request in flight, paced, net
    // direction, capped burst. Other remote keys still go straight through.
    private val tvVolumeLock = Any()
    private var tvVolumePending = 0
    private var tvVolumePump: Job? = null

    fun tvVolume(action: String) = tvRemote(action)

    fun tvRemote(action: String) {
        if (action == "volume_up" || action == "volume_down") {
            val step = if (action == "volume_up") 1 else -1
            synchronized(tvVolumeLock) {
                tvVolumePending = (tvVolumePending + step)
                    .coerceIn(-TV_VOLUME_MAX_BURST, TV_VOLUME_MAX_BURST)
                if (tvVolumePump?.isActive != true) {
                    tvVolumePump = scope.launch(Dispatchers.IO) { drainTvVolume() }
                }
            }
            return
        }
        val target = ambientTarget()
        if (target == null) {
            _cecNotice.value = "No paired receiver."
            return
        }
        val (host, port) = target
        scope.launch(Dispatchers.IO) {
            val res = iptvClient.cec(host, port, action)
            _cecNotice.value = when {
                res == null -> "Could not reach the TV."
                res.ok && res.method == "cec" -> remoteAck(action)
                res.message != null -> res.message
                res.ok -> "Done."
                else -> "The TV did not answer."
            }
        }
    }

    private suspend fun drainTvVolume() {
        while (true) {
            val step = synchronized(tvVolumeLock) {
                if (tvVolumePending == 0) {
                    tvVolumePump = null
                    return
                }
                val s = if (tvVolumePending > 0) 1 else -1
                tvVolumePending -= s
                s
            }
            val target = ambientTarget()
            if (target == null) {
                synchronized(tvVolumeLock) {
                    tvVolumePending = 0
                    tvVolumePump = null
                }
                _cecNotice.value = "No paired receiver."
                return
            }
            val action = if (step > 0) "volume_up" else "volume_down"
            val res = iptvClient.cec(target.first, target.second, action)
            if (res == null) {
                // Do not keep hammering a dead link; drop the rest of the burst.
                synchronized(tvVolumeLock) { tvVolumePending = 0 }
            }
            _cecNotice.value = when {
                res == null -> "Could not reach the TV."
                res.ok && res.method == "cec" -> remoteAck(action)
                res.message != null -> res.message
                res.ok -> "Done."
                else -> "The TV did not answer."
            }
            delay(TV_VOLUME_GAP_MS)
        }
    }

    private fun remoteAck(action: String): String = when (action) {
        "volume_up", "volume_down" -> "TV volume changed."
        "mute" -> "Mute sent."
        "tv_off" -> "TV standby sent."
        "tv_on" -> "TV wake sent."
        "input_select" -> "Input list opened."
        else -> "Sent to TV."
    }

    fun addM3u(url: String, name: String) {
        val clean = url.trim()
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) {
            _playlistMessage.value = "Enter a full http(s) playlist link."
            return
        }
        val target = ambientTarget()
        if (target == null) {
            _playlistMessage.value = "No paired receiver."
            return
        }
        val (host, port) = target
        _playlistBusy.value = true
        _playlistMessage.value = null
        scope.launch(Dispatchers.IO) {
            val res = iptvClient.addM3u(host, port, clean, name.trim())
            _playlistBusy.value = false
            if (res == null) {
                _playlistMessage.value = "Could not reach the TV."
                return@launch
            }
            if (res.ok) {
                _playlistMessage.value = "Playlist added: ${res.channels} channel(s)."
                refreshIptvMeta()
                loadIptv(append = false)
            } else {
                _playlistMessage.value = when (res.error) {
                    "fetch_failed" -> "Could not download the playlist link."
                    "empty_playlist" -> "No channels were found in this playlist."
                    "bad_url" -> "Enter a full http(s) playlist link."
                    else -> "Playlist failed: ${res.error ?: "unknown error"}"
                }
            }
        }
    }

    fun clearPlaylistMessage() {
        _playlistMessage.value = null
    }

    fun removeSource(source: String) {
        val target = ambientTarget() ?: return
        val (host, port) = target
        _playlistBusy.value = true
        scope.launch(Dispatchers.IO) {
            val res = iptvClient.removeSource(host, port, source)
            _playlistBusy.value = false
            if (res?.ok == true) {
                _playlistMessage.value = "Playlist removed."
                refreshIptvMeta()
                loadIptv(append = false)
            } else {
                _playlistMessage.value = "Could not remove the playlist."
            }
        }
    }

    /** Re-pick the YouTube video quality on the TV (480p / 720p / 1080p). */
    fun setLinkQuality(height: Int) {
        val text = lastLinkText
        if (text.isBlank()) return
        val wasPaused = _watchStatus.value?.paused == true
        val resumeAt = _watchStatus.value?.positionSec ?: 0.0
        linkAckJob?.cancel()
        // Keep the playing card mounted while a rung is resolving/switching;
        // otherwise the quality chips vanish on the first tap and feel dead.
        val targetHeight = if (height <= 0) LinkStreamPicker.MAX_HEIGHT else height
        val rung = if (height <= 0) "" else rungLabel(targetHeight)
        _linkQuality.value = rung
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                AdFreeResolver.repick(targetHeight) ?: AdFreeResolver.resolve(text, targetHeight)
            }
            when (result) {
                is ResolveResult.Success -> {
                    val link = result.link
                    _linkQuality.value = if (height <= 0) "" else rungLabel(link.rungHeight)
                    control.sendJson(
                        WsProtocol.sessionStartLink(
                            link.videoUrl, link.audioUrl, link.title, link.vcodec, link.acodec,
                            link.skipSegments, rung = rung, bitrateKbps = link.bitrateKbps,
                            resumePos = resumeAt,
                            reresolve = true,
                            isLive = link.isLive,
                        ),
                    )
                    if (wasPaused) {
                        scope.launch {
                            delay(300)
                            control.sendJson(WsProtocol.sessionCommand("pause"))
                        }
                    }
                    Log.i(TAG, "quality pick requested=$rung actual=${link.rungHeight}p sent")
                }
                is ResolveResult.Failed -> {
                    _linkState.value = LinkUiState.Failed("Quality change failed: ${result.reason}")
                }
            }
        }
    }

    fun transportToggle() = applyTransport("toggle")
    fun transportNext() = applyTransport("next")
    fun transportPrevious() = applyTransport("previous")

    /** Seek the phone source (or the TV player when the Pi owns the bar). */
    fun transportPlayQueueItem(queueId: Long) {
        if (_controlTarget.value == ControlTarget.Pi) return
        scope.launch(Dispatchers.Default) {
            val result = TransportRemote.skipToQueueItem(appContext, queueId)
            Log.i(TAG, "skip to queue item $queueId -> $result")
            pollMediaSession()
        }
    }

    fun transportSeekTo(positionMs: Long) {
        if (_controlTarget.value == ControlTarget.Pi) {
            watchSeekTo(positionMs / 1000.0)
            return
        }
        scope.launch(Dispatchers.Default) {
            val result = TransportRemote.apply(appContext, "seek_to", positionMs.coerceAtLeast(0L))
            Log.i(TAG, "seek_to ${positionMs}ms -> $result")
            // Re-send metadata with the new position so the TV progress
            // bar resyncs after a phone-side seek.
            lastSentMetadataKey = null
            pollMediaSession()
        }
    }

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
        control.sendJson(WsProtocol.sessionCommand("toggle"))
        Log.i(TAG, "control target=pi: toggle (was paused=$paused)")
    }

    /** Stop whatever is playing on the Pi (from any paired phone). */
    fun watchStop() {
        control.sendJson(WsProtocol.sessionCommand("stop"))
        Log.i(TAG, "control target=pi: stop")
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

    /** Set the TV playback speed directly (0.25x..4x; the Pi clamps the value). */
    fun watchSetSpeed(speed: Float) {
        val prev = _watchStatus.value?.speed ?: 1f
        val clamped = speed.coerceIn(0.25f, 4f)
        control.sendJson(WsProtocol.commandSpeed(clamped.toDouble()))
        Log.i(TAG, "control target=pi: speed $prev -> $clamped")
    }

    fun watchToggleCaptions() {
        val sid = _watchStatus.value?.sid
        val next = if (sid != null) null else (lastSubSid ?: 1)
        watchSelectCaption(next)
    }

    /** Sid null -> captions off; otherwise pick that stream subtitle track. */
    fun watchSelectCaption(sid: Int?) {
        val prev = _watchStatus.value?.sid
        if (sid != null) lastSubSid = sid
        control.sendJson(WsProtocol.commandSid(sid))
        Log.i(TAG, "control target=pi: captions sid=$prev -> $sid")
    }

    /** Pick one of the stream's audio tracks (id from watch.status). */
    fun watchSelectAudio(aid: Int) {
        val prev = _watchStatus.value?.aid
        control.sendJson(WsProtocol.commandAid(aid))
        Log.i(TAG, "control target=pi: audio aid=$prev -> $aid")
    }

    /** Turn the TV video stats overlay on/off; persists locally and on Pi. */
    fun setVideoStatsOverlay(enabled: Boolean) {
        _videoStatsOverlay.value = enabled
        settingsPrefs.edit().putBoolean(KEY_VIDEO_STATS_OVERLAY, enabled).apply()
        control.sendJson(WsProtocol.commandStats(enabled))
        Log.i(TAG, "tv debug overlay -> $enabled")
    }

    fun watchSetVolume(value: Int) {
        control.sendJson(WsProtocol.commandVolume(value.coerceIn(0, 100)))
    }

    /** Ask the Pi to free only unused memory (keeps playback running). */
    fun cleanPiMemory() {
        if (controlStatus.value != ControlStatus.Connected) {
            _systemNotice.value = "Receiver is not connected."
            return
        }
        _systemNotice.value = null
        _systemBusy.value = "clean_memory"
        control.sendJson(WsProtocol.systemAction("clean_memory"))
    }

    /** Reboot the Pi. The TV stops, then the control link reconnects. */
    fun rebootPi() {
        if (controlStatus.value != ControlStatus.Connected) {
            _systemNotice.value = "Receiver is not connected."
            return
        }
        _systemNotice.value = null
        _systemBusy.value = "reboot"
        control.sendJson(WsProtocol.systemAction("reboot"))
    }

    /** Shut down the Pi safely; the receiver acks first, then powers off. */
    fun powerOffPi() {
        if (controlStatus.value != ControlStatus.Connected) {
            _systemNotice.value = "Receiver is not connected."
            return
        }
        _systemNotice.value = null
        _systemBusy.value = "power_off"
        control.sendJson(WsProtocol.systemAction("power_off"))
    }

    fun clearSystemNotice() {
        _systemNotice.value = null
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
            lastSentMetadataKey = null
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

    private fun applySnapshot(snap: TransportRemote.Snapshot) {
        _mediaAccess.value = snap.hasAccess
        AudioCaptureState.sessionPlaying.value = snap.isPlaying && snap.hasSession
        if (!snap.hasSession) {
            if (_nowPlaying.value.hasSession) _nowPlaying.value = NowPlaying()
            return
        }
        val qIdx = snap.queue.indexOfFirst { it.id == snap.activeQueueId }
        val nextItems = (if (qIdx >= 0) snap.queue.drop(qIdx + 1) else snap.queue)
            .take(5)
            .map { q ->
                UpNextItem(q.id, q.title.ifBlank { q.subtitle.ifBlank { "Untitled" } }, q.subtitle)
            }
        val np = NowPlaying(
            title = snap.title, artist = snap.artist, album = snap.album,
            appLabel = labelFor(snap.pkg), appPackage = snap.pkg,
            isPlaying = snap.isPlaying, positionMs = snap.positionMs,
            durationMs = snap.durationMs, hasSession = true,
            canSeek = TransportPolicy.canSeek(snap.actionsMask),
            upNext = nextItems,
        )
        if (np != _nowPlaying.value) _nowPlaying.value = np
    }

    /** Load the in-app player artwork on IO only when the track art changes. */
    private suspend fun refreshArtwork() {
        artUiLock.withLock {
            val np = _nowPlaying.value
            if (!np.hasSession) {
                if (uiArtKey != null) {
                    uiArtKey = null
                    _artwork.value = null
                }
                return@withLock
            }
            val key = withContext(Dispatchers.IO) { TransportRemote.currentArtKey() }
            if (key == uiArtKey) return@withLock
            val bmp = if (key.isNotBlank()) {
                withContext(Dispatchers.IO) { TransportRemote.currentArtBitmap(640) }
            } else null
            uiArtKey = key
            _artwork.value = bmp?.asImageBitmap()
        }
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
        applySnapshot(TransportRemote.snapshot.value)
        refreshArtwork()
        pushMetadataIfNeeded(forceSend)
    }

    /** Push metadata immediately on snapshot changes. Artwork sampling/JPEG/
     *  Base64 run on Dispatchers.IO and travel as a separate WS frame. */
    private suspend fun pushMetadataIfNeeded(forceSend: Boolean = false) {
        val np = _nowPlaying.value
        if (!AudioCaptureState.casting.value || _controlTarget.value != ControlTarget.Phone || !np.hasSession) return
        metadataPushLock.withLock {
            val cur = _nowPlaying.value
            if (!AudioCaptureState.casting.value || _controlTarget.value != ControlTarget.Phone || !cur.hasSession) return@withLock
            val artKey = withContext(Dispatchers.IO) { TransportRemote.currentArtKey() }
            // Detect a position jump (e.g. a seek in the source app) that
            // did not change title/artist/playing: push a fresh position.
            val nowElapsed = SystemClock.elapsedRealtime()
            val expectedPos = if (lastSentPlaying) {
                lastSentPosMs + (nowElapsed - lastSentPosAt)
            } else lastSentPosMs
            val seekJump = lastSentMetadataKey != null &&
                kotlin.math.abs(cur.positionMs - expectedPos) > 1500L
            val key = listOf(
                cur.title, cur.artist, cur.album, cur.appPackage, cur.isPlaying, artKey,
                if (seekJump) cur.positionMs / 1000L else "",
            ).joinToString("|")
            if (!forceSend && key == lastSentMetadataKey) return@withLock
            lastSentMetadataKey = key
            val needArt = artKey.isNotBlank() &&
                (forceSend || artKey != lastArtKey || lastArtB64 == null)
            val freshArtB64 = withContext(Dispatchers.IO) {
                if (needArt) {
                    TransportRemote.currentArtJpeg()?.let {
                        android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)
                    }
                } else null
            }
            control.sendJson(
                WsProtocol.metadata(
                    title = cur.title, artist = cur.artist, album = cur.album,
                    app = cur.appLabel, pkg = cur.appPackage, playing = cur.isPlaying,
                    positionMs = cur.positionMs, durationMs = cur.durationMs,
                    bitrateBps = _audioBitrateKbps.value * 1000,
                    artworkB64 = null,
                ),
            )
            if (needArt && freshArtB64 != null) {
                lastArtKey = artKey
                lastArtB64 = freshArtB64
                control.sendJson(WsProtocol.artwork(freshArtB64))
            } else if (artKey.isBlank()) {
                lastArtKey = ""
                lastArtB64 = null
            }
            lastSentPosMs = cur.positionMs
            lastSentPosAt = nowElapsed
            lastSentPlaying = cur.isPlaying
            Log.i(TAG, "metadata -> Pi: '${cur.title}' / '${cur.artist}' (${cur.appPackage}, playing=${cur.isPlaying}, art=${needArt && freshArtB64 != null})")
        }
    }

    // ---- recent link casts (persisted, newest first, max 8) ----

    fun castRecentLink(item: RecentLink) = castLink(item.text)

    fun clearRecentLinks() {
        _recentLinks.value = emptyList()
        settingsPrefs.edit().remove(KEY_RECENT_LINKS).apply()
    }

    private fun recordRecentLink(text: String, title: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        val entry = RecentLink(clean, title.trim(), System.currentTimeMillis())
        val next = (listOf(entry) + _recentLinks.value.filterNot { it.text == clean }).take(8)
        _recentLinks.value = next
        val arr = JSONArray()
        next.forEach {
            arr.put(
                JSONObject().put("text", it.text).put("title", it.title)
                    .put("at", it.savedAtMs),
            )
        }
        settingsPrefs.edit().putString(KEY_RECENT_LINKS, arr.toString()).apply()
    }

    private fun loadRecentLinks(): List<RecentLink> {
        val raw = settingsPrefs.getString(KEY_RECENT_LINKS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val text = o.optString("text").trim()
                if (text.isBlank()) null
                else RecentLink(text, o.optString("title"), o.optLong("at"))
            }
        }.getOrDefault(emptyList())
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
        const val KEY_VIDEO_STATS_OVERLAY = "video_stats_overlay"
        const val KEY_RECENT_LINKS = "recent_links_v1"
        const val RTSP_PORT = 8654
        const val LINK_RESOLVE_TIMEOUT_MS = 20_000L
        // WH024: no opening buffer hold (cache-pause-initial=no); the
        // honest ack waits only for real playback, but a slow link may
        // still take a while to open the demuxer.
        const val LINK_ACK_TIMEOUT_MS = 120_000L
        const val LINK_STOP_TIMEOUT_MS = 3_000L
        const val LINK_WEB_ACK_TIMEOUT_MS = 90_000L
        const val BITCHORD_PACKAGE = "com.music.bitchord"
        const val TV_VOLUME_GAP_MS = 90L
        const val TV_VOLUME_MAX_BURST = 8
    }
}
