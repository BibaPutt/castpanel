package app.castpanel.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import app.castpanel.ui.theme.Surface

/**
 * Blurred artwork backdrop (PLAN.md §4.1): downscaled art under a 40% black
 * scrim. M0 has no real artwork pipeline yet, so [artColors] are drawn as
 * soft radial blobs; with no colors the backdrop is the flat Surface
 * fallback exactly as specified.
 */
@Composable
fun ArtworkBackdrop(
    modifier: Modifier = Modifier,
    artColors: List<Color> = emptyList(),
    artwork: ImageBitmap? = null,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val surface = MaterialTheme.colorScheme.surface
    // Heavy blur wash: shrink the sleeve to 24x24 first (smooth at any
    // API level, cheap), then apply a strong Gaussian blur. No shapes
    // from the cover stay readable behind the UI text.
    val washArt = remember(artwork) {
        artwork?.let { bmp ->
            try {
                val small = Bitmap.createScaledBitmap(
                    bmp.asAndroidBitmap(), 24, 24, true,
                )
                small.asImageBitmap()
            } catch (_: Throwable) {
                bmp
            }
        }
    }
    Box(modifier = modifier) {
        if (washArt != null) {
            Image(
                bitmap = washArt,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .blur(80.dp, BlurredEdgeTreatment.Unbounded)
                    .alpha(0.85f),
            )
            // Darker scrim so white text stays easy to read.
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawRect(Color.Black.copy(alpha = 0.58f))
            }
        } else if (artColors.isEmpty()) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawRect(surface)
            }
        } else {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawRect(Surface)
                val w = size.width
                val h = size.height
                artColors.forEachIndexed { index, color ->
                    val center = when (index % 3) {
                        0 -> Offset(w * 0.25f, h * 0.30f)
                        1 -> Offset(w * 0.78f, h * 0.55f)
                        else -> Offset(w * 0.45f, h * 0.85f)
                    }
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(color.copy(alpha = 0.85f), Color.Transparent),
                            center = center,
                            radius = maxOf(w, h) * 0.55f,
                        ),
                        center = center,
                        radius = maxOf(w, h) * 0.55f,
                    )
                }
                // 40% black scrim over the artwork.
                drawRect(Color.Black.copy(alpha = 0.40f))
            }
        }
        content()
    }
}
