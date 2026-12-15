package app.castpanel.control

import android.content.Context
import android.os.Build
import app.castpanel.capture.AudioCaptureState
import app.castpanel.capture.LaneCapability
import app.castpanel.capture.VideoCaptureState
import app.castpanel.net.PairResult
import app.castpanel.ui.CastPanelState
import app.castpanel.ui.LinkUiState
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream

/**
 * WH016 B1 minimal phone control API: loopback only (127.0.0.1:8790, reach
 * it from the PC via `adb forward tcp:8790 tcp:8790`), bearer-token auth
 * (per-install token in DataStore), JSON only.
 *
 * Endpoints: GET /status, GET /logs?tail=N, POST /pair, POST /start/audio,
 * POST /stop. /start/audio never fakes MediaProjection consent: with no
 * cast running it signals HomeScreen to run the permission+consent chain
 * and answers needConsent:true.
 */
internal class PhoneApiServer(
    context: Context,
    private val state: CastPanelState,
) : NanoHTTPD("127.0.0.1", PORT) {

    private val appContext = context.applicationContext
    private val token: String by lazy { runBlocking { ApiTokenStore(appContext).getOrCreate() } }

    override fun serve(session: IHTTPSession): Response {
        val status = try {
            handle(session)
        } catch (t: Throwable) {
            AppLog.log("api ${session.method} ${session.uri} error: ${t.message}")
            json(500, JSONObject().put("ok", false).put("error", "internal: ${t.message}"))
        }
        AppLog.log("api ${session.method} ${session.uri} -> ${status.status}")
        return status
    }

    private fun handle(session: IHTTPSession): Response {
        if (!authorized(session.headers["authorization"], token)) {
            return json(401, JSONObject().put("ok", false).put("error", "unauthorized"))
        }
        val method = session.method
        val uri = session.uri
        return when {
            method == Method.GET && uri == "/status" -> json(200, statusJson())
            method == Method.GET && uri == "/logs" -> {
                val tail = session.parameters["tail"]?.firstOrNull()?.toIntOrNull() ?: 200
                val lines = JSONArray()
                AppLog.tail(tail).forEach { lines.put(it) }
                json(200, JSONObject().put("ok", true).put("lines", lines))
            }
            method == Method.POST && uri == "/pair" -> pair(session)
            method == Method.POST && uri == "/start/audio" -> startAudio(session)
            method == Method.POST && uri == "/start/video" -> startVideo(session)
            method == Method.POST && uri == "/transport" -> {
                val body = readJsonBody(session) ?: JSONObject()
                val action = body.optString("action")
                val known = setOf("play", "pause", "toggle", "play_pause", "next",
                    "previous", "prev", "stop", "seek")
                if (action.lowercase() !in known) {
                    json(400, JSONObject().put("ok", false)
                        .put("error", "unknown action"))
                } else {
                    val result = state.dispatchTransport(action)
                    json(200, JSONObject()
                        .put("ok", result.name == "Applied" || result.name == "Rejected")
                        .put("action", action)
                        .put("result", result.name))
                }
            }
            method == Method.POST && uri == "/link" -> link(session)
            method == Method.POST && uri == "/stop" -> {
                state.stopCast()
                json(200, JSONObject().put("ok", true))
            }
            else -> json(404, JSONObject().put("ok", false).put("error", "not_found"))
        }
    }

    private fun statusJson(): JSONObject {
        val rows = state.rows.value
        val receivers = JSONArray()
        rows.forEach { row ->
            receivers.put(
                JSONObject()
                    .put("id", row.host)
                    .put("name", row.name)
                    .put("host", row.host)
                    .put("port", row.port)
                    .put("paired", row.paired)
                    .put("online", row.online)
                    .put("statusText", row.statusText),
            )
        }
        val np = state.nowPlaying.value
        val nowPlaying = if (np.hasSession) {
            JSONObject()
                .put("title", np.title).put("artist", np.artist).put("album", np.album)
                .put("app", np.appLabel).put("package", np.appPackage)
                .put("playing", np.isPlaying)
                .put("positionMs", np.positionMs).put("durationMs", np.durationMs)
        } else {
            JSONObject.NULL
        }
        val api = Build.VERSION.SDK_INT
        return JSONObject()
            .put("ok", true)
            .put("service", "castpanel-phone-api")
            .put("apiLevel", api)
            .put("capabilities", JSONObject()
                .put("audioLane", LaneCapability.audioLaneAvailable(api))
                .put("audioLaneReason", LaneCapability.audioLaneUnavailableReason(api) ?: JSONObject.NULL)
                .put("notificationsRequired", LaneCapability.notificationsRequired(api)))
            .put("receivers", receivers)
            .put("pairedHost", rows.firstOrNull { it.paired }?.host ?: JSONObject.NULL)
            .put("controlStatus", state.controlStatus.value.name)
            .put("controlRttMs", state.lastRttMs.value ?: JSONObject.NULL)
            .put("casting", AudioCaptureState.casting.value)
            .put("live", AudioCaptureState.live.value)
            .put("packetsSent", AudioCaptureState.packetsSent.value)
            .put("bitrateKbps", state.audioBitrateKbps.value)
            .put("error", AudioCaptureState.error.value ?: JSONObject.NULL)
            .put("audioDiag", JSONObject()
                .put("requestedRate", AudioCaptureState.diag.value.requestedRate)
                .put("actualRate", AudioCaptureState.diag.value.actualRate)
                .put("peak", AudioCaptureState.diag.value.peak)
                .put("rms", AudioCaptureState.diag.value.rms)
                .put("errors", AudioCaptureState.diag.value.errors)
                .put("frames", AudioCaptureState.diag.value.frames))
            .put("whitelist", JSONArray(state.whitelist.value.toList()))
            .put("video", JSONObject()
                .put("casting", VideoCaptureState.casting.value)
                .put("live", VideoCaptureState.live.value)
                .put("packetsSent", VideoCaptureState.packetsSent.value)
                .put("error", VideoCaptureState.error.value ?: JSONObject.NULL)
                .put("width", VideoCaptureState.width.value)
                .put("height", VideoCaptureState.height.value)
                .put("droppedFrames", VideoCaptureState.droppedFrames.value))
            .put("nowPlaying", nowPlaying)
            .put("link", linkJson())
    }

    /** Lane AF-2 link session snapshot (Pi-ack-gated states only). */
    private fun linkJson(): JSONObject {
        val obj = JSONObject()
        when (val ls = state.linkState.value) {
            LinkUiState.Idle -> obj.put("state", "idle")
            LinkUiState.Resolving -> obj.put("state", "resolving")
            LinkUiState.WaitingPiAck -> obj.put("state", "waiting_ack")
            is LinkUiState.Playing -> obj.put("state", "playing").put("title", ls.title)
            is LinkUiState.Failed -> obj.put("state", "failed").put("message", ls.message)
        }
        return obj
    }

    /** Lane AF-2: POST {"url": "..."} resolves on-phone and sends to the Pi
     *  asynchronously; poll GET /status "link" for the Pi-ack-gated result. */
    private fun link(session: IHTTPSession): Response {
        val body = readJsonBody(session) ?: JSONObject()
        val url = body.optString("url").trim()
        if (url.isBlank()) {
            return json(400, JSONObject().put("ok", false).put("error", "missing url"))
        }
        state.castLink(url)
        return json(200, JSONObject().put("ok", true).put("accepted", true))
    }

    private fun pair(session: IHTTPSession): Response {
        val body = readJsonBody(session)
            ?: return json(400, JSONObject().put("ok", false).put("error", "bad_json"))
        val receiverId = body.optString("receiverId")
        val code = body.optString("code").trim()
        if (code.isBlank()) {
            return json(400, JSONObject().put("ok", false).put("error", "missing code"))
        }
        val row = if (receiverId.isNotBlank()) {
            state.receiverById(receiverId)
        } else {
            state.rows.value.firstOrNull()
        } ?: return json(404, JSONObject().put("ok", false).put("error", "receiver not found"))
        return when (val result = state.pairBlocking(row.host, row.port, code)) {
            is PairResult.Success -> json(200, JSONObject().put("ok", true))
            is PairResult.WrongCode -> json(401, JSONObject().put("ok", false)
                .put("error", "wrong_code").put("attemptsLeft", result.attemptsLeft))
            is PairResult.Locked -> json(429, JSONObject().put("ok", false)
                .put("error", "locked").put("retryAfterSec", result.retryAfterSec))
            is PairResult.Failed -> json(502, JSONObject().put("ok", false)
                .put("error", result.message))
        }
    }

    private fun startAudio(session: IHTTPSession): Response {
        val body = readJsonBody(session) ?: JSONObject()
        val receiverId = body.optString("receiverId")
        val row = if (receiverId.isNotBlank()) {
            state.receiverById(receiverId)
                ?: return json(404, JSONObject().put("ok", false).put("error", "receiver not found"))
        } else {
            state.rows.value.firstOrNull { it.paired }
                ?: return json(400, JSONObject().put("ok", false).put("error", "no paired receiver"))
        }
        if (!row.paired) {
            return json(400, JSONObject().put("ok", false)
                .put("error", "only the paired receiver can receive Lane B casts"))
        }
        state.select(row.host)
        val alreadyRunning = state.requestStartAudioFromApi()
        return json(200, JSONObject()
            .put("ok", true)
            .put("needConsent", !alreadyRunning)
            .put("live", AudioCaptureState.live.value)
            .put("casting", AudioCaptureState.casting.value))
    }

    /** WH020: mirror of /start/audio for Lane C; consent still needs the user tap. */
    private fun startVideo(session: IHTTPSession): Response {
        val body = readJsonBody(session) ?: JSONObject()
        val receiverId = body.optString("receiverId")
        val row = if (receiverId.isNotBlank()) {
            state.receiverById(receiverId)
                ?: return json(404, JSONObject().put("ok", false).put("error", "receiver not found"))
        } else {
            state.rows.value.firstOrNull { it.paired }
                ?: return json(400, JSONObject().put("ok", false).put("error", "no paired receiver"))
        }
        if (!row.paired) {
            return json(400, JSONObject().put("ok", false)
                .put("error", "only the paired receiver can receive Lane C casts"))
        }
        state.select(row.host)
        val alreadyRunning = state.requestStartVideoFromApi()
        return json(200, JSONObject()
            .put("ok", true)
            .put("needConsent", !alreadyRunning)
            .put("live", VideoCaptureState.live.value)
            .put("casting", VideoCaptureState.casting.value))
    }

    private fun readJsonBody(session: IHTTPSession): JSONObject? {
        val length = session.headers["content-length"]?.toIntOrNull() ?: 0
        if (length <= 0) return JSONObject()
        if (length > MAX_BODY) return null
        val bytes = readUpTo(session.inputStream, length)
        return runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
    }

    private fun readUpTo(input: InputStream, length: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(length)
        val buf = ByteArray(8192)
        var remaining = length
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size, remaining))
            if (n < 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        return out.toByteArray()
    }

    private fun json(status: Int, body: JSONObject): Response =
        newFixedLengthResponse(Response.Status.lookup(status), "application/json", body.toString())

    companion object {
        const val PORT = 8790
        private const val MAX_BODY = 64 * 1024
    }
}
