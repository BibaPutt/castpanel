package app.castpanel.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.VolumeUp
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
import app.castpanel.ui.WatchStatusUi
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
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
@Composable
fun WatchTransportBar(
    status: WatchStatusUi?,
    modifier: Modifier = Modifier,
    onPlayPause: () -> Unit = {},
    onSkipBack: () -> Unit = {},
    onSkipForward: () -> Unit = {},
    onSeekTo: (Double) -> Unit = {},
    onCycleSpeed: () -> Unit = {},
    onToggleCaptions: () -> Unit = {},
    onVolume: (Int) -> Unit = {},
) {
    val enabled = status != null
    var scrubbing by remember { mutableStateOf<Float?>(null) }
    var volume by remember { mutableStateOf(100f) }
    val dur = status?.durationSec?.toFloat() ?: 0f
    val posShown = scrubbing ?: (status?.positionSec?.toFloat() ?: 0f)
    Column(
        modifier = modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.35f),
    ) {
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
                text = fmtWatchSec(dur.toDouble()),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = posShown.coerceIn(0f, if (dur > 0f) dur else 1f),
            onValueChange = { scrubbing = it },
            onValueChangeFinished = {
                scrubbing?.let { onSeekTo(it.toDouble()) }
                scrubbing = null
            },
            valueRange = 0f..(if (dur > 0f) dur else 1f),
            enabled = enabled,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TransportGlyph(Icons.Filled.Replay10, "Back 10 seconds", 42.dp, onSkipBack, enabled)
            TransportGlyph(
                imageVector = if (status?.paused == false) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                description = if (status?.paused == false) "Pause" else "Play",
                size = 72.dp,
                onClick = onPlayPause,
                enabled = enabled,
            )
            TransportGlyph(Icons.Filled.Forward10, "Forward 10 seconds", 42.dp, onSkipForward, enabled)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onCycleSpeed, enabled = enabled) {
                Text(
                    text = "${fmtWatchSpeed(status?.speed ?: 1f)}\u00d7",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            TextButton(onClick = onToggleCaptions, enabled = enabled) {
                Text(
                    text = "CC",
                    style = MaterialTheme.typography.titleMedium,
                    color = if (status?.sid != null) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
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

private fun fmtWatchSec(sec: Double): String {
    val total = sec.toLong().coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

private fun fmtWatchSpeed(v: Float): String =
    if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()
