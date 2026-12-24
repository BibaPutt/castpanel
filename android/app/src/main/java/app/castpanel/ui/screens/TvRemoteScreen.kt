package app.castpanel.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ExitToApp
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeDown
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.castpanel.net.ControlStatus
import app.castpanel.ui.CastPanelState
import app.castpanel.ui.components.GlassCard
import app.castpanel.ui.components.PillStyle
import app.castpanel.ui.components.SquirclePill

/**
 * Full Toshiba CT-90336 / URC103TSBLCD-style remote. Every key posts a CEC
 * action through the Pi via [CastPanelState.tvRemote]; the status card shows
 * the Pi's acknowledgement ([CastPanelState.cecNotice]), never a local guess.
 * Keys that standard CEC cannot carry are shown disabled with the reason.
 */
@Composable
fun TvRemoteScreen(
    state: CastPanelState,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
) {
    val rows by state.rows.collectAsState()
    val controlStatus by state.controlStatus.collectAsState()
    val cecNotice by state.cecNotice.collectAsState()
    val paired = rows.firstOrNull { it.paired } != null
    val connected = controlStatus == ControlStatus.Connected
    val haptic = LocalHapticFeedback.current
    var showKeypad by rememberSaveable { mutableStateOf(false) }

    fun press(action: String) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        state.tvRemote(action)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
    ) {
        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack, modifier = Modifier.size(40.dp)) {
                    Icon(
                        imageVector = Icons.Filled.ArrowBack,
                        contentDescription = "Back to Settings",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Spacer(Modifier.width(4.dp))
            }
            Text(
                text = "TV Remote",
                style = MaterialTheme.typography.displaySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = when {
                    !paired -> "Not paired"
                    !connected -> "Connecting…"
                    else -> "Connected"
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Pi power reboots or shuts down the CastPanel Pi (the receiver). " +
                "TV keys go through the Pi over HDMI (CEC) to the Toshiba TV, and " +
                "Play/Pause/Stop/Skip control the TV player while something is playing. " +
                "The TV is switched on or off with its own remote (or the TV standby row).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(12.dp))
        val notice = cecNotice?.trim().orEmpty()
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "TV response",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = if (notice.isNotEmpty()) {
                    notice
                } else {
                    "No key sent yet. Each press is acknowledged by the Pi and the reply shows here."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (notice.isNotEmpty()) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }

        Spacer(Modifier.height(12.dp))
        // Pi power = the receiver (CastPanel Pi): reboot / safely power off.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            KeyLabel(
                label = "Pi off",
                icon = Icons.Filled.PowerSettingsNew,
                danger = true,
                enabled = connected,
                onClick = { state.powerOffPi() },
                modifier = Modifier.weight(1f),
            )
            KeyLabel(
                label = "Pi reboot",
                icon = Icons.Filled.Refresh,
                enabled = connected,
                onClick = { state.rebootPi() },
                modifier = Modifier.weight(1f),
            )
            KeyLabel(
                label = "Back",
                icon = Icons.Filled.ExitToApp,
                onClick = { press("exit") },
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = if (connected) {
                "Pi power controls the CastPanel Pi (the receiver), not the TV screen."
            } else {
                "Connect to the Pi to use Pi power."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // TV standby through the Pi's HDMI-CEC adapter (secondary row).
        Spacer(Modifier.height(10.dp))
        Text(
            text = "TV (HDMI-CEC)",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            KeyLabel(
                label = "TV standby",
                icon = Icons.Filled.PowerSettingsNew,
                onClick = { press("tv_off") },
                modifier = Modifier.weight(1f),
            )
            KeyLabel(
                label = "TV on",
                icon = Icons.Filled.PowerSettingsNew,
                onClick = { press("tv_on") },
                modifier = Modifier.weight(1f),
            )
        }

        Spacer(Modifier.height(10.dp))
        SquirclePill(
            text = "Source / Input",
            modifier = Modifier.fillMaxWidth(),
            onClick = { press("input_select") },
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Source opens the TV input list. Pick an HDMI port with the D-pad and OK.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(12.dp))
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Navigation",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                KeyLabel(
                    label = "Menu",
                    icon = Icons.Filled.Menu,
                    onClick = { press("root_menu") },
                    modifier = Modifier.weight(1f),
                )
                KeyLabel(
                    label = "Up",
                    icon = Icons.Filled.KeyboardArrowUp,
                    onClick = { press("up") },
                    modifier = Modifier.weight(1f),
                )
                KeyLabel(
                    label = "Guide",
                    icon = Icons.Filled.LiveTv,
                    onClick = { press("electronic_program_guide") },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                KeyLabel(
                    label = "Left",
                    icon = Icons.Filled.KeyboardArrowLeft,
                    onClick = { press("left") },
                    modifier = Modifier.weight(1f),
                )
                RemoteKey(
                    onClick = { press("select") },
                    modifier = Modifier.weight(1f),
                    primary = true,
                ) {
                    Text(
                        text = "OK",
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                }
                KeyLabel(
                    label = "Right",
                    icon = Icons.Filled.KeyboardArrowRight,
                    onClick = { press("right") },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                KeyLabel(
                    label = "Settings",
                    icon = Icons.Filled.Settings,
                    onClick = { press("setup_menu") },
                    modifier = Modifier.weight(1f),
                )
                KeyLabel(
                    label = "Down",
                    icon = Icons.Filled.KeyboardArrowDown,
                    onClick = { press("down") },
                    modifier = Modifier.weight(1f),
                )
                KeyLabel(
                    label = "Info",
                    icon = Icons.Filled.Info,
                    onClick = { press("display_information") },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Volume & channel",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                KeyLabel(
                    label = "Vol −",
                    icon = Icons.Filled.VolumeDown,
                    onClick = { press("volume_down") },
                    modifier = Modifier.weight(1f),
                )
                KeyLabel(
                    label = "Mute",
                    icon = Icons.Filled.VolumeOff,
                    onClick = { press("mute") },
                    modifier = Modifier.weight(1f),
                )
                KeyLabel(
                    label = "Vol +",
                    icon = Icons.Filled.VolumeUp,
                    onClick = { press("volume_up") },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(8.dp))
            var playerVolume by rememberSaveable { mutableStateOf(100f) }
            Text(
                text = "Player volume ${playerVolume.toInt()}%",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = playerVolume,
                onValueChange = {
                    playerVolume = it
                    state.setPlayerVolume(it.toInt())
                },
                valueRange = 0f..100f,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                KeyLabel(
                    label = "CH −",
                    icon = null,
                    onClick = { press("channel_down") },
                    modifier = Modifier.weight(1f),
                )
                KeyLabel(
                    label = "CH +",
                    icon = null,
                    onClick = { press("channel_up") },
                    modifier = Modifier.weight(1f),
                )
                KeyLabel(
                    label = "Prev CH",
                    icon = null,
                    onClick = { press("previous_channel") },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Playback & extras",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconKey(
                    icon = Icons.Filled.FastRewind,
                    description = "Rewind",
                    onClick = { press("rewind") },
                    modifier = Modifier.weight(1f),
                )
                IconKey(
                    icon = Icons.Filled.PlayArrow,
                    description = "Play",
                    onClick = { press("play") },
                    modifier = Modifier.weight(1f),
                )
                IconKey(
                    icon = Icons.Filled.Pause,
                    description = "Pause",
                    onClick = { press("pause") },
                    modifier = Modifier.weight(1f),
                )
                IconKey(
                    icon = Icons.Filled.Stop,
                    description = "Stop",
                    onClick = { press("stop") },
                    modifier = Modifier.weight(1f),
                )
                IconKey(
                    icon = Icons.Filled.FastForward,
                    description = "Fast forward",
                    onClick = { press("fast_forward") },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconKey(
                    icon = Icons.Filled.SkipPrevious,
                    description = "Skip backward",
                    onClick = { press("backward") },
                    modifier = Modifier.weight(1f),
                )
                IconKey(
                    icon = Icons.Filled.SkipNext,
                    description = "Skip forward",
                    onClick = { press("forward") },
                    modifier = Modifier.weight(1f),
                )
                KeyLabel(
                    label = "Timer",
                    icon = null,
                    onClick = { press("timer_programming") },
                    modifier = Modifier.weight(1f),
                )
                KeyLabel(
                    label = "Help",
                    icon = null,
                    onClick = { press("help") },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                KeyLabel(
                    label = "Page up",
                    icon = null,
                    onClick = { press("page_up") },
                    modifier = Modifier.weight(1f),
                )
                KeyLabel(
                    label = "Page down",
                    icon = null,
                    onClick = { press("page_down") },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        SquirclePill(
            text = if (showKeypad) "Hide keypad" else "Show keypad",
            style = PillStyle.Secondary,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                showKeypad = !showKeypad
            },
        )
        if (showKeypad) {
            Spacer(Modifier.height(10.dp))
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Channel number",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(10.dp))
                listOf(
                    listOf("1", "2", "3"),
                    listOf("4", "5", "6"),
                    listOf("7", "8", "9"),
                ).forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        row.forEach { digit ->
                            RemoteKey(
                                onClick = { press("number_$digit") },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = digit,
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    KeyLabel(
                        label = "Clear",
                        icon = null,
                        onClick = { press("clear") },
                        modifier = Modifier.weight(1f),
                    )
                    RemoteKey(
                        onClick = { press("number_0") },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = "0",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                    }
                    KeyLabel(
                        label = "Enter",
                        icon = null,
                        onClick = { press("enter") },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Text(
            text = "Not available over CEC",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "CEC does not support these keys. They need an IR blaster, which the Pi does not have.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf("Subtitle", "Teletext", "R", "G", "Y", "B").forEach { label ->
                DisabledKey(label)
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf("Picture", "Aspect", "Sleep", "Favourites").forEach { label ->
                DisabledKey(label)
            }
        }

        Spacer(Modifier.height(24.dp))
    }
}

/**
 * Shared key surface: rounded square, min 56 dp, token colors only.
 * Primary is the white OK key; danger tints the label with the accent token.
 */
@Composable
private fun RemoteKey(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(18.dp)
    val background = if (primary) scheme.onSurface else scheme.surfaceVariant
    val foreground = when {
        !enabled -> scheme.onSurfaceVariant.copy(alpha = 0.5f)
        primary -> scheme.surface
        danger -> scheme.error
        else -> scheme.onSurface
    }
    Box(
        modifier = modifier
            .heightIn(min = 56.dp)
            .clip(shape)
            .background(background)
            .then(
                if (primary) Modifier
                else Modifier.border(1.dp, scheme.outline.copy(alpha = if (enabled) 1f else 0.4f), shape),
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides foreground) {
            content()
        }
    }
}

@Composable
private fun KeyLabel(
    label: String,
    icon: ImageVector?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
) {
    RemoteKey(
        onClick = onClick,
        modifier = modifier,
        primary = primary,
        danger = danger,
        enabled = enabled,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(5.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontWeight = FontWeight.SemiBold,
                ),
                maxLines = 1,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun IconKey(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    RemoteKey(onClick = onClick, modifier = modifier) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            modifier = Modifier.size(24.dp),
        )
    }
}

@Composable
private fun DisabledKey(label: String) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = Modifier
            .heightIn(min = 40.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(1.dp, MaterialTheme.colorScheme.outline, shape)
            .semantics(mergeDescendants = true) {
                disabled()
                contentDescription = "$label — CEC does not support this key"
            }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}
