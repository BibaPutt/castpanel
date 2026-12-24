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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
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
import app.castpanel.ui.media.data.BackgroundSources
import app.castpanel.ui.media.data.MediaRepository
import app.castpanel.ui.media.data.StreamRipSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean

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

/**
 * Title identity from the title modal's detail request:
 * `/api/public/tmdb/{movie|tv}/{id}` with `append_to_response` that includes
 * `recommendations`. Hero/card prefetch calls (credits/images only) are ignored.
 */
fun parseDetailApiTitle(url: String): WatchWaveTitle? {
    val host = hostOf(url)
    if (!isWatchWaveHost(host)) return null
    val path = url.substringAfter("://", "").substringAfter('/', "").substringBefore('?').substringBefore('#')
    val segs = path.split('/').filter { it.isNotEmpty() }
    if (segs.size != 5) return null
    if (segs[0].lowercase() != "api" || segs[1].lowercase() != "public" || segs[2].lowercase() != "tmdb") return null
    val type = segs[3].lowercase()
    if (type != "movie" && type != "tv") return null
    val id = segs[4]
    if (id.isEmpty() || !id.all { it.isDigit() }) return null
    val query = url.substringAfter('?', "").substringBefore('#')
    if (!query.contains("append_to_response") || !query.contains("recommendations")) return null
    val params = HashMap<String, String>()
    for (part in query.split('&')) {
        val i = part.indexOf('=')
        if (i > 0) params[part.substring(0, i).lowercase()] = part.substring(i + 1)
    }
    val season = params["season"]?.toIntOrNull()?.takeIf { it > 0 } ?: 1
    val episode = params["episode"]?.toIntOrNull()?.takeIf { it > 0 } ?: 1
    return WatchWaveTitle(type, id, season, episode)
}

/** True for the VidRift embed hosts that WatchWave's players load in an iframe. */
fun isVidriftHost(host: String): Boolean {
    val h = host.lowercase()
    return h == "embed.vidrift.net" || h == "embed.vidrift.in" ||
        h.endsWith(".vidrift.net") || h.endsWith(".vidrift.in")
}

/** `/embed/{movie|tv}/{id}[/{season}/{episode}]` on a VidRift embed host. */
fun parseEmbedTitle(url: String): WatchWaveTitle? {
    val host = hostOf(url)
    if (!isVidriftHost(host)) return null
    val path = url.substringAfter("://", "").substringAfter('/', "").substringBefore('?').substringBefore('#')
    val segs = path.split('/').filter { it.isNotEmpty() }
    if (segs.size < 3 || segs[0].lowercase() != "embed") return null
    val type = segs[1].lowercase()
    if (type != "movie" && type != "tv") return null
    val id = segs[2]
    if (id.isEmpty() || !id.all { it.isDigit() }) return null
    val season = segs.getOrNull(3)?.toIntOrNull()?.takeIf { it > 0 } ?: 1
    val episode = segs.getOrNull(4)?.toIntOrNull()?.takeIf { it > 0 } ?: 1
    return WatchWaveTitle(type, id, season, episode)
}

/**
 * Which title the cast sheet should treat as open: the most recent signal wins
 * (a `/title/` page URL, the title dialog's card/detail call, or its VidRift
 * embed iframe). When two signals describe the same title the embed wins
 * because it carries the season/episode actually playing.
 */
fun pickTitleRef(
    urlRef: WatchWaveTitle?,
    urlAt: Long,
    embedRef: WatchWaveTitle?,
    embedAt: Long,
    detailRef: WatchWaveTitle?,
    detailAt: Long,
): WatchWaveTitle? {
    if (embedRef != null && detailRef != null && embedRef.key == detailRef.key) return embedRef
    var best: WatchWaveTitle? = null
    var bestAt = Long.MIN_VALUE
    for ((ref, at) in listOf(urlRef to urlAt, detailRef to detailAt, embedRef to embedAt)) {
        if (ref != null && at > bestAt) {
            best = ref
            bestAt = at
        }
    }
    return best
}

/** While the TV plays: block VidRift embed iframes and any media file/manifest load. */
fun shouldBlockWhileTvOn(url: String): Boolean =
    hostOf(url).contains("vidrift") || classifyMediaUrl(url) != null

// --------------------------------------------------------------- JS snippets

/**
 * Safe back handling inside the site: close an open dialog / search / menu
 * first; returns `true` when the page consumed the back press.
 */
