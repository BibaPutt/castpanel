package app.castpanel.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Small on-disk-less logo cache shared by all channel rows. The iptv-org
 * catalogue gives the official broadcaster logo URL in `channel.logo`.
 */
private object LogoCache {
    private val maxKb = (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt().coerceIn(4096, 16384)
    private val cache = object : LruCache<String, Bitmap>(maxKb) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    private val failed = HashSet<String>()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    fun peek(url: String): Bitmap? = cache.get(url)

    fun hasFailed(url: String): Boolean = synchronized(failed) { url in failed }

    suspend fun load(url: String, sizePx: Int): Bitmap? {
        if (url.isBlank() || hasFailed(url)) return null
        peek(url)?.let { return it }
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        return withContext(Dispatchers.IO.limitedParallelism(2)) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "CastPanel/0.2")
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        synchronized(failed) { failed += url }
                        return@use null
                    }
                    val bytes = resp.body?.bytes() ?: return@use null
                    val bmp = decodeScaled(bytes, sizePx)
                    if (bmp != null) cache.put(url, bmp)
                    else synchronized(failed) { failed += url }
                    bmp
                }
            } catch (_: Exception) {
                synchronized(failed) { failed += url }
                null
            }
        }
    }

    private fun decodeScaled(bytes: ByteArray, sizePx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= sizePx && bounds.outHeight / (sample * 2) >= sizePx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }
}

/**
 * Official channel logo with a quiet Live TV icon fallback. Never blocks the
 * UI thread and never crashes on a bad link.
 */
@Composable
fun ChannelLogo(
    url: String,
    name: String,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
) {
    val fallback = @Composable {
        Box(
            modifier = modifier
                .size(size)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.LiveTv,
                contentDescription = name,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(size * 0.55f),
            )
        }
    }
    if (url.isBlank()) {
        fallback()
        return
    }
    if (LogoCache.hasFailed(url)) {
        fallback()
        return
    }
    val initial = remember(url) { LogoCache.peek(url)?.asImageBitmap() }
    val bitmap by produceState<ImageBitmap?>(initialValue = initial, key1 = url) {
        if (value == null) value = LogoCache.load(url, 64)?.asImageBitmap()
    }
    val bmp = bitmap
    if (bmp == null) {
        fallback()
    } else {
        Image(
            bitmap = bmp,
            contentDescription = name,
            contentScale = ContentScale.Fit,
            modifier = modifier
                .size(size)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
    }
}
