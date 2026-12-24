@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package app.castpanel.ui.media

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import app.castpanel.net.ControlStatus
import app.castpanel.ui.CastPanelState
import app.castpanel.ui.LinkUiState
import app.castpanel.ui.MediaTrackUi
import app.castpanel.ui.WatchStatusUi
import app.castpanel.ui.media.data.MediaRepository
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** One selectable audio / subtitle track of the phone player. */
private data class TrackChoice(
    val group: TrackGroup,
    val trackIndex: Int,
    val label: String,
    val selected: Boolean,
)

private enum class TrackSheet { None, Subtitles, Audio, Speed }

private val SPEED_STEPS = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)

/** Manual speed choices offered for TV playback (sent as-is to the Pi). */
private val TV_SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

private fun speedLabel(speed: Float): String {
    val rounded = (speed * 100f).roundToInt() / 100.0
    return if (rounded == rounded.toLong().toDouble()) "${rounded.toLong()}x" else "${rounded}x"
}

// ---------------------------------------------------------------- next episode

private fun nextEpisodeOf(detail: MediaDetail, season: Int, episode: Int): PlayEpisode? {
    val seasons = detail.seasons.filter { it.episodes.isNotEmpty() }.sortedBy { it.season }
    if (seasons.isEmpty()) return null
    val cur = seasons.firstOrNull { it.season == season }
    if (cur != null) {
        val next = cur.episodes.sortedBy { it.episode }.firstOrNull { it.episode > episode }
        if (next != null) return PlayEpisode(next.season, next.episode, next.name)
    }
    val nextSeason = seasons.firstOrNull { it.season > season } ?: return null
    val first = nextSeason.episodes.sortedBy { it.episode }.firstOrNull() ?: return null
    return PlayEpisode(first.season, first.episode, first.name)
}

@Composable
private fun rememberNextEpisode(
    title: MediaTitle,
    season: Int?,
    episode: Int?,
    repo: MediaRepository,
): PlayEpisode? {
    val state = produceState<PlayEpisode?>(
        initialValue = null,
        key1 = title.key,
        key2 = season,
        key3 = episode,
    ) {
        value = if (title.kind == MediaKind.Movie || season == null || episode == null) {
            null
        } else {
            runCatching { nextEpisodeOf(repo.detail(title), season, episode) }.getOrNull()
        }
    }
    return state.value
}

// ---------------------------------------------------------------------- host

/**
 * Full-screen playback host. Phone + direct source → Media3 ExoPlayer;
 * phone + embed source → WebView; TV → remote-control overlay driving the
 * Pi through CastPanelState's link lane (play/pause, seek, speed, volume,
 * captions, audio, next episode, stop).
 */
@Composable
fun PlaybackHost(
    request: PlayRequest,
    repo: MediaRepository,
    state: CastPanelState,
    onClose: () -> Unit,
    onPlayNext: (PlayEpisode) -> Unit,
    onSendToTv: () -> Unit = {},
    onSourceFailed: () -> Unit = {},
) {
    val next = rememberNextEpisode(request.title, request.season, request.episode, repo)
    val nextRef = next
    val onNext: (() -> Unit)? = if (nextRef != null) ({ onPlayNext(nextRef) }) else null

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        when {
            request.mode == PlayMode.Tv -> TvPlayer(
                request = request,
                repo = repo,
                state = state,
                next = next,
                onNext = onNext,
                onClose = onClose,
                onSourceFailed = onSourceFailed,
            )

            request.source.isDirect -> PhonePlayer(
                request = request,
                repo = repo,
                next = next,
                onNext = onNext,
                onClose = onClose,
                onSourceFailed = onSourceFailed,
            )

            else -> PhoneEmbedPlayer(
                request = request,
                repo = repo,
                onClose = onClose,
                onSendToTv = onSendToTv,
                onSourceFailed = onSourceFailed,
            )
        }
    }
}

/** "Auto 2 of 7 · provider 720p" label for auto-mode playback; empty for manual picks. */
private fun autoLabel(request: PlayRequest): String {
    if (!request.auto) return ""
    val total = request.autoTotal.coerceAtLeast(request.autoIndex + 1)
    return "Auto ${request.autoIndex + 1} of $total · ${request.source.name}"
}

// ------------------------------------------------------------ phone: embed

