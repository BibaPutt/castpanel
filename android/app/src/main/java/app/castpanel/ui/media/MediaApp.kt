package app.castpanel.ui.media

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.castpanel.ui.CastPanelState
import app.castpanel.ui.media.data.MediaRepository
import kotlinx.coroutines.launch

/** Internal WatchWave-style dock for the Movies & TV section. */
enum class MediaDock(val label: String, val icon: ImageVector) {
    Home("Home", Icons.Filled.Home),
    Movies("Movies", Icons.Filled.Movie),
    Series("Series", Icons.Filled.Tv),
    Anime("Anime", Icons.Filled.AutoAwesome),
}

/** Sub-screens stacked on top of the dock root (Detail / Search). */
sealed interface MediaOverlay {
    data class Detail(val title: MediaTitle) : MediaOverlay
    data object Search : MediaOverlay
}

enum class PlayMode(val label: String) {
    Phone("Play on phone"),
    Tv("Play on TV"),
}

/** Next episode for the "Next episode" button in both players. */
data class PlayEpisode(val season: Int, val episode: Int, val name: String)

/**
 * One active playback. [requestId] changes on every new play/next/auto-retry
 * so players restart cleanly. When [auto] is true, [candidates] holds the
 * remaining sources to try in order whenever [source] fails.
 */
data class PlayRequest(
    val title: MediaTitle,
    val source: StreamSource,
    val season: Int? = null,
    val episode: Int? = null,
    val episodeTitle: String? = null,
    val mode: PlayMode = PlayMode.Phone,
    val requestId: Long = 0L,
    val auto: Boolean = false,
    /** Remaining sources to try in Auto mode when [source] fails. */
    val candidates: List<StreamSource> = emptyList(),
    /** 0-based position of [source] in the Auto list + the Auto list size. */
    val autoIndex: Int = 0,
    val autoTotal: Int = 0,
)

/** Title + episode waiting for the user to pick a source in the source sheet. */
data class SourcePickerRequest(
    val title: MediaTitle,
    val season: Int? = null,
    val episode: Int? = null,
    val episodeTitle: String? = null,
    val mode: PlayMode = PlayMode.Phone,
)

/**
 * WatchWave-style Movies & TV section: catalog from TMDB (via WatchWave's
 * public proxy) + AniList + the bundled free shelf, with phone (Media3 /
 * WebView) and TV (Pi link lane) playback. Entry point from CastPanelApp.
 */
