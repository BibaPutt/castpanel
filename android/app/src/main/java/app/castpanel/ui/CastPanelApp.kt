package app.castpanel.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.castpanel.ui.media.MediaApp
import app.castpanel.ui.screens.HomeScreen
import app.castpanel.ui.screens.AmbientPhotosScreen
import app.castpanel.ui.screens.LiveTvScreen
import app.castpanel.ui.screens.SettingsScreen
import app.castpanel.ui.screens.TvRemoteScreen
import app.castpanel.ui.theme.CastPanelTheme
import app.castpanel.ui.theme.rememberReducedMotion

/**
 * Bottom-bar destinations: Cast · Live TV · Movies & TV · Settings.
 * Remote (opened from the floating button in Settings / Live TV) and Photos
 * (opened from Settings → Ambient idle) are full screens reached from those
 * entry points, so they stay out of the bar.
 */
private enum class Tab(val label: String, val icon: ImageVector, val inBar: Boolean = true) {
    Home("Cast", Icons.Filled.Cast),
    LiveTv("Live TV", Icons.Filled.LiveTv),
    Media("Movies & TV", Icons.Filled.Movie),
    Settings("Settings", Icons.Filled.Settings),
    Remote("Remote", Icons.Filled.SettingsRemote, inBar = false),
    Photos("Photos", Icons.Filled.PhotoLibrary, inBar = false),
}

/**
 * App shell: three destinations (Home / Receivers / Settings) in a floating
 * pill nav modeled on the BitChord visual reference (dark pill, selected
 * item in a lighter filled circle, grey unselected icons), reimplemented
 * here — no BitChord code or assets. Content swaps crossfade over 180 ms,
 * or instantly when the system animator scale is 0 (PLAN.md §4.1).
 */
@Composable
fun CastPanelApp(
    modifier: Modifier = Modifier,
    sharedText: String? = null,
    onSharedConsumed: () -> Unit = {},
) {
    var tab by remember { mutableStateOf(Tab.Home) }
    val reducedMotion = rememberReducedMotion()
    val context = LocalContext.current
    val state = remember { CastPanelState(context.applicationContext) }

    // Lane AF-2: a link shared from another app lands on Home (Link lane).
    LaunchedEffect(sharedText) {
        if (!sharedText.isNullOrBlank()) {
            app.castpanel.control.AppLog.log("share link received from another app")
            state.setSharedLink(sharedText)
            tab = Tab.Home
            onSharedConsumed()
        }
    }

    DisposableEffect(state) {
        state.start()
        onDispose { state.shutdown() }
    }

    val nowPlaying by state.nowPlaying.collectAsState()
    val artwork by state.artwork.collectAsState()
    val watchStatus by state.watchStatus.collectAsState()
    val piNow by state.piNow.collectAsState()
    val linkState by state.linkState.collectAsState()
    val controlTarget by state.controlTarget.collectAsState()
    val mediaAccess by state.mediaAccess.collectAsState()
    val showMini = tab != Tab.Home && tab != Tab.Media && tab != Tab.Photos && (
        nowPlaying.hasSession || controlTarget == ControlTarget.Pi ||
            linkState is LinkUiState.Playing
        )

    // Cap content width so wide (1280x800) windows stay a centered panel
    // instead of stretching the phone layout edge to edge. Movies & TV is
    // full-bleed and carries its own WatchWave-style dock and back arrow.
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center,
    ) {
        if (tab == Tab.Media) {
            MediaApp(
                state = state,
                onBack = { tab = Tab.Home },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Column(
                // widthIn must come before fillMaxSize or the fill fixes the
                // width first and the cap never applies on wide windows.
                modifier = Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxSize()
                    .statusBarsPadding()
                    .imePadding(),
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    Crossfade(
                        targetState = tab,
                        animationSpec = tween(durationMillis = if (reducedMotion) 0 else 180),
                        label = "tabCrossfade",
                    ) { current ->
                        when (current) {
                            Tab.Home -> HomeScreen(
                                state = state,
                                onOpenReceivers = { tab = Tab.Settings },
                                onOpenSettings = { tab = Tab.Settings },
                            )
                            Tab.LiveTv -> LiveTvScreen(
                                state = state,
                                onOpenRemote = { tab = Tab.Remote },
                            )
                            Tab.Remote -> TvRemoteScreen(
                                state = state,
                                onBack = { tab = Tab.Settings },
                            )
                            Tab.Settings -> SettingsScreen(
                                state = state,
                                onOpenPhotos = { tab = Tab.Photos },
                                onOpenRemote = { tab = Tab.Remote },
                            )
                            Tab.Photos -> AmbientPhotosScreen(state = state, onBack = { tab = Tab.Settings })
                            Tab.Media -> Unit // handled full-bleed above
                        }
                    }
                }
                if (showMini) {
                    val piOnTv = controlTarget == ControlTarget.Pi
                    val tvPaused = watchStatus?.paused ?: piNow?.paused ?: true
                    val tvKind = piNow?.kind ?: watchStatus?.kind ?: ""
                    val tvKnown = watchStatus != null || piNow != null
                    MiniPlayerBar(
                        artwork = artwork,
                        title = when {
                            piOnTv ->
                                watchStatus?.title?.ifBlank { null }
                                    ?: piNow?.title?.ifBlank { null } ?: "TV player"
                            linkState is LinkUiState.Playing ->
                                (linkState as LinkUiState.Playing).title.ifBlank { "TV player" }
                            else -> nowPlaying.title.ifBlank { "Now playing" }
                        },
                        subtitle = when {
                            piOnTv ->
                                if (!tvKnown) "Syncing with TV…"
                                else when (tvKind) {
                                    PiNow.KIND_AUDIO ->
                                        if (tvPaused) "Paused on TV" else "Music on TV"
                                    PiNow.KIND_CAST ->
                                        if (tvPaused) "Paused on TV" else "Casting to TV"
                                    PiNow.KIND_AMBIENT -> "Ambient photos"
                                    PiNow.KIND_IPTV -> "Live TV on TV"
                                    else -> if (tvPaused) "Paused on TV" else "Playing on TV"
                                }
                            linkState is LinkUiState.Playing -> "Playing on TV"
                            else -> nowPlaying.artist.ifBlank { nowPlaying.appLabel }
                        },
                        isPlaying = if (piOnTv) {
                            tvKnown && !tvPaused
                        } else nowPlaying.isPlaying,
                        toggleEnabled = if (piOnTv) {
                            tvKnown && watchStatus?.canPause != false &&
                                tvKind != PiNow.KIND_AMBIENT
                        } else nowPlaying.hasSession && mediaAccess,
                        onOpen = { tab = Tab.Home },
                        onToggle = {
                            if (piOnTv) state.watchTogglePlay()
                            else state.transportToggle()
                        },
                    )
                }
                BottomBar(current = tab, onSelect = { tab = it })
            }
        }
    }
}