/**
 * Phone playback for embed-only providers: a WebView loading the embed page
 * (JS + DOM storage on, playback without a user gesture). The top overlay
 * offers Back, Send to TV and Reload.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun PhoneEmbedPlayer(
    request: PlayRequest,
    repo: MediaRepository,
    onClose: () -> Unit,
    onSendToTv: () -> Unit,
    onSourceFailed: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val title = request.title
    var reloadKey by remember { mutableStateOf(0) }
    val ep = episodeLabel(title, request.season, request.episode, request.episodeTitle)

    LaunchedEffect(request.requestId) {
        repo.recordPlay(title, request.season, request.episode, request.episodeTitle, 0.0, 0.0, "phone")
    }
    BackHandler { onClose() }

    val webView = remember {
        WebView(ctx).apply {
            setBackgroundColor(AndroidColor.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onReceivedError(
                    view: WebView?,
                    req: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    // Auto mode: a dead embed page (main frame failed to load)
                    // moves straight to the next source.
                    if (req?.isForMainFrame == true && request.auto && request.candidates.isNotEmpty()) {
                        onSourceFailed()
                    }
                }
            }
        }
    }
    DisposableEffect(webView) {
        onDispose {
            runCatching { webView.stopLoading() }
            runCatching { webView.loadUrl("about:blank") }
            runCatching { webView.destroy() }
        }
    }
    LaunchedEffect(webView, reloadKey) {
        runCatching { webView.loadUrl(request.source.embedUrl) }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { webView },
            modifier = Modifier.fillMaxSize(),
        )

        // Top overlay: back, title, send to TV, reload.
        Column(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xE6000000), Color(0x99000000), Color.Transparent),
                    ),
                )
                .statusBarsPadding()
                .padding(start = 4.dp, end = 6.dp, top = 4.dp, bottom = 10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                WwIconButton(
                    icon = Icons.Filled.ArrowBack,
                    contentDescription = "Back",
                    background = Color.Transparent,
                    onClick = onClose,
                )
                Column(modifier = Modifier.weight(1f).padding(horizontal = 4.dp)) {
                    Text(
                        text = title.title,
                        color = WwText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val sub = listOf(ep, autoLabel(request).ifBlank { request.source.name })
                        .filter { it.isNotBlank() }.joinToString(" · ")
                    if (sub.isNotBlank()) {
                        Text(
                            text = sub,
                            color = WwMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                WwIconButton(
                    icon = Icons.Filled.Cast,
                    contentDescription = "Send to TV",
                    background = WwChipBg,
                    onClick = onSendToTv,
                )
                Spacer(Modifier.width(6.dp))
                WwIconButton(
                    icon = Icons.Filled.Refresh,
                    contentDescription = "Reload player",
                    background = WwChipBg,
                    onClick = { reloadKey += 1 },
                )
            }
            Text(
                text = "Embed player · if the video does not start, tap Reload or Send to TV.",
                color = WwMuted.copy(alpha = 0.85f),
                fontSize = 10.sp,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 2.dp),
            )
        }
    }
}

// ----------------------------------------------------------- phone: direct

private fun trackChoices(tracks: Tracks, type: Int): List<TrackChoice> {
    val out = ArrayList<TrackChoice>()
    for (group in tracks.groups) {
        if (group.type != type || group.length == 0) continue
        for (i in 0 until group.length) {
            val fmt = group.getTrackFormat(i)
            val lang = fmt.language?.takeIf { it.isNotBlank() && it != "und" }
            val base = fmt.label?.takeIf { it.isNotBlank() }
                ?: listOfNotNull(lang, fmt.codecs?.takeIf { it.isNotBlank() && it != "unknown" })
                    .joinToString(" · ")
                    .ifBlank { "Track ${out.size + 1}" }
            val showLang = lang != null && fmt.label?.contains(lang, ignoreCase = true) != true
            val label = if (showLang) "$base ($lang)" else base
            out += TrackChoice(
                group = group.mediaTrackGroup,
                trackIndex = i,
                label = label,
                selected = group.isTrackSelected(i),
            )
        }
    }
    return out
}

private fun ExoPlayer.selectTrack(choice: TrackChoice, type: Int) {
    trackSelectionParameters = trackSelectionParameters.buildUpon()
        .setTrackTypeDisabled(type, false)
        .setOverrideForType(TrackSelectionOverride(choice.group, choice.trackIndex))
        .build()
}

private fun ExoPlayer.disableTrackType(type: Int) {
    trackSelectionParameters = trackSelectionParameters.buildUpon()
        .setTrackTypeDisabled(type, true)
        .build()
}

/**
 * Phone playback for direct URLs (HLS / MP4) with Media3 ExoPlayer: custom
 * seek bar, ±10 s, speed, captions, audio tracks, volume, buffering, retry,
 * next episode and resume from watch history.
 */