@Composable
fun MediaApp(
    state: CastPanelState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val repo = remember { MediaRepository(ctx.applicationContext, scope) }
    DisposableEffect(repo) {
        repo.start()
        onDispose { repo.shutdown() }
    }

    val shelves by repo.shelves.collectAsState()
    val continueWatching by repo.continueWatching.collectAsState()
    val loading by repo.loading.collectAsState()
    val error by repo.error.collectAsState()

    var dock by remember { mutableStateOf(MediaDock.Home) }
    var overlays by remember { mutableStateOf<List<MediaOverlay>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var picker by remember { mutableStateOf<SourcePickerRequest?>(null) }
    var playback by remember { mutableStateOf<PlayRequest?>(null) }
    var requestSeq by remember { mutableStateOf(0L) }
    val overlay = overlays.lastOrNull()

    fun askToPlay(
        title: MediaTitle,
        season: Int? = null,
        episode: Int? = null,
        episodeTitle: String? = null,
        mode: PlayMode,
    ) {
        // Series/anime always carry an explicit season/episode so history and
        // provider URLs stay consistent (default S1 E1 when none was picked).
        val s = if (title.kind == MediaKind.Movie) null else (season ?: 1)
        val e = if (title.kind == MediaKind.Movie) null else (episode ?: 1)
        picker = SourcePickerRequest(title, s, e, episodeTitle, mode)
    }

    fun startPlayback(req: SourcePickerRequest, source: StreamSource, all: List<StreamSource>, auto: Boolean) {
        requestSeq += 1
        playback = PlayRequest(
            title = req.title,
            source = source,
            season = req.season,
            episode = req.episode,
            episodeTitle = req.episodeTitle,
            mode = req.mode,
            requestId = requestSeq,
            auto = auto,
            candidates = if (auto) all.filter { it.url != source.url } else emptyList(),
            autoIndex = 0,
            autoTotal = if (auto) all.size else 0,
        )
    }

    /** Auto mode: the current source failed, move to the next candidate. */
    fun advanceAuto() {
        val cur = playback ?: return
        if (!cur.auto) return
        val nextSrc = cur.candidates.firstOrNull() ?: return
        requestSeq += 1
        playback = cur.copy(
            source = nextSrc,
            candidates = cur.candidates.drop(1),
            requestId = requestSeq,
            autoIndex = cur.autoIndex + 1,
        )
    }

    fun playNext(next: PlayEpisode) {
        val cur = playback ?: return
        scope.launch {
            val list = repo.sources(cur.title, next.season, next.episode)
            val src = list.firstOrNull() ?: return@launch
            requestSeq += 1
            playback = cur.copy(
                source = src,
                season = next.season,
                episode = next.episode,
                episodeTitle = next.name,
                requestId = requestSeq,
                candidates = if (cur.auto) list.filter { it.url != src.url } else emptyList(),
                autoIndex = 0,
                autoTotal = if (cur.auto) list.size else 0,
            )
        }
    }

    fun openSearch() {
        searchQuery = ""
        overlays = overlays + MediaOverlay.Search
    }

    fun goBack() {
        when {
            overlays.isNotEmpty() -> {
                if (overlays.last() is MediaOverlay.Search) searchQuery = ""
                overlays = overlays.dropLast(1)
            }
            dock != MediaDock.Home -> dock = MediaDock.Home
            else -> onBack()
        }
    }

    // The playback host installs its own BackHandler while it is visible.
    BackHandler(enabled = playback == null) { goBack() }

    Box(modifier = modifier.fillMaxSize().background(WwBg)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            if (overlay is MediaOverlay.Search) {
                SearchTopBar(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    onBack = {
                        searchQuery = ""
                        overlays = overlays.dropLast(1)
                    },
                )
            } else {
                MediaTopBar(
                    onBack = { goBack() },
                    onSearch = { openSearch() },
                    onRefresh = if (overlay == null && dock == MediaDock.Home) ({ repo.refresh(true) }) else null,
                    refreshing = loading,
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (overlay) {
                    is MediaOverlay.Detail -> MediaDetailScreen(
                        title = overlay.title,
                        repo = repo,
                        onPlay = { t, s, e, epTitle, mode -> askToPlay(t, s, e, epTitle, mode) },
                        onOpenTitle = { t -> overlays = overlays + MediaOverlay.Detail(t) },
                    )

                    MediaOverlay.Search -> MediaSearchScreen(
                        query = searchQuery,
                        repo = repo,
                        onOpenDetail = { overlays = overlays + MediaOverlay.Detail(it) },
                    )

                    null -> when (dock) {
                        MediaDock.Home -> MediaHomeScreen(
                            shelves = shelves,
                            continueWatching = continueWatching,
                            loading = loading,
                            error = error,
                            onRefresh = { repo.refresh(true) },
                            onOpenDetail = { overlays = overlays + MediaOverlay.Detail(it) },
                            onPlay = { t, mode -> askToPlay(t, mode = mode) },
                            onRemoveContinue = { repo.removeContinue(it.title.key) },
                        )

                        MediaDock.Movies -> MediaBrowseScreen(
                            kind = MediaKind.Movie,
                            repo = repo,
                            onOpenDetail = { overlays = overlays + MediaOverlay.Detail(it) },
                        )

                        MediaDock.Series -> MediaBrowseScreen(
                            kind = MediaKind.Series,
                            repo = repo,
                            onOpenDetail = { overlays = overlays + MediaOverlay.Detail(it) },
                        )

                        MediaDock.Anime -> MediaBrowseScreen(
                            kind = MediaKind.Anime,
                            repo = repo,
                            onOpenDetail = { overlays = overlays + MediaOverlay.Detail(it) },
                        )
                    }
                }
            }

            if (overlay == null) {
                MediaDockBar(current = dock, onSelect = { dock = it })
            }
        }

        // Source picker (modal bottom sheet inside the media Box). Sources are
        // resolved fresh for every open (PlavioHD links are short-lived), with
        // the embed list as fallback.
        picker?.let { req ->
            val loaded = produceState<List<StreamSource>?>(
                initialValue = null,
                key1 = req.title.key,
                key2 = req.season,
                key3 = req.episode,
            ) {
                value = repo.sources(req.title, req.season, req.episode)
            }
            val list = loaded.value
            MediaSourceSheet(
                request = req,
                sources = list.orEmpty(),
                loading = list == null,
                onDismiss = { picker = null },
                onPick = { src, auto ->
                    picker = null
                    startPlayback(req, src, list.orEmpty(), auto)
                },
            )
        }

        // Full-screen playback host: phone player or TV remote-control player.
        playback?.let { req ->
            key(req.requestId) {
                PlaybackHost(
                    request = req,
                    repo = repo,
                    state = state,
                    onClose = { playback = null },
                    onPlayNext = { next -> playNext(next) },
                    onSendToTv = { playback = req.copy(mode = PlayMode.Tv, requestId = ++requestSeq) },
                    onSourceFailed = { advanceAuto() },
                )
            }
        }
    }
}

@Composable
private fun MediaTopBar(
    onBack: () -> Unit,
    onSearch: () -> Unit,
    onRefresh: (() -> Unit)?,
    refreshing: Boolean,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WwIconButton(
            icon = Icons.Filled.ArrowBack,
            contentDescription = "Back",
            background = Color.Transparent,
            onClick = onBack,
        )
        Spacer(Modifier.width(2.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
            Text(
                text = "MOVIES",
                color = WwText,
                fontSize = 15.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.sp,
            )
            Text(
                text = " & ",
                color = WwAccent,
                fontSize = 15.sp,
                fontWeight = FontWeight.Black,
            )
            Text(
                text = "TV",
                color = WwText,
                fontSize = 15.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.sp,
            )
        }
        if (onRefresh != null) {
            if (refreshing) {
                WwIconButton(
                    icon = Icons.Filled.Sync,
                    contentDescription = "Refreshing catalog",
                    background = Color.Transparent,
                    enabled = false,
                    onClick = {},
                )
            } else {
                WwIconButton(
                    icon = Icons.Filled.Refresh,
                    contentDescription = "Refresh catalog",
                    background = Color.Transparent,
                    onClick = onRefresh,
                )
            }
        }
        WwIconButton(
            icon = Icons.Filled.Search,
            contentDescription = "Search",
            background = Color.Transparent,
            onClick = onSearch,
        )
    }
}

@Composable
private fun SearchTopBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onBack: () -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        // Wait one frame so the field is attached before asking for focus.
        runCatching { focusRequester.requestFocus() }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WwIconButton(
            icon = Icons.Filled.ArrowBack,
            contentDescription = "Back",
            background = Color.Transparent,
            onClick = onBack,
        )
        Spacer(Modifier.width(4.dp))
        Row(
            modifier = Modifier
                .weight(1f)
                .height(42.dp)
                .clip(RoundedCornerShape(50))
                .background(WwChipBg)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
                tint = WwMuted,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = TextStyle(color = WwText, fontSize = 14.sp),
                cursorBrush = SolidColor(WwAccent),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text(
                                text = "Search movies, series, anime…",
                                color = WwMuted,
                                fontSize = 14.sp,
                                maxLines = 1,
                            )
                        }
                        inner()
                    }
                },
            )
            if (query.isNotEmpty()) {
                WwIconButton(
                    icon = Icons.Filled.Close,
                    contentDescription = "Clear search",
                    size = 24.dp,
                    background = Color.Transparent,
                    onClick = { onQueryChange("") },
                )
            }
        }
    }
}

@Composable
private fun MediaDockBar(
    current: MediaDock,
    onSelect: (MediaDock) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .clip(RoundedCornerShape(30.dp))
                .background(Color(0xF0191919))
                .border(1.dp, WwBorder, RoundedCornerShape(30.dp))
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MediaDock.entries.forEach { item ->
                val selected = item == current
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clip(RoundedCornerShape(26.dp))
                        .clickable { onSelect(item) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(if (selected) WwAccent else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = item.label,
                            tint = if (selected) WwText else WwMuted,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = item.label,
                        color = if (selected) WwText else WwMuted,
                        fontSize = 10.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
