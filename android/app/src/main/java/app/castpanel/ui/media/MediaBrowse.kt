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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.castpanel.ui.media.data.MediaRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class FilterKind(val title: String) {
    Genre("Genre"),
    Year("Year"),
    Language("Language"),
    Rating("Rating"),
    Source("Source"),
}

private val YEAR_OPTIONS: List<Pair<String, Pair<Int?, Int?>>> = listOf(
    "Any year" to (null to null),
    "2026" to (2026 to 2026),
    "2025" to (2025 to 2025),
    "2024" to (2024 to 2024),
    "2023" to (2023 to 2023),
    "2022" to (2022 to 2022),
    "2021" to (2021 to 2021),
    "2020" to (2020 to 2020),
    "2015-2019" to (2015 to 2019),
    "2010-2014" to (2010 to 2014),
    "Older (before 2010)" to (null to 2009),
)

private val LANGUAGE_OPTIONS: List<Pair<String, String?>> = listOf(
    "Any language" to null,
    "English" to "en",
    "Hindi" to "hi",
    "Tamil" to "ta",
    "Telugu" to "te",
    "Malayalam" to "ml",
    "Korean" to "ko",
    "Japanese" to "ja",
    "Spanish" to "es",
    "French" to "fr",
)

private val RATING_OPTIONS: List<Pair<String, Double?>> = listOf(
    "Any rating" to null,
    "9+ (great)" to 9.0,
    "8+ (great)" to 8.0,
    "7+ (good)" to 7.0,
    "6+ (ok)" to 6.0,
)

private val SOURCE_OPTIONS: List<Pair<String, String?>> = listOf(
    "Any source" to null,
    "TMDB" to "TMDB",
    "AniList" to "AniList",
)

/**
 * Movies / Series / Anime tab: search field + filter chips (Genre, Year,
 * Language, Rating, Source) and a 3-column poster grid with "Load more".
 */