@Composable
private fun PhonePlayer(
    request: PlayRequest,
    repo: MediaRepository,
    next: PlayEpisode?,
    onNext: (() -> Unit)?,
    onClose: () -> Unit,
    onSourceFailed: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val title = request.title
    val view = LocalView.current
    val resumeSec = remember { repo.resumePosition(title.key, request.season, request.episode) }

    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    val player = remember(request.requestId) {
        val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        // Browser UA by default (most hosts reject the OkHttp UA), plus the
        // per-source headers the provider asked for (Referer / Origin / UA).
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = app.castpanel.ui.media.data.PlavioSource.BROWSER_UA
        headers.putAll(request.source.headers)
        val httpFactory = OkHttpDataSource.Factory(client).setDefaultRequestProperties(headers)
        val dataSourceFactory = DefaultDataSource.Factory(ctx, httpFactory)
        ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
    }

    var isPlaying by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(true) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var positionSec by remember { mutableStateOf(resumeSec) }
    var durationSec by remember { mutableStateOf(0.0) }
    var speed by remember { mutableStateOf(1f) }
    var volume by remember { mutableStateOf(1f) }
    var muted by remember { mutableStateOf(false) }
    var captionsOn by remember { mutableStateOf(false) }
    var hasAudioTracks by remember { mutableStateOf(false) }
    var trackSheet by remember { mutableStateOf(TrackSheet.None) }
    var dragPos by remember { mutableStateOf<Float?>(null) }
    var reloadKey by remember { mutableStateOf(0) }

    LaunchedEffect(request.requestId, reloadKey) {
        repo.recordPlay(title, request.season, request.episode, request.episodeTitle, resumeSec, 0.0, "phone")
    }

    DisposableEffect(player, request.requestId, reloadKey) {
        var resumeApplied = false
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) errorText = null
            }

            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> buffering = true
                    Player.STATE_READY -> {
                        buffering = false
                        errorText = null
                        if (!resumeApplied) {
                            resumeApplied = true
                            val durMs = player.duration
                            if (resumeSec > 5.0 && durMs > 0 && durMs / 1000.0 - resumeSec > 15.0) {
                                player.seekTo((resumeSec * 1000.0).toLong())
                            }
                        }
                    }

                    Player.STATE_ENDED -> buffering = false
                    Player.STATE_IDLE -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                buffering = false
                isPlaying = false
                if (request.auto && request.candidates.isNotEmpty()) {
                    // Auto mode: move to the next source in the list.
                    onSourceFailed()
                } else {
                    errorText = "Could not play this stream (${error.errorCodeName}). Try another source."
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.length > 0 }
                captionsOn = textGroups.any { g -> (0 until g.length).any { g.isTrackSelected(it) } }
                hasAudioTracks = tracks.groups.any {
                    it.type == C.TRACK_TYPE_AUDIO && it.length > 1
                }
            }
        }
        player.addListener(listener)
        player.setMediaItem(MediaItem.fromUri(request.source.url))
        player.prepare()
        player.playWhenReady = true
        player.volume = if (muted) 0f else volume
        player.setPlaybackSpeed(speed)

        onDispose {
            val pos = runCatching { player.currentPosition / 1000.0 }.getOrDefault(0.0)
            val dur = runCatching { player.duration / 1000.0 }.getOrNull() ?: 0.0
            if (pos > 1.0) runCatching { repo.recordProgress(title.key, pos, if (dur > 0.0) dur else 0.0) }
            runCatching { player.removeListener(listener) }
            runCatching { player.release() }
        }
    }

    LaunchedEffect(player) {
        var tick = 0
        while (true) {
            delay(500)
            tick += 1
            val state = runCatching { player.playbackState }.getOrDefault(Player.STATE_IDLE)
            if (state == Player.STATE_IDLE) continue
            val pos = runCatching { player.currentPosition / 1000.0 }.getOrDefault(0.0)
            val dur = runCatching { player.duration / 1000.0 }.getOrDefault(0.0)
            if (dragPos == null) positionSec = pos
            if (dur > 0.0) durationSec = dur
            if (isPlaying && tick % 10 == 0 && dur > 0.0) {
                runCatching { repo.recordProgress(title.key, pos, dur) }
            }
        }
    }

    BackHandler { onClose() }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { c ->
                PlayerView(c).apply {
                    useController = false
                    setShutterBackgroundColor(AndroidColor.BLACK)
                    setBackgroundColor(AndroidColor.BLACK)
                    this.player = player
                }
            },
            update = { it.player = player },
            modifier = Modifier.fillMaxSize(),
        )

        // Buffering spinner.
        if (buffering && errorText == null) {
            CircularProgressIndicator(
                color = WwText,
                strokeWidth = 3.dp,
                modifier = Modifier.align(Alignment.Center).size(44.dp),
            )
        }

        // Top overlay.
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent)),
                )
                .statusBarsPadding()
                .padding(start = 4.dp, end = 6.dp, top = 4.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WwIconButton(
                icon = Icons.Filled.ArrowBack,
                contentDescription = "Back",
                background = Color.Transparent,
                onClick = onClose,
            )
            Column(modifier = Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(
                    text = title.title,
                    color = WwText,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val ep = listOf(
                    episodeLabel(title, request.season, request.episode, request.episodeTitle),
                    autoLabel(request),
                ).filter { it.isNotBlank() }.joinToString(" · ")
                if (ep.isNotBlank()) {
                    Text(
                        text = ep,
                        color = WwMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (onNext != null) {
                WwIconButton(
                    icon = Icons.Filled.SkipNext,
                    contentDescription = "Next episode",
                    background = WwChipBg,
                    onClick = onNext,
                )
            }
        }

        // Error + retry.
        val err = errorText
        if (err != null) {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = err,
                    color = WwText,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                WwButton(
                    text = "Retry",
                    icon = Icons.Filled.Refresh,
                    filled = true,
                    onClick = {
                        errorText = null
                        buffering = true
                        player.setMediaItem(MediaItem.fromUri(request.source.url))
                        player.prepare()
                        player.playWhenReady = true
                    },
                )
                Spacer(Modifier.height(8.dp))
                WwChip(text = "Back", selected = false, onClick = onClose)
            }
        } else {
            // Center transport: -10 s / play-pause / +10 s.
            Row(
                modifier = Modifier.align(Alignment.Center),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                WwIconButton(
                    icon = Icons.Filled.Replay10,
                    contentDescription = "Back 10 seconds",
                    size = 48.dp,
                    onClick = {
                        player.seekTo((player.currentPosition - 10_000L).coerceAtLeast(0L))
                        dragPos = null
                    },
                )
                Spacer(Modifier.width(22.dp))
                WwIconButton(
                    icon = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (isPlaying) "Pause" else "Play",
                    size = 66.dp,
                    background = WwAccent,
                    onClick = {
                        if (player.playbackState == Player.STATE_ENDED) {
                            player.seekTo(0L)
                            player.playWhenReady = true
                        } else {
                            if (player.isPlaying) player.pause() else {
                                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                                player.playWhenReady = true
                            }
                        }
                    },
                )
                Spacer(Modifier.width(22.dp))
                WwIconButton(
                    icon = Icons.Filled.Forward10,
                    contentDescription = "Forward 10 seconds",
                    size = 48.dp,
                    onClick = {
                        val dur = player.duration
                        val target = player.currentPosition + 10_000L
                        player.seekTo(if (dur > 0) target.coerceAtMost(dur) else target)
                        dragPos = null
                    },
                )
            }
        }

        // Bottom controls: seek bar + track chips.
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(listOf(Color.Transparent, Color(0xDD000000))),
                )
                .navigationBarsPadding()
                .padding(start = 14.dp, end = 14.dp, top = 26.dp, bottom = 10.dp),
        ) {
            val dur = durationSec
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = formatTime((dragPos ?: positionSec.toFloat()).toDouble()),
                    color = WwText,
                    fontSize = 11.sp,
                )
                Slider(
                    value = (dragPos ?: positionSec.toFloat()).coerceIn(0f, (dur.toFloat()).coerceAtLeast(1f)),
                    onValueChange = { dragPos = it },
                    onValueChangeFinished = {
                        dragPos?.let { sec ->
                            val durMs = player.duration
                            val target = (sec * 1000.0).toLong()
                            player.seekTo(if (durMs > 0) target.coerceIn(0L, durMs) else target.coerceAtLeast(0L))
                        }
                        dragPos = null
                    },
                    valueRange = 0f..(dur.toFloat().coerceAtLeast(1f)),
                    enabled = dur > 0.0,
                    colors = wwSliderColors(),
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                )
                Text(
                    text = formatTime(dur),
                    color = WwMuted,
                    fontSize = 11.sp,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                WwChip(
                    text = "Speed ${speedLabel(speed)}",
                    selected = speed != 1f,
                    onClick = {
                        val idx = SPEED_STEPS.indexOfFirst { it == speed }
                        val nextSpeed = SPEED_STEPS[(idx + 1).coerceAtLeast(0) % SPEED_STEPS.size]
                        speed = nextSpeed
                        player.setPlaybackSpeed(nextSpeed)
                    },
                )
                WwChip(
                    text = if (captionsOn) "Captions on" else "Captions",
                    selected = captionsOn,
                    onClick = { trackSheet = TrackSheet.Subtitles },
                )
                if (hasAudioTracks) {
                    WwChip(
                        text = "Audio",
                        selected = false,
                        onClick = { trackSheet = TrackSheet.Audio },
                    )
                }
                Spacer(Modifier.weight(1f))
                WwIconButton(
                    icon = if (muted || volume <= 0.001f) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                    contentDescription = if (muted) "Unmute" else "Mute",
                    size = 34.dp,
                    background = WwChipBg,
                    onClick = {
                        muted = !muted
                        player.volume = if (muted) 0f else volume
                    },
                )
                Slider(
                    value = if (muted) 0f else volume,
                    onValueChange = {
                        volume = it
                        muted = false
                        player.volume = it
                    },
                    valueRange = 0f..1f,
                    colors = wwSliderColors(),
                    modifier = Modifier.width(96.dp).height(34.dp),
                )
            }
        }
    }

    // Subtitle / audio track picker.
    when (trackSheet) {
        TrackSheet.None -> Unit
        TrackSheet.Subtitles -> {
            val choices = trackChoices(player.currentTracks, C.TRACK_TYPE_TEXT)
            val options = listOf("Off" to !captionsOn) + choices.map { it.label to it.selected }
            OptionSheetDialog(
                title = "Captions",
                options = options,
                emptyHint = "No subtitle tracks in this stream.",
                onPick = { idx ->
                    trackSheet = TrackSheet.None
                    if (idx == 0) {
                        player.disableTrackType(C.TRACK_TYPE_TEXT)
                        captionsOn = false
                    } else {
                        choices.getOrNull(idx - 1)?.let { player.selectTrack(it, C.TRACK_TYPE_TEXT) }
                        captionsOn = true
                    }
                },
                onDismiss = { trackSheet = TrackSheet.None },
            )
        }

        TrackSheet.Audio -> {
            val choices = trackChoices(player.currentTracks, C.TRACK_TYPE_AUDIO)
            OptionSheetDialog(
                title = "Audio",
                options = choices.map { it.label to it.selected },
                emptyHint = "No alternate audio tracks in this stream.",
                onPick = { idx ->
                    trackSheet = TrackSheet.None
                    choices.getOrNull(idx)?.let { player.selectTrack(it, C.TRACK_TYPE_AUDIO) }
                },
                onDismiss = { trackSheet = TrackSheet.None },
            )
        }

        // Speed choices only exist in the TV remote; the phone player keeps its own chip.
        TrackSheet.Speed -> Unit
    }
}

