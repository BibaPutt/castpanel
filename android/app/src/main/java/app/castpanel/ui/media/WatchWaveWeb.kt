@file:Suppress("SetJavaScriptEnabled")

package app.castpanel.ui.media

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.castpanel.ui.CastPanelState
import app.castpanel.ui.LinkUiState
import app.castpanel.ui.media.data.MediaRepository
import app.castpanel.ui.media.data.StreamRipSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener

/** The live WatchWave site — the same page the official WatchWave app loads. */
const val WATCHWAVE_HOME = "https://watchwave.pro/"

private const val MAX_DETECTED = 30
private const val PAGE_BG = 0xFF141414.toInt()

// ------------------------------------------------------------ pure helpers

/** One media URL seen in the WebView's network traffic or in a `<video>` tag. */
data class DetectedStream(
    val url: String,
    /** "HLS", "DASH", "MP4", "MKV", "WebM" */
    val kind: String,
    val referer: String = "",
    val origin: String = "",
    /** "network" (sniffed request) or "video" (read from a `<video>` element). */
    val via: String = "network",
)

/** Title identity parsed from a watchwave.pro `/title/{movie|tv}/{tmdbId}` URL. */
data class WatchWaveTitle(
    val type: String,
    val id: String,
    val season: Int = 1,
    val episode: Int = 1,
) {
    val isTv: Boolean get() = type == "tv"
    val key: String get() = "$type:$id"
}

/** Playable kind for a media URL, or null when it is not a file/manifest URL. */
fun classifyMediaUrl(url: String): String? {
    val u = url.trim()
    if (u.length < 10 || !(u.startsWith("http://") || u.startsWith("https://"))) return null
    val path = u.substringBefore('?').substringBefore('#').lowercase()
    val ext = path.substringAfterLast('/').substringAfterLast('.', "")
    return when (ext) {
        "m3u8" -> "HLS"
        "mpd" -> "DASH"
        "mp4", "m4v" -> "MP4"
        "mkv" -> "MKV"
        "webm" -> "WebM"
        else -> if (path.endsWith(".m3u8")) "HLS" else null
    }
}

/** Host part of a URL ("https://a.b/c?d" → "a.b"). */
fun hostOf(url: String): String =
    url.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore(':').lowercase()

/** Origin of a URL ("https://a.b:8443/x" → "https://a.b:8443"), or "" for non-http. */
fun originOf(url: String): String {
    val scheme = url.substringBefore("://", "").lowercase()
    if (scheme != "http" && scheme != "https") return ""
    val rest = url.substringAfter("://")
    val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
    return "$scheme://$authority"
}

/** `/title/{movie|tv}/{id}` on watchwave.pro, with optional `?season=&episode=` for TV. */
fun parseWatchWaveTitle(url: String): WatchWaveTitle? {
    val host = hostOf(url)
    if (host != "watchwave.pro" && !host.endsWith(".watchwave.pro")) return null
    val path = url.substringAfter("://", "").substringAfter('/', "").substringBefore('?').substringBefore('#')
    val segs = path.split('/').filter { it.isNotEmpty() }
    if (segs.size < 3 || segs[0].lowercase() != "title") return null
    val type = segs[1].lowercase()
    if (type != "movie" && type != "tv") return null
    val id = segs[2]
    if (id.isEmpty() || !id.all { it.isDigit() }) return null
    val query = url.substringAfter('?', "").substringBefore('#')
    val params = HashMap<String, String>()
    for (part in query.split('&')) {
        val i = part.indexOf('=')
        if (i > 0) params[part.substring(0, i).lowercase()] = part.substring(i + 1)
    }
    val season = params["season"]?.toIntOrNull()?.takeIf { it > 0 } ?: 1
    val episode = params["episode"]?.toIntOrNull()?.takeIf { it > 0 } ?: 1
    return WatchWaveTitle(type, id, season, episode)
}

/** True for watchwave.pro and its subdomains: those stay inside the WebView. */
private fun isWatchWaveHost(host: String): Boolean {
    val h = host.lowercase()
    return h == "watchwave.pro" || h.endsWith(".watchwave.pro")
}