@Composable
fun MediaBrowseScreen(
    kind: MediaKind,
    repo: MediaRepository,
    onOpenDetail: (MediaTitle) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var filters by remember(kind) { mutableStateOf(MediaFilters()) }
    var items by remember(kind) { mutableStateOf<List<MediaTitle>>(emptyList()) }
    var page by remember(kind) { mutableStateOf(0) }
    var totalPages by remember(kind) { mutableStateOf(1) }
    var loading by remember(kind) { mutableStateOf(true) }
    var loadingMore by remember(kind) { mutableStateOf(false) }
    var error by remember(kind) { mutableStateOf<String?>(null) }
    var genres by remember(kind) { mutableStateOf<List<GenreOption>>(emptyList()) }
    var reloadTick by remember(kind) { mutableStateOf(0) }
    var dialog by remember { mutableStateOf<FilterKind?>(null) }

    LaunchedEffect(kind) {
        genres = runCatching { repo.genres(kind) }.getOrDefault(emptyList())
    }

    LaunchedEffect(kind, filters, reloadTick) {
        loading = true
        error = null
        val res = runCatching { repo.browse(kind, filters, 1) }
        res.onSuccess {
            items = it.items
            page = it.page
            totalPages = it.totalPages
            error = null
        }.onFailure {
            items = emptyList()
            page = 0
            totalPages = 1
            error = it.message ?: "Could not load titles."
        }
        loading = false
    }

    fun loadMore() {
        if (loadingMore || loading || page >= totalPages) return
        loadingMore = true
        scope.launch {
            runCatching { repo.browse(kind, filters, page + 1) }
                .onSuccess { next ->
                    val seen = items.map { it.key }.toHashSet()
                    items = items + next.items.filter { seen.add(it.key) }
                    page = next.page
                    totalPages = next.totalPages
                }
                .onFailure { error = it.message ?: "Could not load more titles." }
            loadingMore = false
        }
    }

    val genreLabel = genres.firstOrNull { it.id != null && it.id == filters.genreId }?.name ?: "Genre"
    val yearLabel = YEAR_OPTIONS.firstOrNull {
        it.second.first == filters.yearFrom && it.second.second == filters.yearTo &&
            (filters.yearFrom != null || filters.yearTo != null)
    }?.first ?: "Year"
    val langLabel = LANGUAGE_OPTIONS.firstOrNull { filters.language != null && it.second == filters.language }?.first
        ?.substringBefore(" ") ?: "Language"
    val ratingLabel = RATING_OPTIONS.firstOrNull { filters.minRating != null && it.second == filters.minRating }?.first
        ?.substringBefore(" ") ?: "Rating"
    val sourceLabel = if (filters.source != null) filters.source!! else "Source"
    val showSource = kind != MediaKind.Anime
    val hasActive = filters.genreId != null || filters.yearFrom != null || filters.yearTo != null ||
        filters.language != null || filters.minRating != null || (showSource && filters.source != null)

    Column(modifier = modifier.fillMaxSize().background(WwBg)) {
        // Filter chips
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WwChip(text = genreLabel, selected = filters.genreId != null) { dialog = FilterKind.Genre }
            WwChip(text = yearLabel, selected = filters.yearFrom != null || filters.yearTo != null) { dialog = FilterKind.Year }
            WwChip(text = langLabel, selected = filters.language != null) { dialog = FilterKind.Language }
            WwChip(text = ratingLabel, selected = filters.minRating != null) { dialog = FilterKind.Rating }
            if (showSource) {
                WwChip(text = sourceLabel, selected = filters.source != null) { dialog = FilterKind.Source }
            }
            if (hasActive) {
                WwChip(text = "Clear", selected = false) { filters = MediaFilters() }
            }
        }

        when {
            loading && items.isEmpty() -> {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator(color = WwAccent, strokeWidth = 3.dp)
                    Spacer(Modifier.height(12.dp))
                    Text("Loading ${kind.label.lowercase()}…", color = WwMuted, fontSize = 13.sp)
                }
            }

            items.isEmpty() -> {
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = error ?: "No titles match these filters.",
                        color = if (error != null) WwText else WwMuted,
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center,
                    )
                    if (error != null || hasActive) {
                        Spacer(Modifier.height(12.dp))
                        WwButton(
                            text = if (error != null) "Try again" else "Clear filters",
                            filled = error == null,
                            onClick = {
                                if (error != null) reloadTick += 1 else filters = MediaFilters()
                            },
                        )
                    }
                }
            }

            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                items(items = items, key = { it.key }) { title ->
                    PosterCard(
                        title = title,
                        width = null,
                        subtitle = posterSubtitle(title),
                        onClick = { onOpenDetail(title) },
                    )
                }

                if (error != null) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            text = error!!,
                            color = WwMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        when {
                            loadingMore -> Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = WwAccent,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Loading more…", color = WwMuted, fontSize = 12.sp)
                            }

                            page < totalPages -> WwButton(
                                text = "Load more",
                                filled = false,
                                onClick = { loadMore() },
                            )

                            else -> Text(
                                text = "You've reached the end",
                                color = WwMuted,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
            }
        }
    }

    // Filter option dialog
    val open = dialog
    if (open != null) {
        when (open) {
            FilterKind.Genre -> {
                val options = listOf("Any genre" to (filters.genreId == null)) +
                    genres.map { g ->
                        val label = if (g.id == null) "${g.name} (AniList)" else g.name
                        label to (filters.genreId != null && g.id == filters.genreId)
                    }
                FilterOptionDialog(
                    title = "Genre",
                    options = options,
                    onPick = { idx ->
                        filters = if (idx == 0) filters.copy(genreId = null) else filters.copy(genreId = genres[idx - 1].id)
                        dialog = null
                    },
                    onDismiss = { dialog = null },
                )
            }

            FilterKind.Year -> FilterOptionDialog(
                title = "Year",
                options = YEAR_OPTIONS.map { it.first to (it.second.first == filters.yearFrom && it.second.second == filters.yearTo && (filters.yearFrom != null || filters.yearTo != null)) },
                onPick = { idx ->
                    val range = YEAR_OPTIONS[idx].second
                    filters = filters.copy(yearFrom = range.first, yearTo = range.second)
                    dialog = null
                },
                onDismiss = { dialog = null },
            )

            FilterKind.Language -> FilterOptionDialog(
                title = "Language",
                options = LANGUAGE_OPTIONS.map { it.first to (filters.language == it.second) },
                onPick = { idx ->
                    filters = filters.copy(language = LANGUAGE_OPTIONS[idx].second)
                    dialog = null
                },
                onDismiss = { dialog = null },
            )

            FilterKind.Rating -> FilterOptionDialog(
                title = "Minimum rating",
                options = RATING_OPTIONS.map { it.first to (filters.minRating == it.second) },
                onPick = { idx ->
                    filters = filters.copy(minRating = RATING_OPTIONS[idx].second)
                    dialog = null
                },
                onDismiss = { dialog = null },
            )

            FilterKind.Source -> FilterOptionDialog(
                title = "Source",
                options = SOURCE_OPTIONS.map { it.first to (filters.source == it.second) },
                onPick = { idx ->
                    filters = filters.copy(source = SOURCE_OPTIONS[idx].second)
                    dialog = null
                },
                onDismiss = { dialog = null },
            )
        }
    }
}

