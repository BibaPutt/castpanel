package app.castpanel.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.castpanel.ui.PiNow
import app.castpanel.ui.WatchStatusUi
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Transport controls in the BitChord player style: huge plain white glyphs,
 * no filled circles (PLAN.md §4.2 component, visual reference = BitChord
 * now-playing screen reimplemented, not copied).
 */
@Composable
fun TransportBar(
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
    // WH018 A1: controls disable (never dead-click) with no live session.
    enabled: Boolean = true,
    onPlayPause: () -> Unit = {},
    onPrevious: () -> Unit = {},
    onNext: () -> Unit = {},
) {
    Row(
        modifier = modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.35f),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TransportGlyph(Icons.Filled.SkipPrevious, "Previous", 42.dp, onPrevious, enabled)
        TransportGlyph(
            imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
            description = if (isPlaying) "Pause" else "Play",
            size = 72.dp,
            onClick = onPlayPause,
            enabled = enabled,
        )
        TransportGlyph(Icons.Filled.SkipNext, "Next", 42.dp, onNext, enabled)
    }
}

@Composable
private fun TransportGlyph(
    imageVector: ImageVector,
    description: String,
    size: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Box(
        modifier = Modifier
            .size(size + 16.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = imageVector,
            contentDescription = description,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(size),
        )
    }
}

// WH025: BitChord-style player bar for a Watch session on the Pi.
// Every value renders from the Pi's watch.status (WH015 \u00a73); a null
// status (not synced yet) disables the bar rather than guessing.
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WatchTransportBar(
    status: WatchStatusUi?,
    modifier: Modifier = Modifier,
    onPlayPause: () -> Unit = {},
    onSkipBack: () -> Unit = {},
    onSkipForward: () -> Unit = {},
    onSeekTo: (Double) -> Unit = {},
    onSelectSpeed: (Float) -> Unit = {},
    onSelectCaption: (Int?) -> Unit = {},
    onSelectAudio: (Int) -> Unit = {},
    onVolume: (Int) -> Unit = {},
) {
    val enabled = status != null
    var scrubbing by remember { mutableStateOf<Float?>(null) }
    var volume by remember { mutableStateOf(100f) }
    val dur = status?.durationSec?.toFloat() ?: 0f
    val posShown = scrubbing ?: (status?.positionSec?.toFloat() ?: 0f)
    val kind = status?.kind ?: PiNow.KIND_LINK
    val isLive = status?.isLive == true || kind == PiNow.KIND_IPTV
    // Multi-phone sync: seek only when the Pi says the stream is seekable.
    // Live TV, screen mirror, music cast and ambient never get a seek bar.
    val canSeek = enabled && status?.canSeek == true && !isLive && dur > 0f
    val canSpeed = enabled && status?.canSpeed == true &&
        (kind == PiNow.KIND_LINK || kind == PiNow.KIND_YOUTUBE)
    val showTracks = enabled &&
        (kind == PiNow.KIND_LINK || kind == PiNow.KIND_YOUTUBE || kind == PiNow.KIND_IPTV)
    val canPause = enabled && status?.canPause != false
    Column(
        modifier = modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.35f),
    ) {
        if (isLive) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "LIVE",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                if (status?.title?.isNotBlank() == true) {
                    Text(
                        text = status.title,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(start = 12.dp),
                    )
                }
            }
        } else if (status?.positionSec != null || dur > 0f) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = fmtWatchSec(posShown.toDouble()),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (dur > 0f) fmtWatchSec(dur.toDouble()) else "",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (canSeek) {
            Slider(
                value = posShown.coerceIn(0f, dur),
                onValueChange = { scrubbing = it },
                onValueChangeFinished = {
                    scrubbing?.let { onSeekTo(it.toDouble()) }
                    scrubbing = null
                },
                valueRange = 0f..dur,
                enabled = true,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (canSeek) {
                TransportGlyph(Icons.Filled.Replay10, "Back 10 seconds", 42.dp, onSkipBack, enabled)
            }
            TransportGlyph(
                imageVector = if (status?.paused == false) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                description = if (status?.paused == false) "Pause" else "Play",
                size = 72.dp,
                onClick = onPlayPause,
                enabled = canPause,
            )
            if (canSeek) {
                TransportGlyph(Icons.Filled.Forward10, "Forward 10 seconds", 42.dp, onSkipForward, enabled)
            }
        }
        val subTracks = status?.subtitles.orEmpty()
        val audioTracks = status?.audioTracks.orEmpty()
        val selectedSub = subTracks.firstOrNull { it.id == status?.sid }
        val captionValue = when {
            status?.sid == null -> "Off"
            selectedSub != null -> selectedSub.label
            else -> "Track ${status?.sid}"
        }
        val selectedAudio = audioTracks.firstOrNull { it.id == status?.aid }
            ?: audioTracks.firstOrNull { it.selected }
        val captionOptions = buildList<Pair<Int, String>> {
            add(-1 to "Off")
            subTracks.forEach { add(it.id to it.label) }
        }
        val audioOptions = audioTracks.map { it.id to it.label }
        if (canSpeed || showTracks) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalArrangement = Arrangement.Center,
            ) {
                if (canSpeed) {
                    WatchSpeedDropdown(
                        speed = status?.speed ?: 1f,
                        enabled = canSpeed,
                        onPick = onSelectSpeed,
                    )
                }
                if (showTracks) {
                    TrackDropdown(
                        title = "Captions",
                        value = captionValue,
                        active = status?.sid != null,
                        enabled = enabled,
                        options = captionOptions,
                        currentId = status?.sid ?: -1,
                        emptyNote = if (subTracks.isEmpty()) "No captions offered by this stream" else null,
                        onPick = { id -> onSelectCaption(if (id < 0) null else id) },
                    )
                    TrackDropdown(
                        title = "Audio",
                        value = selectedAudio?.label ?: "Default",
                        active = selectedAudio != null,
                        enabled = enabled,
                        options = audioOptions,
                        currentId = selectedAudio?.id,
                        emptyNote = if (audioTracks.isEmpty()) "No selectable audio tracks" else null,
                        onPick = { id -> if (id > 0) onSelectAudio(id) },
                    )
                }
            }
        }
        if (status?.canVolume != false) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Filled.VolumeUp,
                    contentDescription = "TV volume",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
                Slider(
                    value = volume,
                    onValueChange = { volume = it },
                    onValueChangeFinished = { onVolume(volume.toInt()) },
                    valueRange = 0f..100f,
                    enabled = enabled,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
            }
        }
    }
}