// ------------------------------------------------------------ TV (remote)

/**
 * "Play on TV": sends the stream to the Pi via CastPanelState.playOnTvDirect
 * and shows a full remote-control overlay fed by the Pi's watch.status
 * (play/pause, seek, ±10 s, speed, volume, captions, audio, next, stop).
 */
@Composable
private fun TvPlayer(
    request: PlayRequest,
    repo: MediaRepository,
    state: CastPanelState,
    next: PlayEpisode?,
    onNext: (() -> Unit)?,
    onClose: () -> Unit,
    onSourceFailed: () -> Unit = {},
) {
    val title = request.title
    val ep = episodeLabel(title, request.season, request.episode, request.episodeTitle)
    val displayTitle = if (ep.isBlank()) title.title else "${title.title} · $ep"

    val linkState by state.linkState.collectAsState()
    val controlStatus by state.controlStatus.collectAsState()
    val watchStatus by state.watchStatus.collectAsState()
    val connected = controlStatus == ControlStatus.Connected

    val resumeSec = remember { repo.resumePosition(title.key, request.season, request.episode) }
    var retryTick by remember { mutableStateOf(0) }
    var lastRecordedAt by remember { mutableStateOf(0L) }
    var dragPos by remember { mutableStateOf<Float?>(null) }
    var volume by remember { mutableStateOf(100) }
    var trackSheet by remember { mutableStateOf(TrackSheet.None) }
    // True once this request's link has been sent, so a stale failure from
    // the previous source cannot trigger another auto-advance.
    var armed by remember { mutableStateOf(false) }

    // Send to the Pi (and again on Retry). A new session.start supersedes
    // the previous one on the receiver, so no sessionStop is needed here.
    LaunchedEffect(request.requestId, retryTick) {
        if (request.reattach && retryTick == 0) {
            // Re-opened the remote for the stream already playing on the Pi:
            // keep that session running instead of starting it over.
            armed = true
            return@LaunchedEffect
        }
        armed = false
        if (retryTick == 0) {
            repo.recordPlay(title, request.season, request.episode, request.episodeTitle, resumeSec, 0.0, "tv")
        }
        // CDNs may need headers (Flickola/VidRift HLS: Referer + browser UA).
        fun header(name: String): String =
            request.source.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()
        state.playOnTvDirect(
            request.source.url,
            displayTitle,
            referer = header("Referer"),
            userAgent = header("User-Agent"),
            headers = request.source.headers.filterKeys {
                !it.equals("Referer", ignoreCase = true) && !it.equals("User-Agent", ignoreCase = true)
            },
        )
        armed = true
    }

    // Auto mode: the Pi reported this source could not play — try the next one.
    LaunchedEffect(linkState, armed) {
        if (armed && connected && linkState is LinkUiState.Failed &&
            request.auto && request.candidates.isNotEmpty()
        ) {
            onSourceFailed()
        }
    }

    BackHandler { onClose() }

    // Persist TV progress from the Pi's watch.status (~every 4 s).
    val wsPos = watchStatus?.positionSec
    val wsDur = watchStatus?.durationSec ?: 0.0
    LaunchedEffect(wsPos, wsDur) {
        if (wsPos == null || wsDur <= 0.0) return@LaunchedEffect
        val now = System.currentTimeMillis()
        if (now - lastRecordedAt >= 4000L) {
            lastRecordedAt = now
            runCatching { repo.recordProgress(title.key, wsPos, wsDur) }
        }
    }

    val ws = watchStatus
    val paused = ws?.paused ?: true
    val statusText = when (val ls = linkState) {
        is LinkUiState.Failed -> ls.message
        is LinkUiState.Resolving -> "Resolving link…"
        is LinkUiState.WaitingPiAck -> "Waiting for the TV…"
        is LinkUiState.Playing -> when {
            !connected -> "Receiver disconnected"
            ws == null -> "Starting playback on TV…"
            ws.paused -> "Paused on TV"
            else -> "Playing on TV"
        }

        LinkUiState.Idle -> if (!connected) "Receiver is not connected — pair it in Settings." else "Connecting…"
    }
    val failed = linkState is LinkUiState.Failed
    val ready = linkState is LinkUiState.Playing && ws != null

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(listOf(Color(0xFF1B1B1B), WwBg, Color(0xFF0C0C0C))),
            ),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxHeight()
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp),
        ) {
            // Top bar.
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WwIconButton(
                    icon = Icons.Filled.ArrowBack,
                    contentDescription = "Back",
                    background = Color.Transparent,
                    onClick = onClose,
                )
                Column(modifier = Modifier.weight(1f).padding(horizontal = 4.dp)) {
                    Text(
                        text = displayTitle,
                        color = WwText,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "On TV · " + autoLabel(request).ifBlank { request.source.name },
                        color = WwMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                WwIconButton(
                    icon = Icons.Filled.Stop,
                    contentDescription = "Stop on TV",
                    background = WwChipBg,
                    enabled = connected,
                    onClick = {
                        state.stopLink()
                        onClose()
                    },
                )
            }

            // Status body.
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(84.dp)
                        .clip(CircleShape)
                        .background(if (failed) WwChipBg else WwAccent.copy(alpha = 0.92f)),
                    contentAlignment = Alignment.Center,
                ) {
                    val icon = when {
                        failed -> Icons.Filled.Tv
                        linkState is LinkUiState.Playing && !paused -> Icons.Filled.PlayArrow
                        else -> Icons.Filled.Tv
                    }
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = WwText,
                        modifier = Modifier.size(40.dp),
                    )
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    text = statusText,
                    color = if (failed) WwText else WwMuted,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    textAlign = TextAlign.Center,
                )
                if (!ready && !failed) {
                    Spacer(Modifier.height(12.dp))
                    CircularProgressIndicator(
                        color = WwAccent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(22.dp),
                    )
                }
                if (failed) {
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        WwButton(
                            text = "Try again",
                            icon = Icons.Filled.Refresh,
                            filled = true,
                            onClick = { retryTick += 1 },
                        )
                        WwButton(
                            text = "Back",
                            filled = false,
                            onClick = onClose,
                        )
                    }
                }
                if (!connected) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "Connect your phone to the receiver in Settings → Receiver.",
                        color = WwMuted.copy(alpha = 0.85f),
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            // Remote-control card.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(WwCard)
                    .border(1.dp, WwBorder, RoundedCornerShape(18.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                // Seek bar (only once the TV reports a duration).
                val dur = ws?.durationSec ?: 0.0
                val cur = ws?.positionSec ?: 0.0
                if (dur > 0.0) {
                    val shown = (dragPos ?: cur.toFloat()).coerceIn(0f, dur.toFloat())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(formatTime(shown.toDouble()), color = WwText, fontSize = 11.sp)
                        Slider(
                            value = shown,
                            onValueChange = { dragPos = it },
                            onValueChangeFinished = {
                                dragPos?.let { state.watchSeekTo(it.toDouble()) }
                                dragPos = null
                            },
                            valueRange = 0f..dur.toFloat().coerceAtLeast(1f),
                            enabled = connected,
                            colors = wwSliderColors(),
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                        )
                        Text(formatTime(dur), color = WwMuted, fontSize = 11.sp)
                    }
                } else {
                    Text(
                        text = "Seek controls appear once the TV is playing.",
                        color = WwMuted.copy(alpha = 0.8f),
                        fontSize = 10.sp,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }

                // Transport row: -10 s, play/pause, +10 s.
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    WwIconButton(
                        icon = Icons.Filled.Replay10,
                        contentDescription = "Back 10 seconds on TV",
                        size = 46.dp,
                        background = WwChipBg,
                        enabled = connected,
                        onClick = { state.watchSeekRel(-10.0); dragPos = null },
                    )
                    Spacer(Modifier.width(14.dp))
                    WwButton(
                        text = if (!paused && ready) "Pause" else "Play",
                        icon = if (!paused && ready) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        filled = true,
                        enabled = connected && ready,
                        onClick = { state.watchTogglePlay() },
                    )
                    Spacer(Modifier.width(14.dp))
                    WwIconButton(
                        icon = Icons.Filled.Forward10,
                        contentDescription = "Forward 10 seconds on TV",
                        size = 46.dp,
                        background = WwChipBg,
                        enabled = connected,
                        onClick = { state.watchSeekRel(10.0); dragPos = null },
                    )
                }

                // Track / mode chips row.
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    WwChip(
                        text = "Speed ${speedLabel(ws?.speed ?: 1f)}",
                        selected = (ws?.speed ?: 1f) != 1f,
                        onClick = { if (connected) trackSheet = TrackSheet.Speed },
                    )
                    WwChip(
                        text = if (ws?.sid != null) "Captions on" else "Captions",
                        selected = ws?.sid != null,
                        onClick = { trackSheet = TrackSheet.Subtitles },
                    )
                    WwChip(
                        text = "Audio",
                        selected = false,
                        onClick = { trackSheet = TrackSheet.Audio },
                    )
                    if (next != null) {
                        Spacer(Modifier.weight(1f))
                        WwChip(
                            text = "Next episode",
                            selected = false,
                            onClick = { onNext?.invoke() },
                        )
                    }
                }

                // Volume row (0..100 on the Pi).
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = if (volume <= 0) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                        contentDescription = "TV volume",
                        tint = WwMuted,
                        modifier = Modifier.size(20.dp),
                    )
                    Slider(
                        value = volume.toFloat(),
                        onValueChange = { volume = it.roundToInt().coerceIn(0, 100) },
                        onValueChangeFinished = { if (connected) state.watchSetVolume(volume) },
                        valueRange = 0f..100f,
                        enabled = connected,
                        colors = wwSliderColors(),
                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                    )
                    Text(
                        text = "$volume",
                        color = WwMuted,
                        fontSize = 11.sp,
                        modifier = Modifier.width(30.dp),
                        textAlign = TextAlign.End,
                    )
                }
            }
        }
    }

    when (trackSheet) {
        TrackSheet.None -> Unit
        TrackSheet.Subtitles -> {
            val subs = ws?.subtitles.orEmpty()
            val sid = ws?.sid
            val options = listOf("Off" to (sid == null)) + subs.map { t -> trackLabel(t) to (t.id == sid) }
            OptionSheetDialog(
                title = "Captions (TV)",
                options = options,
                emptyHint = "No subtitle tracks reported by the TV.",
                onPick = { idx ->
                    trackSheet = TrackSheet.None
                    if (idx == 0) state.watchSelectCaption(null)
                    else subs.getOrNull(idx - 1)?.let { state.watchSelectCaption(it.id) }
                },
                onDismiss = { trackSheet = TrackSheet.None },
            )
        }

        TrackSheet.Audio -> {
            val audio = ws?.audioTracks.orEmpty()
            val aid = ws?.aid
            val options = audio.map { t -> trackLabel(t) to (t.id == aid || t.selected) }
            OptionSheetDialog(
                title = "Audio (TV)",
                options = options,
                emptyHint = "No alternate audio tracks reported by the TV.",
                onPick = { idx ->
                    trackSheet = TrackSheet.None
                    audio.getOrNull(idx)?.let { state.watchSelectAudio(it.id) }
                },
                onDismiss = { trackSheet = TrackSheet.None },
            )
        }

        TrackSheet.Speed -> {
            val cur = ws?.speed ?: 1f
            val options = TV_SPEEDS.map { s -> speedLabel(s) to (kotlin.math.abs(s - cur) < 0.01f) }
            OptionSheetDialog(
                title = "Speed (TV)",
                options = options,
                onPick = { idx ->
                    trackSheet = TrackSheet.None
                    TV_SPEEDS.getOrNull(idx)?.let { state.watchSetSpeed(it) }
                },
                onDismiss = { trackSheet = TrackSheet.None },
            )
        }
    }
}

