package app.castpanel.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import app.castpanel.ui.theme.CardShape

/**
 * PLAN.md §4.1: cards are SurfaceVariant at 60% alpha, 24 dp corner radius,
 * 1 dp Outline border. Pass [onClick] null for a non-interactive card.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    // 60% applies to the card surface color only — Modifier.alpha would
    // also fade the text inside (contrast rule, PLAN.md §4.1).
    var cardModifier = modifier
        .clip(CardShape)
        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
        .border(1.dp, MaterialTheme.colorScheme.outline, CardShape)
    if (onClick != null) {
        cardModifier = cardModifier.clickable(onClick = onClick)
    }
    Box(modifier = cardModifier) {
        Column(
            modifier = Modifier.padding(16.dp),
            content = content,
        )
    }
}