private const val BACK_JS =
    "(function(){" +
        // Only count elements that are really on screen: hidden dialogs and
        // 0-size buttons still have client rects and used to swallow the tap.
        "function shown(el){if(!el)return false;var r=el.getBoundingClientRect();if(r.width<=0||r.height<=0)return false;var cs=getComputedStyle(el);return cs.visibility!=='hidden'&&cs.display!=='none'&&parseFloat(cs.opacity||'1')>0;}" +
        "var e=new CustomEvent('watchwave:android-back',{cancelable:true});" +
        "if(!window.dispatchEvent(e))return true;" +
        "var dialogs=Array.from(document.querySelectorAll('[role=\"dialog\"][aria-modal=\"true\"]')).filter(shown);" +
        "if(dialogs.length){var d=dialogs[dialogs.length-1];" +
        "var a=document.activeElement;var t=a&&d.contains(a)?a:d;" +
        "var k=new KeyboardEvent('keydown',{key:'Escape',bubbles:true,cancelable:true});t.dispatchEvent(k);" +
        "if(!k.defaultPrevented){var c=d.querySelector('button[aria-label*=\"Close\" i],button[aria-label*=\"Cancel\" i],a[aria-label*=\"Close\" i],a[aria-label*=\"Cancel\" i]');if(c)c.click();}" +
        "return true;}" +
        "var closeSearch=document.querySelector('button[aria-label=\"Close search\"]');" +
        "if(shown(closeSearch)){closeSearch.click();return true;}" +
        "var expanded=Array.from(document.querySelectorAll('[aria-expanded=\"true\"]'));" +
        "for(var i=expanded.length-1;i>=0;i--){if(shown(expanded[i])){expanded[i].click();return true;}}" +
        "return false;})()"

/**
 * Collects media URLs from the main frame's `<video>` tags, the page title and
 * the open title dialog's card identity (`c`, from the card that was tapped).
 */
private const val DETECT_JS =
    "(function(){try{" +
        "var out=[];" +
        "document.querySelectorAll('video').forEach(function(v){var s=v.currentSrc||v.src||'';if(s&&s.indexOf('blob:')!==0)out.push({u:s,h:'video'});});" +
        "document.querySelectorAll('video source').forEach(function(v){var s=v.src||'';if(s&&s.indexOf('blob:')!==0)out.push({u:s,h:'video'});});" +
        // The title dialog is the visible [role=dialog][aria-modal] whose
        // aria-label ends in " details" (the site sets "<name> details" or
        // "Title details"). Only then does the remembered card count; a
        // remembered card is forgotten once no title dialog is on screen.
        "var c=null;var dlg=false;var an='';try{var ds=document.querySelectorAll('[role=\"dialog\"][aria-modal=\"true\"]');" +
        "for(var i=0;i<ds.length;i++){var d=ds[i];var rr=d.getBoundingClientRect();" +
        "if(rr.width<=0||rr.height<=0)continue;var dcs=getComputedStyle(d);" +
        "if(dcs.visibility==='hidden'||dcs.display==='none'||parseFloat(dcs.opacity||'1')<=0)continue;" +
        "var al=d.getAttribute('aria-label')||'';if(al.slice(-8)!==' details')continue;" +
        "dlg=true;an=al.slice(0,-8).trim();if(an==='Title')an='';" +
        "var k=window.__cpCardTitle;if(k&&k.type&&k.id){c={t:k.type,i:String(k.id)};}break;}" +
        "if(!dlg)window.__cpCardTitle=null;}catch(e){}" +
        "return JSON.stringify({u:location.href,t:document.title,v:out,c:c,d:dlg?1:0,a:an});" +
        "}catch(e){return JSON.stringify({u:'',t:'',v:[],c:null,d:0,a:''});}})()"

/** Validates a card identity read from the DOM ("movie"/"tv" + numeric TMDB id). */
fun cardTitleRef(type: String?, id: String?): WatchWaveTitle? {
    val t = type?.trim()?.lowercase().orEmpty()
    if (t != "movie" && t != "tv") return null
    val i = id?.trim().orEmpty()
    if (i.isEmpty() || i.length > 12 || !i.all { it.isDigit() }) return null
    return WatchWaveTitle(t, i)
}

/** Pauses + mutes whatever the main frame itself is playing (used before casting). */
private const val PAUSE_MEDIA_JS =
    "(function(){try{" +
        "document.querySelectorAll('video,audio').forEach(function(v){try{v.pause();v.muted=true;}catch(e){}});" +
        "}catch(e){}})()"

