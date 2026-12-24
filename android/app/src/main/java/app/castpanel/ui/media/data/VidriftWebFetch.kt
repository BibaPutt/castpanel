package app.castpanel.ui.media.data

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Asks the VidRift embed host for a title's player servers (Orion, Titan,
 * Atlas, Lyra, Vela, BigBang…) from inside a real WebView.
 *
 * The host's bot gate answers 502/403 to non-browser clients (OkHttp, urllib)
 * on its api paths no matter the headers; the WebView's Chromium network stack
 * passes it the same way the site's own player does. The WebView loads a plain
 * text page on the embed host (no player script, nothing plays) and then runs
 * same-origin `fetch('/api/source/...')` for each provider.
 */
object VidriftWebFetch {

    /** Same-origin page on the embed host without any player script. */
    private const val CONTEXT_URL = "https://embed.vidrift.net/robots.txt"

    /** Public (not private): WebView only exposes @JavascriptInterface methods of public classes. */
    class Bridge {
        val done = CompletableDeferred<String>()

        @JavascriptInterface
        fun onResults(json: String?) {
            done.complete(json.orEmpty())
        }
    }

    /**
     * Returns provider key → streams. Failed providers are simply absent.
     * Runs entirely off the Pi: it only talks to the embed host from the phone.
     */
    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    suspend fun fetch(
        ctx: Context,
        sourcePath: String,
        token: String,
        parent: String,
        providers: List<String>,
    ): Map<String, List<BackgroundSources.VidriftStream>> {
        if (providers.isEmpty() || token.isBlank()) return emptyMap()
        val raw = withContext(Dispatchers.Main) {
            var wv: WebView? = null
            try {
                val web = WebView(ctx)
                wv = web
                web.settings.javaScriptEnabled = true
                web.settings.domStorageEnabled = true
                // Same UA cleanup as the main WatchWave WebView: look like mobile Chrome.
                web.settings.userAgentString = web.settings.userAgentString
                    .replace("; wv)", ")").replace(" Version/4.0", "")
                val bridge = Bridge()
                web.addJavascriptInterface(bridge, "CPProbe")
                val loaded = CompletableDeferred<Boolean>()
                web.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (!loaded.isCompleted) loaded.complete(true)
                    }
                }
                web.loadUrl(CONTEXT_URL)
                val ok = withTimeoutOrNull(12_000) { loaded.await() } == true
                if (!ok) {
                    ""
                } else {
                    val arr = JSONArray()
                    providers.forEach { arr.put(it) }
                    web.evaluateJavascript(buildScript(sourcePath, token, parent, arr.toString()), null)
                    withTimeoutOrNull(20_000) { bridge.done.await() }.orEmpty()
                }
            } catch (e: Exception) {
                ""
            } finally {
                runCatching { wv?.destroy() }
            }
        }
        return parseResults(raw, providers)
    }

    /** JS that fetches every provider's `/api/source` reply and hands back a JSON array of body texts. */
    fun buildScript(sourcePath: String, token: String, parent: String, providersJson: String): String {
        val base = JSONObject.quote("/api/source/" + sourcePath)
        val tok = JSONObject.quote(token)
        val par = JSONObject.quote(parent)
        return "(function(){try{" +
            "var P=$providersJson;" +
            "var base=$base,tok=$tok,par=$par;" +
            "function report(t){try{CPProbe.onResults(t);}catch(e){}}" +
            "function ask(p){try{return fetch(base+'?token='+encodeURIComponent(tok)+'&provider='+encodeURIComponent(p)+" +
            "'&parent='+encodeURIComponent(par)+'&nofallback=1',{credentials:'include'})" +
            ".then(function(r){return r.text().then(function(t){return (r.ok?'OK:':'HTTP'+r.status+':')+t;});}," +
            "function(e){return 'FETCHERR:'+e;})" +
            ".catch(function(e){return 'FETCHERR:'+e;});}catch(e){return Promise.resolve('ASKERR:'+e);}}" +
            "Promise.all(P.map(ask)).then(function(a){report(JSON.stringify(a));}," +
            "function(e){report('ERRALL:'+e);});" +
            "}catch(e){try{CPProbe.onResults('ERR:'+e);}catch(e2){}}})();"
    }

    /** Turns the JSON array of provider reply bodies (same order as [providers]) into provider → streams. */
    fun parseResults(raw: String, providers: List<String>): Map<String, List<BackgroundSources.VidriftStream>> {
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, List<BackgroundSources.VidriftStream>>()
        for (i in providers.indices) {
            val text = if (i < arr.length() && !arr.isNull(i)) arr.optString(i) else ""
            // Entries are "OK:<body>" for 2xx, "HTTP<code>:<body>" / "FETCHERR:…" otherwise.
            if (!text.startsWith("OK:")) continue
            val streams = BackgroundSources.parseVidriftSource(text.substring(3))
            if (streams.isNotEmpty()) out[providers[i]] = streams
        }
        return out
    }
}