// --------------------------------------------------------------- JS snippets

/**
 * Safe back handling inside the site: close an open dialog / search / menu
 * first; returns `true` when the page consumed the back press.
 */
private const val BACK_JS =
    "(function(){" +
        "var e=new CustomEvent('watchwave:android-back',{cancelable:true});" +
        "if(!window.dispatchEvent(e))return true;" +
        "var dialogs=Array.from(document.querySelectorAll('[role=\"dialog\"][aria-modal=\"true\"]')).filter(function(d){return d.getClientRects().length>0;});" +
        "if(dialogs.length){var d=dialogs[dialogs.length-1];" +
        "var a=document.activeElement;var t=a&&d.contains(a)?a:d;" +
        "var k=new KeyboardEvent('keydown',{key:'Escape',bubbles:true,cancelable:true});t.dispatchEvent(k);" +
        "if(!k.defaultPrevented){var c=d.querySelector('button[aria-label*=\"Close\" i],button[aria-label*=\"Cancel\" i],a[aria-label*=\"Close\" i],a[aria-label*=\"Cancel\" i]');if(c)c.click();}" +
        "return true;}" +
        "var closeSearch=document.querySelector('button[aria-label=\"Close search\"]');" +
        "if(closeSearch&&closeSearch.getClientRects().length){closeSearch.click();return true;}" +
        "var expanded=Array.from(document.querySelectorAll('[aria-expanded=\"true\"]'));" +
        "for(var i=expanded.length-1;i>=0;i--){if(expanded[i].getClientRects().length){expanded[i].click();return true;}}" +
        "return false;})()"

/** Collects media URLs from the main frame's `<video>` tags + the page title as JSON. */
private const val DETECT_JS =
    "(function(){try{" +
        "var out=[];" +
        "document.querySelectorAll('video').forEach(function(v){var s=v.currentSrc||v.src||'';if(s&&s.indexOf('blob:')!==0)out.push({u:s,h:'video'});});" +
        "document.querySelectorAll('video source').forEach(function(v){var s=v.src||'';if(s&&s.indexOf('blob:')!==0)out.push({u:s,h:'video'});});" +
        "return JSON.stringify({u:location.href,t:document.title,v:out});" +
        "}catch(e){return JSON.stringify({u:'',t:'',v:[]});}})()"

/** Pauses + mutes whatever the main frame itself is playing (used before casting). */
private const val PAUSE_MEDIA_JS =
    "(function(){try{" +
        "document.querySelectorAll('video,audio').forEach(function(v){try{v.pause();v.muted=true;}catch(e){}});" +
        "}catch(e){}})()"

/** Installed once per page load: reports media play/pause + fullscreen to the `Android` bridge. */
private const val HOOKS_JS =
    "(function(){" +
        "if(window.__cpWatchWaveHooks)return;window.__cpWatchWaveHooks=true;" +
        "var sync=function(e){try{var x=e&&e.target;if(x&&(x.tagName==='VIDEO'||x.tagName==='AUDIO'))Android.setMediaState(!x.paused&&!x.ended,x.tagName==='VIDEO');}catch(err){}};" +
        "document.addEventListener('play',sync,true);" +
        "document.addEventListener('pause',sync,true);" +
        "document.addEventListener('ended',sync,true);" +
        "document.addEventListener('webkitfullscreenchange',function(){if(document.webkitFullscreenElement)Android.enterFullscreen();},true);" +
        "window.addEventListener('pagehide',function(){Android.exitFullscreen();});" +
        "})();"

// ------------------------------------------------------------------ sniffer

/** Thread-safe, de-duplicated list of media URLs seen while browsing. */
private class MediaSniffer(private val onNew: (DetectedStream) -> Unit) {
    private val lock = Any()
    private val seen = LinkedHashMap<String, DetectedStream>()

    fun clear() = synchronized(lock) { seen.clear() }

    fun offer(item: DetectedStream): Boolean {
        val added = synchronized(lock) {
            if (item.url.isBlank() || seen.size >= MAX_DETECTED || seen.containsKey(item.url)) false
            else {
                seen[item.url] = item
                true
            }
        }
        if (added) onNew(item)
        return added
    }
}