/** Manual playback-speed picker for the TV (any of these values is sent as-is). */
private val WATCH_SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

@Composable
private fun WatchSpeedDropdown(speed: Float, enabled: Boolean, onPick: (Float) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val changed = kotlin.math.abs(speed - 1f) > 0.01f
    Box {
        TextButton(
            onClick = { open = true },
            enabled = enabled,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Text(
                text = "Speed: ${fmtWatchSpeed(speed)}\u00d7",
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                softWrap = false,
                color = if (changed) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface,
            )
            Icon(
                imageVector = Icons.Filled.ArrowDropDown,
                contentDescription = "Choose playback speed",
                tint = if (changed) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(20.dp),
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            WATCH_SPEEDS.forEach { s ->
                val selected = kotlin.math.abs(s - speed) < 0.01f
                DropdownMenuItem(
                    text = { Text("${fmtWatchSpeed(s)}\u00d7") },
                    leadingIcon = if (selected) {
                        {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = "Selected",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    } else null,
                    onClick = {
                        open = false
                        onPick(s)
                    },
                )
            }
        }
    }
}

@Composable
private fun TrackDropdown(
    title: String,
    value: String,
    active: Boolean,
    enabled: Boolean,
    options: List<Pair<Int, String>>,
    currentId: Int?,
    emptyNote: String?,
    onPick: (Int) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(
            onClick = { open = true },
            enabled = enabled,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Text(
                text = "$title: $value",
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                color = if (active) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.widthIn(max = 168.dp),
            )
            Icon(
                imageVector = Icons.Filled.ArrowDropDown,
                contentDescription = "Choose $title",
                tint = if (active) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (id, label) ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = label,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = if (id == currentId) {
                        {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = "Selected",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    } else null,
                    onClick = {
                        open = false
                        onPick(id)
                    },
                )
            }
            if (emptyNote != null) {
                DropdownMenuItem(
                    text = { Text(emptyNote, style = MaterialTheme.typography.bodySmall) },
                    enabled = false,
                    onClick = {},
                )
            }
        }
    }
}

private fun fmtWatchSec(sec: Double): String {
    val total = sec.toLong().coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

private fun fmtWatchSpeed(v: Float): String =
    if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()
