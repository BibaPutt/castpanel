package app.castpanel.ui.media

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Home of the Movies & TV section: cinematic hero, Continue Watching row,
 * then every catalog shelf as a horizontal poster row.
 */
@Composable
fun MediaHomeScreen(
    shelves: List<MediaShelf>,
    continueWatching: List<ContinueItem>,
    loading: Boolean,
    error: String?,
    onRefresh: () -> Unit,
    onOpenDetail: (MediaTitle) -> Unit,
    onPlay: (MediaTitle, PlayMode) -> Unit,
    onRemoveContinue: (ContinueItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Hero = first item of the first non-demo shelf (falls back to any shelf).
    val hero = remember(shelves) {
        val shelf = shelves.firstOrNull { it.id != "free" && it.items.isNotEmpty() }
            ?: shelves.firstOrNull { it.items.isNotEmpty() }
        shelf?.items?.firstOrNull()
    }

    LazyColumn(
        modifier = modifier.fillMaxSize().background(WwBg),
        contentPadding = PaddingValues(bottom = 12.dp),
    ) {
        if (error != null) {
            item(key = "error") {
                HomeErrorBanner(message = error, onRetry = onRefresh)
            }
        }

        if (hero != null) {
            item(key = "hero") {
                MediaHero(
                    title = hero,
                    onPlay = { mode -> onPlay(hero, mode) },
                    onMoreInfo = { onOpenDetail(hero) },
                )
            }
        } else if (shelves.isEmpty()) {
            item(key = "empty") {
                if (loading) {
                    HomeLoading()
                } else {
                    HomeEmpty(onRefresh)
                }
            }
        }

        if (continueWatching.isNotEmpty()) {
            item(key = "cw_header") { SectionHeader("Continue Watching") }
            item(key = "cw_row") {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(
                        items = continueWatching,
                        key = { "${it.title.key}#${it.season}#${it.episode}" },
                    ) { item ->
                        ContinueCard(
                            item = item,
                            onClick = { onOpenDetail(item.title) },
                            onRemove = { onRemoveContinue(item) },
                        )
                    }
                }
            }
        }

        shelves.forEach { shelf ->
            if (shelf.items.isNotEmpty()) {
                item(key = "sh_${shelf.id}") { SectionHeader(shelf.title) }
                item(key = "row_${shelf.id}") {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(items = shelf.items, key = { it.key }) { title ->
                            PosterCard(
                                title = title,
                                width = 118.dp,
                                onClick = { onOpenDetail(title) },
                            )
                        }
                    }
                }
            }
        }

        if (loading && shelves.isNotEmpty()) {
            item(key = "loading_more") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = WwAccent,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Refreshing catalog…", color = WwMuted, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun MediaHero(
    title: MediaTitle,
    onPlay: (PlayMode) -> Unit,
    onMoreInfo: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(430.dp),
    ) {
        val img = title.backdropUrl ?: title.posterUrl
        if (img != null) {
            RemoteImage(
                url = img,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
            )
        } else {
            Box(
                modifier = Modifier.fillMaxSize().background(WwCard),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = initialsOf(title.title),
                    color = WwMuted.copy(alpha = 0.4f),
                    fontSize = 72.sp,
                    fontWeight = FontWeight.Black,
                )
            }
        }
        // Darkening scrim so the title and buttons stay readable.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colorStops = arrayOf(
                            0.0f to Color(0x33000000),
                            0.45f to Color(0x66000000),
                            1.0f to WwBg,
                        ),
                    ),
                ),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Text(
                text = title.title,
                color = WwText,
                fontSize = 27.sp,
                lineHeight = 32.sp,
                fontWeight = FontWeight.Black,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            val meta = metaLine(title)
            if (meta.isNotBlank()) {
                Text(
                    text = meta,
                    color = WwMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (title.overview.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = title.overview,
                    color = WwMuted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WwButton(
                    text = "Play on phone",
                    icon = Icons.Filled.PlayArrow,
                    filled = true,
                    onClick = { onPlay(PlayMode.Phone) },
                )
                WwButton(
                    text = "Play on TV",
                    icon = Icons.Filled.Tv,
                    filled = false,
                    onClick = { onPlay(PlayMode.Tv) },
                )
                WwIconButton(
                    icon = Icons.Filled.Info,
                    contentDescription = "More info",
                    size = 40.dp,
                    onClick = onMoreInfo,
                )
            }
        }
    }
}

@Composable
private fun ContinueCard(
    item: ContinueItem,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    val t = item.title
    Column(
        modifier = Modifier
            .width(172.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(96.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(WwCard),
        ) {
            val img = t.backdropUrl ?: t.posterUrl
            if (img != null) {
                RemoteImage(url = img, modifier = Modifier.fillMaxSize())
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = initialsOf(t.title),
                        color = WwMuted,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Black,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(34.dp)
                    .background(
                        Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))),
                    ),
            )
            if (item.durationSec > 0.0) {
                val frac = (item.positionSec / item.durationSec).coerceIn(0.02, 1.0).toFloat()
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color(0x55FFFFFF)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(frac)
                            .height(3.dp)
                            .background(WwAccent),
                    )
                }
            }
            Text(
                text = if (item.target == "tv") "TV" else "PHONE",
                color = WwText,
                fontSize = 8.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.6.sp,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color(0x99000000))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Color(0x99000000))
                    .clickable(onClick = onRemove),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Remove from Continue Watching",
                    tint = WwText,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(
            text = t.title,
            color = WwText,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val sub = when {
            t.kind != MediaKind.Movie && item.season != null && item.episode != null ->
                "S${item.season} E${item.episode}" +
                    if (item.episodeTitle.isNotBlank()) " · ${item.episodeTitle}" else ""
            item.positionSec > 0.0 -> "Resume ${formatTime(item.positionSec)}"
            else -> t.source
        }
        Text(
            text = sub,
            color = WwMuted,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HomeErrorBanner(message: String, onRetry: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF241414))
            .border(1.dp, WwAccent.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message,
            color = WwText,
            fontSize = 12.sp,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        WwChip(text = "Retry", selected = false, onClick = onRetry)
    }
}

@Composable
private fun HomeLoading() {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 90.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator(color = WwAccent, strokeWidth = 3.dp)
        Spacer(Modifier.height(14.dp))
        Text("Loading catalog…", color = WwMuted, fontSize = 13.sp)
    }
}

@Composable
private fun HomeEmpty(onRefresh: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 90.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Nothing here yet",
            color = WwText,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "The catalog could not be loaded. Check the internet connection and try again.",
            color = WwMuted,
            fontSize = 13.sp,
        )
        Spacer(Modifier.height(14.dp))
        WwButton(text = "Try again", filled = true, onClick = onRefresh)
    }
}
