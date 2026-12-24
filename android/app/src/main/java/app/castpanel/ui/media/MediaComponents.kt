package app.castpanel.ui.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** WatchWave palette (copied from its CSS tokens). */
val WwBg = Color(0xFF141414)
val WwCard = Color(0xFF1A1A1A)
val WwAccent = Color(0xFFE50914)
val WwText = Color(0xFFFFFFFF)
val WwMuted = Color(0xFFB3B3B3)
val WwBorder = Color(0x1AFFFFFF)
val WwChipBg = Color(0xFF2A2A2A)
val WwPlaceholder = Color(0xFF232323)

/** Tiny OkHttp image loader with an in-memory LRU. No Coil/Glide dependency. */
object WwImageLoader {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val lru = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun cached(url: String): Bitmap? = lru.get(url)

    suspend fun load(url: String): Bitmap? {
        lru.get(url)?.let { return it }
        return runCatching {
            withContext(Dispatchers.IO) {
                val req = Request.Builder().url(url).header("User-Agent", "CastPanel/0.2").build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body?.bytes() ?: return@use null
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bmp != null) lru.put(url, bmp)
                    bmp
                }
            }
        }.getOrNull()
    }
}

@Composable
fun RemoteImage(
    url: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    alignment: Alignment = Alignment.Center,
    alpha: Float = 1f,
) {
    var bmp by remember(url) { mutableStateOf(if (url.isNullOrBlank()) null else WwImageLoader.cached(url)) }
    LaunchedEffect(url) {
        if (!url.isNullOrBlank() && bmp == null) bmp = WwImageLoader.load(url)
    }
    Box(modifier.background(WwPlaceholder)) {
        val b = bmp
        if (b != null) {
            Image(
                bitmap = b.asImageBitmap(),
                contentDescription = null,
                contentScale = contentScale,
                alignment = alignment,
                alpha = alpha,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
fun WwIconButton(
    icon: ImageVector,
    contentDescription: String,
    size: Dp = 38.dp,
    tint: Color = WwText,
    background: Color = Color(0x99000000),
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(background)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) tint else WwMuted.copy(alpha = 0.5f),
            modifier = Modifier.size(size * 0.52f),
        )
    }
}

@Composable
fun WwButton(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    filled: Boolean = true,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (filled) WwAccent else WwChipBg)
            .border(1.dp, if (filled) Color.Transparent else WwBorder, RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = if (enabled) WwText else WwMuted, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text = text,
            color = if (enabled) WwText else WwMuted,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

@Composable
fun WwChip(text: String, selected: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) WwText else WwChipBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    ) {
        Text(
            text = text,
            color = if (selected) WwBg else WwText,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = WwText,
        fontSize = 17.sp,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 10.dp),
    )
}

/**
 * 2:3 poster card used by shelves and the browse grid.
 * [width] = null makes the card fill its parent (grid cell).
 */
@Composable
fun PosterCard(
    title: MediaTitle,
    modifier: Modifier = Modifier,
    width: Dp? = 118.dp,
    showLabel: Boolean = true,
    subtitle: String? = null,
    onClick: () -> Unit,
) {
    Column(
        modifier = (if (width != null) modifier.width(width) else modifier.fillMaxWidth())
            .clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(8.dp))
                .background(WwCard),
            contentAlignment = Alignment.Center,
        ) {
            val img = title.posterUrl ?: title.backdropUrl
            if (img != null) {
                RemoteImage(img, modifier = Modifier.fillMaxSize())
            } else {
                Text(
                    text = initialsOf(title.title),
                    color = WwMuted,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Black,
                )
            }
        }
        if (showLabel) {
            Spacer(Modifier.height(5.dp))
            Text(
                text = title.title,
                color = WwText,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = WwMuted,
                    fontSize = 10.sp,
                    lineHeight = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

fun initialsOf(title: String): String {
    val words = title.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
    if (words.isEmpty()) return "?"
    return words.take(2).joinToString("") { it.first().uppercase() }
}

fun formatTime(sec: Double): String {
    if (!sec.isFinite() || sec <= 0.0) return "0:00"
    val total = sec.roundToInt()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

fun formatRuntime(min: Int): String {
    if (min <= 0) return ""
    val h = min / 60
    val m = min % 60
    return when {
        h > 0 && m > 0 -> "${h}h ${m}m"
        h > 0 -> "${h}h"
        else -> "${m}m"
    }
}

fun metaLine(title: MediaTitle): String {
    val parts = ArrayList<String>()
    if (title.year.isNotBlank()) parts.add(title.year)
    if (title.rating > 0.0) parts.add("★ %.1f".format(title.rating))
    if (title.genres.isNotEmpty()) parts.add(title.genres.take(3).joinToString(" • "))
    return parts.joinToString("  ·  ")
}

fun episodeLabel(title: MediaTitle, season: Int?, episode: Int?, episodeTitle: String?): String {
    if (title.kind == MediaKind.Movie) return ""
    val s = season ?: 1
    val e = episode ?: 1
    return if (episodeTitle.isNullOrBlank()) "S$s E$e" else "S$s E$e · $episodeTitle"
}
