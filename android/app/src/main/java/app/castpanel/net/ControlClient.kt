package app.castpanel.net

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

enum class ControlStatus { Disconnected, Connecting, Connected }

/**
 * WebSocket control client (PLAN.md §7.2): connects to ws://host:port/control,
 * sends {"type":"hello","token":...} first, then ping/pong keep-alive.
 * While a token is configured it auto-reconnects every [RECONNECT_MS]ms —
 * M1 acceptance is reconnect < 5 s after a Pi reboot, so the retry gap plus
 * connect time must stay well under that once the Pi is back.
 */
class ControlClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build(),
) {
    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "castpanel-control").apply { isDaemon = true }
        }

    private val _status = MutableStateFlow(ControlStatus.Disconnected)
    val status: StateFlow<ControlStatus> = _status.asStateFlow()

    private val _lastRttMs = MutableStateFlow<Int?>(null)
    val lastRttMs: StateFlow<Int?> = _lastRttMs.asStateFlow()

    /** Pi-relayed remote keys (M2): "toggle" | "next" | "previous". */
    @Volatile var onMediaKey: ((String) -> Unit)? = null

    /** Lane AF-2: Pi session.state acks ("playing"|"paused"|"idle"|"error").
     *  WH024: idle carries the Pi position/duration for the bookmark. */
    @Volatile var onSessionState: ((state: String, error: String?, title: String?, position: Double, duration: Double) -> Unit)? = null

    /** WH025: Pi watch.status pushes (1 Hz + on-change) for the Pi-routed bar.
     *  [json] carries the full payload (aid/subtitles/audio/stats). */
    @Volatile var onWatchStatus: ((position: Double?, duration: Double, paused: Boolean,
        speed: Double, sid: Int?, aid: Int?, title: String, json: JSONObject) -> Unit)? = null

    /** WH024: Pi asks for a rung re-pick (ABR step/climb, expiry resume). */
    @Volatile var onWatchReresolve: ((rung: String, reason: String, position: Double) -> Unit)? = null

    /** WH022: Pi detected RTP loss and asks for an IDR (loss recovery). */
    @Volatile var onRequestIdr: (() -> Unit)? = null

    /** Pi system action result (clean_memory / reboot). */
    @Volatile var onSystemResult: ((action: String, ok: Boolean, message: String) -> Unit)? = null

    /** Live TV state pushes (starting / playing / idle / error). */
    @Volatile var onIptvState: ((org.json.JSONObject) -> Unit)? = null

    /** Local movie state pushes (starting / playing / idle / error). */
    @Volatile var onMediaState: ((org.json.JSONObject) -> Unit)? = null

    /** Multi-device sync: authoritative Pi state snapshot (on connect and on
     *  every change). Revision-ordered; the UI applies the latest. */
    @Volatile var onStateSnapshot: ((org.json.JSONObject) -> Unit)? = null

    @Volatile private var socket: WebSocket? = null
    @Volatile private var targetHost: String? = null
    @Volatile private var targetPort: Int = 8787
    @Volatile private var token: String? = null
    @Volatile private var autoReconnect = false
    @Volatile private var reconnectTask: ScheduledFuture<*>? = null
    @Volatile private var pingTask: ScheduledFuture<*>? = null
    @Volatile private var pingSentAt: Long = 0L

    /** Begin (or retarget) the control connection with reconnect loop. */
    fun start(host: String, port: Int, authToken: String) {
        targetHost = host
        targetPort = port
        token = authToken
        autoReconnect = true
        connectOnce()
    }

    /** Stop everything; used on forget/reset. */
    fun stop() {
        autoReconnect = false
        reconnectTask?.cancel(false)
        pingTask?.cancel(false)
        socket?.close(1000, "stop")
        socket = null
        _status.value = ControlStatus.Disconnected
        _lastRttMs.value = null
    }

    /** Permanent teardown for a disposed UI state: stop tasks and threads. */
    fun shutdown() {
        stop()
        reconnectTask?.cancel(true)
        pingTask?.cancel(true)
        scheduler.shutdownNow()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun connectOnce() {
        val host = targetHost ?: return
        val authToken = token ?: return
        if (_status.value == ControlStatus.Connected || _status.value == ControlStatus.Connecting) {
            // A connect attempt is already in flight / established. The
            // reconnect scheduler invokes connectOnce only after failure,
            // and onFailure resets status first, so this is just a guard.
            if (socket != null) return
        }
        _status.value = ControlStatus.Connecting
        val request = Request.Builder()
            .url("ws://$host:$targetPort/control")
            .build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "ws open $host:$targetPort")
                webSocket.send(WsProtocol.hello(authToken).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (json.optString("type")) {
                    "welcome" -> {
                        _status.value = ControlStatus.Connected
                        Log.i(TAG, "control connected (welcome)")
                        reconnectTask?.cancel(false)
                        schedulePingLoop()
                    }
                    "pong" -> {
                        val sent = pingSentAt
                        if (sent > 0L) {
                            _lastRttMs.value = (System.currentTimeMillis() - sent).toInt()
                        }
                    }
                    "media_key" -> onMediaKey?.invoke(json.optString("key"))
                    "session.state" -> onSessionState?.invoke(
                        json.optString("state"),
                        if (json.isNull("error")) null else json.optString("error").ifBlank { null },
                        if (json.isNull("title")) null else json.optString("title").ifBlank { null },
                        json.optDouble("position", 0.0),
                        json.optDouble("duration", 0.0),
                    )
                    "watch.status" -> onWatchStatus?.invoke(
                        if (json.isNull("position")) null else json.optDouble("position"),
                        json.optDouble("duration", 0.0),
                        json.optBoolean("paused", false),
                        json.optDouble("speed", 1.0),
                        if (json.isNull("sid")) null else json.optInt("sid").takeIf { it > 0 },
                        if (json.isNull("aid")) null else json.optInt("aid").takeIf { it > 0 },
                        json.optString("title"),
                        json,
                    )
                    "watch.reresolve" -> onWatchReresolve?.invoke(
                        json.optString("rung"),
                        json.optString("reason"),
                        json.optDouble("position", 0.0),
                    )
                    "request_idr" -> onRequestIdr?.invoke()
                    "system.result" -> onSystemResult?.invoke(
                        json.optString("action"),
                        json.optBoolean("ok"),
                        json.optString("message"),
                    )
                    "iptv.state" -> onIptvState?.invoke(json)
                    "media.state" -> onMediaState?.invoke(json)
                    "state.snapshot" -> onStateSnapshot?.invoke(json)
                    "bye" -> webSocket.close(1000, "bye")
                    else -> Unit
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "ws closed code=$code reason=$reason")
                handleDrop()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.i(TAG, "ws failure: ${t.message}")
                handleDrop()
            }
        })
    }

    private fun handleDrop() {
        socket = null
        pingTask?.cancel(false)
        if (_status.value != ControlStatus.Disconnected) {
            _status.value = ControlStatus.Disconnected
        }
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (!autoReconnect) return
        if (reconnectTask?.isDone == false) return
        val at = System.currentTimeMillis()
        reconnectTask = scheduler.schedule({
            Log.i(TAG, "reconnect attempt at $at (target $targetHost:$targetPort)")
            connectOnce()
        }, RECONNECT_MS, TimeUnit.MILLISECONDS)
    }

    private fun schedulePingLoop() {
        pingTask?.cancel(false)
        pingTask = scheduler.scheduleAtFixedRate({
            pingSentAt = System.currentTimeMillis()
            socket?.send(WsProtocol.ping().toString())
        }, PING_INTERVAL_MS, PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    fun sendStop() {
        socket?.send(WsProtocol.stop().toString())
    }

    /** Send an arbitrary control JSON object (metadata, cast_state, unpair...). */
    fun sendJson(obj: JSONObject) {
        val sent = socket?.send(obj.toString()) ?: false
        if (!sent) Log.i(TAG, "sendJson dropped (not connected): ${obj.optString("type")}")
    }

    companion object {
        private const val TAG = "CastPanelControl"
        private const val RECONNECT_MS = 1500L
        private const val PING_INTERVAL_MS = 15000L
    }
}