/** Compact now-playing bar shown on Receivers and Settings tabs. */
@Composable
private fun MiniPlayerBar(
    artwork: ImageBitmap?,
    title: String,
    subtitle: String,
    isPlaying: Boolean,
    toggleEnabled: Boolean,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onOpen)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF2A2A2C)),
            contentAlignment = Alignment.Center,
        ) {
            if (artwork != null) {
                Image(
                    bitmap = artwork,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.MusicNote,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(CircleShape)
                .clickable(enabled = toggleEnabled, onClick = onToggle),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = if (isPlaying) "Pause" else "Play",
                tint = if (toggleEnabled) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

@Composable
private fun BottomBar(current: Tab, onSelect: (Tab) -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(66.dp)
                .clip(RoundedCornerShape(33.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(
                    1.dp,
                    MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
                    RoundedCornerShape(33.dp),
                )
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Tab.entries.filter { it.inBar }.forEach { destination ->
                val selected = destination == current
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier
                        .weight(1f)
                        .clip(CircleShape)
                        .clickable { onSelect(destination) }
                        .padding(vertical = 4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(
                                if (selected) Color(0xFF3A3A3C) else Color.Transparent,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = destination.icon,
                            contentDescription = destination.label,
                            tint = if (selected) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(21.dp),
                        )
                    }
                    Text(
                        text = destination.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }
}

@Preview(name = "Phone 390x844", widthDp = 390, heightDp = 844, showBackground = true)
@Composable
private fun CastPanelPhonePreview() {
    CastPanelTheme { CastPanelApp() }
}

@Preview(name = "Large 1280x800", widthDp = 1280, heightDp = 800, showBackground = true)
@Composable
private fun CastPanelLargePreview() {
    CastPanelTheme { CastPanelApp() }
}