/** Installed once per page load: reports media play/pause + fullscreen to the `Android` bridge. */
private const val HOOKS_JS =
    "(function(){" +
        "if(window.__cpWatchWaveHooks)return;window.__cpWatchWaveHooks=true;" +
        // Every WatchWave card (home, search, listings, recommendations) carries
        // its TMDB identity in data-media-* attributes. Remember the card that
        // was tapped so the title dialog opened by it is known without relying
        // on network calls (the site caches TMDB replies client-side). Search
        // suggestions are plain buttons without ids: report their name/year so
        // the app can look up the TMDB id itself.
        "if(!window.__cpCardHook){window.__cpCardHook=true;" +
        "var probe=function(e){try{" +
        "var t0=e.target;if(!t0||!t0.closest)return;" +
        "var el=t0.closest('[data-media-card][data-media-type][data-media-id]');" +
        "if(el){var t=String(el.getAttribute('data-media-type')||'');var id=String(el.getAttribute('data-media-id')||'');" +
        "if((t==='movie'||t==='tv')&&/^[0-9]+$/.test(id)){window.__cpCardTitle={type:t,id:id};" +
        "if(window.Android&&Android.cardTitle)Android.cardTitle(t,id);}return;}" +
        "var b=t0.closest('button,a');if(!b||b.closest('[role=\"dialog\"]'))return;" +
        "var meta='';var title='';var ns=b.querySelectorAll('*');" +
        "for(var i=0;i<ns.length;i++){var n=ns[i];if(n.children.length)continue;" +
        "var s=(n.textContent||'').replace(/\\s+/g,' ').trim();if(!s)continue;" +
        "if(!meta&&/^(?:(?:19|20)\\d{2}\\s+)?(?:Movie|Series|TV)(?:\\s*[\\u2022\\u00b7]\\s*(?:19|20)\\d{2})?$/.test(s)){meta=s;continue;}" +
        "if(s.length<=140&&s.length>title.length)title=s;}" +
        "if(!meta||!title)return;" +
        "var ty=/Series|TV/.test(meta)?'tv':'movie';var ym=meta.match(/(?:19|20)\\d{2}/);" +
        "var sg=window.__cpSug;if(sg&&sg.type===ty&&sg.title===title&&Date.now()-(sg.at||0)<1500)return;" +
        "window.__cpSug={type:ty,title:title,at:Date.now()};window.__cpCardTitle=null;" +
        "if(window.Android&&Android.suggestionTitle)Android.suggestionTitle(ty,title,ym?ym[0]:'');" +
        "}catch(err){}};" +
        "document.addEventListener('click',probe,true);" +
        "document.addEventListener('mousedown',probe,true);}" +
        "var sync=function(e){try{var x=e&&e.target;if(x&&(x.tagName==='VIDEO'||x.tagName==='AUDIO')){" +
        // While the TV owns playback, any play that still slips through is
        // stopped immediately (covers blob/MSE players the URL block misses).
        "if(window.__cpTvBlocked&&e.type==='play'){try{x.pause();x.muted=true;}catch(err){}}" +
        "Android.setMediaState(!x.paused&&!x.ended,x.tagName==='VIDEO');}}catch(err){}};" +
        "document.addEventListener('play',sync,true);" +
        "document.addEventListener('pause',sync,true);" +
        "document.addEventListener('ended',sync,true);" +
        "document.addEventListener('webkitfullscreenchange',function(){if(document.webkitFullscreenElement)Android.enterFullscreen();},true);" +
        "window.addEventListener('pagehide',function(){Android.exitFullscreen();});" +
        "})();"

/**
 * Injected after every page load: strips the site's Discord / promo clutter
 * (invite popup, "Join our Discord" buttons + links, the community-servers
 * modal, the seasonal snow overlay) without touching the catalog or players.
 * The site's own "don't show the Discord invite again" flag is set too, and a
 * MutationObserver re-applies on the SPA's later renders.
 */
