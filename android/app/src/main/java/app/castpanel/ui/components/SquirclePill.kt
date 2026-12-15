package app.castpanel.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.castpanel.ui.theme.PillShape

enum class PillStyle { Primary, Secondary, Destructive }

/**
 * Fully-rounded (50%) pill button (PLAN.md §4.1).
 * Primary = white fill, black text. Secondary = transparent + 1 dp outline.
 * Destructive uses the accent red fill.
 */
@Composable
fun SquirclePill(
    text: String,
    modifier: Modifier = Modifier,
    style: PillStyle = PillStyle.Primary,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val container: Color
    val label: Color
    when (style) {
        PillStyle.Primary -> {
            if (enabled) {
                container = scheme.onSurface
                label = scheme.surface
            } else {
                container = scheme.surfaceVariant
                label = scheme.onSurfaceVariant
            }
        }
        PillStyle.Secondary -> {
            container = Color.Transparent
            label = scheme.onSurface
        }
        PillStyle.Destructive -> {
            container = scheme.error
            label = scheme.onError
        }
    }
    var pillModifier = modifier
        .clip(PillShape)
        .background(container)
        .heightIn(min = 52.dp)
    if (style == PillStyle.Secondary) {
        pillModifier = pillModifier.border(1.dp, scheme.outline, PillShape)
    }
    pillModifier = pillModifier
        .alpha(if (style == PillStyle.Primary || enabled) 1f else 0.5f)
        .clickable(enabled = enabled, onClick = onClick)
        .padding(horizontal = 24.dp, vertical = 14.dp)

    Box(modifier = pillModifier, contentAlignment = Alignment.Center) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
            color = label,
        )
    }
}
