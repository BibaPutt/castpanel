@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package app.castpanel.ui.screens

import android.graphics.Color as AndroidColor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.VolumeDown
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import app.castpanel.net.ControlStatus
import app.castpanel.ui.CastPanelState
import app.castpanel.ui.LinkUiState
import app.castpanel.ui.components.ChannelLogo
import app.castpanel.ui.components.GlassCard
import app.castpanel.ui.media.data.LiveGroup
import app.castpanel.ui.media.data.PlavioChannel
import app.castpanel.ui.media.data.PlavioLiveSource
import app.castpanel.ui.media.data.PlavioSource
import app.castpanel.ui.theme.AccentRed
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** One live channel being played (phone or TV) with its freshly resolved URL. */
private data class LivePlay(
    val channel: PlavioChannel,
    val url: String,
    val headers: Map<String, String>,
    val onPhone: Boolean,
)

/**
 * Live TV groups: real live channels from the community PlavioLive add-on,
 * split into Indian cricket, Formula 1, Football, General sports, News,
 * Entertainment and Other live TV. Every channel offers Play on phone and
 * Play on TV; the stream URL is resolved fresh on every play, and a channel
 * with no stream is reported as-is (never faked).
 */
@Composable
fun LiveGroupsSection(
    state: CastPanelState,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val client = remember {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }
    var groupName by rememberSaveable { mutableStateOf(LiveGroup.Cricket.name) }
    val group = runCatching { LiveGroup.valueOf(groupName) }.getOrDefault(LiveGroup.Cricket)
    var reload by remember { mutableStateOf(0) }
    val loaded = produceState<Result<List<PlavioChannel>>?>(initialValue = null, group, reload) {
        value = runCatching { PlavioLiveSource.channelsFor(client, group) }
    }
    var resolvingId by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var play by remember { mutableStateOf<LivePlay?>(null) }

    fun launch(channel: PlavioChannel, onPhone: Boolean) {
        if (resolvingId != null) return
        resolvingId = channel.id
        notice = null
        scope.launch {
            val resolved = runCatching { PlavioLiveSource.resolve(client, channel.id) }.getOrNull()
            resolvingId = null
            if (resolved == null) {
                notice = "${channel.name} has no working stream right now — try another channel."
            } else {
                play = LivePlay(channel, resolved.first, resolved.second, onPhone)
            }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            LiveGroup.entries.forEach { g ->
                LiveChip(g.label, g == group) {
                    if (g != group) {
                        groupName = g.name
                        notice = null
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = group.blurb,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        notice?.let { msg ->
            Text(
                text = msg,
                style = MaterialTheme.typography.bodySmall,
                color = AccentRed,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        val res = loaded.value
        when {
            res == null -> Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Text("Loading live channels…", style = MaterialTheme.typography.bodyMedium)
            }

            res.isFailure -> Column(modifier = Modifier.padding(vertical = 18.dp)) {
                Text(
                    text = "Could not load live channels. Check the internet connection and try again.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = { reload += 1 }) { Text("Retry") }
            }

            else -> {
                val channels = res.getOrDefault(emptyList())
                if (channels.isEmpty()) {
                    Text(
                        text = "No live channels in this group right now.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 18.dp),
                    )
                } else {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        item(key = "count") {
                            Text(
                                text = "${channels.size} live channels · community source (PlavioLive)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                        items(channels, key = { it.id }) { ch ->
                            LiveChannelRow(
                                channel = ch,
                                resolving = resolvingId == ch.id,
                                enabled = resolvingId == null,
                                onPhone = { launch(ch, true) },
                                onTv = { launch(ch, false) },
                            )
                        }
                    }
                }
            }
        }
    }

    play?.let { p ->
        Dialog(
            onDismissRequest = { play = null },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
                if (p.onPhone) {
                    LivePhonePlayer(
                        url = p.url,
                        headers = p.headers,
                        title = p.channel.name,
                        onClose = { play = null },
                        onSendToTv = { play = p.copy(onPhone = false) },
                    )
                } else {
                    LiveTvRemote(
                        state = state,
                        url = p.url,
                        title = p.channel.name,
                        onClose = { play = null },
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(
                if (selected) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.surfaceVariant,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.surface
            else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
    }
}

@Composable
private fun LiveChannelRow(
    channel: PlavioChannel,
    resolving: Boolean,
    enabled: Boolean,
    onPhone: () -> Unit,
    onTv: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .clip(RoundedCornerShape(14.dp))
            .padding(horizontal = 4.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChannelLogo(url = channel.logo, name = channel.name, size = 40.dp)
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = channel.name,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Live · ${channel.source}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (resolving) {
            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
        }
        RoundIcon(
            icon = Icons.Filled.PlayArrow,
            description = "Play ${channel.name} on phone",
            enabled = enabled,
            onClick = onPhone,
        )
        Spacer(Modifier.width(6.dp))
        RoundIcon(
            icon = Icons.Filled.Tv,
            description = "Play ${channel.name} on TV",
            enabled = enabled,
            onClick = onTv,
        )
    }
}

@Composable
private fun RoundIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = if (enabled) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.size(20.dp),
        )
    }
}

// ------------------------------------------------------------------ phone

/** Full-screen phone player for a live HLS channel (play/pause, mute, retry, send to TV). */
@Composable
private fun LivePhonePlayer(
    url: String,
    headers: Map<String, String>,
    title: String,
    onClose: () -> Unit,
    onSendToTv: () -> Unit,
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val player = remember(url) {
        val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val hdrs = LinkedHashMap<String, String>()
        hdrs["User-Agent"] = PlavioSource.BROWSER_UA
        hdrs.putAll(headers)
        val dataSourceFactory = DefaultDataSource.Factory(
            ctx,
            OkHttpDataSource.Factory(client).setDefaultRequestProperties(hdrs),
        )
        ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
    }
    var isPlaying by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(true) }
    var muted by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var retryKey by remember { mutableStateOf(0) }

    DisposableEffect(player, retryKey) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> buffering = true
                    Player.STATE_READY -> {
                        buffering = false
                        errorText = null
                    }
                    Player.STATE_ENDED -> buffering = false
                    Player.STATE_IDLE -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                buffering = false
                isPlaying = false
                errorText = "Could not play this channel (${error.errorCodeName}). Try another channel."
            }
        }
        player.addListener(listener)
        player.setMediaItem(MediaItem.fromUri(url))
        player.prepare()
        player.playWhenReady = true
        player.volume = if (muted) 0f else 1f
        onDispose {
            runCatching { player.removeListener(listener) }
            runCatching { player.stop() }
        }
    }
    DisposableEffect(player) {
        onDispose { runCatching { player.release() } }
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
        if (buffering && errorText == null) {
            CircularProgressIndicator(
                color = Color.White,
                strokeWidth = 3.dp,
                modifier = Modifier.align(Alignment.Center).size(44.dp),
            )
        }

        // Top bar: back, title, send to TV.
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .background(Color(0xAA000000))
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RoundIcon(Icons.Filled.ArrowBack, "Back", true, onClose)
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "Live on phone",
                    color = Color(0xFFBDBDBD),
                    fontSize = 11.sp,
                )
            }
            RoundIcon(Icons.Filled.Cast, "Send to TV", true, onSendToTv)
        }

        val err = errorText
        if (err != null) {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(text = err, color = Color.White, fontSize = 14.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(onClick = { errorText = null; buffering = true; retryKey += 1 }) {
                        Text("Retry", color = Color.White)
                    }
                    TextButton(onClick = onClose) { Text("Back", color = Color.White) }
                }
            }
        } else {
            // Bottom transport: play/pause + mute.
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color(0xAA000000))
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                RoundIcon(
                    icon = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    description = if (isPlaying) "Pause" else "Play",
                    enabled = true,
                    onClick = { if (isPlaying) player.pause() else player.play() },
                )
                Spacer(Modifier.width(18.dp))
                RoundIcon(
                    icon = if (muted) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                    description = if (muted) "Unmute" else "Mute",
                    enabled = true,
                    onClick = {
                        muted = !muted
                        player.volume = if (muted) 0f else 1f
                    },
                )
            }
        }
    }
}