private const val CLEAN_JS =
    "(function(){" +
        "if(window.__cpClean)return;window.__cpClean=true;" +
        "try{localStorage.setItem('pf_discord_hide','1');sessionStorage.setItem('pf_discord_shown','1');}catch(e){}" +
        "var css='[aria-labelledby=\"discord-invite-title\"]{display:none!important}'+" +
        "'button[aria-label=\"Join our Discord\"],a[aria-label=\"Join our Discord\"]{display:none!important}'+" +
        "'a[href*=\"discord.gg\"],a[href*=\"discord.com\"]{display:none!important}'+" +
        "'.christmas-snow-layer{display:none!important}'+" +
        "'[data-cp-hide=\"1\"]{display:none!important}';" +
        "var st=document.getElementById('cp-clean-style');" +
        "if(!st){st=document.createElement('style');st.id='cp-clean-style';st.textContent=css;(document.head||document.documentElement).appendChild(st);}" +
        "var sweep=function(){" +
        "var dialogs=document.querySelectorAll('[role=\"dialog\"]');" +
        "for(var i=0;i<dialogs.length;i++){var d=dialogs[i];if(d.getAttribute('data-cp-hide')==='1')continue;" +
        "var t=d.textContent||'';" +
        "if(t.indexOf('Join our Discord')>=0||t.indexOf('Our community servers')>=0||t.indexOf('Join Discord')>=0){" +
        "var c=d.querySelector('button[aria-label=\"Close\"],button[aria-label*=\"Close\" i]');" +
        "d.setAttribute('data-cp-hide','1');if(c)try{c.click();}catch(e){}}}" +
        "var nodes=document.querySelectorAll('button,a');" +
        "for(var j=0;j<nodes.length;j++){var n=nodes[j];if(n.getAttribute('data-cp-hide')==='1')continue;" +
        "var tx=(n.textContent||'').replace(/\\s+/g,' ').trim();var al=n.getAttribute('aria-label')||'';" +
        "if((/^Join (our )?Discord$/i.test(tx)||/^Join (our )?Discord$/i.test(al)||/discord/i.test(al))&&tx.length<=24&&n.getClientRects().length)" +
        "n.setAttribute('data-cp-hide','1');}};" +
        "var queued=false;" +
        "var run=function(){if(queued)return;queued=true;requestAnimationFrame(function(){queued=false;try{sweep();}catch(e){}});};" +
        "try{new MutationObserver(run).observe(document.documentElement,{childList:true,subtree:true});}catch(e){}" +
        "run();" +
        "})();"

/**
 * App-scoped TV session: survives leaving Movies & TV (the browser composable
 * is disposed on tab switch). Without it a fresh WebView on return would not
 * know the TV still plays and the site's hero/preview would sound on the phone.
 */
private object TvSession {
    val request = mutableStateOf<PlayRequest?>(null)
}

/**
 * True when the Pi's link state is (or is about to be) the session we started.
 * The Pi echoes the title we sent: "Name" or "Name · S1E2" for episodes.
 */
