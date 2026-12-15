package app.castpanel.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.castpanel.ui.screens.HomeScreen
import app.castpanel.ui.screens.ReceiverSheetScreen
import app.castpanel.ui.screens.SettingsScreen
import app.castpanel.ui.theme.CastPanelTheme
import app.castpanel.ui.theme.rememberReducedMotion

private enum class Tab(val label: String, val icon: ImageVector) {
    Home("Cast", Icons.Filled.Cast),
    Receivers("Receivers", Icons.Filled.Tv),
    Settings("Settings", Icons.Filled.Settings),
}

/**
 * App shell: three destinations (Home / Receivers / Settings) in a floating
 * pill nav modeled on the BitChord visual reference (dark pill, selected
 * item in a lighter filled circle, grey unselected icons), reimplemented
 * here — no BitChord code or assets. Content swaps crossfade over 180 ms,
 * or instantly when the system animator scale is 0 (PLAN.md §4.1).
 */
@Composable
fun CastPanelApp(
    modifier: Modifier = Modifier,
    sharedText: String? = null,
    onSharedConsumed: () -> Unit = {},
) {
    var tab by remember { mutableStateOf(Tab.Home) }
    val reducedMotion = rememberReducedMotion()
    val context = LocalContext.current
    val state = remember { CastPanelState(context.applicationContext) }

    // Lane AF-2: a link shared from another app lands on Home (Link lane).
    LaunchedEffect(sharedText) {
        if (!sharedText.isNullOrBlank()) {
            app.castpanel.control.AppLog.log("share link received from another app")
            state.setSharedLink(sharedText)
            tab = Tab.Home
            onSharedConsumed()
        }
    }

    DisposableEffect(state) {
        state.start()
        onDispose { state.stop() }
    }

    // Cap content width so wide (1280x800) windows stay a centered panel
    // instead of stretching the phone layout edge to edge.
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            // widthIn must come before fillMaxSize or the fill fixes the
            // width first and the cap never applies on wide windows.
            modifier = Modifier
                .widthIn(max = 640.dp)
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            Box(modifier = Modifier.weight(1f)) {
                Crossfade(
                    targetState = tab,
                    animationSpec = tween(durationMillis = if (reducedMotion) 0 else 180),
                    label = "tabCrossfade",
                ) { current ->
                    when (current) {
                        Tab.Home -> HomeScreen(
                            state = state,
                            onOpenReceivers = { tab = Tab.Receivers },
                            onOpenSettings = { tab = Tab.Settings },
                        )
                        Tab.Receivers -> ReceiverSheetScreen(state = state)
                        Tab.Settings -> SettingsScreen(state = state)
                    }
                }
            }
            BottomBar(current = tab, onSelect = { tab = it })
        }
    }
}

@Composable
private fun BottomBar(current: Tab, onSelect: (Tab) -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(66.dp)
                .clip(RoundedCornerShape(33.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(
                    1.dp,
                    MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
                    RoundedCornerShape(33.dp),
                )
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Tab.entries.forEach { destination ->
                val selected = destination == current
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier
                        .weight(1f)
                        .clip(CircleShape)
                        .clickable { onSelect(destination) }
                        .padding(vertical = 4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(
                                if (selected) Color(0xFF3A3A3C) else Color.Transparent,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = destination.icon,
                            contentDescription = destination.label,
                            tint = if (selected) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(21.dp),
                        )
                    }
                    Text(
                        text = destination.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }
}

@Preview(name = "Phone 390x844", widthDp = 390, heightDp = 844, showBackground = true)
@Composable
private fun CastPanelPhonePreview() {
    CastPanelTheme { CastPanelApp() }
}

@Preview(name = "Large 1280x800", widthDp = 1280, heightDp = 800, showBackground = true)
@Composable
private fun CastPanelLargePreview() {
    CastPanelTheme { CastPanelApp() }
}
