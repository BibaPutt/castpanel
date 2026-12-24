package app.castpanel.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.VolumeDown
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.castpanel.net.IptvFacet
import app.castpanel.net.IptvFilters
import app.castpanel.net.IptvNow
import app.castpanel.net.ScaleState
import app.castpanel.ui.CastPanelState
import app.castpanel.ui.components.ChannelLogo
import app.castpanel.ui.components.GlassCard
import app.castpanel.ui.components.PillStyle
import app.castpanel.ui.components.SquirclePill
import app.castpanel.ui.theme.AccentRed
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Live TV tab (Phase 3): channel browser backed by the Pi's iptv-org
 * catalogue, My TV favourites, user M3U playlists, local movies and the
 * TV volume remote (CEC). Playback always runs on the Pi's one mpv.
 */
@Composable
fun LiveTvScreen(
    state: CastPanelState,
    modifier: Modifier = Modifier,
    onOpenRemote: () -> Unit = {},
) {
    var section by remember { mutableStateOf(0) }
    val meta by state.iptvMeta.collectAsState()
    val controlStatus by state.controlStatus.collectAsState()
    val rows by state.rows.collectAsState()
    val paired = rows.firstOrNull { it.paired } != null
    val connected = controlStatus == app.castpanel.net.ControlStatus.Connected

    LaunchedEffect(Unit) {
        state.refreshIptvMeta()
        state.loadIptv(append = false)
        while (true) {
            delay(10_000)
            state.refreshIptvMeta()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
    ) {
        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Live TV",
                style = MaterialTheme.typography.displaySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!paired || !connected) {
                Text(
                    text = if (!paired) "Not paired" else "Connecting…",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("Live groups", "Channels", "Movies", "Playlists").forEachIndexed { index, label ->
                val selected = section == index
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(
                            if (selected) MaterialTheme.colorScheme.onSurface
                            else MaterialTheme.colorScheme.surfaceVariant,
                        )
                        .clickable { section = index }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (selected) MaterialTheme.colorScheme.surface
                        else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Box(modifier = Modifier.weight(1f)) {
            when (section) {
                0 -> LiveGroupsSection(state)
                1 -> ChannelsSection(state, meta)
                2 -> MoviesSection(state)
                else -> PlaylistsSection(state, meta, onOpenRemote)
            }
        }
    }
}

@Composable
private fun FilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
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
private fun NowCard(
    now: IptvNow,
    onStop: () -> Unit,
    onVolume: (String) -> Unit,
    cecNotice: String?,
    mediaMode: Boolean = false,
    scaleState: ScaleState? = null,
    onZoomIn: (() -> Unit)? = null,
    onZoomOut: (() -> Unit)? = null,
    onZoomReset: (() -> Unit)? = null,
    onSourcePrev: (() -> Unit)? = null,
    onSourceNext: (() -> Unit)? = null,
    onAuto: ((Boolean) -> Unit)? = null,
    onSourceSelect: ((Int) -> Unit)? = null,
    onPlayerVolume: ((Int) -> Unit)? = null,
) {
    if (!now.active && now.message.isBlank()) return
    val haptic = LocalHapticFeedback.current
    var playerVolume by remember { mutableStateOf(100f) }
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        if (now.active) {
            Text(
                text = (if (mediaMode) "On TV: " else "Live on TV: ") + now.title.ifBlank { "TV" },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = when (now.state) {
                    "starting" -> "Starting on the TV…"
                    "playing" -> "Playing on the TV"
                    "error" -> "Stream failed on the TV"
                    else -> now.state
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (now.codecWarning.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = now.codecWarning,
                    style = MaterialTheme.typography.bodySmall,
                    color = AccentRed,
                )
            }
            if (now.state == "error" && now.message.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = now.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = AccentRed,
                )
            }
            if (!mediaMode && (onZoomIn != null || onZoomOut != null)) {
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Size ${scaleState?.effectivePercent ?: 100}%",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onZoomOut?.invoke() }) { Text("−") }
                    TextButton(onClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onZoomIn?.invoke() }) { Text("+") }
                    TextButton(onClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onZoomReset?.invoke() }) { Text("Reset") }
                }
            }
            if (!mediaMode && onAuto != null) {
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Auto switch",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (now.auto) "Moves to another stream if this one stops"
                            else "Manual source stays fixed",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = now.auto,
                        onCheckedChange = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onAuto(it)
                        },
                    )
                }
            }
            if (!mediaMode && now.sources.isNotEmpty() && onSourceSelect != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Stream quality",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    now.sources.forEach { opt ->
                        FilterChip(
                            label = opt.label,
                            selected = opt.index == now.sourceIndex,
                        ) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onSourceSelect(opt.index)
                        }
                    }
                }
            }
            if (!mediaMode && (now.sourceCount > 0 || now.source.isNotBlank())) {
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val label = if (now.sourceCount > 1)
                        "Source ${now.sourceIndex + 1}/${now.sourceCount}: ${now.source.ifBlank { "?" }}"
                    else
                        "Source: ${now.source.ifBlank { "?" }}"
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    if (now.sourceCount > 1) {
                        TextButton(onClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onSourcePrev?.invoke() },
                                   enabled = now.sourceIndex > 0) { Text("Prev") }
                        TextButton(onClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onSourceNext?.invoke() },
                                   enabled = now.sourceIndex < now.sourceCount - 1) { Text("Next") }
                    }
                }
            }
            if (onPlayerVolume != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Player volume ${playerVolume.roundToInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = playerVolume,
                    onValueChange = {
                        playerVolume = it
                        onPlayerVolume(it.roundToInt())
                    },
                    valueRange = 0f..100f,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onStop() }) { Text("Stop") }
                TextButton(onClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onVolume("volume_down") }) {
                    Icon(Icons.Filled.VolumeDown, contentDescription = "TV volume down", modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Vol −")
                }
                TextButton(onClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onVolume("volume_up") }) {
                    Icon(Icons.Filled.VolumeUp, contentDescription = "TV volume up", modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Vol +")
                }
                TextButton(onClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onVolume("mute") }) {
                    Icon(Icons.Filled.VolumeOff, contentDescription = "TV mute", modifier = Modifier.size(18.dp))
                }
            }
        } else {
            Text(
                text = now.message,
                style = MaterialTheme.typography.bodySmall,
                color = AccentRed,
            )
        }
        if (!cecNotice.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = cecNotice,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Spacer(Modifier.height(10.dp))
}