fun isOwnTvLink(linkState: LinkUiState, req: PlayRequest?): Boolean {
    if (req == null) return false
    return when (linkState) {
        is LinkUiState.WaitingPiAck -> true
        is LinkUiState.Playing -> {
            val mine = req.title.title
            val t = linkState.title
            mine.isNotEmpty() && (t == mine || t.startsWith("$mine · "))
        }
        else -> false
    }
}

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
    // Name from the open title dialog's aria-label ("<name> details"): the
    // page title stays "WatchWave" while a dialog is open over the home page.
    var dialogName by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf(false) }
    var fullscreenView by remember { mutableStateOf<View?>(null) }
    var sheetOpen by remember { mutableStateOf(false) }
    // Title signals seen in the network: the page URL (refreshed from JS), the
    // VidRift embed iframe, and the title modal's detail API call.
    var urlRef by remember { mutableStateOf<WatchWaveTitle?>(null) }
    var embedRef by remember { mutableStateOf<WatchWaveTitle?>(null) }
    var detailRef by remember { mutableStateOf<WatchWaveTitle?>(null) }
    var urlAt by remember { mutableStateOf(0L) }
    var embedAt by remember { mutableStateOf(0L) }
    var detailAt by remember { mutableStateOf(0L) }
    var signalSeq by remember { mutableStateOf(0L) }
    // Latest search-suggestion lookup: an older answer must not overwrite a
    // title the user opened afterwards.
    var suggestionSeq by remember { mutableStateOf(0L) }
    val titleRef = pickTitleRef(urlRef, urlAt, embedRef, embedAt, detailRef, detailAt)
    var detected by remember { mutableStateOf(listOf<DetectedStream>()) }
    var ripLoading by remember { mutableStateOf(false) }
    var rip by remember { mutableStateOf<StreamRipSource.Resolution?>(null) }
    var ripKey by remember { mutableStateOf("") }
    var ripTick by remember { mutableStateOf(0) }
    // Background sources (Flickola / Harbour) for the title open on WatchWave
    // (reached with the site's own search or any card/detail page).
    var bgLoading by remember { mutableStateOf(false) }
    var flickola by remember { mutableStateOf<BackgroundSources.FlickolaResult?>(null) }
    var harbour by remember { mutableStateOf<BackgroundSources.HarbourResult?>(null) }
    var bgKey by remember { mutableStateOf("") }
    var bgTick by remember { mutableStateOf(0) }
    var playback by remember { mutableStateOf<PlayRequest?>(null) }
    var requestSeq by remember { mutableStateOf(0L) }
    // The stream last handed to the TV. App-scoped (TvSession) and kept after
    // the remote is closed or another tab is opened, so the TV session's
    // controls can be re-opened and the phone stays silent throughout.
    var tvRequest by TvSession.request
    val linkState by state.linkState.collectAsState()
    val watchStatus by state.watchStatus.collectAsState()
    val tvOn = isOwnTvLink(linkState, tvRequest)
    // Set while the TV is playing from here: shouldInterceptRequest blocks
    // VidRift embeds and media loads so the phone's WebView stays silent.
    // Seeded from tvOn so a fresh WebView is blocked from its very first load.
    val tvOnBlock = remember { AtomicBoolean(tvOn) }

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
                PageBridge(
                    onExitFullscreen = { handler.post { fullscreenCb[0]?.onCustomViewHidden() } },
                    onCardTitle = { type, id ->
                        // A card was tapped: it opens a title dialog for this
                        // title, so the sheet can follow it right away even
                        // when the site answers from its cache (no network).
                        handler.post {
                            suggestionSeq += 1
                            cardTitleRef(type, id)?.let { ref ->
                                if (detailRef?.key != ref.key) {
                                    signalSeq += 1
                                    detailRef = ref
                                    detailAt = signalSeq
                                }
                            }
                        }
                    },
                    onSuggestionTitle = { type, title, year ->
                        // A search suggestion was tapped: rows have no ids, so
                        // resolve the TMDB id from WatchWave's own search.
                        handler.post {
                            suggestionSeq += 1
                            val mine = suggestionSeq
                            scope.launch {
                                val hit = withContext(Dispatchers.IO) {
                                    BackgroundSources.searchTitle(type, title, year)
                                } ?: return@launch
                                if (mine != suggestionSeq) return@launch
                                cardTitleRef(hit.type, hit.id)?.let { ref ->
                                    signalSeq += 1
                                    detailRef = ref
                                    detailAt = signalSeq
                                }
                            }
                        }
                    },
                ),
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
                    val url = request?.url?.toString()
                    if (request != null && url != null) {
                        // TV owns playback right now: never let the site's embed
                        // iframe or media load (and start audio) on the phone.
                        if (tvOnBlock.get() && shouldBlockWhileTvOn(url)) {
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        // Which title is the site opening? The title modal's
                        // detail call or its VidRift embed iframe (runs on an IO
                        // thread: post the state write to the main thread).
                        val detail = parseDetailApiTitle(url)
                        val embed = if (detail == null) parseEmbedTitle(url) else null
                        if (detail != null || embed != null) {
                            handler.post {
                                signalSeq += 1
                                if (embed != null) {
                                    embedRef = embed
                                    embedAt = signalSeq
                                } else if (detail != null) {
                                    detailRef = detail
                                    detailAt = signalSeq
                                }
                            }
                        }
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
                    view?.evaluateJavascript(CLEAN_JS, null)
                    // The page reloads while the TV owns playback: tell the new
                    // document so it pauses/mutes anything that tries to start.
                    view?.evaluateJavascript(
                        "window.__cpTvBlocked=" + tvOnBlock.get() + ";" + PAUSE_MEDIA_JS,
                        null,
                    )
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
            // Title dialog open in the DOM: its card gives type + TMDB id even
            // when the site served the detail from its cache (no API call).
            val titleDialogOpen = obj.optInt("d", 0) == 1
            dialogName = if (titleDialogOpen) obj.optString("a").trim() else ""
            obj.optJSONObject("c")?.let { c ->
                cardTitleRef(c.optString("t"), c.optString("i"))?.let { card ->
                    if (detailRef?.key != card.key || detailAt == 0L) {
                        signalSeq += 1
                        detailRef = card
                        detailAt = signalSeq
                    }
                }
            }
            // Dialog closed and not on a /title/ page: nothing is open, so
            // forget the dialog signal (the sheet shows the hint again).
            if (!titleDialogOpen && detailRef != null) {
                val onTitlePage = parseWatchWaveTitle(here.ifBlank { pageUrl }) != null
                if (!onTitlePage) {
                    detailRef = null
                    detailAt = 0L
                }
            }
            val referer = here.ifBlank { pageUrl }
            val arr = obj.optJSONArray("v") ?: return@evaluateJavascript
            for (i in 0 until arr.length()) {
                val u = arr.optJSONObject(i)?.optString("u").orEmpty()
                val kind = classifyMediaUrl(u) ?: continue
                sniffer.offer(DetectedStream(u, kind, referer, originOf(referer), "video"))
            }
        }
    }

    // Page URL signal. SPA routes (history.pushState) don't fire
    // doUpdateVisitedHistory, so refreshFromPage() also feeds pageUrl from JS.
    var lastUrlKey by remember { mutableStateOf("") }
    LaunchedEffect(pageUrl) {
        val ref = parseWatchWaveTitle(pageUrl)
        val keyNow = ref?.key ?: ""
        if (keyNow != lastUrlKey) {
            if (lastUrlKey.isNotEmpty()) {
                // Left a /title/ URL (home, search, another title): forget the
                // embed/detail signals that described the previous title.
                embedRef = null
                detailRef = null
                embedAt = 0L
                detailAt = 0L
            }
            lastUrlKey = keyNow
        }
        if (ref != null && ref != urlRef) {
            signalSeq += 1
            urlAt = signalSeq
        } else if (ref == null) {
            urlAt = 0L
        }
        urlRef = ref
    }

    // A different title (page URL, title overlay, or embed iframe) starts with
    // a clean detected list and fresh StreamRip / background results.
    var lastTitleKey by remember { mutableStateOf("") }
    LaunchedEffect(titleRef?.key) {
        val keyNow = titleRef?.key ?: ""
        if (keyNow != lastTitleKey) {
            lastTitleKey = keyNow
            sniffer.clear()
            detected = emptyList()
            rip = null
            ripKey = ""
            ripTick = 0
            bgLoading = false
            flickola = null
            harbour = null
            bgKey = ""
            bgTick = 0
        }
    }

    // Opening the sheet: rescan the page; on a title page fetch StreamRip files.
    // Keyed on the title too: the URL/embed arrives a moment later.
    LaunchedEffect(sheetOpen, ripTick, titleRef) {
        if (!sheetOpen) return@LaunchedEffect
        refreshFromPage()
        val ref = titleRef ?: return@LaunchedEffect
        val want = "${ref.key}:${ref.season}:${ref.episode}#$ripTick"
        if (ripKey == want && rip != null) return@LaunchedEffect
        ripLoading = true
        val res = withContext(Dispatchers.IO) {
            StreamRipSource.resolve(ref.type, ref.id, ref.season, ref.episode)
        }
        rip = res
        ripKey = want
        ripLoading = false
    }

    // Background sources for the open title: Flickola (VidRift embed HLS) and
    // Harbour (Torrentio direct links), fetched in parallel while the sheet is open.
    LaunchedEffect(sheetOpen, bgTick, titleRef) {
        if (!sheetOpen) return@LaunchedEffect
        val ref = titleRef ?: return@LaunchedEffect
        val want = "${ref.key}:${ref.season}:${ref.episode}#$bgTick"
        if (bgKey == want && flickola != null && harbour != null) return@LaunchedEffect
        bgLoading = true
        val season = if (ref.isTv) ref.season else null
        val episode = if (ref.isTv) ref.episode else null
        val (f, h) = coroutineScope {
            val a = async { BackgroundSources.resolveFlickola(ctx, ref.type, ref.id, season, episode) }
            val b = async { BackgroundSources.resolveHarbour(ref.type, ref.id, season, episode) }
            a.await() to b.await()
        }
        flickola = f
        harbour = h
        bgKey = want
        bgLoading = false
    }

    /** Stop whatever the site's own player is doing on the phone before casting. */
    fun pausePageMedia() {
        runCatching { webView.evaluateJavascript(PAUSE_MEDIA_JS, null) }
    }

    /** Every row in the cast sheet plays on the TV (single action). */
    fun playSource(source: StreamSource, displayTitle: String, season: Int?, episode: Int?) {
        val ref = titleRef
        val kind = if (season != null) MediaKind.Series else MediaKind.Movie
        val key = ref?.key ?: "watchwave:${displayTitle.lowercase().replace(' ', '-')}"
        pausePageMedia()
        requestSeq += 1
        val request = PlayRequest(
            title = MediaTitle(key = key, kind = kind, title = displayTitle.ifBlank { "WatchWave" }),
            source = source,
            season = season,
            episode = episode,
            mode = PlayMode.Tv,
            requestId = requestSeq,
        )
        tvRequest = request
        playback = request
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

    // While the TV is playing from here: silence the phone for real. The site
    // plays inside a cross-origin embed iframe that page JS cannot pause, so
    // block further embed/media loads and reload the page — that tears the
    // iframe + its audio down (the SPA returns to its home view; the title
    // overlay closes and the detected list is kept). On a fresh entry (another
    // tab was open while the TV played) the block is already on from the first
    // load, so no reload is needed.
    LaunchedEffect(tvOn) {
        if (tvOn) {
            val wasBlocked = tvOnBlock.getAndSet(true)
            if (!wasBlocked) {
                pausePageMedia()
                runCatching { webView.reload() }
            }
            runCatching { webView.evaluateJavascript("window.__cpTvBlocked=true;$PAUSE_MEDIA_JS", null) }
        } else {
            tvOnBlock.set(false)
            runCatching { webView.evaluateJavascript("window.__cpTvBlocked=false;", null) }
            if (playback == null) runCatching { webView.onResume() }
        }
    }

    // The TV session belongs to the app, not to this screen: once the Pi is no
    // longer playing our stream (stopped on the TV, another source cast there,
    // or the link failed), forget it so the page is released and the
    // "On TV now" bar disappears.
    LaunchedEffect(linkState, playback == null) {
        val req = tvRequest
        if (playback == null && req != null && !isOwnTvLink(linkState, req)) {
            tvRequest = null
        }
    }

    // While a native player or the TV remote covers the page, pause the WebView
    // itself so nothing behind it keeps running.
    LaunchedEffect(playback != null) {
        if (playback != null) {
            pausePageMedia()
            runCatching { webView.onPause() }
        } else if (!tvOn) {
            runCatching { webView.onResume() }
        }
    }

    // Back (button or hardware key): close our sheet, then let the site close
    // its own dialog/search, then step back through WatchWave's pages; only
    // leave to CastPanel when the WebView has no page left to go back to.
    fun goBackSmart() {
        if (sheetOpen) {
            sheetOpen = false
        } else {
            webView.evaluateJavascript(BACK_JS) { handled ->
                if (handled == "true") return@evaluateJavascript
                if (webView.canGoBack()) webView.goBack() else onBack()
            }
        }
    }

    BackHandler(enabled = playback == null && fullscreenView == null) {
        goBackSmart()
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
                    contentDescription = "Play on TV",
                    tint = WwText,
                    modifier = Modifier.size(26.dp),
                )
            }
        }

        // Visible back button (top-left) over the site.
        if (playback == null && fullscreenView == null && !sheetOpen && !loadError) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(start = 12.dp, top = 10.dp)
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(Color(0xCC141414))
                    .border(1.dp, WwBorder, CircleShape)
                    .clickable { goBackSmart() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = WwText,
                    modifier = Modifier.size(22.dp),
                )
            }
        }

        val ref = titleRef
        if (sheetOpen && playback == null) {
            CastSheet(
                detected = detected,
                titleRef = ref,
                pageTitle = dialogName.ifBlank { pageTitle },
                rip = rip,
                ripLoading = ripLoading,
                bgLoading = bgLoading,
                flickola = flickola,
                harbour = harbour,
                onRescan = {
                    refreshFromPage()
                    if (ref != null) {
                        ripTick += 1
                        bgTick += 1
                    }
                },
                onPlayDetected = { d ->
                    playSource(detectedToSource(d), dialogName.ifBlank { pageTitle }, null, null)
                },
                onPlayFile = { f ->
                    playSource(
                        fileToSource(f),
                        dialogName.ifBlank { pageTitle },
                        if (ref?.isTv == true) ref.season else null,
                        if (ref?.isTv == true) ref.episode else null,
                    )
                },
                onPlayFlickola = { f ->
                    playSource(
                        flickolaToSource(f),
                        dialogName.ifBlank { pageTitle },
                        if (ref?.isTv == true) ref.season else null,
                        if (ref?.isTv == true) ref.episode else null,
                    )
                },
                onPlayHarbour = { h ->
                    playSource(
                        harbourToSource(h),
                        dialogName.ifBlank { pageTitle },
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
private class PageBridge(
    private val onExitFullscreen: () -> Unit,
    private val onCardTitle: (String, String) -> Unit,
    private val onSuggestionTitle: (String, String, String) -> Unit,
) {
    @JavascriptInterface
    fun enterFullscreen() = Unit

    /** A WatchWave card was tapped: its type ("movie"/"tv") and TMDB id. */
    @JavascriptInterface
    fun cardTitle(type: String?, id: String?) = onCardTitle(type.orEmpty(), id.orEmpty())

    /** A search suggestion (no TMDB id in the DOM) was tapped: type, name, year. */
    @JavascriptInterface
    fun suggestionTitle(type: String?, title: String?, year: String?) =
        onSuggestionTitle(type.orEmpty(), title.orEmpty(), year.orEmpty())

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
    bgLoading: Boolean,
    flickola: BackgroundSources.FlickolaResult?,
    harbour: BackgroundSources.HarbourResult?,
    onRescan: () -> Unit,
    onPlayDetected: (DetectedStream) -> Unit,
    onPlayFile: (StreamRipSource.File) -> Unit,
    onPlayFlickola: (BackgroundSources.FlickolaStream) -> Unit,
    onPlayHarbour: (BackgroundSources.HarbourStream) -> Unit,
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
                        text = "Play on TV",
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
                            onTv = { onPlayDetected(d) },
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
                                onTv = { onPlayFile(f) },
                            )
                        }
                    }
                }

                // ---- Background sources (Flickola / Harbour) for the title
                // open on WatchWave (found with the site's own search / cards).
                if (titleRef == null) {
                    BgNote("Open a movie or show on WatchWave (its search lists every title) to check Flickola and Harbour for it.")
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "FLICKOLA · WATCHWAVE PLAYER SERVERS",
                            color = WwMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.6.sp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    val f = flickola
                    val h = harbour
                    when {
                        bgLoading -> Row(
                            modifier = Modifier.padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(color = WwAccent, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text("Checking Flickola & Harbour…", color = WwMuted, fontSize = 12.sp)
                        }

                        f == null && h == null -> BgNote("No background result yet — tap Rescan.")

                        else -> {
                            if (f != null) {
                                if (f.streams.isNotEmpty()) {
                                    f.streams.forEach { s ->
                                        CastRow(
                                            name = s.name,
                                            subtitle = listOf("Flickola", s.kind, s.quality, hostOf(s.url))
                                                .filter { it.isNotBlank() }
                                                .joinToString(" · "),
                                            onTv = { onPlayFlickola(s) },
                                        )
                                    }
                                } else {
                                    BgNote(f.error ?: "Flickola has no video link for this title right now.")
                                }
                            }
                            if (h != null) {
                                when {
                                    h.playable.isNotEmpty() -> h.playable.forEach { s ->
                                        CastRow(
                                            name = listOf("Harbour", s.quality).filter { it.isNotBlank() }.joinToString(" · "),
                                            subtitle = listOf("Torrentio", s.kind, s.name).filter { it.isNotBlank() }.joinToString(" · "),
                                            onTv = { onPlayHarbour(s) },
                                        )
                                    }

                                    h.torrentOnly > 0 -> BgNote(
                                        "Harbour: found ${h.torrentOnly} torrent-only results — torrents can't play directly on the TV.",
                                    )

                                    else -> BgNote(h.error ?: "Harbour has no direct links for this title right now.")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BgNote(text: String) {
    Text(
        text = text,
        color = WwMuted,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        modifier = Modifier.padding(vertical = 6.dp),
    )
}

@Composable
private fun CastRow(
    name: String,
    subtitle: String,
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
        CastActionChip(icon = Icons.Filled.Tv, label = "Play on TV", filled = true, onClick = onTv)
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

/**
 * One Flickola / WatchWave player server (Orion, Titan, Atlas, Lyra, BigBang…).
 * The embed host 403s requests without the browser fetch headers, so the TV
 * must send the stream's own header set (embed Referer/Origin/Sec-Fetch for
 * embed-origin URLs; embed Referer + browser UA for third-party CDNs).
 */
fun flickolaToSource(s: BackgroundSources.FlickolaStream): StreamSource = StreamSource(
    id = "flickola:${s.url.hashCode()}",
    name = "Flickola · ${s.name}",
    subtitle = listOf(s.kind, s.quality, hostOf(s.url)).filter { it.isNotBlank() }.joinToString(" · "),
    embedUrl = s.url,
    directUrl = s.url,
    headers = LinkedHashMap(s.headers),
)

/** Harbour direct link from Torrentio (only direct http(s) links reach the TV). */
fun harbourToSource(h: BackgroundSources.HarbourStream): StreamSource = StreamSource(
    id = "harbour:${h.url.hashCode()}",
    name = listOf("Harbour", "Torrentio", h.quality).filter { it.isNotBlank() }.joinToString(" · "),
    subtitle = h.kind,
    embedUrl = h.url,
    directUrl = h.url,
)