/** WebView `shouldInterceptRequest` runs on an IO thread: inspect a request there. */
private fun sniffRequest(req: WebResourceRequest): DetectedStream? {
    val url = req.url?.toString() ?: return null
    if (!req.method.isNullOrEmpty() && !req.method.equals("GET", ignoreCase = true)) return null
    val kind = classifyMediaUrl(url) ?: return null
    val headers = req.requestHeaders.orEmpty()
    fun h(name: String): String = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()
    val referer = h("Referer")
    val origin = h("Origin").ifBlank { originOf(referer) }
    return DetectedStream(url = url, kind = kind, referer = referer, origin = origin, via = "network")
}

// -------------------------------------------------------------------- screen

/**
 * Movies & TV = the real WatchWave site in a WebView (same page the official
 * WatchWave app loads), plus a floating Cast button that lets the current
 * video play on this phone (ExoPlayer) or on the TV (Pi link lane).
 */
@Composable
fun WatchWaveBrowser(
    state: CastPanelState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val handler = remember { Handler(Looper.getMainLooper()) }
    val repo = remember { MediaRepository(ctx.applicationContext, scope) }
    DisposableEffect(repo) {
        repo.start()
        onDispose { repo.shutdown() }
    }

    var pageUrl by remember { mutableStateOf(WATCHWAVE_HOME) }
    var pageTitle by remember { mutableStateOf("WatchWave") }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf(false) }
    var fullscreenView by remember { mutableStateOf<View?>(null) }
    var sheetOpen by remember { mutableStateOf(false) }
    var titleRef by remember { mutableStateOf<WatchWaveTitle?>(null) }
    var detected by remember { mutableStateOf(listOf<DetectedStream>()) }
    var ripLoading by remember { mutableStateOf(false) }
    var rip by remember { mutableStateOf<StreamRipSource.Resolution?>(null) }
    var ripKey by remember { mutableStateOf("") }
    var ripTick by remember { mutableStateOf(0) }
    var playback by remember { mutableStateOf<PlayRequest?>(null) }
    var requestSeq by remember { mutableStateOf(0L) }
    // The stream last handed to the TV. Kept after the remote is closed so the
    // TV session's controls can be re-opened without restarting the stream.
    var tvRequest by remember { mutableStateOf<PlayRequest?>(null) }
    val linkState by state.linkState.collectAsState()
    val watchStatus by state.watchStatus.collectAsState()
    val tvOn = tvRequest != null &&
        (linkState is LinkUiState.Playing || linkState is LinkUiState.WaitingPiAck)

    val fullscreenCb = remember { arrayOfNulls<WebChromeClient.CustomViewCallback>(1) }

    val sniffer = remember {
        MediaSniffer { item ->
            handler.post {
                if (detected.none { it.url == item.url } && detected.size < MAX_DETECTED) {
                    detected = detected + item
                }
            }
        }
    }

    val webView = remember {
        WebView(ctx).apply {
            setBackgroundColor(PAGE_BG)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            // The site's own wrapper strips the WebView markers from the UA so
            // embedded players / logins treat it like a mobile Chrome browser.
            settings.userAgentString = settings.userAgentString.replace("; wv)", ")").replace(" Version/4.0", "")
            addJavascriptInterface(
                PageBridge { handler.post { fullscreenCb[0]?.onCustomViewHidden() } },
                "Android",
            )
            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (fullscreenView != null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    fullscreenView = view
                    fullscreenCb[0] = callback
                }

                override fun onHideCustomView() {
                    fullscreenView = null
                    fullscreenCb[0]?.onCustomViewHidden()
                    fullscreenCb[0] = null
                }

                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (newProgress >= 100) loading = false
                }

                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    if (message != null && message.trim().matches(Regex("(?i)script error\\.?"))) {
                        result?.cancel()
                        return true
                    }
                    return super.onJsAlert(view, url, message, result)
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    return routeUrl(view, uri, ctx)
                }

                @Deprecated("Deprecated in Java")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    val uri = Uri.parse(url) ?: return false
                    return routeUrl(view, uri, ctx)
                }

                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    if (request != null) {
                        // Sniff media URLs in the background; never block the request.
                        runCatching { sniffRequest(request)?.let { sniffer.offer(it) } }
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    if (request?.isForMainFrame == true) {
                        loadError = true
                        loading = false
                    }
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    loadError = false
                    loading = true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    loading = false
                    view?.evaluateJavascript(HOOKS_JS, null)
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    if (!url.isNullOrBlank()) pageUrl = url
                }
            }
        }
    }

    DisposableEffect(webView) {
        webView.loadUrl(WATCHWAVE_HOME)
        onDispose {
            runCatching { webView.stopLoading() }
            runCatching { webView.removeJavascriptInterface("Android") }
            runCatching { webView.loadUrl("about:blank") }
            runCatching { webView.destroy() }
        }
    }

    /** Pull `<video>` URLs + the page title out of the main frame. */
    fun refreshFromPage() {
        webView.evaluateJavascript(DETECT_JS) { raw ->
            val json = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull() ?: return@evaluateJavascript
            val obj = runCatching { JSONObject(json) }.getOrNull() ?: return@evaluateJavascript
            val docTitle = obj.optString("t").substringBefore(" — ").trim()
            if (docTitle.isNotEmpty()) pageTitle = docTitle
            // SPA routes (history.pushState) don't fire doUpdateVisitedHistory,
            // so take the live URL from JS — that's what tells us the open title.
            val here = obj.optString("u")
            if (here.isNotBlank() && isWatchWaveHost(hostOf(here)) && here != pageUrl) pageUrl = here
            val referer = here.ifBlank { pageUrl }
            val arr = obj.optJSONArray("v") ?: return@evaluateJavascript
            for (i in 0 until arr.length()) {
                val u = arr.optJSONObject(i)?.optString("u").orEmpty()
                val kind = classifyMediaUrl(u) ?: continue
                sniffer.offer(DetectedStream(u, kind, referer, originOf(referer), "video"))
            }
        }
    }

    // A different title (SPA navigation) starts with a clean detected list.
    var lastTitleKey by remember { mutableStateOf("") }
    LaunchedEffect(pageUrl) {
        val ref = parseWatchWaveTitle(pageUrl)
        val keyNow = ref?.key ?: ""
        if (keyNow != lastTitleKey) {
            lastTitleKey = keyNow
            sniffer.clear()
            detected = emptyList()
            rip = null
            ripKey = ""
            ripTick = 0
        }
        titleRef = ref
    }

    // Opening the sheet: rescan the page; on a title page fetch StreamRip files.
    // Keyed on the title key too: the URL arrives a moment later from refreshFromPage().
    LaunchedEffect(sheetOpen, ripTick, titleRef?.key) {
        if (!sheetOpen) return@LaunchedEffect
        refreshFromPage()
        val ref = titleRef ?: return@LaunchedEffect
        val want = "${ref.key}#$ripTick"
        if (ripKey == want && rip != null) return@LaunchedEffect
        ripLoading = true
        val res = withContext(Dispatchers.IO) {
            StreamRipSource.resolve(ref.type, ref.id, ref.season, ref.episode)
        }
        rip = res
        ripKey = want
        ripLoading = false
    }

    /** Stop whatever the site's own player is doing on the phone before casting. */
    fun pausePageMedia() {
        runCatching { webView.evaluateJavascript(PAUSE_MEDIA_JS, null) }
    }

    fun playSource(source: StreamSource, displayTitle: String, mode: PlayMode, season: Int?, episode: Int?) {
        val ref = titleRef
        val kind = if (season != null) MediaKind.Series else MediaKind.Movie
        val key = ref?.key ?: "watchwave:${displayTitle.lowercase().replace(' ', '-')}"
        pausePageMedia()
        if (mode == PlayMode.Phone && tvOn) {
            // Phone takes over: stop the TV so both never play at once.
            state.stopLink()
            tvRequest = null
        }
        requestSeq += 1
        val request = PlayRequest(
            title = MediaTitle(key = key, kind = kind, title = displayTitle.ifBlank { "WatchWave" }),
            source = source,
            season = season,
            episode = episode,
            mode = mode,
            requestId = requestSeq,
        )
        playback = request
        if (mode == PlayMode.Tv) tvRequest = request
        sheetOpen = false
    }

    fun playNextEpisode(next: PlayEpisode) {
        val cur = playback ?: return
        val ref = titleRef ?: return
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                StreamRipSource.resolve(ref.type, ref.id, next.season, next.episode)
            }
            val file = res.files.firstOrNull() ?: return@launch
            requestSeq += 1
            val request = cur.copy(
                source = fileToSource(file),
                season = next.season,
                episode = next.episode,
                episodeTitle = next.name,
                requestId = requestSeq,
                reattach = false,
            )
            playback = request
            if (request.mode == PlayMode.Tv) tvRequest = request
        }
    }

    // While a native player or the TV remote covers the page — or while the TV
    // is still playing from here — pause the WebView itself. The site plays in
    // a cross-origin embed iframe, so pausing it is the only way to keep the
    // phone silent behind TV playback.
    LaunchedEffect(playback != null, tvOn) {
        if (playback != null || tvOn) {
            pausePageMedia()
            runCatching { webView.onPause() }
        } else {
            runCatching { webView.onResume() }
        }
    }

    BackHandler(enabled = playback == null && fullscreenView == null) {
        if (sheetOpen) {
            sheetOpen = false
        } else {
            webView.evaluateJavascript(BACK_JS) { handled ->
                if (handled == "true") return@evaluateJavascript
                if (webView.canGoBack()) webView.goBack() else onBack()
            }
        }
    }

    Box(modifier = modifier.fillMaxSize().background(WwBg)) {
        AndroidView(
            factory = { webView },
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        )

        if (loading && !loadError) {
            CircularProgressIndicator(
                color = WwText,
                strokeWidth = 3.dp,
                modifier = Modifier.align(Alignment.Center).size(36.dp),
            )
        }

        if (loadError) {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "Couldn't load WatchWave",
                    color = WwText,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Check your internet connection and try again.",
                    color = WwMuted,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WwButton(
                        text = "Retry",
                        icon = Icons.Filled.Refresh,
                        filled = true,
                        onClick = {
                            loadError = false
                            loading = true
                            webView.loadUrl(WATCHWAVE_HOME)
                        },
                    )
                    WwButton(text = "Back", filled = false, onClick = onBack)
                }
            }
        }

        // TV still playing from here while its remote is closed: a compact bar
        // that re-opens the TV controls (tap) or stops the TV.
        if (tvOn && playback == null && fullscreenView == null && !sheetOpen) {
            val tv = tvRequest
            val tvPaused = watchStatus?.paused ?: true
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .navigationBarsPadding()
                    .padding(start = 14.dp, end = 82.dp, bottom = 104.dp)
                    .height(54.dp)
                    .clip(RoundedCornerShape(27.dp))
                    .background(WwCard)
                    .border(1.dp, WwBorder, RoundedCornerShape(27.dp))
                    .clickable { playback = tv?.copy(reattach = true) }
                    .padding(start = 14.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Filled.Tv,
                    contentDescription = null,
                    tint = WwAccent,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "On TV now · tap for controls",
                        color = WwMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.3.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = tv?.title?.title.orEmpty(),
                        color = WwText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(6.dp))
                WwIconButton(
                    icon = if (!tvPaused) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (!tvPaused) "Pause on TV" else "Play on TV",
                    size = 38.dp,
                    background = WwChipBg,
                    enabled = watchStatus != null,
                    onClick = { state.watchTogglePlay() },
                )
                Spacer(Modifier.width(4.dp))
                WwIconButton(
                    icon = Icons.Filled.Stop,
                    contentDescription = "Stop on TV",
                    size = 38.dp,
                    background = WwChipBg,
                    onClick = {
                        tvRequest = null
                        state.stopLink()
                    },
                )
            }
        }

        // Floating cast button (hidden while a native player or video fullscreen covers the page).
        if (playback == null && fullscreenView == null && !sheetOpen) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 14.dp, bottom = 104.dp)
                    .size(54.dp)
                    .clip(CircleShape)
                    .background(WwAccent)
                    .clickable { sheetOpen = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Cast,
                    contentDescription = "Play on phone or TV",
                    tint = WwText,
                    modifier = Modifier.size(26.dp),
                )
            }
        }

        val ref = titleRef
        if (sheetOpen && playback == null) {
            CastSheet(
                detected = detected,
                titleRef = ref,
                pageTitle = pageTitle,
                rip = rip,
                ripLoading = ripLoading,
                onRescan = {
                    refreshFromPage()
                    if (ref != null) ripTick += 1
                },
                onPlayDetected = { d, mode ->
                    playSource(detectedToSource(d), pageTitle, mode, null, null)
                },
                onPlayFile = { f, mode ->
                    playSource(
                        fileToSource(f),
                        pageTitle,
                        mode,
                        if (ref?.isTv == true) ref.season else null,
                        if (ref?.isTv == true) ref.episode else null,
                    )
                },
                onDismiss = { sheetOpen = false },
            )
        }

        // Native player / TV remote on top of the site.
        playback?.let { req ->
            key(req.requestId) {
                PlaybackHost(
                    request = req,
                    repo = repo,
                    state = state,
                    onClose = { playback = null },
                    onPlayNext = { next -> playNextEpisode(next) },
                    onSendToTv = { playback = req.copy(mode = PlayMode.Tv, requestId = ++requestSeq) },
                )
            }
        }

        // HTML5 video fullscreen view handed over by WebChromeClient.
        val fs = fullscreenView
        if (fs != null) {
            AndroidView(
                factory = { fs },
                modifier = Modifier.fillMaxSize().background(Color.Black),
            )
        }
    }

}

