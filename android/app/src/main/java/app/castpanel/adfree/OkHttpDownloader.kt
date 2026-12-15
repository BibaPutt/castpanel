package app.castpanel.adfree

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.util.concurrent.TimeUnit

/**
 * Bridges NewPipeExtractor's [Downloader] SPI onto OkHttp (the app already
 * ships OkHttp for the control client). Adapted from the NewPipe app's
 * OkHttpDownloader sample; NewPipeExtractor is GPL-3.0, see
 * castpanel/third_party/NOTICE.md.
 */
class OkHttpDownloader : Downloader() {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    override fun execute(request: Request): Response {
        val headers: Map<String, List<String>> = request.headers() ?: emptyMap()
        val builder = okhttp3.Request.Builder().url(request.url())
        headers.forEach { (name, values) ->
            values.forEach { value -> builder.addHeader(name, value) }
        }
        val method = request.httpMethod().uppercase()
        if (method == "GET" || method == "HEAD") {
            builder.method(method, null)
        } else {
            val data = request.dataToSend() ?: ByteArray(0)
            val contentType = headers["Content-Type"]?.firstOrNull()?.toMediaTypeOrNull()
            builder.method(method, data.toRequestBody(contentType))
        }
        client.newCall(builder.build()).execute().use { resp ->
            val body = resp.body?.string() ?: ""
            val headerMap = mutableMapOf<String, List<String>>()
            resp.headers.forEach { (name, value) ->
                headerMap.merge(name, listOf(value)) { old, new -> old + new }
            }
            return Response(
                resp.code,
                resp.message,
                headerMap,
                body,
                resp.request.url.toString(),
            )
        }
    }
}
