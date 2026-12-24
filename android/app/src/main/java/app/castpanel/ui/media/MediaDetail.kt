package app.castpanel.ui.media

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.castpanel.ui.media.data.MediaRepository

/**
 * Title detail: backdrop + poster header, Play on phone / Play on TV,
 * overview, season selector + episode rows (each with phone / TV buttons),
 * cast, "More like this".
 */
@Composable
fun MediaDetailScreen(
    title: MediaTitle,
    repo: MediaRepository,
    onPlay: (MediaTitle, Int?, Int?, String?, PlayMode) -> Unit,
    onOpenTitle: (MediaTitle) -> Unit,
    modifier: Modifier = Modifier,
) {
    var detail by remember(title.key) { mutableStateOf<MediaDetail?>(null) }
    var loading by remember(title.key) { mutableStateOf(true) }
    var error by remember(title.key) { mutableStateOf<String?>(null) }
    var reloadTick by remember(title.key) { mutableStateOf(0) }
    var selectedSeason by remember(title.key) { mutableStateOf(1) }

    LaunchedEffect(title.key, reloadTick) {
        loading = true
        error = null
        runCatching { repo.detail(title) }
            .onSuccess { d ->
                detail = d
                val first = d.seasons.firstOrNull { it.episodes.isNotEmpty() }?.season
                selectedSeason = first ?: 1
            }
            .onFailure { error = it.message ?: "Could not load details." }
        loading = false
    }

    val d = detail
    val overview = d?.title?.overview?.takeIf { it.isNotBlank() } ?: title.overview
    val seasons = d?.seasons.orEmpty()
    val currentSeason = seasons.firstOrNull { it.season == selectedSeason }
        ?: seasons.firstOrNull { it.episodes.isNotEmpty() }
    val episodes = currentSeason?.episodes.orEmpty()
    val primarySeason: Int? = if (title.kind == MediaKind.Movie) null else (currentSeason?.season ?: selectedSeason)
    val primaryEpisode: Int? = if (title.kind == MediaKind.Movie) null else (episodes.firstOrNull()?.episode ?: 1)
    val primaryEpisodeTitle: String? = if (title.kind == MediaKind.Movie) null else episodes.firstOrNull()?.name

    LazyColumn(
        modifier = modifier.fillMaxSize().background(WwBg),
        contentPadding = PaddingValues(bottom = 26.dp),
    ) {
        item(key = "header") {
            DetailHeader(title = title, detail = d)
        }

        item(key = "actions") {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WwButton(
                    text = "Play on phone",
                    icon = Icons.Filled.PlayArrow,
                    filled = true,
                    modifier = Modifier.weight(1f),
                    onClick = { onPlay(title, primarySeason, primaryEpisode, primaryEpisodeTitle, PlayMode.Phone) },
                )
                WwButton(
                    text = "Play on TV",
                    icon = Icons.Filled.Tv,
                    filled = false,
                    modifier = Modifier.weight(1f),
                    onClick = { onPlay(title, primarySeason, primaryEpisode, primaryEpisodeTitle, PlayMode.Tv) },
                )
            }
        }

        if (loading && d == null) {
            item(key = "loading") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 26.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = WwAccent)
                    Spacer(Modifier.width(10.dp))
                    Text("Loading details…", color = WwMuted, fontSize = 12.sp)
                }
            }
        }

        if (error != null) {
            item(key = "error") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = error.orEmpty(),
                        color = WwMuted,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    WwChip(text = "Retry", selected = false, onClick = { reloadTick += 1 })
                }
            }
        }

        if (overview.isNotBlank()) {
            item(key = "overview") {
                Text(
                    text = overview,
                    color = WwMuted,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
        }

        if (seasons.isNotEmpty()) {
            item(key = "episodes_header") { SectionHeader("Episodes") }
            item(key = "season_row") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    seasons.forEach { s ->
                        WwChip(
                            text = "S${s.season}",
                            selected = currentSeason?.season == s.season,
                            onClick = { selectedSeason = s.season },
                        )
                    }
                }
            }
            item(key = "season_name") {
                Text(
                    text = currentSeason?.name?.takeIf { it.isNotBlank() } ?: "Season ${currentSeason?.season ?: 1}",
                    color = WwMuted,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp),
                )
            }
            items(
                items = episodes,
                key = { "ep_${it.season}_${it.episode}" },
            ) { ep ->
                EpisodeRow(
                    episode = ep,
                    onPlayPhone = { onPlay(title, ep.season, ep.episode, ep.name, PlayMode.Phone) },
                    onPlayTv = { onPlay(title, ep.season, ep.episode, ep.name, PlayMode.Tv) },
                )
            }
        }

        val cast = d?.cast.orEmpty()
        if (cast.isNotEmpty()) {
            item(key = "cast_header") { SectionHeader("Cast") }
            item(key = "cast_row") {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(items = cast, key = { "cast_$it" }) { name ->
                        Text(
                            text = name,
                            color = WwText,
                            fontSize = 12.sp,
                            maxLines = 1,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(WwChipBg)
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                        )
                    }
                }
            }
        }

        val similar = d?.similar.orEmpty().filter { it.key != title.key }
        if (similar.isNotEmpty()) {
            item(key = "similar_header") { SectionHeader("More like this") }
            item(key = "similar_row") {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(items = similar, key = { "sim_${it.key}" }) { other ->
                        PosterCard(
                            title = other,
                            width = 118.dp,
                            onClick = { onOpenTitle(other) },
                        )
                    }
                }
            }
        }

        item(key = "disclaimer") {
            Text(
                text = "Sources are third-party embeds; CastPanel does not host any video.",
                color = WwMuted.copy(alpha = 0.75f),
                fontSize = 10.sp,
                lineHeight = 14.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
            )
        }
    }
}

