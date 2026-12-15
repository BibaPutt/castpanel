package app.castpanel.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import app.castpanel.net.ControlStatus
import app.castpanel.ui.CastPanelState
import app.castpanel.ui.components.GlassCard
import app.castpanel.ui.components.PillStyle
import app.castpanel.ui.components.SquirclePill
import app.castpanel.ui.components.StatRow
import android.content.Intent
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * S4 — Settings (PLAN.md §4.3). BitChord styling: pill segmented controls
 * (dark container, lighter selected segment), icon-tile rows inside the
 * surface-alpha cards. Receiver/connection rows are live (M1); quality and
 * playback choices persist locally until the M2+ settings store lands.
 * Scroll content ends with clear space above the floating nav insets.
 */
@Composable
fun SettingsScreen(
    state: CastPanelState,
    modifier: Modifier = Modifier,
) {
    val audioBitrate by state.audioBitrateKbps.collectAsState()
    var videoCap by remember { mutableStateOf(6) }
    var keepScreenOn by remember { mutableStateOf(false) }
    var diagnostics by remember { mutableStateOf(false) }
    var manualMode by remember { mutableStateOf(false) }

    val rows by state.rows.collectAsState()
    val controlStatus by state.controlStatus.collectAsState()
    val rttMs by state.lastRttMs.collectAsState()
    val pairedRow = rows.firstOrNull { it.paired }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
    ) {
        Spacer(Modifier.height(18.dp))
        Text(
            text = "Settings",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(22.dp))

        SectionTitle("Receiver")
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            SettingRow(
                icon = Icons.Filled.Tv,
                title = pairedRow?.name ?: "Not paired",
                subtitle = if (pairedRow != null) {
                    if (manualMode) "Manual IP" else "Auto · ${pairedRow.host}"
                } else {
                    "Pair a receiver from the Receivers tab"
                },
            )
            Spacer(Modifier.height(14.dp))
            SegmentedRow(
                options = listOf("Auto", "Manual IP"),
                selected = if (manualMode) "Manual IP" else "Auto",
                onSelected = { manualMode = it == "Manual IP" },
            )
            Spacer(Modifier.height(14.dp))
            SquirclePill(
                text = if (pairedRow != null) "Reset pairing token" else "No paired receiver",
                style = PillStyle.Secondary,
                enabled = pairedRow != null,
                modifier = Modifier.fillMaxWidth(),
                onClick = state::forget,
            )
        }

        Spacer(Modifier.height(24.dp))
        SectionTitle("Quality")
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Filled.GraphicEq)
                Spacer(Modifier.width(12.dp))
                Text(
                    text = "Audio bitrate",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(Modifier.height(12.dp))
            SegmentedRow(
                options = listOf("96 kbps", "128 kbps", "192 kbps"),
                selected = "$audioBitrate kbps",
                onSelected = { state.setAudioBitrate(it.removeSuffix(" kbps").toInt()) },
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Applies to the AAC encoder (live while casting).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(18.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Filled.Cast)
                Spacer(Modifier.width(12.dp))
                Text(
                    text = "Video bitrate cap",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(Modifier.height(12.dp))
            SegmentedRow(
                options = listOf("4 Mbit/s", "6 Mbit/s", "8 Mbit/s"),
                selected = "$videoCap Mbit/s",
                onSelected = { videoCap = it.removeSuffix(" Mbit/s").toInt() },
            )
        }

        Spacer(Modifier.height(24.dp))
        SectionTitle("Playback")
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            SettingSwitchRow(
                icon = Icons.Filled.Tv,
                title = "Keep screen on",
                subtitle = "Lane C (app capture) only",
                checked = keepScreenOn,
                onCheckedChange = { keepScreenOn = it },
            )
        }

        Spacer(Modifier.height(24.dp))
        // WH018 B1/B2: per-app whitelist — only these apps' audio is
        // captured to the TV; everything else stays on the phone.
        SectionTitle("Cast these apps only")
        val whitelist by state.whitelist.collectAsState()
        val mutePhone by state.mutePhoneMedia.collectAsState()
        val settingsContext = LocalContext.current
        var appQuery by remember { mutableStateOf("") }
        var launchableApps by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
        LaunchedEffect(Unit) {
            launchableApps = withContext(Dispatchers.Default) {
                val pm = settingsContext.packageManager
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                runCatching {
                    pm.queryIntentActivities(intent, 0).mapNotNull { ri ->
                        val pkg = ri.activityInfo.packageName
                        if (pkg == settingsContext.packageName) null
                        else pkg to ri.loadLabel(pm).toString()
                    }.distinctBy { it.first }.sortedBy { it.second.lowercase() }
                }.getOrDefault(emptyList())
            }
        }
        Text(
            text = "Only audio from ticked apps goes to the TV. Everything else — Instagram reels, games, calls — stays on this phone exactly as before. Changing this while casting restarts capture.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = appQuery,
            onValueChange = { appQuery = it },
            label = { Text("Search apps") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        if (whitelist.isEmpty()) {
            Text(
                text = "Pick at least one app to cast",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Spacer(Modifier.height(8.dp))
        }
        launchableApps
            .filter {
                appQuery.isBlank() ||
                    it.second.contains(appQuery, ignoreCase = true) ||
                    it.first.contains(appQuery, ignoreCase = true)
            }
            .take(60)
            .forEach { (pkg, label) ->
                SettingSwitchRow(
                    icon = Icons.Filled.Apps,
                    title = label,
                    subtitle = pkg,
                    checked = pkg in whitelist,
                    onCheckedChange = { included -> state.setWhitelistPackage(pkg, included) },
                )
                Spacer(Modifier.height(6.dp))
            }
        Spacer(Modifier.height(6.dp))
        SettingSwitchRow(
            icon = Icons.Filled.VolumeOff,
            title = "Mute phone media while casting (all apps)",
            subtitle = "Mutes the whole media stream on this phone while casting",
            checked = mutePhone,
            onCheckedChange = { state.setMutePhoneMedia(it) },
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Android cannot mute a single app. While casting, a whitelisted app's sound may also play on the phone unless the toggle above is on. Per-app phone muting is not possible without root.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SectionTitle("Diagnostics")
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            SettingSwitchRow(
                icon = Icons.Filled.Insights,
                title = "Diagnostics",
                subtitle = "Show lane, codec, bitrate and RTT",
                checked = diagnostics,
                onCheckedChange = { diagnostics = it },
            )
            if (diagnostics) {
                Spacer(Modifier.height(14.dp))
                StatRow(label = "Lane", value = "— (not casting)")
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Receiver",
                    value = pairedRow?.name ?: "None paired",
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Control",
                    value = when (controlStatus) {
                        ControlStatus.Connected -> "Connected" +
                            (rttMs?.let { " · $it ms" } ?: "")
                        ControlStatus.Connecting -> "Connecting…"
                        ControlStatus.Disconnected -> "Disconnected"
                    },
                )
                Spacer(Modifier.height(8.dp))
                StatRow(label = "Control port", value = "8787")
            }
        }

        Spacer(Modifier.height(24.dp))
        SectionTitle("About")
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            StatRow(label = "CastPanel", value = "0.3.0 (M2)")
            Spacer(Modifier.height(8.dp))
            StatRow(label = "Max stream", value = "H.264 1080p30")
        }

        // Clearance so the last card can scroll fully above the nav insets.
        Spacer(Modifier.height(36.dp))
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.headlineSmall,
        color = MaterialTheme.colorScheme.onSurface,
    )
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun IconTile(icon: ImageVector) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF2A2A2C)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun SettingRow(icon: ImageVector, title: String, subtitle: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconTile(icon)
        Spacer(Modifier.width(12.dp))
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SettingSwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            IconTile(icon)
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.surface,
                checkedTrackColor = MaterialTheme.colorScheme.onSurface,
                uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
        )
    }
}

/** BitChord segmented control: dark pill track, lighter selected segment. */
@Composable
private fun SegmentedRow(
    options: List<String>,
    selected: String,
    onSelected: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(Color(0xFF1B1B1D))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(CircleShape)
                    .background(if (isSelected) Color(0xFF45454A) else Color.Transparent)
                    .clickable { onSelected(option) }
                    .padding(vertical = 11.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = option,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}
