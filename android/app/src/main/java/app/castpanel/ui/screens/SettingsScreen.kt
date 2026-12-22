package app.castpanel.ui.screens

import androidx.compose.foundation.Image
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
import androidx.compose.material.icons.filled.Headset
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lightbulb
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import app.castpanel.capture.AudioCaptureState
import app.castpanel.capture.VideoCaptureState
import app.castpanel.compat.DeviceCompat
import app.castpanel.net.ControlStatus
import app.castpanel.ui.CastPanelState
import app.castpanel.ui.LinkUiState
import app.castpanel.ui.components.GlassCard
import app.castpanel.ui.components.PillStyle
import app.castpanel.ui.components.SquirclePill
import app.castpanel.ui.components.StatRow
import android.content.Intent
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    onOpenPhotos: () -> Unit = {},
    onOpenLedPanel: () -> Unit = {},
) {
    val audioBitrate by state.audioBitrateKbps.collectAsState()
    val videoStatsOverlay by state.videoStatsOverlay.collectAsState()
    var videoCap by remember { mutableStateOf(6) }
    var keepScreenOn by remember { mutableStateOf(false) }
    var diagnostics by remember { mutableStateOf(false) }
    var manualMode by remember { mutableStateOf(false) }

    val rows by state.rows.collectAsState()
    val controlStatus by state.controlStatus.collectAsState()
    val rttMs by state.lastRttMs.collectAsState()
    val pairedRow = rows.firstOrNull { it.paired }
    val audioCasting by AudioCaptureState.casting.collectAsState()
    val audioLive by AudioCaptureState.live.collectAsState()
    val audioPackets by AudioCaptureState.packetsSent.collectAsState()
    val videoCasting by VideoCaptureState.casting.collectAsState()
    val videoLive by VideoCaptureState.live.collectAsState()
    val videoFrames by VideoCaptureState.packetsSent.collectAsState()
    val videoWidth by VideoCaptureState.width.collectAsState()
    val videoHeight by VideoCaptureState.height.collectAsState()
    val linkState by state.linkState.collectAsState()
    val btStatus by state.btStatus.collectAsState()
    val btError by state.btError.collectAsState()
    val ledStatus by state.ledStatus.collectAsState()
    val ledError by state.ledError.collectAsState()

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

        SectionTitle("LED Panel")
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            SettingRow(
                icon = Icons.Filled.Lightbulb,
                title = "LED PANEL (TAP)",
                subtitle = ledStatus?.let { "${it.mode.replaceFirstChar { c -> c.uppercase() }} � ${it.channels.joinToString(" + ") { it.replaceFirstChar { c -> c.uppercase() } }}" } ?: "Ambient Flow � All three",
                onClick = onOpenLedPanel,
            )
            if (ledError != null) {
                Text(ledError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
        Spacer(Modifier.height(12.dp))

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
        SectionTitle("Bluetooth audio")
        LaunchedEffect(Unit) {
            while (true) {
                state.refreshBluetooth()
                delay(2500)
            }
        }
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            val bt = btStatus
            SettingSwitchRow(
                icon = Icons.Filled.Headset,
                title = "Bluetooth audio",
                subtitle = if (bt?.enabled == true) {
                    "Send TV sound to Bluetooth headphones"
                } else {
                    "Off \u00b7 TV speakers stay active"
                },
                checked = bt?.enabled == true,
                onCheckedChange = { on ->
                    if (pairedRow != null && bt?.busy == null) {
                        state.setBluetoothEnabled(on)
                    }
                },
            )
            Spacer(Modifier.height(12.dp))
            when {
                pairedRow == null -> Text(
                    text = "Pair a receiver first \u2014 Bluetooth runs on the TV.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                bt == null -> Text(
                    text = btError ?: "Loading from the TV\u2026",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (btError != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> {
                    val busyText = when (bt.busy) {
                        "starting" -> "Starting Bluetooth\u2026"
                        "stopping" -> "Stopping Bluetooth\u2026"
                        "pairing" -> "Pairing\u2026 keep the headphones close to the TV"
                        "connecting" -> "Connecting\u2026"
                        "disconnecting" -> "Disconnecting\u2026"
                        "removing" -> "Removing device\u2026"
                        else -> null
                    }
                    val err = btError ?: bt.error
                    if (busyText != null) {
                        Text(
                            text = busyText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                    if (err != null) {
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                    val connectedDev = bt.connected?.let { mac ->
                        bt.devices.firstOrNull { it.address == mac }
                    }
                    if (bt.connected != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconTile(Icons.Filled.Headset)
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = connectedDev?.name ?: bt.connected,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "Connected \u00b7 Sound: Bluetooth headphones",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = bt.battery?.let { "Battery $it%" }
                                        ?: "Battery not available",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                            Text(
                                text = "Disconnect",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(enabled = bt.busy == null) {
                                        state.btDisconnect(bt.connected)
                                    }
                                    .padding(horizontal = 4.dp, vertical = 8.dp),
                            )
                            Text(
                                text = "Reconnect",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(enabled = bt.busy == null) {
                                        state.btReconnect(bt.connected)
                                    }
                                    .padding(horizontal = 4.dp, vertical = 8.dp),
                            )
                        }
                    } else {
                        Text(
                            text = if (bt.enabled) "Sound: TV speakers \u00b7 No headphones connected"
                            else "Sound: TV speakers",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (bt.enabled) {
                        Spacer(Modifier.height(12.dp))
                        SquirclePill(
                            text = when {
                                bt.scanning -> "Stop scan"
                                bt.devices.isEmpty() -> "Scan for headphones"
                                else -> "Scan again"
                            },
                            style = PillStyle.Secondary,
                            enabled = bt.busy == null,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { state.btScan(!bt.scanning) },
                        )
                        if (bt.scanning) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "Scanning for nearby audio devices\u2026",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        if (bt.devices.isEmpty()) {
                            Text(
                                text = "No audio devices yet. Put the headphones in pairing mode and tap Scan.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            bt.devices.forEach { dev ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    IconTile(Icons.Filled.Headset)
                                    Spacer(Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = dev.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                        )
                                        Text(
                                            text = when {
                                                dev.connected -> "Connected"
                                                dev.paired -> "Paired"
                                                else -> "Nearby"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    val action = if (dev.connected) "Disconnect"
                                        else if (dev.paired) "Connect" else "Pair"
                                    Text(
                                        text = action,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (dev.connected) MaterialTheme.colorScheme.error
                                            else MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable(enabled = bt.busy == null && !bt.scanning) {
                                                when {
                                                    dev.connected -> state.btDisconnect(dev.address)
                                                    dev.paired -> state.btConnect(dev.address)
                                                    else -> state.btPair(dev.address)
                                                }
                                            }
                                            .padding(horizontal = 8.dp, vertical = 8.dp),
                                    )
                                    if (dev.paired && !dev.connected) {
                                        Text(
                                            text = "Forget",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable(enabled = bt.busy == null) {
                                                    state.btForget(dev.address)
                                                }
                                                .padding(horizontal = 8.dp, vertical = 8.dp),
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Pairing runs on the TV. While headphones are connected, sound plays only in the headphones and the TV keeps showing video. TV sound returns when you disconnect or switch Bluetooth off.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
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
                subtitle = "Screen/app casting only",
                checked = keepScreenOn,
                onCheckedChange = { keepScreenOn = it },
            )
        }

        Spacer(Modifier.height(24.dp))
        // WH026: ambient idle \u2014 the Pi downloads public Google Photos
        // albums itself and plays them as a slideshow when idle.
        SectionTitle("Ambient idle")
        val ambientStatus by state.ambientStatus.collectAsState()
        val ambientError by state.ambientError.collectAsState()
        val ambientPhotos by state.ambientPhotos.collectAsState()
        val ambientPhotosAlbum by state.ambientPhotosAlbum.collectAsState()
        var selectedPhotoAlbum by remember { mutableStateOf<String?>(null) }
        var newAlbumLink by remember { mutableStateOf("") }
        var newAlbumName by remember { mutableStateOf("") }
        var renameUrl by remember { mutableStateOf<String?>(null) }
        var renameText by remember { mutableStateOf("") }
        LaunchedEffect(Unit) {
            while (true) {
                state.refreshAmbient()
                delay(10_000)
            }
        }
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            SettingSwitchRow(
                icon = Icons.Filled.Image,
                title = "Ambient slideshow",
                subtitle = "Google Photos albums on the TV when idle",
                checked = ambientStatus?.enabled == true,
                onCheckedChange = { state.setAmbientEnabled(it) },
            )
            SettingSwitchRow(
                icon = Icons.Filled.Image,
                title = "Smart rotation",
                subtitle = "Auto-rotate sideways photos (face detection)",
                checked = ambientStatus?.smartRotate == true,
                onCheckedChange = { state.setAmbientSmartRotate(it) },
            )
            if (pairedRow == null) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "Pair a receiver first \u2014 albums download onto the Pi itself.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (ambientStatus != null) {
                val status = ambientStatus!!
                Spacer(Modifier.height(14.dp))
                // Album-wise: tap an album to play it on the TV now;
                // "All albums" mixes everything. Active = radio dot.
                if (status.links.isEmpty()) {
                    Text(
                        text = "No albums yet. Give an album a name, paste " +
                            "its public Google Photos link (Share \u2192 Create " +
                            "link) \u2014 the Pi downloads the photos itself.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                } else {
                    Text(
                        text = "PLAYING ON TV NOW",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    if (status.links.size > 1) {
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .clickable { state.setAmbientActiveAlbums(emptyList()) }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (status.activeUrls.isEmpty()) "\u2611" else "\u2610",
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "All albums",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "Photos from every album, shuffled",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                    }
                    status.links.forEach { link ->
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .clickable {
                                        val sel = if (link.active) {
                                            status.activeUrls - link.url
                                        } else {
                                            status.activeUrls + link.url
                                        }
                                        state.setAmbientActiveAlbums(sel)
                                    }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (link.active) "\u2611" else "\u2610",
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = link.name ?: link.title ?: "Shared album",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = when {
                                        link.error != null -> link.error
                                        link.totalOnPage != null ->
                                            "${link.count} of ${link.totalOnPage} photos on the Pi"
                                        else -> "${link.count} photos on the Pi"
                                    } + if (link.active) " \u00b7 Playing now" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (link.error != null) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                            Text(
                                text = "Rename",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        renameUrl = link.url
                                        renameText = link.name ?: link.title ?: ""
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                            Text(
                                text = "Remove",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { state.removeAmbientAlbum(link.url) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                            Text(
                                text = "Photos",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(onClick = onOpenPhotos)
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                        Spacer(Modifier.height(2.dp))
                    }
                    Spacer(Modifier.height(10.dp))
                }
                if (renameUrl != null) {
                    AlertDialog(
                        onDismissRequest = { renameUrl = null },
                        title = { Text("Rename album") },
                        text = {
                            OutlinedTextField(
                                value = renameText,
                                onValueChange = { renameText = it },
                                label = { Text("Album name") },
                                singleLine = true,
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                state.renameAmbientAlbum(renameUrl!!, renameText)
                                renameUrl = null
                            }) { Text("Save") }
                        },
                        dismissButton = {
                            TextButton(onClick = { renameUrl = null }) {
                                Text("Cancel")
                            }
                        },
                    )
                }
                OutlinedTextField(
                    value = newAlbumName,
                    onValueChange = { newAlbumName = it },
                    label = { Text("Album name (e.g. Family 2026)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = newAlbumLink,
                    onValueChange = { newAlbumLink = it },
                    label = { Text("Google Photos album link") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                SquirclePill(
                    text = "Add album",
                    style = PillStyle.Primary,
                    enabled = newAlbumLink.trim().startsWith("http"),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        state.addAmbientAlbum(newAlbumName, newAlbumLink)
                        newAlbumName = ""
                        newAlbumLink = ""
                    },
                )
                Spacer(Modifier.height(14.dp))
                StatRow(
                    label = "Photos on Pi",
                    value = "${status.photos} \u00b7 ${status.bytes / (1024 * 1024)} MB",
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Last sync",
                    value = status.lastSyncEpochSec?.let {
                        SimpleDateFormat("d MMM, HH:mm", Locale.US)
                            .format(Date((it * 1000).toLong()))
                    } ?: "Never",
                )
                if (status.refreshing) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Downloading\u2026 ${status.progressDone}/${status.progressTotal}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                status.lastError?.let { err ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                ambientError?.let { err ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Spacer(Modifier.height(12.dp))
                SquirclePill(
                    text = if (status.refreshing) "Refreshing\u2026" else "Refresh now",
                    style = PillStyle.Secondary,
                    enabled = !status.refreshing && status.links.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { state.refreshAmbientPhotos() },
                )
            } else {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "Loading from the Pi\u2026",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(24.dp))
        // Pi stats: whole-board snapshot (receiverd /health piStats),
        // refreshed by the same 10 s poll as the ambient section above.
        SectionTitle("Raspberry Pi")
        val piStats by state.piStats.collectAsState()
        fun fmtBytes(b: Long): String = when {
            b >= 1_073_741_824 -> "%.1f GB".format(b / 1_073_741_824.0)
            b >= 1_048_576 -> "%.1f MB".format(b / 1_048_576.0)
            b >= 1024 -> "%.0f KB".format(b / 1024.0)
            else -> "$b B"
        }
        fun fmtUptime(sec: Long): String {
            val d = sec / 86400
            val h = (sec % 86400) / 3600
            val m = (sec % 3600) / 60
            return if (d > 0) "${d}d ${h}h ${m}m"
            else if (h > 0) "${h}h ${m}m" else "${m}m"
        }
        fun netVal(bps: Long?, total: Long?): String =
            listOfNotNull(
                bps?.let { "${fmtBytes(it)}/s" },
                total?.let { "${fmtBytes(it)} total" },
            ).joinToString(" \u00b7 ").ifEmpty { "\u2014" }
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            val s = piStats
            if (s == null) {
                Text(
                    text = "Loading from the Pi\u2026",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val memTotal = s.memTotalKb
                val memAvail = s.memAvailableKb
                val swapTotal = s.swapTotalKb
                val diskTotal = s.diskTotalBytes
                val diskUsed = s.diskUsedBytes
                s.model?.let {
                    StatRow(label = "Model", value = it)
                    Spacer(Modifier.height(8.dp))
                }
                StatRow(
                    label = "CPU usage",
                    value = s.cpuPercent?.let { "%.1f %%".format(it) } ?: "\u2014",
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "CPU temperature",
                    value = s.cpuTempC?.let { "%.1f \u00b0C".format(it) } ?: "\u2014",
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Load (1 min)",
                    value = s.load1?.let {
                        "%.2f".format(it) + (s.cores?.let { c -> " / $c cores" } ?: "")
                    } ?: "\u2014",
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Memory",
                    value = if (memTotal != null && memAvail != null) {
                        "${fmtBytes((memTotal - memAvail) * 1024)} / " +
                            "${fmtBytes(memTotal * 1024)} (" +
                            (s.memUsedPercent?.let { "%.0f".format(it) } ?: "?") + "%)"
                    } else "\u2014",
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Swap",
                    value = when {
                        swapTotal == null -> "\u2014"
                        swapTotal == 0L -> "None"
                        else -> "${fmtBytes((swapTotal - (s.swapFreeKb ?: 0)) * 1024)} / " +
                            fmtBytes(swapTotal * 1024)
                    },
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Storage",
                    value = if (diskTotal != null && diskUsed != null) {
                        "${fmtBytes(diskUsed)} / ${fmtBytes(diskTotal)} (" +
                            (s.diskUsedPercent?.let { "%.0f".format(it) } ?: "?") + "%)"
                    } else "\u2014",
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Network down \u2193",
                    value = netVal(s.netRxBps, s.netRxBytes),
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Network up \u2191",
                    value = netVal(s.netTxBps, s.netTxBytes),
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Uptime",
                    value = s.uptimeSec?.let { fmtUptime(it) } ?: "\u2014",
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Power supply",
                    value = when (val t = s.throttled) {
                        null -> "\u2014"
                        0 -> "OK"
                        else -> "Throttled (0x%X)".format(t)
                    },
                )
            }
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
        var appLimit by remember { mutableStateOf(10) }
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
            onValueChange = { appQuery = it; appLimit = 10 },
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
        val filteredApps = launchableApps
            .filter {
                appQuery.isBlank() ||
                    it.second.contains(appQuery, ignoreCase = true) ||
                    it.first.contains(appQuery, ignoreCase = true)
            }
        filteredApps
            .take(appLimit)
            .forEach { (pkg, label) ->
                SettingSwitchRow(
                    icon = Icons.Filled.Apps,
                    title = label,
                    subtitle = pkg,
                    checked = pkg in whitelist,
                    onCheckedChange = { included -> state.setWhitelistPackage(pkg, included) },
                    leading = { AppIconTile(pkg, label) },
                )
                Spacer(Modifier.height(6.dp))
            }
        if (filteredApps.size > appLimit) {
            TextButton(onClick = { appLimit += 20 }) { Text("Load more (${filteredApps.size - appLimit} left)") }
        } else if (appLimit > 10 && filteredApps.isNotEmpty()) {
            TextButton(onClick = { appLimit = 10 }) { Text("Show less") }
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
                title = "TV video debug overlay",
                subtitle = "Show FPS, codec and bitrate on TV videos",
                checked = videoStatsOverlay,
                onCheckedChange = { state.setVideoStatsOverlay(it) },
            )
            SettingSwitchRow(
                icon = Icons.Filled.Insights,
                title = "Diagnostics",
                subtitle = "Show lane, codec, bitrate and RTT",
                checked = diagnostics,
                onCheckedChange = { diagnostics = it },
            )
            if (diagnostics) {
                val ls = linkState
                val laneText = when {
                    videoLive -> "Lane C · video live"
                    audioLive -> "Lane B · audio live"
                    ls is LinkUiState.Playing -> "Link · TV player"
                    ls is LinkUiState.WaitingPiAck -> "Link · waiting for TV"
                    videoCasting || audioCasting -> "Connecting…"
                    else -> "Idle (not casting)"
                }
                val streamText = when {
                    videoLive -> "H.264 ${videoWidth}×${videoHeight} · $videoFrames frames sent"
                    audioLive -> "AAC $audioBitrate kbps · $audioPackets frames sent"
                    ls is LinkUiState.Playing -> ls.title.ifBlank { "Direct stream on Pi" }
                    ls is LinkUiState.WaitingPiAck -> "Resolving/starting on Pi"
                    videoCasting -> "Starting Lane C"
                    audioCasting -> "Starting Lane B"
                    else -> "—"
                }
                Spacer(Modifier.height(14.dp))
                StatRow(label = "State", value = laneText)
                Spacer(Modifier.height(8.dp))
                StatRow(label = "Stream", value = streamText)
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Receiver",
                    value = pairedRow?.let { "${it.name} · ${it.host}" } ?: "None paired",
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Control",
                    value = when (controlStatus) {
                        ControlStatus.Connected -> "Connected" +
                            (rttMs?.let { " · $it ms RTT" } ?: "")
                        ControlStatus.Connecting -> "Connecting…"
                        ControlStatus.Disconnected -> "Disconnected"
                    },
                )
                Spacer(Modifier.height(8.dp))
                StatRow(label = "Control port", value = pairedRow?.port?.toString() ?: "8787")
            }
        }

        Spacer(Modifier.height(24.dp))
        SectionTitle("Device compatibility")
        val compat = remember {
            DeviceCompat.check(android.os.Build.VERSION.SDK_INT, android.os.Build.VERSION.RELEASE ?: "")
        }
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            StatRow(
                label = "Android",
                value = "${compat.release} (API ${compat.apiLevel})",
            )
            Spacer(Modifier.height(8.dp))
            StatRow(
                label = "App support",
                value = if (compat.supported) "Supported" else "Not supported",
            )
            Spacer(Modifier.height(8.dp))
            StatRow(
                label = "Phone audio cast",
                value = if (compat.audioCast) "Yes" else "Android 10+ only",
            )
            Spacer(Modifier.height(8.dp))
            StatRow(
                label = "Screen mirror",
                value = if (compat.screenCast) "Yes" else "Not available",
            )
            Spacer(Modifier.height(8.dp))
            StatRow(
                label = "Live TV and movies",
                value = if (compat.liveTv) "Yes" else "Not available",
            )
            Spacer(Modifier.height(8.dp))
            StatRow(
                label = "App list visibility",
                value = if (compat.packageVisibilityQueries) "Android 11+ rules handled"
                else "Always visible",
            )
            compat.notes.forEach { note ->
                Spacer(Modifier.height(6.dp))
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(24.dp))
        SectionTitle("TV picture scale")
        val scale by state.scaleState.collectAsState()
        LaunchedEffect(Unit) { state.refreshScale() }
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            StatRow(
                label = "Global size",
                value = "${scale?.globalPercent ?: 0}% (100% = normal)",
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { state.adjustScale("global", -5) }) { Text("−") }
                TextButton(onClick = { state.adjustScale("global", 5) }) { Text("+") }
                TextButton(onClick = { state.resetScale("global") }) { Text("Reset") }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Applies to YouTube links, web links and movies. While a Live TV channel plays, its own saved size is used instead.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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

/** Real launcher icon for whitelist rows (loaded off main, 48 px). */
@Composable
private fun AppIconTile(pkg: String, label: String) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(initialValue = null, pkg) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                context.packageManager.getApplicationIcon(pkg)
                    .toBitmap(96, 96)
                    .asImageBitmap()
            }.getOrNull()
        }
    }
    val bmp = bitmap
    if (bmp != null) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(Color(0xFF2A2A2C)),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                bitmap = bmp,
                contentDescription = label,
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(30.dp),
            )
        }
    } else {
        IconTile(Icons.Filled.Apps)
    }
}

@Composable
private fun SettingRow(icon: ImageVector, title: String, subtitle: String, onClick: (() -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = if (onClick != null) Modifier.fillMaxWidth().clickable(onClick = onClick) else Modifier.fillMaxWidth()) {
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
    leading: (@Composable () -> Unit)? = null,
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
            if (leading != null) leading() else IconTile(icon)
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