@Composable
private fun DetailHeader(title: MediaTitle, detail: MediaDetail?) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(252.dp)
            .background(WwCard),
    ) {
        val backdrop = title.backdropUrl ?: title.posterUrl
        if (backdrop != null) {
            RemoteImage(
                url = backdrop,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
            )
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = initialsOf(title.title),
                    color = WwMuted.copy(alpha = 0.35f),
                    fontSize = 64.sp,
                    fontWeight = FontWeight.Black,
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colorStops = arrayOf(
                            0.0f to Color(0x22000000),
                            0.5f to Color(0x77000000),
                            1.0f to WwBg,
                        ),
                    ),
                ),
        )
        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Box(
                modifier = Modifier
                    .width(88.dp)
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(8.dp))
                    .border(1.dp, WwBorder, RoundedCornerShape(8.dp))
                    .background(WwCard),
                contentAlignment = Alignment.Center,
            ) {
                val poster = title.posterUrl ?: title.backdropUrl
                if (poster != null) {
                    RemoteImage(url = poster, modifier = Modifier.fillMaxSize())
                } else {
                    Text(
                        text = initialsOf(title.title),
                        color = WwMuted,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Black,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title.title,
                    color = WwText,
                    fontSize = 20.sp,
                    lineHeight = 24.sp,
                    fontWeight = FontWeight.Black,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                val meta = metaLine(title)
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        color = WwMuted,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val runtime = formatRuntime(detail?.runtimeMin ?: 0)
                val extra = ArrayList<String>()
                if (runtime.isNotBlank()) extra.add(runtime)
                if (title.source.isNotBlank()) extra.add(title.source)
                if (extra.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = extra.joinToString(" · "),
                        color = WwMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val tagline = detail?.tagline.orEmpty()
                if (tagline.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "“$tagline”",
                        color = WwMuted,
                        fontSize = 11.sp,
                        fontStyle = FontStyle.Italic,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val status = detail?.status.orEmpty()
                if (status.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = status,
                        color = WwMuted,
                        fontSize = 10.sp,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun EpisodeRow(
    episode: MediaEpisode,
    onPlayPhone: () -> Unit,
    onPlayTv: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(WwCard)
            .padding(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .width(92.dp)
                .height(52.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(WwPlaceholder),
            contentAlignment = Alignment.Center,
        ) {
            if (!episode.stillUrl.isNullOrBlank()) {
                RemoteImage(url = episode.stillUrl, modifier = Modifier.fillMaxSize())
            } else {
                Text(
                    text = "E${episode.episode}",
                    color = WwMuted,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "E${episode.episode} · ${episode.name.ifBlank { "Episode ${episode.episode}" }}",
                color = WwText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = ArrayList<String>()
            if (episode.airDate.isNotBlank()) sub.add(episode.airDate)
            val rt = formatRuntime(episode.runtimeMin)
            if (rt.isNotBlank()) sub.add(rt)
            if (sub.isNotEmpty()) {
                Text(
                    text = sub.joinToString(" · "),
                    color = WwMuted,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        WwIconButton(
            icon = Icons.Filled.PlayCircle,
            contentDescription = "Play episode ${episode.episode} on phone",
            size = 34.dp,
            background = WwChipBg,
            onClick = onPlayPhone,
        )
        Spacer(Modifier.width(4.dp))
        WwIconButton(
            icon = Icons.Filled.Tv,
            contentDescription = "Play episode ${episode.episode} on TV",
            size = 34.dp,
            background = WwChipBg,
            onClick = onPlayTv,
        )
    }
}

/**
 * Source picker bottom sheet: provider name + subtitle, Direct streams first
 * (repo.sources already orders them that way). "Auto" walks the list until a
 * source actually plays; tapping one source plays only that one (manual).
 * [onPick] receives the chosen source and whether Auto mode is on.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaSourceSheet(
    request: SourcePickerRequest,
    sources: List<StreamSource>,
    loading: Boolean = false,
    onDismiss: () -> Unit,
    onPick: (StreamSource, Boolean) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = WwCard,
        contentColor = WwText,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 4.dp)
                    .size(width = 40.dp, height = 4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(WwBorder),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 20.dp),
        ) {
            Text(
                text = request.title.title,
                color = WwText,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val ep = episodeLabel(request.title, request.season, request.episode, request.episodeTitle)
            val sub = if (ep.isBlank()) request.mode.label else "${request.mode.label} · $ep"
            Text(text = sub, color = WwMuted, fontSize = 12.sp)
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Choose a source",
                color = WwText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))

            if (loading) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        color = WwAccent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "Finding working sources…",
                        color = WwMuted,
                        fontSize = 13.sp,
                    )
                }
                Spacer(Modifier.height(6.dp))
            } else if (sources.isEmpty()) {
                Text(
                    text = "No sources available for this title.",
                    color = WwMuted,
                    fontSize = 13.sp,
                )
            } else {
                // Auto: try the best source first and keep moving down the
                // list whenever one fails.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(WwAccent.copy(alpha = 0.22f))
                        .border(1.dp, WwAccent, RoundedCornerShape(10.dp))
                        .clickable { onPick(sources.first(), true) }
                        .padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Bolt,
                        contentDescription = null,
                        tint = WwText,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Auto — best working source",
                            color = WwText,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "Tries ${sources.size} source(s) in order until one plays",
                            color = WwMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(
                        imageVector = if (request.mode == PlayMode.Tv) Icons.Filled.Tv else Icons.Filled.PlayArrow,
                        contentDescription = null,
                        tint = WwText,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    sources.forEach { src ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(WwBg)
                                .border(
                                    1.dp,
                                    if (src.isDirect) WwAccent.copy(alpha = 0.55f) else WwBorder,
                                    RoundedCornerShape(10.dp),
                                )
                                .clickable { onPick(src, false) }
                                .padding(horizontal = 12.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = src.name,
                                        color = WwText,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (src.isDirect) {
                                        Spacer(Modifier.width(6.dp))
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(WwAccent)
                                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                        ) {
                                            Text(
                                                text = "DIRECT",
                                                color = WwText,
                                                fontSize = 8.sp,
                                                fontWeight = FontWeight.Bold,
                                                letterSpacing = 0.5.sp,
                                            )
                                        }
                                    }
                                }
                                if (src.subtitle.isNotBlank()) {
                                    Text(
                                        text = src.subtitle,
                                        color = WwMuted,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Icon(
                                imageVector = if (request.mode == PlayMode.Tv) Icons.Filled.Tv else Icons.Filled.PlayArrow,
                                contentDescription = null,
                                tint = WwText,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                text = "Community sources (PlavioHD + embed providers) are third-party links; CastPanel does not host " +
                    "any video. Auto is best for phone playback; for TV, a manual direct source is the most reliable.",
                color = WwMuted,
                fontSize = 10.sp,
                lineHeight = 14.sp,
            )
        }
    }
}
