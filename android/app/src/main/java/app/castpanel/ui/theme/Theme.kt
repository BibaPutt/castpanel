package app.castpanel.ui.theme

import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

private val DarkScheme = darkColorScheme(
    primary = OnSurface,
    onPrimary = Surface,
    secondary = AccentRed,
    onSecondary = OnSurface,
    background = Surface,
    onBackground = OnSurface,
    surface = Surface,
    onSurface = OnSurface,
    surfaceVariant = SurfaceVariant,
    onSurfaceVariant = OnSurfaceVar,
    outline = Outline,
    error = AccentRed,
    onError = OnSurface,
)

private val LightScheme = lightColorScheme(
    primary = OnSurfaceLight,
    onPrimary = SurfaceLight,
    secondary = AccentRed,
    onSecondary = OnSurfaceLight,
    background = SurfaceLight,
    onBackground = OnSurfaceLight,
    surface = SurfaceLight,
    onSurface = OnSurfaceLight,
    surfaceVariant = SurfaceVarLight,
    onSurfaceVariant = OnSurfaceVarL,
    outline = OutlineLight,
    error = AccentRed,
    onError = OnSurfaceLight,
)

/**
 * CastPanel theme. Dark by default (PLAN.md §2); the light scheme exists but
 * M0 always launches dark unless [darkTheme] is overridden by a caller.
 */
@Composable
fun CastPanelTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkScheme else LightScheme,
        typography = CastTypography,
        shapes = CastShapes,
        content = content,
    )
}

/**
 * True when the user has disabled animations system-wide
 * (`Settings.Global.ANIMATOR_DURATION_SCALE == 0`, PLAN.md §4.1).
 * Callers must make content swaps instant in that case.
 */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }
}
