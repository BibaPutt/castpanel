package app.castpanel.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import app.castpanel.ui.theme.AccentRed
import app.castpanel.ui.theme.ReadyNeutral
import app.castpanel.ui.theme.rememberReducedMotion

/** Red pulsing dot shown only while actually casting (PLAN.md §4.2). */
@Composable
fun LiveDot(modifier: Modifier = Modifier) {
    val reducedMotion = rememberReducedMotion()
    val alpha = if (reducedMotion) {
        1f
    } else {
        val transition = rememberInfiniteTransition(label = "liveDot")
        val animated by transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "liveDotAlpha",
        )
        animated
    }
    Box(
        modifier = modifier
            .size(9.dp)
            .alpha(alpha)
            .clip(CircleShape)
            .background(AccentRed),
    )
}

enum class ReceiverState { Ready, Offline, Casting }

/**
 * BitChord "Recents" row style: rounded-square thumb (Tv glyph), medium
 * white title, grey subtitle, grey trailing detail. The dot before the
 * title is neutral white when ready, red-pulsing only while casting, and
 * a hollow grey ring when offline (M1 gate: neutral ready dot, no green).
 * [selected] lifts the row onto a SurfaceVariant rounded container.
 */
@Composable
fun ReceiverChip(
    name: String,
    state: ReceiverState,
    modifier: Modifier = Modifier,
    latencyMs: Int? = null,
    statusText: String? = null,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    var rowModifier = modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(20.dp))
    if (selected) {
        rowModifier = rowModifier
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(20.dp))
    }
    if (onClick != null) {
        rowModifier = rowModifier.clickable(onClick = onClick)
    }
    Row(
        modifier = rowModifier.padding(horizontal = 4.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Tv,
                contentDescription = null,
                tint = if (state == ReceiverState.Offline) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                modifier = Modifier.size(26.dp),
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when (state) {
                    ReceiverState.Casting -> LiveDot()
                    ReceiverState.Ready -> Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(ReadyNeutral),
                    )
                    ReceiverState.Offline -> Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .border(1.5.dp, MaterialTheme.colorScheme.onSurfaceVariant, CircleShape),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(0.dp))
            Text(
                text = statusText ?: when (state) {
                    ReceiverState.Ready -> "Ready"
                    ReceiverState.Offline -> "Offline"
                    ReceiverState.Casting -> "Casting"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        if (latencyMs != null && state != ReceiverState.Offline) {
            Text(
                text = "$latencyMs ms",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