private fun trackLabel(t: MediaTrackUi): String {
    val base = t.label.takeIf { it.isNotBlank() } ?: "Track ${t.id}"
    if (t.lang.isBlank() || base.contains(t.lang, ignoreCase = true)) return base
    return "$base (${t.lang})"
}

// ---------------------------------------------------------------- dialogs

@Composable
private fun wwSliderColors() = SliderDefaults.colors(
    thumbColor = WwText,
    activeTrackColor = WwAccent,
    inactiveTrackColor = Color(0x33FFFFFF),
    disabledThumbColor = WwMuted.copy(alpha = 0.5f),
    disabledActiveTrackColor = WwMuted.copy(alpha = 0.4f),
    disabledInactiveTrackColor = Color(0x22FFFFFF),
)

/**
 * Simple single-choice dialog used for captions / audio on both players.
 * Index 0 is "Off" for captions; for audio every index is a real track.
 */
@Composable
private fun OptionSheetDialog(
    title: String,
    options: List<Pair<String, Boolean>>,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
    emptyHint: String = "",
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(WwCard)
                .border(1.dp, WwBorder, RoundedCornerShape(16.dp))
                .padding(vertical = 8.dp),
        ) {
            Text(
                text = title,
                color = WwText,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
            )
            if (options.isEmpty() && emptyHint.isNotBlank()) {
                Text(
                    text = emptyHint,
                    color = WwMuted,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                )
            } else {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    options.forEachIndexed { idx, opt ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onPick(idx) }
                                .padding(horizontal = 18.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = opt.first,
                                color = if (opt.second) WwText else WwMuted,
                                fontSize = 14.sp,
                                fontWeight = if (opt.second) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.weight(1f),
                            )
                            if (opt.second) {
                                Icon(
                                    imageVector = Icons.Filled.Check,
                                    contentDescription = "Selected",
                                    tint = WwAccent,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
