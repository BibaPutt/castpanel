package app.castpanel.capture

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/**
 * Minimal RTSP publisher client shared by Lane B (audio, extracted from
 * AudioCaptureService WH015-era RtspClient) and Lane C (video, WH020):
 * OPTIONS / DESCRIBE / SETUP / PLAY / TEARDOWN, one track, RTP/AVP unicast
 * UDP. Reconnect is owned by the service loop; this class is one session.
 *
 * DESCRIBE advertises the lane so receiverd can answer the right SDP:
 *  - audio: X-CastPanel-Media: a + X-CastPanel-Sample-Rate (SDP clock rate)
 *  - video: X-CastPanel-Media: v + X-CastPanel-SPS/-PPS (base64, no start
 *    codes) for the fmtp sprop-parameter-sets.
 */
internal class RtspPublisher(
    private val host: String,
    private val port: Int,
    private val basePath: String,
    private val trackId: Int,
    private val mediaMode: String,
) {
    private var socket: Socket? = null
    private var reader: BufferedReader? = null
    private var writer: PrintWriter? = null
    private var sessionId: String? = null
    private var udp: DatagramSocket? = null
    private var serverRtpPort = 0
    private var hostAddr: InetAddress? = null
    private val cseq = AtomicInteger(0)
    @Volatile private var playing = false
    @Volatile private var broken = false

    /** Negotiated capture rate (audio only), advertised on DESCRIBE. */
    @Volatile var sampleRate = 48_000
    /** Base64 SPS/PPS without start codes (video only), advertised on DESCRIBE. */
    @Volatile var spsB64: String? = null
    @Volatile var ppsB64: String? = null

    fun playing(): Boolean = playing && !broken

    @Synchronized
    fun connectAndPlay(): Boolean {
        teardownQuietly()
        broken = false
        val addr = InetAddress.getByName(host)
        hostAddr = addr
        val sock = Socket()
        sock.connect(InetSocketAddress(addr, port), 5_000)
        sock.soTimeout = 8_000
        socket = sock
        reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.US_ASCII))
        writer = PrintWriter(sock.getOutputStream(), true)
        val base = "rtsp://$host:$port/$basePath"
        if (!request("OPTIONS", base, 200)) return false
        val describeExtra = buildString {
            append("Accept: application/sdp\r\n")
            append("X-CastPanel-Media: $mediaMode")
            if (mediaMode == "a") append("\r\nX-CastPanel-Sample-Rate: $sampleRate")
            spsB64?.let { append("\r\nX-CastPanel-SPS: $it") }
            ppsB64?.let { append("\r\nX-CastPanel-PPS: $it") }
        }
        if (!request("DESCRIBE", base, 200, extra = describeExtra)) return false
        val udpSock = DatagramSocket() // already bound to an ephemeral port by the constructor
        // WH022/Luch queue discipline: DSCP CS5 video / CS6 audio so
        // WMM puts RTP in the video/voice queues ahead of bulk traffic
        // on congested APs (the weak-TV-Wi-Fi fix that is ours to send).
        runCatching {
            udpSock.trafficClass = if (mediaMode == "v") DSCP_CS5_VIDEO else DSCP_CS6_AUDIO
        }
        udp = udpSock
        val transport = "Transport: RTP/AVP;unicast;client_port=${udpSock.localPort}-${udpSock.localPort + 1}"
        if (!request("SETUP", "$base/trackID=$trackId", 200, extra = transport)) return false
        // PLAY (no Range header = whole stream from start)
        if (!request("PLAY", base, 200)) return false
        playing = true
        Log.i(TAG, "session=$sessionId serverRtpPort=$serverRtpPort clientPort=${udpSock.localPort} media=$mediaMode track=$trackId")
        return true
    }

    fun sendRtp(bytes: ByteArray) {
        if (!playing || broken) return
        val sock = udp ?: return
        val destPort = serverRtpPort
        val addr = hostAddr ?: return
        try {
            sock.send(DatagramPacket(bytes, bytes.size, addr, destPort))
        } catch (t: Throwable) {
            Log.i(TAG, "UDP send failed (${t.message}); session marked broken for reconnect")
            broken = true
        }
    }

    @Synchronized
    fun keepalive() {
        if (socket == null) {
            broken = true
            return
        }
        // Acknowledged OPTIONS read-back proves liveness; any failure marks
        // the session broken so the owning loop clears live and reconnects
        // (WH016 T-15: sendOnly keepalive hid a dead receiver forever).
        val ok = runCatching { request("OPTIONS", "*", 200) }.getOrDefault(false)
        if (!ok) broken = true
    }

    @Synchronized
    fun teardown() {
        if (playing && socket != null) {
            runCatching { request("TEARDOWN", "rtsp://$host:$port/$basePath", 200, sendOnly = true) }
        }
        teardownQuietly()
    }

    @Synchronized
    fun teardownQuietly() {
        playing = false
        runCatching { udp?.close() }
        runCatching { socket?.close() }
        udp = null
        socket = null
        reader = null
        writer = null
        sessionId = null
        serverRtpPort = 0
    }

    /** sendOnly: write request without reading a response (keepalive/teardown). */
    private fun request(
        method: String,
        url: String,
        expectStatus: Int,
        extra: String? = null,
        sendOnly: Boolean = false,
    ): Boolean {
        val w = writer ?: return false
        val r = reader ?: return false
        val seq = cseq.incrementAndGet()
        val sb = StringBuilder()
        sb.append("$method $url RTSP/1.0\r\n")
        sb.append("CSeq: $seq\r\n")
        sessionId?.let { sb.append("Session: $it\r\n") }
        if (extra != null) sb.append(extra).append("\r\n")
        sb.append("\r\n")
        w.print(sb.toString())
        w.flush()
        if (w.checkError()) return false
        if (sendOnly) return true
        // Status line + headers; capture Session / Transport / Content-Length.
        val statusLine = r.readLine() ?: return false
        val code = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: -1
        var contentLength = 0
        while (true) {
            val line = r.readLine() ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val name = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                when (name) {
                    "session" -> sessionId = value.split(";")[0].trim()
                    "transport" -> {
                        val m = Regex("server_port=(\\d+)-(\\d+)").find(value)
                        if (m != null) serverRtpPort = m.groupValues[1].toInt()
                    }
                    "content-length" -> contentLength = value.toIntOrNull() ?: 0
                }
            }
        }
        if (contentLength > 0) {
            val sink = CharArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val n = r.read(sink, readTotal, contentLength - readTotal)
                if (n < 0) break
                readTotal += n
            }
        }
        if (code != expectStatus) {
            Log.i(TAG, "$method -> $statusLine (expected $expectStatus)")
            return false
        }
        return true
    }

    private companion object {
        const val TAG = "CastPanelRTSP"
        const val DSCP_CS5_VIDEO = 40
        const val DSCP_CS6_AUDIO = 48
    }
}