/**
 * Exposed to page JS as `Android`; keeps the site's own hooks from throwing.
 * (Fullscreen itself is handled natively by WebChromeClient.onShowCustomView.)
 */
private class PageBridge(private val onExitFullscreen: () -> Unit) {
    @JavascriptInterface
    fun enterFullscreen() = Unit

    @JavascriptInterface
    fun exitFullscreen() = onExitFullscreen()

    @JavascriptInterface
    fun setMediaPlaying(playing: Boolean) = Unit

    @JavascriptInterface
    fun setMediaState(playing: Boolean, video: Boolean) = Unit

    @JavascriptInterface
    fun setAutoLandscapeEnabled(enabled: Boolean) = Unit
}

/** watchwave.pro links stay in the WebView; anything else opens in the browser. */
private fun routeUrl(view: WebView?, uri: Uri, ctx: Context): Boolean {
    val scheme = uri.scheme
    if (scheme == null) return true
    if (scheme.equals("http", true) || scheme.equals("https", true)) {
        val host = uri.host
        if (host != null && isWatchWaveHost(host)) {
            view?.loadUrl(uri.toString())
            return true
        }
    }
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
        .onFailure { Toast.makeText(ctx, "No app can open this link", Toast.LENGTH_SHORT).show() }
    return true
}

