package app.castpanel.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import app.castpanel.ui.theme.PillShape

/** Casting lanes from PLAN.md §6. Auto is the default (§4.3 S1). */
enum class CastLaneUi(val label: String, val chipLabel: String) {
    Auto("Auto (best lane)", "Auto"),
    Audio("Audio casting", "Audio"),
    App("Screen/app casting", "Casting"),
    Link("Link casting", "Link"),
}

/** Lane selector: one button per lane, one click to switch. */
@Composable
fun LaneChip(
    selected: CastLaneUi,
    onSelected: (CastLaneUi) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CastLaneUi.entries.forEach { lane ->
            val isSelected = lane == selected
            Text(
                text = lane.chipLabel,
                style = MaterialTheme.typography.labelLarge,
                color = if (isSelected) MaterialTheme.colorScheme.onPrimary
                else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .clip(PillShape)
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant
                    )
                    .border(1.dp, MaterialTheme.colorScheme.outline, PillShape)
                    .clickable { onSelected(lane) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}