// --------------------------------------------------------------------- TV

/**
 * "Play on TV" for a live channel: sends the resolved HLS URL to the Pi and
 * turns the phone into the remote (play/pause, TV volume, mute, stop, live
 * connection + playback state). Back stops the Pi playback and closes.
 */
@Composable
private fun LiveTvRemote(
    state: CastPanelState,
    url: String,
    title: String,
    onClose: () -> Unit,
) {
    val linkState by state.linkState.collectAsState()
    val controlStatus by state.controlStatus.collectAsState()
    val watchStatus by state.watchStatus.collectAsState()
    val connected = controlStatus == ControlStatus.Connected
    var retryTick by remember { mutableStateOf(0) }

    LaunchedEffect(url, retryTick) {
        state.playOnTvDirect(url, title, isLive = true)
    }
    BackHandler {
        state.stopLink()
        onClose()
    }

    val failed = linkState is LinkUiState.Failed
    val ready = linkState is LinkUiState.Playing && watchStatus != null
    val paused = watchStatus?.paused ?: true
    val statusText = when (val ls = linkState) {
        is LinkUiState.Failed -> ls.message
        is LinkUiState.Resolving -> "Resolving link…"
        is LinkUiState.WaitingPiAck -> "Waiting for the TV…"
        is LinkUiState.Playing -> when {
            !connected -> "Receiver disconnected"
            watchStatus == null -> "Starting live TV on the TV…"
            watchStatus!!.paused -> "Paused on TV"
            else -> "Playing live on TV"
        }
        LinkUiState.Idle -> if (!connected) "Receiver is not connected — pair it in Settings." else "Connecting…"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF101010))
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RoundIcon(Icons.Filled.ArrowBack, "Back", true) {
                state.stopLink()
                onClose()
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "Live on TV · ${if (connected) "Receiver connected" else "Receiver not connected"}",
                    color = Color(0xFF9E9E9E),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            RoundIcon(Icons.Filled.Stop, "Stop on TV", connected) {
                state.stopLink()
                onClose()
            }
        }

        Column(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(84.dp)
                    .clip(CircleShape)
                    .background(if (failed) Color(0xFF2A2A2A) else Color(0xFFE53935)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (!paused && ready) Icons.Filled.PlayArrow else Icons.Filled.Tv,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(40.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
            Text(
                text = statusText,
                color = Color.White,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
            )
            if (!ready && !failed) {
                Spacer(Modifier.height(12.dp))
                CircularProgressIndicator(
                    color = Color(0xFFE53935),
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(22.dp),
                )
            }
            if (failed) {
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(onClick = { retryTick += 1 }) { Text("Try again", color = Color.White) }
                    TextButton(onClick = onClose) { Text("Close", color = Color.White) }
                }
            }
        }

        GlassCard(modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                IconButtonCircle(Icons.Filled.PlayArrow, "Play on TV", connected && ready) {
                    if (paused) state.watchTogglePlay()
                }
                Spacer(Modifier.width(10.dp))
                IconButtonCircle(Icons.Filled.Pause, "Pause on TV", connected && ready) {
                    if (!paused) state.watchTogglePlay()
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                TextButton(onClick = { state.tvVolume("volume_down") }, enabled = connected) {
                    Icon(Icons.Filled.VolumeDown, contentDescription = "TV volume down", modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Vol −")
                }
                TextButton(onClick = { state.tvVolume("mute") }, enabled = connected) {
                    Icon(Icons.Filled.VolumeOff, contentDescription = "TV mute", modifier = Modifier.size(18.dp))
                }
                TextButton(onClick = { state.tvVolume("volume_up") }, enabled = connected) {
                    Icon(Icons.Filled.VolumeUp, contentDescription = "TV volume up", modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Vol +")
                }
            }
            if (!ready && !failed) {
                PaddingNote("Seek controls appear once the TV is playing.")
            }
        }
    }
}

@Composable
private fun PaddingNote(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun IconButtonCircle(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(46.dp)
            .clip(CircleShape)
            .background(if (enabled) Color(0xFF2A2A2A) else Color(0xFF1C1C1C))
            .border(1.dp, Color(0xFF3A3A3A), CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = if (enabled) Color.White else Color(0xFF666666),
            modifier = Modifier.size(22.dp),
        )
    }
}
