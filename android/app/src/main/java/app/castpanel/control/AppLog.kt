package app.castpanel.control

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-memory ring buffer backing GET /logs (WH016 B1). Only lines explicitly
 * fed here appear (cast lifecycle, API events, errors) — never logcat, and
 * never request headers. As a second line of defence, 64-char hex tokens
 * and pairing codes are redacted before storage.
 */
internal object AppLog {

    private const val CAPACITY = 500
    private val buffer = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val hex64 = Regex("[0-9a-fA-F]{64}")
    private val code6 = Regex("\"code\"\\s*:\\s*\"\\d{6}\"")

    @Synchronized
    fun log(line: String) {
        val redacted = code6.replace(hex64.replace(line, "[redacted]"), "\"code\":\"[redacted]\"")
        val stamped = "${fmt.format(Date())} $redacted"
        buffer.addLast(stamped)
        while (buffer.size > CAPACITY) buffer.removeFirst()
    }

    @Synchronized
    fun tail(n: Int): List<String> {
        val count = n.coerceIn(0, CAPACITY)
        return buffer.toList().takeLast(count)
    }
}
