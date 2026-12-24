package app.castpanel.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.TvOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.castpanel.capture.AudioCaptureState
import app.castpanel.capture.VideoCaptureState
import app.castpanel.net.ControlStatus
import app.castpanel.ui.CastPanelState
import app.castpanel.ui.LinkUiState
import app.castpanel.ui.PiNow
import app.castpanel.ui.components.ArtworkBackdrop
import app.castpanel.ui.components.CastLaneUi
import app.castpanel.ui.components.EmptyState
import app.castpanel.ui.components.GlassCard
import app.castpanel.ui.components.LaneChip
import app.castpanel.ui.components.PillStyle
import app.castpanel.ui.components.ReceiverChip
import app.castpanel.ui.components.ReceiverState
import app.castpanel.ui.components.SquirclePill
import app.castpanel.ui.components.TransportBar
import app.castpanel.ui.components.WatchTransportBar
import app.castpanel.ui.ControlTarget
import app.castpanel.ui.theme.AccentRed
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * S1 — Home (Cast), PLAN.md §4.3, laid out like the BitChord now-playing
 * visual reference (own implementation): top bar, big rounded-square
 * artwork, title row with dark circle actions, thick white seek bar,
 * huge plain transport glyphs, centered output row. Track metadata is a
 * static placeholder until M2 session monitoring; receiver/connection
 * state below IS live (discovery + control socket, M1).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    state: CastPanelState,
    onOpenReceivers: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var lane by remember { mutableStateOf(CastLaneUi.Auto) }
    var linkText by remember { mutableStateOf("") }
    var showAccessDialog by remember { mutableStateOf(false) }
    var pendingAudioAfterVideo by remember { mutableStateOf(false) }

    val rows by state.rows.collectAsState()
    val controlStatus by state.controlStatus.collectAsState()
    val rttMs by state.lastRttMs.collectAsState()
    val discovering by state.discovering.collectAsState()
    val nowPlaying by state.nowPlaying.collectAsState()
    val mediaAccess by state.mediaAccess.collectAsState()
    val audioBitrate by state.audioBitrateKbps.collectAsState()
    val casting by AudioCaptureState.casting.collectAsState()
    val live by AudioCaptureState.live.collectAsState()
    val castPackets by AudioCaptureState.packetsSent.collectAsState()
    val castError by AudioCaptureState.error.collectAsState()
    val videoCasting by VideoCaptureState.casting.collectAsState()
    val videoLive by VideoCaptureState.live.collectAsState()
    val videoError by VideoCaptureState.error.collectAsState()
    val videoFrames by VideoCaptureState.packetsSent.collectAsState()
    val videoWidth by VideoCaptureState.width.collectAsState()
    val videoHeight by VideoCaptureState.height.collectAsState()
    val audioDiag by AudioCaptureState.diag.collectAsState()
    val transportNotice by state.transportNotice.collectAsState()
    val linkState by state.linkState.collectAsState()
    val linkQuality by state.linkQuality.collectAsState()
    val linkIsWeb by state.linkIsWeb.collectAsState()
    val controlTarget by state.controlTarget.collectAsState()
    val watchStatus by state.watchStatus.collectAsState()
    val piNow by state.piNow.collectAsState()
    val videoStatsOverlay by state.videoStatsOverlay.collectAsState()
    val sharedLink by state.sharedLink.collectAsState()
    val artwork by state.artwork.collectAsState()
    val ambientStatus by state.ambientStatus.collectAsState()
    val recentLinks by state.recentLinks.collectAsState()
    val context = LocalContext.current

    // Refresh Pi idle-screen status while Home is visible and paired.
    val pairedHost = rows.firstOrNull { it.paired }?.host
    LaunchedEffect(pairedHost) {
        if (pairedHost != null) {
            while (true) {
                state.refreshAmbient()
                delay(15_000)
            }
        }
    }

    // Smooth progress between MediaController updates while playing.
    var livePosMs by remember { mutableStateOf(nowPlaying.positionMs) }
    LaunchedEffect(nowPlaying.positionMs, nowPlaying.isPlaying, nowPlaying.durationMs) {
        val base = nowPlaying.positionMs
        val start = android.os.SystemClock.elapsedRealtime()
        livePosMs = base
        if (!nowPlaying.isPlaying) return@LaunchedEffect
        while (true) {
            delay(500)
            val p = base + (android.os.SystemClock.elapsedRealtime() - start)
            livePosMs = if (nowPlaying.durationMs > 0) {
                p.coerceAtMost(nowPlaying.durationMs)
            } else p
        }
    }

    // M2 Lane B: RECORD_AUDIO first (Android 11+ requires a runtime grant for
    // playback capture; manifest alone gives AudioFlinger app-op 27 denial),
    // then POST_NOTIFICATIONS (API 33+), then projection consent (no display).
    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            state.startCast(result.resultCode, data)
        } else {
            state.setCastError("Permission denied — screen-capture consent is required to cast audio.")
        }
    }
    fun launchConsent() {
        val mpm = context.getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        val consentIntent = mpm.createScreenCaptureIntent()
        projectionLauncher.launch(consentIntent)
    }
    // WH020 Lane C: API 34+ single-app picker; API 29-33 whole-screen intent.
    val videoProjectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            state.startCastVideo(result.resultCode, data)
            // A MediaProjection consent result is single-use. Do NOT pass
            // this data to Lane B: request a fresh consent for audio below.
            pendingAudioAfterVideo = true
        } else {
            VideoCaptureState.error.value =
                "Permission denied — screen-capture consent is required to cast video."
        }
    }
    fun launchVideoConsent() {
        val mpm = context.getSystemService(MediaProjectionManager::class.java)
        val consentIntent = if (android.os.Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(
                android.media.projection.MediaProjectionConfig.createConfigForUserChoice(),
            )
        } else {
            @Suppress("DEPRECATION") mpm.createScreenCaptureIntent()
        }
        videoProjectionLauncher.launch(consentIntent)
    }
    val notifyPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { launchConsent() }
    val recordPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        when {
            !granted -> state.setCastError(
                "Microphone access is required for playback capture. Grant it in App info -> Permissions.",
            )
            android.os.Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED ->
                notifyPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            else -> launchConsent()
        }
    }
    // After video starts, run the normal audio permission + SECOND consent
    // chain. The first consent was consumed by VideoCaptureService.
    LaunchedEffect(pendingAudioAfterVideo) {
        if (!pendingAudioAfterVideo) return@LaunchedEffect
        pendingAudioAfterVideo = false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            recordPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            launchConsent()
        }
    }
    fun requestCast() {
        // WH020: App lane = Lane C video (no RECORD_AUDIO / listener needed
        // to START video; transport still needs the listener grant).
        if (lane == CastLaneUi.App) {
            launchVideoConsent()
            return
        }
        if (lane == CastLaneUi.Link) {
            if (linkText.isBlank()) {
                state.setCastError("Paste a link first — or share one to CastPanel from any app.")
            } else {
                state.castLink(linkText)
            }
            return
        }
        if (!mediaAccess) {
            showAccessDialog = true
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            recordPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        launchConsent()
    }
    // WH016 B1: POST /start/audio on the loopback API signals here; running
    // requestCast() keeps the single user consent tap (never faked headless).
    LaunchedEffect(state) {
        state.pendingCastRequests.collect { requestCast() }
    }
    // WH020: POST /start/video signals here; consent stays a real user tap.
    LaunchedEffect(state) {
        state.pendingVideoRequests.collect { launchVideoConsent() }
    }
    // Lane AF-2: a link shared from another app pre-fills the Link lane.
    LaunchedEffect(sharedLink) {
        val shared = sharedLink
        if (!shared.isNullOrBlank()) {
            linkText = shared
            lane = CastLaneUi.Link
            state.consumeSharedLink()
        }
    }
    if (showAccessDialog) {
        AlertDialog(
            onDismissRequest = { showAccessDialog = false },
            title = { Text("Media access needed") },
            text = {
                Text("CastPanel needs notification-listener access to read the playing track (title/artist) and control playback. Enable \"CastPanel media access\" in the next screen.")
            },
            confirmButton = {
                TextButton(onClick = {
                    showAccessDialog = false
                    context.startActivity(Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }) { Text("Open settings") }
            },
            dismissButton = {
                TextButton(onClick = { showAccessDialog = false }) { Text("Cancel") }
            },
        )
    }
    val primaryRow = rows.firstOrNull()
    val pairedRow = rows.firstOrNull { it.paired }
    val connected = controlStatus == ControlStatus.Connected
    val linkStateNow = linkState
    val linkPlaying = linkStateNow is LinkUiState.Playing
    val tvKind = piNow?.kind ?: watchStatus?.kind ?: ""
    // Header shows the TV player when the Pi owns the transport bar
    // (from any phone, not only the one that cast).
    val tvTitle = if (controlTarget == ControlTarget.Pi) {
        watchStatus?.title?.ifBlank { null } ?: piNow?.title?.ifBlank { null }
    } else null
    val headerTitle = tvTitle
        ?: nowPlaying.title.ifBlank {
            if (linkStateNow is LinkUiState.Playing) linkStateNow.title else ""
        }
    val headerSubtitle = when {
        tvTitle != null -> when (tvKind) {
            PiNow.KIND_AUDIO -> "Music on TV"
            PiNow.KIND_CAST -> "Casting to TV"
            PiNow.KIND_AMBIENT -> "Ambient photos"
            PiNow.KIND_IPTV -> "Live TV"
            else -> "Playing on TV"
        }
        nowPlaying.artist.isNotBlank() -> nowPlaying.artist
        nowPlaying.appLabel.isNotBlank() -> nowPlaying.appLabel
        linkPlaying -> "TV player"
        else -> "—"
    }

    ArtworkBackdrop(
        modifier = modifier.fillMaxSize(),
        artColors = listOf(Color(0xFF7A1E2B), Color(0xFF1E3A5F), Color(0xFF3A2B12)),
        artwork = artwork,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(16.dp))

            // Top bar: equalizer mark + wordmark left, status pill right.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    EqualizerMark()
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "CastPanel",
                        style = MaterialTheme.typography.headlineSmall
                            .copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.combinedClickable(
                            onClick = {},
                            onLongClick = {
                                val next = !videoStatsOverlay
                                state.setVideoStatsOverlay(next)
                                android.widget.Toast.makeText(
                                    context,
                                    "TV debug overlay ${if (next) "on" else "off"}",
                                    android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            },
                        ),
                    )
                }
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable(onClick = onOpenReceivers)
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Cast,
                        contentDescription = "Receiver",
                        tint = if (connected) AccentRed
                        else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = when {
                            connected -> "Connected"
                            pairedRow != null -> "Paired"
                            primaryRow != null -> "Found"
                            discovering -> "Searching"
                            else -> "No receiver"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }

            Spacer(Modifier.height(22.dp))

            // Rounded-square artwork: real sleeve when available, with the
            // BitChord "Top Picks" style bottom-left overlay caption.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(280.dp)
                    .clip(RoundedCornerShape(24.dp)),
            ) {
                if (artwork != null) {
                    Image(
                        bitmap = artwork!!,
                        contentDescription = "Album artwork",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    ArtworkBackdrop(
                        modifier = Modifier.fillMaxSize(),
                        artColors = listOf(
                            Color(0xFF8A2432), Color(0xFF274B73), Color(0xFF4A3517),
                        ),
                    )
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.MusicNote,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.55f),
                            modifier = Modifier.size(72.dp),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    Color.Transparent,
                                    Color.Black.copy(alpha = 0.10f),
                                    Color.Black.copy(alpha = 0.72f),
                                ),
                            ),
                        ),
                )
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(18.dp),
                ) {
                    Text(
                        text = if (tvTitle != null) "On TV" else "Now playing",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.75f),
                    )
                    Text(
                        text = headerTitle.ifBlank { "Nothing playing" },
                        style = MaterialTheme.typography.headlineSmall
                            .copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                        maxLines = 1,
                    )
                }
            }

            Spacer(Modifier.height(20.dp))

            // Title row with BitChord-player style dark circle actions.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = headerTitle.ifBlank { "No track" },
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        text = headerSubtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                CircleAction(
                    description = "Receiver",
                    onClick = onOpenReceivers,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Cast,
                        contentDescription = "Receiver",
                        tint = if (connected) AccentRed
                        else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Spacer(Modifier.width(10.dp))
                CircleAction(
                    description = "Settings",
                    onClick = onOpenSettings,
                ) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = "Settings",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Spacer(Modifier.height(18.dp))
            if (controlTarget != ControlTarget.Pi) {
                SeekBar(
                    positionMs = if (videoLive) 0L else livePosMs,
                    durationMs = if (videoLive) 0L else nowPlaying.durationMs,
                    enabled = !videoLive && nowPlaying.hasSession && nowPlaying.canSeek &&
                        nowPlaying.durationMs > 0,
                    onSeek = state::transportSeekTo,
                )
                Spacer(Modifier.height(6.dp))
            }
            // WH025 PATCH: exactly one control target. Pi -> TV player
            // bar from Pi watch.status; mirror LIVE -> disabled bar;
            // otherwise the phone source bar (unchanged).
            if (controlTarget == ControlTarget.Pi) {
                val kind = tvKind.ifBlank { PiNow.KIND_LINK }
                if (kind == PiNow.KIND_AMBIENT) {
                    Text(
                        text = "Ambient photos are on the TV. Any paired phone can change them below.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    WatchTransportBar(
                        status = watchStatus,
                        onPlayPause = state::watchTogglePlay,
                        onSkipBack = { state.watchSeekRel(-10.0) },
                        onSkipForward = { state.watchSeekRel(10.0) },
                        onSeekTo = state::watchSeekTo,
                        onSelectSpeed = state::watchSetSpeed,
                        onSelectCaption = state::watchSelectCaption,
                        onSelectAudio = state::watchSelectAudio,
                        onVolume = state::watchSetVolume,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = if (watchStatus == null) "Syncing with the TV player…"
                        else when (kind) {
                            PiNow.KIND_AUDIO -> "Music on TV — any paired phone can control it"
                            PiNow.KIND_CAST -> "Casting to TV — any paired phone can control it"
                            PiNow.KIND_IPTV -> "Live TV on the TV"
                            else -> "Controlling the TV player"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    SquirclePill(
                        text = "Stop on TV",
                        style = PillStyle.Secondary,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = state::watchStop,
                    )
                }
            } else if (videoLive) {
                TransportBar(
                    isPlaying = true,
                    enabled = false,
                    onPlayPause = {},
                    onPrevious = {},
                    onNext = {},
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "LIVE screen mirror — transport controls are disabled.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                TransportBar(
                    isPlaying = nowPlaying.isPlaying,
                    enabled = nowPlaying.hasSession && mediaAccess,
                    onPlayPause = state::transportToggle,
                    onPrevious = state::transportPrevious,
                    onNext = state::transportNext,
                )
                if (transportNotice != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = transportNotice!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (!mediaAccess) {
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Transport needs notification access",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = {
                            context.startActivity(
                                Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                            )
                        }) { Text("Open settings") }
                    }
                } else if (!nowPlaying.hasSession) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "No playing app found — controls light up when a session is active.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Queue from the source app's media session (when published).
            if (controlTarget != ControlTarget.Pi && !videoLive &&
                nowPlaying.upNext.isNotEmpty()
            ) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Up next",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                nowPlaying.upNext.take(3).forEach { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { state.transportPlayQueueItem(item.id) }
                            .padding(horizontal = 4.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = "Play ${item.title}",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                            )
                            if (item.subtitle.isNotBlank() && item.subtitle != item.title) {
                                Text(
                                    text = item.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                text = when {
                    connected -> "${pairedRow?.name ?: "Receiver"} · Connected"
                    pairedRow != null -> "${pairedRow.name} · Paired"
                    primaryRow != null -> "${primaryRow.name} · Not paired"
                    else -> "No receiver"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onOpenReceivers)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            Spacer(Modifier.height(6.dp))
            LaneChip(
                selected = lane,
                onSelected = { lane = it },
                modifier = Modifier.padding(horizontal = 8.dp),
            )

            Spacer(Modifier.height(14.dp))

            if (primaryRow != null) {
                ReceiverChip(
                    name = primaryRow.name,
                    state = when {
                        live || videoLive || linkPlaying -> ReceiverState.Casting
                        primaryRow.online || connected -> ReceiverState.Ready
                        else -> ReceiverState.Offline
                    },
                    latencyMs = if (connected) rttMs else null,
                    statusText = when {
                        videoLive -> "Casting video · ${primaryRow.host}"
                        live -> "Casting audio · AAC ${audioBitrate}k · ${primaryRow.host}"
                        linkPlaying -> "Playing link (ad-free) · ${primaryRow.host}"
                        casting || videoCasting -> "Connecting to ${primaryRow.host}…"
                        connected -> "Connected · ${primaryRow.host}"
                        else -> primaryRow.statusText
                    },
                    selected = pairedRow?.host == primaryRow.host,
                    onClick = onOpenReceivers,
                )
                Spacer(Modifier.height(18.dp))
            } else if (discovering) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "Looking for receivers on this Wi-Fi…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(18.dp))
            } else {
                EmptyState(
                    icon = Icons.Filled.TvOff,
                    message = "No receivers found yet.\nMake sure the Pi is on and on this Wi-Fi.",
                    action = {
                        SquirclePill(
                            text = "Retry discovery",
                            style = PillStyle.Secondary,
                            onClick = state::restartDiscovery,
                        )
                    },
                )
                Spacer(Modifier.height(18.dp))
            }

            // Quick ambient controls for the TV idle screen.
            if (pairedRow != null && connected) {
                val amb = ambientStatus
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "TV idle screen",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = when {
                                    amb == null -> "Loading status from the Pi…"
                                    amb.enabled -> "Ambient slideshow · ${amb.photos} photos"
                                    else -> "Pairing card"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = amb?.enabled == true,
                            enabled = amb != null,
                            onCheckedChange = { state.setAmbientEnabled(it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.surface,
                                checkedTrackColor = MaterialTheme.colorScheme.onSurface,
                                uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                            ),
                        )
                    }
                    if (amb?.enabled == true && amb.screen == "ambient") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                onClick = { state.ambientPrev() },
                                modifier = Modifier.weight(1f),
                            ) { Text("Previous photo") }
                            TextButton(
                                onClick = { state.ambientNext() },
                                modifier = Modifier.weight(1f),
                            ) { Text("Next photo") }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
            }

            val shownError = castError ?: videoError
            if (shownError != null) {
                Text(
                    text = shownError,
                    style = MaterialTheme.typography.bodyMedium,
                    color = AccentRed,
                )
                Spacer(Modifier.height(10.dp))
            }

            // Lane AF-2: paste field above the main action pill (Link lane).
            if (lane == CastLaneUi.Link &&
                (linkState is LinkUiState.Idle || linkState is LinkUiState.Failed)
            ) {
                OutlinedTextField(
                    value = linkText,
                    onValueChange = { linkText = it },
                    label = { Text("Paste a YouTube, website or direct link") },
                    placeholder = { Text("https://youtu.be/…") },
                    singleLine = false,
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
            }

            if (linkState is LinkUiState.Failed) {
                Text(
                    text = (linkState as LinkUiState.Failed).message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = AccentRed,
                )
                Spacer(Modifier.height(10.dp))
            }

            when {
                linkState is LinkUiState.Resolving -> {
                    SquirclePill(
                        text = "Resolving link…",
                        style = PillStyle.Secondary,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = false,
                        onClick = {},
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "Resolving on this phone (up to 20 s) — the TV plays only after the Pi confirms.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                linkState is LinkUiState.WaitingPiAck -> {
                    SquirclePill(
                        text = "Waiting for TV… (tap to cancel)",
                        style = PillStyle.Secondary,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = state::stopLink,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "Link sent — waiting for the Pi to confirm playback…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                linkState is LinkUiState.Playing || linkState is LinkUiState.Resolving ||
                    linkState is LinkUiState.WaitingPiAck -> {
                    SquirclePill(
                        text = "Stop link",
                        style = PillStyle.Secondary,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = state::stopLink,
                    )
                    Spacer(Modifier.height(10.dp))
                    val playTitle = (linkState as? LinkUiState.Playing)?.title.orEmpty()
                    Text(
                        text = if (playTitle.isNotBlank()) {
                            "Playing on TV: $playTitle. This phone can lock — playback continues on the TV."
                        } else {
                            "Playing on TV. This phone can lock — playback continues on the TV."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!linkIsWeb) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "Video quality on the TV",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(0 to "Auto", 720 to "720p", 1080 to "1080p")
                                .forEach { (height, label) ->
                                    val selected = (height == 0 && linkQuality.isBlank()) ||
                                        (height > 0 && linkQuality == label)
                                    Box(
                                        modifier = Modifier
                                            .clip(CircleShape)
                                            .background(
                                                if (selected) MaterialTheme.colorScheme.onSurface
                                                else MaterialTheme.colorScheme.surfaceVariant,
                                            )
                                            .clickable { state.setLinkQuality(height) }
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (selected) MaterialTheme.colorScheme.surface
                                            else MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "The TV restarts the video at the chosen quality and keeps your place.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                live || videoLive -> {
                    SquirclePill(
                        text = "Stop casting",
                        style = PillStyle.Secondary,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = state::stopCast,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = if (videoLive) {
                            "Casting Lane C video · ${videoWidth}×${videoHeight} · $videoFrames frames sent. " +
                                "Video stops when the phone locks."
                        } else {
                            "Casting Lane B audio · AAC ${audioBitrate}k · $castPackets frames sent. " +
                                "Playback stays on this phone; only audio goes to the TV."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                casting || videoCasting -> {
                    // Pipeline running but Pi has not confirmed PLAY + RTP yet
                    // (WH015 §3: never show Live from the local flag alone).
                    SquirclePill(
                        text = "Connecting… (tap to cancel)",
                        style = PillStyle.Secondary,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = state::stopCast,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = if (videoCasting) {
                            "Waiting for the Pi to confirm PLAY and the first video packets…"
                        } else {
                            "Waiting for the Pi to confirm PLAY and the first audio packets…"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                pairedRow != null && connected &&
                    android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q -> {
                    // API 26-28: AudioPlaybackCapture does not exist. Lane B is
                    // disabled with a visible reason; pairing/control still work.
                    SquirclePill(
                        text = "System audio needs Android 10+",
                        modifier = Modifier.fillMaxWidth(),
                        enabled = false,
                        onClick = {},
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "Lane B audio capture requires Android 10 (API 29)+. " +
                            "This device runs Android ${android.os.Build.VERSION.RELEASE} " +
                            "(API ${android.os.Build.VERSION.SDK_INT}); pairing and control still work.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                pairedRow != null && connected -> {
                    SquirclePill(
                        text = if (lane == CastLaneUi.App) {
                            "Cast video to ${pairedRow.name}"
                        } else if (lane == CastLaneUi.Link) {
                            "Send link to ${pairedRow.name}"
                        } else {
                            "Cast audio to ${pairedRow.name}"
                        },
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { requestCast() },
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = if (lane == CastLaneUi.App) {
                            "Captures the app you pick (YouTube, Flikora…) and shows it on the TV. Video stops when the phone locks."
                        } else if (lane == CastLaneUi.Link) {
                            "YouTube links resolve ad-free; direct MP4/HLS links and website pages play on the TV through its own resolver when the phone cannot read them. The phone screen can lock."
                        } else if (mediaAccess) {
                            "Streams whitelisted apps' audio to the TV. Android cannot mute a single app — sound also plays on this phone (Settings can mute all media while casting)."
                        } else {
                            "Needs media-access permission first (track info + transport control)."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (casting) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Capture ${audioDiag.requestedRate}→${audioDiag.actualRate} Hz · peak ${audioDiag.peak} · rms ${audioDiag.rms} · errors ${audioDiag.errors}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                pairedRow != null -> {
                    SquirclePill(
                        text = "Reconnect to ${pairedRow.name}",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = state::reconnectNow,
                    )
                }
                else -> {
                    SquirclePill(
                        text = "Pair a receiver",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenReceivers,
                    )
                }
            }

            // Recent link casts: one tap sends the same link again.
            if (recentLinks.isNotEmpty() && !live && !videoLive && !linkPlaying &&
                linkState !is LinkUiState.Resolving && linkState !is LinkUiState.WaitingPiAck
            ) {
                Spacer(Modifier.height(18.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Recent links",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    TextButton(onClick = state::clearRecentLinks) { Text("Clear") }
                }
                recentLinks.take(5).forEach { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable {
                                lane = CastLaneUi.Link
                                state.castRecentLink(item)
                            }
                            .padding(horizontal = 4.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = "Send link again",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.title.ifBlank { item.text },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                            )
                            if (item.title.isNotBlank()) {
                                Text(
                                    text = item.text,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                        Text(
                            text = fmtRecentTime(item.savedAtMs),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(Modifier.height(28.dp))
        }
    }
}

private fun fmtRecentTime(ms: Long): String {
    if (ms <= 0L) return ""
    return SimpleDateFormat("d MMM, HH:mm", Locale.US).format(Date(ms))
}

private fun fmtMs(ms: Long): String {
    if (ms <= 0) return "0:00"
    val totalSec = ms / 1000
    return "%d:%02d".format(totalSec / 60, totalSec % 60)
}

@Composable
private fun EqualizerMark() {
    val scheme = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.5.dp),
    ) {
        listOf(9.dp, 16.dp, 12.dp, 18.dp).forEach { height: Dp ->
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(height)
                    .clip(RoundedCornerShape(2.dp))
                    .background(scheme.onSurface),
            )
        }
    }
}

@Composable
private fun CircleAction(
    description: String,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(42.dp)
            .clip(CircleShape)
            .background(Color(0xFF2A2A2C))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

/** Thick white seek bar like the BitChord player; seekable when the
 * source session advertises ACTION_SEEK_TO. */
@Composable
private fun SeekBar(
    positionMs: Long,
    durationMs: Long,
    enabled: Boolean,
    onSeek: (Long) -> Unit,
) {
    var scrubFrac by remember { mutableStateOf<Float?>(null) }
    val dur = durationMs.coerceAtLeast(0L)
    val shownMs = if (scrubFrac != null && dur > 0) {
        (scrubFrac!! * dur).toLong()
    } else positionMs
    val frac = if (dur > 0) {
        (positionMs.toFloat() / dur).coerceIn(0f, 1f)
    } else 0f
    val sliderValue = scrubFrac ?: frac
    Column(modifier = Modifier.fillMaxWidth()) {
        Slider(
            value = sliderValue,
            onValueChange = { if (enabled) scrubFrac = it },
            onValueChangeFinished = {
                val f = scrubFrac
                scrubFrac = null
                if (enabled && f != null && dur > 0) onSeek((f * dur).toLong())
            },
            enabled = enabled,
            valueRange = 0f..1f,
            modifier = Modifier.fillMaxWidth(),
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = Color.White,
                inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                disabledThumbColor = Color.White.copy(alpha = 0.45f),
                disabledActiveTrackColor = Color.White.copy(alpha = 0.55f),
                disabledInactiveTrackColor = Color.White.copy(alpha = 0.18f),
            ),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = fmtMs(shownMs),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = fmtMs(dur),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