// Live TV sports hub: chip label -> channel-name query keyword.
// '|' means OR on the Pi (f1|formula matches "F1" or "Formula").
private val SPORT_FILTERS: List<Pair<String, String>> = listOf(
    "Cricket" to "cricket",
    "Football" to "football",
    "F1 / Racing" to "f1|formula",
    "Tennis" to "tennis",
    "Basketball" to "basketball",
    "Combat" to "ufc|boxing|wwe|fight",
)

private fun sportKeyword(label: String): String =
    SPORT_FILTERS.firstOrNull { it.first == label }?.second ?: ""

@Composable
private fun ChannelsSection(state: CastPanelState, meta: app.castpanel.net.IptvMeta?) {
    val items by state.iptvItems.collectAsState()
    val total by state.iptvTotal.collectAsState()
    val loading by state.iptvLoading.collectAsState()
    val error by state.iptvError.collectAsState()
    val filters by state.iptvFilters.collectAsState()
    val now by state.iptvNow.collectAsState()
    val cecNotice by state.cecNotice.collectAsState()
    var query by remember { mutableStateOf(filters.q) }
    // Selected sport chip; "" = none. Local UI state, saved across rotation.
    var activeSport by rememberSaveable { mutableStateOf("") }
    val hasRefresh = (meta?.lastRefreshSec ?: 0.0) > 0.0

    // Sport chips set the Pi query directly; mirror it back into the search box.
    LaunchedEffect(filters.q) {
        if (filters.q != query) query = filters.q
    }

    LaunchedEffect(query) {
        if (query != filters.q) {
            delay(350)
            state.setIptvQuery(query)
        }
    }

    val listState = rememberLazyListState()
    val nearEnd by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 4
        }
    }
    LaunchedEffect(nearEnd, items.size, total, loading) {
        if (nearEnd && !loading && items.size < total) {
            state.loadIptv(append = true)
        }
    }

    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        item(key = "now") {
            val scale by state.scaleState.collectAsState()
            LaunchedEffect(now?.state, now?.id) { state.refreshScale() }
            now?.let {
                NowCard(
                    now = it,
                    onStop = { state.stopIptv() },
                    onVolume = { act -> state.tvVolume(act) },
                    cecNotice = cecNotice,
                    scaleState = scale,
                    onZoomIn = { state.adjustScale("channel", 5) },
                    onZoomOut = { state.adjustScale("channel", -5) },
                    onZoomReset = { state.resetScale("channel") },
                    onSourcePrev = { state.prevSource() },
                    onSourceNext = { state.nextSource() },
                    onAuto = { state.setIptvAuto(it) },
                    onSourceSelect = { state.selectIptvSource(it) },
                    onPlayerVolume = { state.setPlayerVolume(it) },
                )
            }
        }
        item(key = "search") {
            OutlinedTextField(
                value = query,
                onValueChange = { typed ->
                    query = typed
                    // Typing your own search leaves the sport shortcut.
                    if (activeSport.isNotEmpty() && typed.trim() != sportKeyword(activeSport)) {
                        activeSport = ""
                    }
                },
                label = { Text("Search channels") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
        }
        item(key = "filters") {
            val cats = meta?.categories.orEmpty().take(16)
            val countries = meta?.countries.orEmpty().take(14)
            val langs = meta?.languages.orEmpty().take(10)
            // ---- Sports hub quick filters (above the category chips) ----
            val sportsOn = "sports" in filters.categories
            Text(
                text = "Live sports \u2014 pick a sport to filter free IPTV channels",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip("All sports", activeSport.isEmpty() && sportsOn) {
                    if (activeSport.isNotEmpty()) {
                        // Leaving a sport: drop its keyword query, keep Sports on.
                        activeSport = ""
                        state.setIptvQuery("")
                        if (!sportsOn) state.toggleIptvCategory("sports")
                    } else {
                        state.toggleIptvCategory("sports")
                    }
                }
                SPORT_FILTERS.forEach { (label, keyword) ->
                    FilterChip(label, activeSport == label) {
                        if (activeSport == label) {
                            // Tapping the active sport again clears only the query.
                            activeSport = ""
                            state.setIptvQuery("")
                        } else {
                            activeSport = label
                            if (!sportsOn) state.toggleIptvCategory("sports")
                            state.setIptvQuery(keyword)
                        }
                    }
                }
                if (filters.q.trim().equals("cricket", ignoreCase = true)) {
                    FilterChip("India", "IN" in filters.countries) {
                        state.toggleIptvCountry("IN")
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            // ---- Category / country / language chips ----
            if (cats.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChip("My TV", filters.my) { state.toggleIptvMy() }
                    cats.forEach { f: IptvFacet ->
                        FilterChip("${f.name} ${f.count}", f.id in filters.categories) {
                            state.toggleIptvCategory(f.id)
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
            if (countries.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    countries.forEach { f: IptvFacet ->
                        FilterChip(f.name, f.id in filters.countries) {
                            state.toggleIptvCountry(f.id)
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
            if (langs.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    langs.forEach { f: IptvFacet ->
                        FilterChip(f.name, f.id in filters.languages) {
                            state.toggleIptvLanguage(f.id)
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
            val active = filters.countries.isNotEmpty() || filters.categories.isNotEmpty() ||
                filters.languages.isNotEmpty() || filters.my
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (active) "$total channels match" else "$total channels",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (active) {
                    TextButton(onClick = { state.clearIptvFilters() }) { Text("Clear filters") }
                }
            }
            if (meta?.refreshing == true) {
                Text(
                    text = "Updating the channel list from iptv-org…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (!hasRefresh && meta != null) {
                Text(
                    text = "Channel list is still loading on the TV. Check again in a moment.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (!meta?.lastError.isNullOrBlank()) {
                Text(
                    text = "Last update failed: ${meta?.lastError}. Old list is still in use.",
                    style = MaterialTheme.typography.bodySmall,
                    color = AccentRed,
                )
            }
            Spacer(Modifier.height(4.dp))
        }
        if (error != null) {
            item(key = "error") {
                Text(
                    text = error ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = AccentRed,
                )
                Spacer(Modifier.height(6.dp))
            }
        }
        if (items.isEmpty() && !loading) {
            item(key = "empty") {
                Text(
                    text = if (pairedHint(meta) ) "No channels match these filters."
                    else "The TV has no channels yet. Pull to refresh or add an M3U playlist.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(items, key = { it.id }) { ch ->
            ChannelRow(channel = ch, onPlay = { state.playIptv(ch) }, onStar = { state.toggleMyTv(ch) })
        }
        item(key = "footer") {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    loading -> CircularProgressIndicator(modifier = Modifier.size(26.dp))
                    items.size < total -> TextButton(onClick = { state.loadIptv(append = true) }) {
                        Text("Load more (${items.size} of $total)")
                    }
                    else -> Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}

private fun pairedHint(meta: app.castpanel.net.IptvMeta?): Boolean =
    (meta?.channelCount ?: 0) > 0

@Composable
private fun ChannelRow(
    channel: app.castpanel.net.IptvChannel,
    onPlay: () -> Unit,
    onStar: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onPlay() })
            .padding(horizontal = 4.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (channel.isMy) Icons.Filled.Star else Icons.Filled.StarBorder,
            contentDescription = if (channel.isMy) "Remove from My TV" else "Add to My TV",
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .clickable(onClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onStar() })
                .padding(6.dp),
        )
        Spacer(Modifier.width(8.dp))
        ChannelLogo(
            url = channel.logo,
            name = channel.name,
            size = 40.dp,
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = channel.name,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = buildList {
                if (channel.countryName.isNotBlank()) add(channel.countryName)
                if (channel.group.isNotBlank()) add(channel.group)
                else channel.categories.take(2).forEach { add(it.replace("-", " ")) }
                add("${channel.streamCount} stream(s)")
            }.joinToString(" · ")
            Text(
                text = sub,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            imageVector = Icons.Filled.PlayArrow,
            contentDescription = "Play on TV",
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(34.dp),
        )
    }
}

@Composable
private fun MoviesSection(state: CastPanelState) {
    val haptic = LocalHapticFeedback.current
    val listing by state.mediaListing.collectAsState()
    val mediaError by state.mediaError.collectAsState()
    val mediaNow by state.mediaNow.collectAsState()
    val cecNotice by state.cecNotice.collectAsState()
    var dir by remember { mutableStateOf("") }
    var newRoot by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        state.refreshMedia("")
    }

    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item(key = "now") {
            mediaNow?.let {
                NowCard(
                    now = it,
                    onStop = { state.stopMedia() },
                    onVolume = { act -> state.tvVolume(act) },
                    cecNotice = cecNotice,
                    mediaMode = true,
                    onPlayerVolume = { state.setPlayerVolume(it) },
                )
            }
        }
        item(key = "path") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (dir.isBlank()) "Media folder" else dir,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row {
                    if (dir.isNotBlank()) {
                        TextButton(onClick = {
                            dir = dir.substringBeforeLast('/', "")
                            state.refreshMedia(dir)
                        }) {
                            Icon(Icons.Filled.ArrowBack, contentDescription = "Up", modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(2.dp))
                            Text("Up")
                        }
                    }
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "Reload folder",
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .clickable { state.refreshMedia(dir) }
                            .padding(7.dp),
                    )
                }
            }
            if (mediaError != null) {
                Text(
                    text = mediaError ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = AccentRed,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Folder: ${listing?.root ?: ""}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = newRoot,
                    onValueChange = { newRoot = it },
                    label = { Text("New folder path on the TV") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (newRoot.isNotBlank()) state.setMediaRoot(newRoot.trim())
                }) { Text("Set") }
            }
            Spacer(Modifier.height(4.dp))
        }
        val items = listing?.items.orEmpty()
        if (items.isEmpty()) {
            item(key = "empty") {
                Text(
                    text = "No video files in this folder. Put files on the TV in /var/lib/castpanel/media (USB or scp).",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(items, key = { it.path }) { entry ->
            var showRename by remember { mutableStateOf(false) }
            var newName by remember { mutableStateOf(entry.name) }
            if (showRename) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { showRename = false },
                    title = { Text("Rename") },
                    text = {
                        OutlinedTextField(
                            value = newName,
                            onValueChange = { newName = it },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            state.renameMedia(entry, newName)
                            showRename = false
                        }) { Text("OK") }
                    },
                    dismissButton = {
                        TextButton(onClick = { showRename = false }) { Text("Cancel") }
                    },
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (entry.isDir) {
                            dir = entry.path
                            state.refreshMedia(dir)
                        } else {
                            state.playMedia(entry)
                        }
                    }
                    .padding(horizontal = 4.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (entry.isDir) Icons.Filled.Folder else Icons.Filled.Movie,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.name,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!entry.isDir) {
                        Text(
                            text = "%.1f MB".format(entry.size / 1048576.0),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (!entry.isDir) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = "Play on TV",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(34.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Icon(
                    imageVector = Icons.Filled.Edit,
                    contentDescription = "Rename",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(24.dp)
                        .clickable { haptic.performHapticFeedback(HapticFeedbackType.LongPress); showRename = true },
                )
                Spacer(Modifier.width(6.dp))
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = "Delete",
                    tint = AccentRed,
                    modifier = Modifier
                        .size(24.dp)
                        .clickable { haptic.performHapticFeedback(HapticFeedbackType.LongPress); state.deleteMedia(entry) },
                )
            }
        }
        item(key = "footer") { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun PlaylistsSection(
    state: CastPanelState,
    meta: app.castpanel.net.IptvMeta?,
    onOpenRemote: () -> Unit,
) {
    val busy by state.playlistBusy.collectAsState()
    val message by state.playlistMessage.collectAsState()
    val cecNotice by state.cecNotice.collectAsState()
    var url by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }

    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item(key = "add") {
            Text(
                text = "M3U playlists",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Add any M3U / M3U8 playlist link. The TV reads it (group, logo, user-agent and referrer headers) and lists its channels with the built-in ones.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Playlist URL (https://…)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Name (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            SquirclePill(
                text = if (busy) "Adding playlist…" else "Add playlist",
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy && url.isNotBlank(),
                onClick = { state.addM3u(url, name) },
            )
            if (message != null) {
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = message ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (message!!.startsWith("Playlist added")) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else AccentRed,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { state.clearPlaylistMessage() }) { Text("OK") }
                }
            }
            Spacer(Modifier.height(14.dp))
        }
        item(key = "list_title") {
            Text(
                text = "Sources",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(4.dp))
        }
        val sources = meta?.sources.orEmpty()
        items(sources, key = { it.source }) { src ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = src.name,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${src.channels} channel(s)" +
                            if (src.url.isNotBlank()) " · ${src.url}" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (src.kind != "builtin") {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = "Remove playlist",
                        tint = AccentRed,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .clickable(enabled = !busy) { state.removeSource(src.source) }
                            .padding(6.dp),
                    )
                }
            }
        }
        if (sources.size <= 1) {
            item(key = "no_sources") {
                Text(
                    text = "Only the built-in iptv-org list is active. It updates once a day.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item(key = "tv") {
            Spacer(Modifier.height(18.dp))
            Text(
                text = "TV remote",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Volume goes through the HDMI cable (CEC). If the TV does not answer, the TV player volume is used instead.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            SquirclePill(
                text = "Open full remote",
                modifier = Modifier.fillMaxWidth(),
                onClick = onOpenRemote,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SquirclePill(
                    text = "Vol −",
                    style = PillStyle.Secondary,
                    modifier = Modifier.weight(1f),
                    onClick = { state.tvVolume("volume_down") },
                )
                SquirclePill(
                    text = "Vol +",
                    style = PillStyle.Secondary,
                    modifier = Modifier.weight(1f),
                    onClick = { state.tvVolume("volume_up") },
                )
                SquirclePill(
                    text = "Mute",
                    style = PillStyle.Secondary,
                    modifier = Modifier.weight(1f),
                    onClick = { state.tvVolume("mute") },
                )
            }
            if (!cecNotice.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = cecNotice ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(14.dp))
            val lr = meta?.lastRefreshSec
            if (lr != null && lr > 0) {
                val fmt = SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault())
                Text(
                    text = "Channel list updated: " + fmt.format(Date((lr * 1000).toLong())),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(6.dp))
            SquirclePill(
                text = if (meta?.refreshing == true) "Updating…" else "Update channel list now",
                style = PillStyle.Secondary,
                modifier = Modifier.fillMaxWidth(),
                enabled = meta?.refreshing != true,
                onClick = { state.refreshIptvCatalogue() },
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}
