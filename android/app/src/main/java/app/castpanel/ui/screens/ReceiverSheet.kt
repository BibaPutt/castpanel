package app.castpanel.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.TvOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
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
import app.castpanel.ui.components.EmptyState
import app.castpanel.ui.components.GlassCard
import app.castpanel.ui.components.PillStyle
import app.castpanel.ui.components.ReceiverChip
import app.castpanel.ui.components.ReceiverState
import app.castpanel.ui.components.SquirclePill
import app.castpanel.ui.components.StatRow
import app.castpanel.ui.theme.AccentRed
import kotlinx.coroutines.delay

/**
 * S2 — Receivers (PLAN.md §4.3), kept as the middle tab per the M1 gate
 * instruction (no bottom sheet). BitChord list styling: rows on black with
 * rounded-square thumbs; pairing field in the BitChord filled-search style.
 * All data is live: mDNS discovery rows, real POST /pair, lockout messages
 * straight from receiverd.
 */
@Composable
fun ReceiverSheetScreen(
    state: CastPanelState,
    modifier: Modifier = Modifier,
) {
    var pairCode by remember { mutableStateOf("") }
    var manualIp by remember { mutableStateOf("") }
    var confirmedIp by remember { mutableStateOf<String?>(null) }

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

    // While Receivers is visible with a paired Pi: refresh dashboard data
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

    LaunchedEffect(pairUi, pairedRow) {
        if (pairUi is PairUiState.Idle && pairedRow != null) {
            pairCode = ""
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
    ) {
        Spacer(Modifier.height(18.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Receivers",
                style = MaterialTheme.typography.displaySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (discovering) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = when {
                rows.isEmpty() && discovering -> "Searching on this Wi-Fi…"
                rows.isEmpty() -> "Nothing found yet."
                else -> "${rows.size} receiver(s) on this Wi-Fi"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(16.dp))

        if (rows.isEmpty()) {
            EmptyState(
                icon = Icons.Filled.TvOff,
                message = "No receivers found yet.\nMake sure the Pi is on and on the same Wi-Fi.",
                action = {
                    SquirclePill(
                        text = "Retry discovery",
                        style = PillStyle.Secondary,
                        onClick = state::restartDiscovery,
                    )
                },
            )
        } else {
            rows.forEach { row ->
                ReceiverChip(
                    name = row.name,
                    state = if (row.online) ReceiverState.Ready else ReceiverState.Offline,
                    latencyMs = if (row.paired && controlStatus == ControlStatus.Connected) {
                        // RTT is bound on the Home screen; list rows stay clean.
                        null
                    } else {
                        null
                    },
                    statusText = row.statusText,
                    selected = selectedHost == row.host ||
                        (selectedHost == null && row.paired),
                    onClick = { state.select(row.host) },
                )
                Spacer(Modifier.height(4.dp))
            }
        }

        if (pairedRow != null) {
            Spacer(Modifier.height(16.dp))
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
                        enabled = controlStatus == ControlStatus.Connected && systemBusy == null,
                        onClick = state::cleanPiMemory,
                    )
                    SquirclePill(
                        text = if (systemBusy == "reboot") "Rebooting Pi…" else "Reboot Pi",
                        style = PillStyle.Secondary,
                        modifier = Modifier.weight(1f),
                        enabled = controlStatus == ControlStatus.Connected && systemBusy == null,
                        onClick = { confirmReboot = true },
                    )
                }
                Spacer(Modifier.height(10.dp))
                SquirclePill(
                    text = if (systemBusy == "power_off") "Shutting down Pi…" else "Power off Pi",
                    style = PillStyle.Secondary,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = controlStatus == ControlStatus.Connected && systemBusy == null,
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

        Spacer(Modifier.height(24.dp))
        Text(
            text = "Pair new receiver",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Enter the 6-digit code shown on the TV.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(14.dp))

        BitChordTextField(
            value = pairCode,
            onValueChange = { value ->
                pairCode = value.filter { it.isDigit() }.take(6)
            },
            placeholder = "6-digit code",
            keyboardType = KeyboardType.NumberPassword,
            textStyle = MaterialTheme.typography.bodyMedium.copy(
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 8.sp,
                textAlign = TextAlign.Center,
            ),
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
            Spacer(Modifier.height(10.dp))
            Text(
                text = message.first,
                style = MaterialTheme.typography.bodySmall,
                color = message.second,
            )
        }

        Spacer(Modifier.height(14.dp))
        SquirclePill(
            text = if (pairUi is PairUiState.Pairing) "Pairing…" else "Pair",
            modifier = Modifier.fillMaxWidth(),
            enabled = pairCode.length == 6 && pairUi !is PairUiState.Pairing,
            onClick = {
                state.pair(
                    code = pairCode,
                    manualIp = confirmedIp ?: manualIp.ifBlank { null },
                )
            },
        )

        Spacer(Modifier.height(28.dp))
        Text(
            text = "Manual IP",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Use this if discovery cannot find the receiver.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.weight(1f)) {
                BitChordTextField(
                    value = manualIp,
                    onValueChange = { manualIp = it.trim() },
                    placeholder = "Receiver IP",
                    keyboardType = KeyboardType.Ascii,
                )
            }
            SquirclePill(
                text = "Connect",
                style = PillStyle.Secondary,
                enabled = manualIp.isNotBlank(),
                onClick = {
                    confirmedIp = manualIp
                    state.select(manualIp)
                },
            )
        }
        if (confirmedIp != null) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = "Pairing will use $confirmedIp. Enter the TV code above and tap Pair.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (pairedRow != null) {
            Spacer(Modifier.height(24.dp))
            SquirclePill(
                text = "Forget ${pairedRow.name}",
                style = PillStyle.Secondary,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    state.forget()
                    confirmedIp = null
                },
            )
        }

        Spacer(Modifier.height(28.dp))
    }
}

/** Filled dark field, 18dp corners, no border — BitChord search-field style. */
@Composable
private fun BitChordTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    keyboardType: KeyboardType,
    modifier: Modifier = Modifier,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = {
            Text(
                text = placeholder,
                // Placeholder never inherits the code field's wide tracking.
                style = textStyle.copy(letterSpacing = 0.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = if (textStyle.textAlign == TextAlign.Center) {
                    TextAlign.Center
                } else {
                    TextAlign.Start
                },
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
        modifier = modifier.fillMaxWidth(),
    )
}
