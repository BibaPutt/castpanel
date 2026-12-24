package app.castpanel.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.castpanel.net.ControlStatus
import app.castpanel.ui.CastPanelState
import app.castpanel.ui.PairUiState
import app.castpanel.ui.components.GlassCard
import app.castpanel.ui.components.PillStyle
import app.castpanel.ui.components.ReceiverChip
import app.castpanel.ui.components.ReceiverState
import app.castpanel.ui.components.SquirclePill
import app.castpanel.ui.components.StatRow
import app.castpanel.ui.theme.AccentRed
import kotlinx.coroutines.delay

/**
 * Settings → Receiver: the single place to see the paired Pi and pair a new
 * one (Wi-Fi discovery, 6-digit TV code, optional manual IP). Replaces the
 * old thin pointer card that sent users to a separate Receivers tab.
 */
@Composable
fun ReceiverSection(
    state: CastPanelState,
    modifier: Modifier = Modifier,
) {
    var pairCode by remember { mutableStateOf("") }
    var manualIp by remember { mutableStateOf("") }
    var manualMode by remember { mutableStateOf(false) }

    val rows by state.rows.collectAsState()
    val discovering by state.discovering.collectAsState()
    val pairUi by state.pairState.collectAsState()
    val selectedHost by state.selectedHost.collectAsState()
    val controlStatus by state.controlStatus.collectAsState()
    val rttMs by state.lastRttMs.collectAsState()
    val ambientStatus by state.ambientStatus.collectAsState()
    val piStats by state.piStats.collectAsState()
    val tvPreview by state.tvPreview.collectAsState()
    val tvPreviewError by state.tvPreviewError.collectAsState()
    val systemNotice by state.systemNotice.collectAsState()
    val systemBusy by state.systemBusy.collectAsState()
    var confirmReboot by remember { mutableStateOf(false) }
    var confirmPowerOff by remember { mutableStateOf(false) }
    val pairedRow = rows.firstOrNull { it.paired }
    val connected = controlStatus == ControlStatus.Connected

    // Clear the code field as soon as pairing succeeds.
    LaunchedEffect(pairUi, pairedRow) {
        if (pairUi is PairUiState.Idle && pairedRow != null) {
            pairCode = ""
        }
    }

    // While Receiver is visible with a paired Pi: refresh dashboard data
    // and one throttled TV preview frame every 6 s.
    LaunchedEffect(pairedRow?.host) {
        if (pairedRow != null) {
            while (true) {
                state.refreshAmbient()
                state.refreshTvPreview()
                delay(6_000)
            }
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        // ---------------------------------------------------------- current
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF232326)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (pairedRow != null) Icons.Filled.Tv else Icons.Filled.Cast,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = pairedRow?.name ?: "No receiver paired",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (pairedRow != null) {
                            "${pairedRow.host}:${pairedRow.port}"
                        } else {
                            "Pair your CastPanel Pi below."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = when {
                            pairedRow == null -> "Not paired"
                            controlStatus == ControlStatus.Connected -> "Connected"
                            controlStatus == ControlStatus.Connecting -> "Connecting…"
                            else -> "Disconnected"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = when {
                            pairedRow == null -> MaterialTheme.colorScheme.onSurfaceVariant
                            connected -> MaterialTheme.colorScheme.onSurface
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    if (pairedRow != null && connected && rttMs != null) {
                        Text(
                            text = "$rttMs ms",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (pairedRow != null) {
                Spacer(Modifier.height(10.dp))
                StatRow(
                    label = "Status",
                    value = when {
                        connected -> "Connected"
                        controlStatus == ControlStatus.Connecting -> "Connecting…"
                        else -> "Disconnected"
                    },
                )
            }
            Spacer(Modifier.height(14.dp))
            SquirclePill(
                text = if (pairedRow != null) "Forget / reset pairing" else "No paired receiver",
                style = PillStyle.Secondary,
                enabled = pairedRow != null,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    state.forget()
                    manualMode = false
                },
            )
        }

        if (pairedRow != null) {
            Spacer(Modifier.height(14.dp))

            // ---------------------------------------------- TV status + preview
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "TV status",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = when (controlStatus) {
                            ControlStatus.Connected -> "Connected"
                            ControlStatus.Connecting -> "Connecting…"
                            ControlStatus.Disconnected -> "Disconnected"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(12.dp))
                val preview = tvPreview
                if (preview != null) {
                    Image(
                        bitmap = preview,
                        contentDescription = "TV screen preview",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(170.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xFF111113)),
                    )
                } else if (tvPreviewError != null) {
                    Text(
                        text = tvPreviewError!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = "Loading TV preview…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(12.dp))
                val amb = ambientStatus
                StatRow(
                    label = "TV screen",
                    value = when (amb?.screen) {
                        "ambient" -> "Ambient slideshow"
                        "idle" -> "Pairing card"
                        "audio" -> "Audio cast"
                        "playing" -> "Casting video"
                        "link" -> "Link playback"
                        "connecting" -> "Connecting"
                        null -> "—"
                        "" -> "—"
                        else -> amb?.screen ?: "—"
                    },
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Latency",
                    value = rttMs?.let { "$it ms" } ?: "—",
                )
                Spacer(Modifier.height(8.dp))
                StatRow(
                    label = "Ambient",
                    value = when {
                        amb == null -> "—"
                        amb.enabled -> "On · ${amb.photos} photos"
                        else -> "Off (pairing card)"
                    },
                )
                piStats?.let { s ->
                    s.cpuTempC?.let {
                        Spacer(Modifier.height(8.dp))
                        StatRow(label = "Pi temperature", value = "%.1f °C".format(it))
                    }
                    s.throttled?.let {
                        Spacer(Modifier.height(8.dp))
                        StatRow(
                            label = "Pi power",
                            value = if (it == 0) "OK" else "Throttled (0x%X)".format(it),
                        )
                    }
                    s.memUsedPercent?.let {
                        Spacer(Modifier.height(8.dp))
                        StatRow(label = "Pi memory", value = "%.0f %% used".format(it))
                    }
                }
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SquirclePill(
                        text = if (systemBusy == "clean_memory") "Cleaning…" else "Clean memory",
                        style = PillStyle.Secondary,
                        modifier = Modifier.weight(1f),
                        enabled = connected && systemBusy == null,
                        onClick = state::cleanPiMemory,
                    )
                    SquirclePill(
                        text = if (systemBusy == "reboot") "Rebooting Pi…" else "Reboot Pi",
                        style = PillStyle.Secondary,
                        modifier = Modifier.weight(1f),
                        enabled = connected && systemBusy == null,
                        onClick = { confirmReboot = true },
                    )
                }
                Spacer(Modifier.height(10.dp))
                SquirclePill(
                    text = if (systemBusy == "power_off") "Shutting down Pi…" else "Power off Pi",
                    style = PillStyle.Secondary,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = connected && systemBusy == null,
                    onClick = { confirmPowerOff = true },
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Clean memory frees only unused cache; playback stays on. " +
                        "Reboot restarts the Pi (TV playback stops for about a minute). " +
                        "Power off shuts the Pi down safely — switch off its power after it stops.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (systemNotice != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = systemNotice!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        if (confirmReboot) {
            AlertDialog(
                onDismissRequest = { confirmReboot = false },
                title = { Text("Reboot Pi?") },
                text = {
                    Text("The Pi will restart. TV playback stops and the phone reconnects when it is back.")
                },
                confirmButton = {
                    TextButton(onClick = {
                        confirmReboot = false
                        state.rebootPi()
                    }) { Text("Reboot") }
                },
                dismissButton = {
                    TextButton(onClick = { confirmReboot = false }) { Text("Cancel") }
                },
            )
        }
        if (confirmPowerOff) {
            AlertDialog(
                onDismissRequest = { confirmPowerOff = false },
                title = { Text("Power off Pi?") },
                text = {
                    Text("The Pi will shut down safely. After it stops, you can switch off the power.")
                },
                confirmButton = {
                    TextButton(onClick = {
                        confirmPowerOff = false
                        state.powerOffPi()
                    }) { Text("Power off") }
                },
                dismissButton = {
                    TextButton(onClick = { confirmPowerOff = false }) { Text("Cancel") }
                },
            )
        }

        Spacer(Modifier.height(14.dp))

        // ------------------------------------------------------ pair a new
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Pair a new receiver",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (discovering) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Turn on the TV, enter the 6-digit code it shows, then tap Pair.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(12.dp))
            SquirclePill(
                text = if (discovering) "Searching on Wi-Fi…" else "Wi-Fi discovery",
                style = PillStyle.Secondary,
                modifier = Modifier.fillMaxWidth(),
                onClick = state::restartDiscovery,
            )

            Spacer(Modifier.height(8.dp))
            if (rows.isEmpty()) {
                Text(
                    text = if (discovering) {
                        "Searching on this Wi-Fi…"
                    } else {
                        "Nothing found yet. Make sure the Pi is on and on the same Wi-Fi, or use Manual IP below."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                rows.forEach { row ->
                    ReceiverChip(
                        name = row.name,
                        state = if (row.online) ReceiverState.Ready else ReceiverState.Offline,
                        statusText = if (row.paired) "${row.statusText} · paired" else row.statusText,
                        selected = selectedHost == row.host || (selectedHost == null && row.paired),
                        onClick = { state.select(row.host) },
                    )
                    Spacer(Modifier.height(4.dp))
                }
            }

            Spacer(Modifier.height(12.dp))
            ReceiverCodeField(
                value = pairCode,
                onValueChange = { value ->
                    pairCode = value.filter { it.isDigit() }.take(6)
                },
                placeholder = "6-digit code",
            )

            val message: Pair<String, Color>? = when (val ui = pairUi) {
                is PairUiState.WrongCode -> "Incorrect code — ${ui.attemptsLeft} attempt(s) left." to AccentRed
                is PairUiState.Locked -> "Too many wrong codes. Try again in ${ui.retryAfterSec}s." to AccentRed
                is PairUiState.Failed -> ui.message to AccentRed
                is PairUiState.Pairing -> "Pairing…" to MaterialTheme.colorScheme.onSurfaceVariant
                is PairUiState.Idle -> if (pairedRow != null) {
                    "Paired with ${pairedRow.name}." to MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    null
                }
            }
            if (message != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = message.first,
                    style = MaterialTheme.typography.bodySmall,
                    color = message.second,
                )
            }

            Spacer(Modifier.height(12.dp))
            SquirclePill(
                text = if (pairUi is PairUiState.Pairing) "Pairing…" else "Pair",
                modifier = Modifier.fillMaxWidth(),
                enabled = pairCode.length == 6 && pairUi !is PairUiState.Pairing,
                onClick = {
                    state.pair(
                        code = pairCode,
                        manualIp = if (manualMode) manualIp.trim().ifBlank { null } else null,
                    )
                },
            )

            Spacer(Modifier.height(12.dp))
            Text(
                text = if (manualMode) "Hide manual IP" else "Use manual IP instead",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { manualMode = !manualMode }
                    .padding(vertical = 6.dp),
            )
            if (manualMode) {
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        ReceiverCodeField(
                            value = manualIp,
                            onValueChange = { manualIp = it.trim() },
                            placeholder = "Receiver IP",
                            keyboardType = KeyboardType.Ascii,
                            codeStyle = false,
                        )
                    }
                    SquirclePill(
                        text = "Select",
                        style = PillStyle.Secondary,
                        enabled = manualIp.isNotBlank(),
                        onClick = {
                            state.select(manualIp)
                            state.restartDiscovery()
                        },
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Pair will use ${
                        manualIp.ifBlank { "the IP you type" }
                    }. Enter the TV code above and tap Pair.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Filled dark field, 18dp corners, no border — same style as ReceiverSheet. */
@Composable
private fun ReceiverCodeField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    keyboardType: KeyboardType = KeyboardType.NumberPassword,
    codeStyle: Boolean = true,
) {
    val textStyle: TextStyle = if (codeStyle) {
        MaterialTheme.typography.bodyMedium.copy(
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 8.sp,
            textAlign = TextAlign.Center,
        )
    } else {
        MaterialTheme.typography.bodyMedium
    }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = {
            Text(
                text = placeholder,
                style = textStyle.copy(letterSpacing = 0.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = if (codeStyle) TextAlign.Center else TextAlign.Start,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        singleLine = true,
        shape = RoundedCornerShape(18.dp),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = Color(0xFF232326),
            unfocusedContainerColor = Color(0xFF232326),
            focusedBorderColor = Color.Transparent,
            unfocusedBorderColor = Color.Transparent,
            focusedTextColor = MaterialTheme.colorScheme.onSurface,
            unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
            cursorColor = MaterialTheme.colorScheme.onSurface,
        ),
        textStyle = textStyle,
        modifier = Modifier.fillMaxWidth(),
    )
}