@Composable
private fun FilterOptionDialog(
    title: String,
    options: List<Pair<String, Boolean>>,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(WwCard)
                .border(1.dp, WwBorder, RoundedCornerShape(16.dp))
                .padding(vertical = 8.dp),
        ) {
            Text(
                text = title,
                color = WwText,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
            )
            Column(
                modifier = Modifier
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                options.forEachIndexed { idx, opt ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(idx) }
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = opt.first,
                            color = if (opt.second) WwText else WwMuted,
                            fontSize = 14.sp,
                            fontWeight = if (opt.second) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.weight(1f),
                        )
                        if (opt.second) {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = "Selected",
                                tint = WwAccent,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun posterSubtitle(title: MediaTitle): String {
    val parts = ArrayList<String>()
    if (title.year.isNotBlank()) parts.add(title.year)
    if (title.rating > 0.0) parts.add("★ %.1f".format(title.rating))
    return parts.joinToString(" · ")
}

/**
 * Search across TMDB + AniList (debounced in the caller's query state):
 * 400 ms debounce, then repo.search(q); results in the same 3-column grid.
 */
@Composable
fun MediaSearchScreen(
    query: String,
    repo: MediaRepository,
    onOpenDetail: (MediaTitle) -> Unit,
    modifier: Modifier = Modifier,
) {
    var results by remember { mutableStateOf<List<MediaTitle>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(query) {
        val q = query.trim()
        if (q.isEmpty()) {
            results = emptyList()
            searching = false
            searched = false
            error = null
            return@LaunchedEffect
        }
        searching = true
        delay(400)
        runCatching { repo.search(q) }
            .onSuccess {
                results = it
                error = null
            }
            .onFailure {
                results = emptyList()
                error = it.message ?: "Search failed."
            }
        searched = true
        searching = false
    }

    Box(modifier = modifier.fillMaxSize().background(WwBg)) {
        val trimmed = query.trim()
        when {
            trimmed.isEmpty() -> SearchHint("Search movies, series and anime across all sources.")

            searching && results.isEmpty() -> Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                CircularProgressIndicator(color = WwAccent, strokeWidth = 3.dp)
                Spacer(Modifier.height(12.dp))
                Text("Searching…", color = WwMuted, fontSize = 13.sp)
            }

            results.isEmpty() && searched -> SearchHint(
                if (error != null) "Search failed. ${error.orEmpty()}" else "No results for \"$trimmed\".",
            )

            results.isNotEmpty() -> LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                items(items = results, key = { it.key }) { title ->
                    PosterCard(
                        title = title,
                        width = null,
                        subtitle = posterSubtitle(title),
                        onClick = { onOpenDetail(title) },
                    )
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        text = "${results.size} result(s) · ${if (searching) "updating…" else "tap a poster for details"}",
                        color = WwMuted,
                        fontSize = 10.sp,
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchHint(text: String) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = text,
            color = WwMuted,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
        )
    }
}