// -------------------------------------------------------------------- sheet

@Composable
private fun CastSheet(
    detected: List<DetectedStream>,
    titleRef: WatchWaveTitle?,
    pageTitle: String,
    rip: StreamRipSource.Resolution?,
    ripLoading: Boolean,
    onRescan: () -> Unit,
    onPlayDetected: (DetectedStream, PlayMode) -> Unit,
    onPlayFile: (StreamRipSource.File, PlayMode) -> Unit,
    onDismiss: () -> Unit,
) {
    val scrimInteraction = remember { MutableInteractionSource() }
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xB3000000))
                .clickable(interactionSource = scrimInteraction, indication = null) { onDismiss() },
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .heightIn(max = 560.dp)
                .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                .background(WwCard)
                .border(1.dp, WwBorder, RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp, top = 12.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Play on phone or TV",
                        color = WwText,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    val sub = when {
                        titleRef == null -> "Open a movie or show page on WatchWave to see direct files."
                        titleRef.isTv -> "$pageTitle · Season ${titleRef.season} · Episode ${titleRef.episode}"
                        else -> "$pageTitle · Movie"
                    }
                    Text(
                        text = sub,
                        color = WwMuted,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                WwIconButton(
                    icon = Icons.Filled.Close,
                    contentDescription = "Close",
                    background = WwChipBg,
                    onClick = onDismiss,
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, bottom = 18.dp),
            ) {
                // ---- Streams detected in the site's player
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "STREAMS DETECTED IN PLAYER",
                        color = WwMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.6.sp,
                        modifier = Modifier.weight(1f),
                    )
                    WwChip(text = "Rescan", selected = false, onClick = onRescan)
                }
                if (detected.isEmpty()) {
                    Text(
                        text = "Nothing yet. Tap Play in the page above, wait for the video to start, then tap Rescan.",
                        color = WwMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        modifier = Modifier.padding(vertical = 6.dp),
                    )
                } else {
                    detected.forEach { d ->
                        CastRow(
                            name = "${hostOf(d.url)} · ${d.kind}",
                            subtitle = buildString {
                                append(if (d.via == "video") "From video tag" else "From network")
                                val r = hostOf(d.referer)
                                if (r.isNotBlank() && r != hostOf(d.url)) append(" · referer $r")
                            },
                            onPhone = { onPlayDetected(d, PlayMode.Phone) },
                            onTv = { onPlayDetected(d, PlayMode.Tv) },
                        )
                    }
                }

                // ---- StreamRip direct files for the open title
                if (titleRef != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "DIRECT FILES · STREAMRIP",
                            color = WwMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.6.sp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    val r = rip
                    when {
                        ripLoading -> Row(
                            modifier = Modifier.padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(color = WwAccent, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text("Checking StreamRip mirrors…", color = WwMuted, fontSize = 12.sp)
                        }

                        r == null -> Text(
                            text = "No StreamRip result yet — tap Rescan.",
                            color = WwMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(vertical = 6.dp),
                        )

                        r.files.isEmpty() -> Text(
                            text = r.error ?: "StreamRip has no working files for this title right now.",
                            color = WwMuted,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            modifier = Modifier.padding(vertical = 6.dp),
                        )

                        else -> r.files.forEach { f ->
                            CastRow(
                                name = f.label.ifBlank { f.quality },
                                subtitle = "StreamRip · ${f.kind.uppercase()} file",
                                onPhone = { onPlayFile(f, PlayMode.Phone) },
                                onTv = { onPlayFile(f, PlayMode.Tv) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CastRow(
    name: String,
    subtitle: String,
    onPhone: () -> Unit,
    onTv: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(
                text = name,
                color = WwText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                color = WwMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        CastActionChip(icon = Icons.Filled.PlayArrow, label = "Phone", filled = false, onClick = onPhone)
        Spacer(Modifier.width(6.dp))
        CastActionChip(icon = Icons.Filled.Tv, label = "TV", filled = true, onClick = onTv)
    }
}

@Composable
private fun CastActionChip(icon: ImageVector, label: String, filled: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (filled) WwAccent else WwChipBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = WwText, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(4.dp))
        Text(label, color = WwText, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

// ------------------------------------------------- source builders (media)

/** Build a playable [StreamSource] from a sniffed media URL (with its Referer/Origin). */
fun detectedToSource(d: DetectedStream): StreamSource {
    val headers = LinkedHashMap<String, String>()
    if (d.referer.isNotBlank()) headers["Referer"] = d.referer
    if (d.origin.isNotBlank()) headers["Origin"] = d.origin
    return StreamSource(
        id = "detected:${d.url.hashCode()}",
        name = "Player · ${d.kind}",
        subtitle = hostOf(d.url),
        embedUrl = d.url,
        directUrl = d.url,
        headers = headers,
    )
}

/** Build a playable [StreamSource] from a StreamRip file (R2 / pixeldrain need no headers). */
fun fileToSource(f: StreamRipSource.File): StreamSource = StreamSource(
    id = "streamrip:${f.url.hashCode()}",
    name = listOf("StreamRip", f.quality, f.host).filter { it.isNotBlank() }.joinToString(" · "),
    subtitle = listOf(f.language, f.size, f.kind.uppercase()).filter { it.isNotBlank() }.joinToString(" · "),
    embedUrl = f.url,
    directUrl = f.url,
)
