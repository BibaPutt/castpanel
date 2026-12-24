package app.castpanel.ui.media.data

import android.content.Context
import app.castpanel.ui.media.BrowsePage
import app.castpanel.ui.media.ContinueItem
import app.castpanel.ui.media.GenreOption
import app.castpanel.ui.media.MediaDetail
import app.castpanel.ui.media.MediaFilters
import app.castpanel.ui.media.MediaKind
import app.castpanel.ui.media.MediaShelf
import app.castpanel.ui.media.MediaTitle
import app.castpanel.ui.media.SourceApp
import app.castpanel.ui.media.StreamSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Media data layer for the WatchWave-style Movies & TV section.
 *
 * Catalog: TMDB through the public WatchWave proxy + AniList GraphQL + the
 * bundled `assets/media/seed.json` "Free to watch" shelf. Everything is cached
 * as JSON under `filesDir/media/`; watch history lives in SharedPreferences
 * `media_history`. NSFW content is hard-filtered before anything is emitted.
 *
 * Threading: all network + disk work runs on `Dispatchers.IO` in a child
 * [SupervisorJob] of [scope]. [shutdown] cancels that job.
 */
class MediaRepository(context: Context, private val scope: CoroutineScope) {

    private val appContext: Context = context.applicationContext ?: context
    private val cache = MediaCache(appContext)

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val parentContext = scope.coroutineContext
    private val repoLock = Any()
    private var repoJob: Job = SupervisorJob(parentContext[Job])
    private var repoScope: CoroutineScope = CoroutineScope(parentContext + repoJob + Dispatchers.IO)

    // -----------------------------------------------------------------------
    // Public state
    // -----------------------------------------------------------------------

    private val _shelves = MutableStateFlow<List<MediaShelf>>(emptyList())
    val shelves: StateFlow<List<MediaShelf>> = _shelves.asStateFlow()

    private val _continueWatching = MutableStateFlow<List<ContinueItem>>(emptyList())
    val continueWatching: StateFlow<List<ContinueItem>> = _continueWatching.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _lastUpdated = MutableStateFlow(0L)
    val lastUpdated: StateFlow<Long> = _lastUpdated.asStateFlow()

    // -----------------------------------------------------------------------
    // Internal state
    // -----------------------------------------------------------------------

    private var started = false
    private var refreshJob: Job? = null
    @Volatile
    private var seedCache: MediaShelf? = null

    private val appsLock = Any()
    @Volatile
    private var appsCache: List<SourceApp>? = null

    private val historyLock = Any()
    private var history: List<HistoryRecord> = emptyList()
    private var historyLoaded = false
    private var historyFlushJob: Job? = null

    // -----------------------------------------------------------------------
    // Lifecycle
    // -----------------------------------------------------------------------

    /**
     * Emits the disk-cached shelves immediately ("Free to watch" always first)
     * and refreshes in the background only when the cache is empty or stale (> 6 h).
     */
    fun start() {
        synchronized(repoLock) {
            if (started) return
            ensureScopeLocked()
            started = true
            refreshJob?.cancel()
            refreshJob = repoScope.launch {
                // Watch history: read from disk and publish before any network work.
                reloadHistoryFromDisk()
                // Catalog: disk first, then network only when a shelf is missing or stale.
                val seeded = seedShelf()
                val cached = cache.readShelves()
                emitShelves(seeded, cached)
                refreshInternal(force = false)
            }
        }
    }

    /** Network refresh. [force] fetches every shelf even when the cache is fresh. */
    fun refresh(force: Boolean = false) {
        synchronized(repoLock) {
            ensureScopeLocked()
            if (!started) {
                // refresh() before start(): initialise like start(), then fetch.
                started = true
                refreshJob?.cancel()
                refreshJob = repoScope.launch {
                    reloadHistoryFromDisk()
                    refreshInternal(force)
                }
                return
            }
            launchRefreshLocked(force)
        }
    }

    /** (Re)creates the job + IO scope when the previous one was shut down. Caller holds [repoLock]. */
    private fun ensureScopeLocked() {
        if (repoJob.isCancelled || !repoJob.isActive) {
            repoJob = SupervisorJob(parentContext[Job])
            repoScope = CoroutineScope(parentContext + repoJob + Dispatchers.IO)
            refreshJob = null
            historyFlushJob = null
        }
    }

    private fun launchRefreshLocked(force: Boolean) {
        val existing = refreshJob
        if (existing != null && existing.isActive) {
            if (!force) return
            existing.cancel()
        }
        refreshJob = repoScope.launch { refreshInternal(force) }
    }

    /** Cancels repository jobs. A later [start] on the same instance creates fresh ones. */
    fun shutdown() {
        val job: Job
        synchronized(repoLock) {
            started = false
            job = repoJob
            refreshJob = null
            historyFlushJob = null
        }
        job.cancel()
    }

    // -----------------------------------------------------------------------
    // Shelves
    // -----------------------------------------------------------------------

    private data class ShelfSpec(val id: String, val title: String, val fetch: () -> List<MediaTitle>)

    private val shelfSpecs: List<ShelfSpec> = listOf(
        ShelfSpec("trending", "Trending Now") {
            tmdbShelf("/trending/all/week", null)
        },
        ShelfSpec("movie_popular", "Popular Movies") {
            tmdbShelf("/movie/popular", MediaKind.Movie)
        },
        ShelfSpec("tv_popular", "Popular Series") {
            tmdbShelf("/tv/popular", MediaKind.Series)
        },
        ShelfSpec("movie_top_rated", "Top Rated Movies") {
            tmdbShelf("/movie/top_rated", MediaKind.Movie)
        },
        ShelfSpec("tv_top_rated", "Top Rated Series") {
            tmdbShelf("/tv/top_rated", MediaKind.Series)
        },
        ShelfSpec("anime_trending", "Trending Anime") {
            anilistShelf(AniListMapper.trendingRequest(1, 20))
        },
        ShelfSpec("anime_popular", "Popular This Season") {
            anilistSeasonShelf()
        },
    )

    private fun seedShelf(): MediaShelf {
        seedCache?.let { return it }
        val json = runCatching {
            appContext.assets.open("media/seed.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
        val shelf = SeedParser.parse(json)
        seedCache = shelf
        return shelf
    }

    /** Publishes [seeded] first, then every cached network shelf in canonical order. */
    private fun emitShelves(seeded: MediaShelf, cached: CachedShelves?) {
        val out = ArrayList<MediaShelf>()
        out.add(seeded)
        if (cached != null) {
            val byId = cached.shelves.associateBy { it.id }
            for (spec in shelfSpecs) {
                val s = byId[spec.id] ?: continue
                val items = NsfwFilter.filterTitles(s.items)
                if (items.isNotEmpty()) out.add(MediaShelf(s.id, s.title, items))
            }
        }
        _shelves.value = out
        if (cached != null && cached.updatedAt > 0L) _lastUpdated.value = cached.updatedAt
    }

    private fun isShelfStale(shelf: CachedShelf?, now: Long): Boolean {
        if (shelf == null || shelf.fetchedAt <= 0L || shelf.items.isEmpty()) return true
        return now - shelf.fetchedAt > SHELF_TTL_MS
    }

    private suspend fun refreshInternal(force: Boolean) {
        val seeded = seedShelf()
        val cached = cache.readShelves()
        emitShelves(seeded, cached)
        val previous = cached?.shelves.orEmpty().associateBy { it.id }
        val now = System.currentTimeMillis()
        val specs = shelfSpecs
        val toFetch = specs.filter { force || isShelfStale(previous[it.id], now) }
        if (toFetch.isEmpty()) {
            // Everything is fresh on disk: nothing to do.
            if (cached != null) _lastUpdated.value = cached.updatedAt
            return
        }

        _loading.value = true
        _error.value = null
        try {
            val fresh = LinkedHashMap<String, CachedShelf>()
            val errors = ArrayList<String>()
            for (spec in toFetch) {
                if (!repoScope.isActive) return
                val result = safeFetch { spec.fetch() }
                val items = result.getOrNull()
                if (items != null && items.isNotEmpty()) {
                    fresh[spec.id] = CachedShelf(
                        id = spec.id,
                        title = spec.title,
                        fetchedAt = System.currentTimeMillis(),
                        items = items,
                    )
                } else {
                    errors.add("${spec.title} unavailable")
                }
            }
            if (!repoScope.isActive) return

            val merged = ArrayList<CachedShelf>()
            for (spec in specs) {
                val f = fresh[spec.id]
                if (f != null) {
                    merged.add(f)
                    continue
                }
                // Keep the stale shelf when its refresh failed, so a partial outage never blanks the home screen.
                val old = previous[spec.id]
                if (old != null && old.items.isNotEmpty()) merged.add(old)
            }

            if (merged.isNotEmpty()) {
                val maxAt = merged.maxOfOrNull { it.fetchedAt } ?: 0L
                if (fresh.isNotEmpty()) {
                    cache.writeShelves(maxAt, merged)
                    _lastUpdated.value = maxAt
                }
                emitShelves(seeded, CachedShelves(updatedAt = if (fresh.isNotEmpty()) maxAt else cached?.updatedAt ?: 0L, shelves = merged))
            }
            _error.value = if (errors.isEmpty()) null else errors.joinToString(" · ")
        } finally {
            _loading.value = false
        }
    }

    // -----------------------------------------------------------------------
    // Browse
    // -----------------------------------------------------------------------

    suspend fun browse(kind: MediaKind, filters: MediaFilters, page: Int = 1): BrowsePage = withContext(Dispatchers.IO) {
        val safePage = page.coerceIn(1, MAX_PAGE)
        val useAniList = kind == MediaKind.Anime || filters.source.equals("AniList", ignoreCase = true)
        if (useAniList) {
            browseAnime(filters, safePage)
        } else {
            browseTmdb(kind, filters, safePage)
        }
    }

    private fun browseTmdb(kind: MediaKind, filters: MediaFilters, page: Int): BrowsePage {
        val tmdbKind = if (kind == MediaKind.Series) MediaKind.Series else MediaKind.Movie
        val prefix = if (tmdbKind == MediaKind.Series) "tv" else "movie"
        val hash = MediaCache.stableHash(
            listOf(
                "browse", "tmdb", tmdbKind.name, page.toString(),
                filters.genreId?.toString() ?: "-",
                filters.yearFrom?.toString() ?: "-",
                filters.yearTo?.toString() ?: "-",
                filters.language?.trim()?.lowercase(Locale.ROOT) ?: "-",
                filters.minRating?.toString() ?: "-",
                filters.source?.trim() ?: "-",
            )
        )
        cache.readBrowse(hash, BROWSE_TTL_MS)?.let { return it }

        val genreMap = genreMap(tmdbKind)
        val minRating = filters.minRating?.takeIf { it > 0.0 && !it.isNaN() }
        val params = ArrayList<Pair<String, String>>()
        params.add("sort_by" to "popularity.desc")
        params.add("page" to page.toString())
        // Contract: vote_count.gte=50 when a minimum rating is set, otherwise a light popularity floor.
        params.add("vote_count.gte" to if (minRating != null) "50" else "20")
        filters.genreId?.let { params.add("with_genres" to it.toString()) }
        val dateGte = if (tmdbKind == MediaKind.Series) "first_air_date.gte" else "primary_release_date.gte"
        val dateLte = if (tmdbKind == MediaKind.Series) "first_air_date.lte" else "primary_release_date.lte"
        filters.yearFrom?.let { if (it > 0) params.add(dateGte to "$it-01-01") }
        filters.yearTo?.let { if (it > 0) params.add(dateLte to "$it-12-31") }
        filters.language?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let {
            params.add("with_original_language" to it)
        }
        if (minRating != null) {
            params.add("vote_average.gte" to formatRating(minRating))
        }

        val result = safeFetch {
            val raw = tmdbGet("/discover/$prefix", params)
            val parsed = TmdbMapper.parsePage(raw, tmdbKind, genreMap, page, TmdbMapper.SOURCE)
            val clean = parsed.copy(
                items = NsfwFilter.filterTitles(parsed.items),
                totalPages = parsed.totalPages.coerceIn(1, MAX_PAGE),
            )
            cache.writeBrowse(hash, clean)
            clean
        }
        return result.getOrNull() ?: cache.readBrowse(hash, -1L) ?: BrowsePage(emptyList(), page, 1, TmdbMapper.SOURCE)
    }

    private fun browseAnime(filters: MediaFilters, page: Int): BrowsePage {
        val req = AniListMapper.browseRequest(filters, page, 20)
        val languageEmpty = AniListMapper.isImpossibleBrowse(filters)
        val hash = MediaCache.stableHash(
            listOf(
                "browse", "anilist", page.toString(),
                filters.genreId?.toString() ?: "-",
                filters.yearFrom?.toString() ?: "-",
                filters.yearTo?.toString() ?: "-",
                filters.language?.trim()?.lowercase(Locale.ROOT) ?: "-",
                filters.minRating?.toString() ?: "-",
                req.query,
            )
        )
        cache.readBrowse(hash, BROWSE_TTL_MS)?.let { return it }
        if (languageEmpty) {
            // AniList only carries Japanese-language animation; any other language filter matches nothing.
            return BrowsePage(emptyList(), page, 1, AniListMapper.SOURCE)
        }

        val result = safeFetch {
            val raw = anilistPost(req)
            val (items, current, last) = AniListMapper.parsePage(raw, page)
            val clean = BrowsePage(
                items = NsfwFilter.filterTitles(items),
                page = current.coerceAtLeast(1),
                totalPages = last.coerceIn(1, MAX_PAGE),
                source = AniListMapper.SOURCE,
            )
            cache.writeBrowse(hash, clean)
            clean
        }
        return result.getOrNull() ?: cache.readBrowse(hash, -1L) ?: BrowsePage(emptyList(), page, 1, AniListMapper.SOURCE)
    }

    // -----------------------------------------------------------------------
    // Search
    // -----------------------------------------------------------------------

    suspend fun search(query: String): List<MediaTitle> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext emptyList()

        val hash = MediaCache.stableHash(listOf("search", q.lowercase(Locale.ROOT)))
        cache.readSearch(hash, SEARCH_TTL_MS)?.let { return@withContext it }

        val merged = LinkedHashMap<String, MediaTitle>()
        var anySuccess = false

        // TMDB multi-search: keep only movie + tv (people are dropped because defaultKind is null).
        val tmdb = safeFetch {
            val params = listOf("query" to q, "page" to "1")
            val raw = tmdbGet("/search/multi", params)
            val movieMap = genreMap(MediaKind.Movie)
            // Multi results use genre_ids of the movie or tv namespace; resolve each item with its own kind's map.
            val seriesMap = genreMap(MediaKind.Series)
            val arr = raw.optJSONArray("results")
            val out = ArrayList<MediaTitle>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val kind = TmdbMapper.kindForMediaType(o.text("media_type")) ?: continue
                    val t = TmdbMapper.parseTitle(o, kind, if (kind == MediaKind.Series) seriesMap else movieMap) ?: continue
                    out.add(t)
                }
            }
            NsfwFilter.filterTitles(out)
        }
        tmdb.getOrNull()?.let { list ->
            anySuccess = true
            for (t in list) merged.putIfAbsent(t.key, t)
        }

        // AniList anime search.
        val anime = safeFetch {
            val raw = anilistPost(AniListMapper.searchRequest(q, 1, 12))
            val (items, _, _) = AniListMapper.parsePage(raw, 1)
            NsfwFilter.filterTitles(items).take(12)
        }
        anime.getOrNull()?.let { list ->
            anySuccess = true
            for (t in list) merged.putIfAbsent(t.key, t)
        }

        val items = merged.values.toList()
        if (anySuccess) cache.writeSearch(hash, items)
        if (items.isNotEmpty()) items else cache.readSearch(hash, -1L) ?: emptyList()
    }

    // -----------------------------------------------------------------------
    // Detail
    // -----------------------------------------------------------------------

    suspend fun detail(title: MediaTitle): MediaDetail = withContext(Dispatchers.IO) {
        // Never hit the network (or return anything) for NSFW titles.
        if (NsfwFilter.isNsfwTitle(title)) return@withContext MediaDetail(title = title, seasons = emptyList(), similar = emptyList())

        if (title.kind == MediaKind.Movie && title.directUrl != null) {
            // Bundled demo/short: everything we know is already in the seed entry.
            return@withContext MediaDetail(title = title)
        }

        cache.readDetail(title.key, DETAIL_TTL_MS)?.let { cached ->
            if (!NsfwFilter.isNsfwTitle(cached.title)) {
                return@withContext cached.copy(
                    similar = NsfwFilter.filterTitles(cached.similar),
                    title = cached.title.copy(adult = false),
                )
            }
        }

        val fetched: MediaDetail? = if (title.kind == MediaKind.Anime) {
            detailAnime(title)
        } else {
            detailTmdb(title)
        }
        if (fetched != null) {
            val clean = sanitizeDetail(fetched, title)
            cache.writeDetail(title.key, clean)
            return@withContext clean
        }
        // Network failed: fall back to a stale cache, then to a minimal detail built from the title.
        val stale = cache.readDetail(title.key, -1L)
        if (stale != null) {
            return@withContext sanitizeDetail(stale, title)
        }
        MediaDetail(title = title.copy(adult = false))
    }

    private fun sanitizeDetail(detail: MediaDetail, requested: MediaTitle): MediaDetail {
        val cleanTitle = detail.title.copy(
            key = requested.key,
            kind = requested.kind,
            source = if (detail.title.source.isNotEmpty()) detail.title.source else requested.source,
            adult = false,
        )
        val similar = NsfwFilter.filterTitles(
            detail.similar.filter { it.key != requested.key }
        ).take(12)
        return detail.copy(title = cleanTitle, similar = similar)
    }

    private suspend fun detailTmdb(title: MediaTitle): MediaDetail? {
        val id = TmdbMapper.idFromKey(title.key) ?: return null
        val kind = title.kind
        val prefix = if (kind == MediaKind.Series) "tv" else "movie"
        val genreMap = genreMap(kind)
        val raw = safeFetch<JSONObject?> {
            val body = tmdbGet(
                "/$prefix/$id",
                listOf("append_to_response" to "credits,recommendations,external_ids")
            )
            // NSFW upstream flags on the detail payload: refuse to map the body.
            if (body.flag("adult", false) || body.flag("softcore", false)) null else body
        }.getOrNull() ?: return null
        val related = NsfwFilter.filterTitles(TmdbMapper.parseRelated(raw, kind, genreMap, 12))
        val seasons = if (kind == MediaKind.Series) fetchTmdbSeasons(id) else emptyList()
        return runCatching {
            TmdbMapper.parseDetail(raw, kind, title.copy(adult = false), genreMap, related, seasons)
        }.getOrNull()
    }

    /**
     * Fetches `/tv/{id}/season/{n}` for the season numbers advertised on the
     * detail payload (specials excluded, at most [MAX_SEASONS]), in parallel.
     * Individual season failures are skipped; a season with no episodes is omitted.
     */
    private suspend fun fetchTmdbSeasons(id: Int): List<app.castpanel.ui.media.MediaSeason> {
        val detail = safeFetch {
            val raw = tmdbGet("/tv/$id", listOf("append_to_response" to "external_ids"))
            val nums = TmdbMapper.seasonNumbers(raw).take(MAX_SEASONS)
            if (nums.isNotEmpty()) return@safeFetch nums
            // Some payloads omit episode counts; fall back to seasons 1..min(number_of_seasons, MAX_SEASONS).
            val count = raw.integer("number_of_seasons", 0).coerceIn(0, MAX_SEASONS)
            (1..count).toList()
        }.getOrNull() ?: return emptyList()
        if (detail.isEmpty()) return emptyList()

        val seasons = coroutineScope {
            detail.map { n ->
                async(Dispatchers.IO) {
                    safeFetch {
                        val raw = tmdbGet("/tv/$id/season/$n")
                        val season = TmdbMapper.parseSeason(raw, n)
                        if (season.episodes.isEmpty()) null else season
                    }.getOrNull()
                }
            }.map { it.await() }
        }
        return seasons.filterNotNull().sortedBy { it.season }
    }

    private fun detailAnime(title: MediaTitle): MediaDetail? {
        val id = AniListMapper.animeKey(0).let { _ -> SourceTemplates.idFromKey(title.key, MediaKind.Anime) } ?: return null
        val result = safeFetch {
            val raw = anilistPost(AniListMapper.detailRequest(id))
            val media = raw.optJSONObject("data")?.optJSONObject("Media")
            if (media == null || media.flag("isAdult", false)) {
                null
            } else {
                AniListMapper.parseDetail(media, title)
            }
        }
        return result.getOrNull()
    }

    // -----------------------------------------------------------------------
    // Genres
    // -----------------------------------------------------------------------

    suspend fun genres(kind: MediaKind): List<GenreOption> = withContext(Dispatchers.IO) {
        if (kind == MediaKind.Anime) return@withContext AniListMapper.animeGenreOptions()
        val fresh = cache.readGenres(kind, GENRES_TTL_MS)
        if (fresh != null) return@withContext fresh
        fetchTmdbGenres(kind) ?: cache.readGenres(kind, -1L) ?: emptyList()
    }

    /** Cached-or-fetched TMDB genre list (blocking; call on IO). */
    private fun fetchTmdbGenres(kind: MediaKind): List<GenreOption>? {
        val path = if (kind == MediaKind.Series) "/genre/tv/list" else "/genre/movie/list"
        return safeFetch {
            val raw = tmdbGet(path)
            val list = TmdbMapper.parseGenres(raw.optJSONArray("genres"))
            if (list.isNotEmpty()) cache.writeGenres(kind, list)
            list
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** id -> name map for TMDB results; fresh cache, else network, else stale cache, else empty (blocking; call on IO). */
    private fun genreMap(kind: MediaKind): Map<Int, String> {
        if (kind == MediaKind.Anime) return emptyMap()
        val list = cache.readGenres(kind, GENRES_TTL_MS)
            ?: fetchTmdbGenres(kind)
            ?: cache.readGenres(kind, -1L)
            ?: emptyList()
        val map = LinkedHashMap<Int, String>()
        for (g in list) {
            val gid = g.id ?: continue
            map[gid] = g.name
        }
        return map
    }

    // -----------------------------------------------------------------------
    // Sources
    // -----------------------------------------------------------------------

    /**
     * Every source for a title, best first: PlavioHD direct streams (HLS /
     * DASH / direct files, freshly resolved because the URLs are signed and
     * short-lived) followed by the embed providers in [SourceTemplates] as
     * fallback. Bundled direct titles skip the network. Never throws: a
     * PlavioHD failure just leaves the embed list.
     */
    suspend fun sources(title: MediaTitle, season: Int?, episode: Int?): List<StreamSource> =
        withContext(Dispatchers.IO) {
            val templates = SourceTemplates.forTitle(title, season, episode)
            if (!title.directUrl.isNullOrBlank()) return@withContext templates
            val direct = runCatching { PlavioSource.fetch(client, title, season, episode) }.getOrDefault(emptyList())
            if (direct.isEmpty()) return@withContext templates
            val out = LinkedHashMap<String, StreamSource>()
            (direct + templates).forEach { src -> if (src.url.isNotBlank()) out.putIfAbsent(src.url, src) }
            out.values.toList()
        }

    // -----------------------------------------------------------------------
    // Sources & apps catalog (bundled, offline)
    // -----------------------------------------------------------------------

    /**
     * The bundled "Sources & apps" catalog (Orion-Data apps + researched
     * open-source list + WatchWave providers), read from assets once and kept
     * in memory. No network. Blocking; call from IO.
     */
    fun appsBlocking(): List<SourceApp> {
        appsCache?.let { return it }
        synchronized(appsLock) {
            appsCache?.let { return it }
            val json = runCatching {
                appContext.assets.open(SourcesCatalog.ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrNull()
            val parsed = SourcesCatalog.parse(json)
            // Cache even an empty result so a missing asset is not re-read on every keystroke.
            appsCache = parsed
            return parsed
        }
    }

    suspend fun apps(): List<SourceApp> = withContext(Dispatchers.IO) { appsBlocking() }

    /** Search the bundled catalog in memory by free-text query + group filter. */
    suspend fun searchApps(query: String, group: String = SourcesCatalog.GROUP_ALL): List<SourceApp> =
        withContext(Dispatchers.IO) { SourcesCatalog.search(appsBlocking(), query, group) }

    // -----------------------------------------------------------------------
    // Watch history / continue watching
    // -----------------------------------------------------------------------

    fun recordPlay(
        title: MediaTitle,
        season: Int?,
        episode: Int?,
        episodeTitle: String?,
        positionSec: Double,
        durationSec: Double,
        target: String,
    ) {
        if (NsfwFilter.isNsfwTitle(title)) return
        val now = System.currentTimeMillis()
        val seriesLike = title.kind != MediaKind.Movie
        val s = if (seriesLike) season else null
        val e = if (seriesLike) episode else null
        val key = HistoryLogic.historyKey(title.key, s, e)
        val record = HistoryRecord(
            key = key,
            title = title.copy(adult = false),
            season = s,
            episode = e,
            episodeTitle = episodeTitle?.trim().orEmpty(),
            positionSec = sanitizeSeconds(positionSec),
            durationSec = sanitizeSeconds(durationSec),
            updatedAt = now,
            target = target.trim().ifEmpty { HistoryLogic.DEFAULT_TARGET },
        )
        synchronized(historyLock) {
            ensureHistoryLoadedLocked()
            history = HistoryLogic.upsert(history, record)
            publishHistoryLocked()
            flushHistoryLocked(immediate = true)
        }
    }

    fun recordProgress(titleKey: String, positionSec: Double, durationSec: Double) {
        val base = titleKey.trim()
        if (base.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(historyLock) {
            ensureHistoryLoadedLocked()
            val updated = HistoryLogic.updateLatestProgress(history, base, positionSec, durationSec, now)
            if (updated === history) return
            history = updated
            publishHistoryLocked()
            flushHistoryLocked(immediate = false)
        }
    }

    fun resumePosition(titleKey: String, season: Int?, episode: Int?): Double {
        val key = HistoryLogic.historyKey(titleKey, season, episode)
        val base = titleKey.trim()
        synchronized(historyLock) {
            ensureHistoryLoadedLocked()
            val record = HistoryLogic.find(history, key)
                ?: history.firstOrNull { it.title.key == base }
            return record?.positionSec?.let { sanitizeSeconds(it) } ?: 0.0
        }
    }

    fun removeContinue(titleKey: String) {
        val base = titleKey.trim()
        if (base.isEmpty()) return
        synchronized(historyLock) {
            ensureHistoryLoadedLocked()
            val updated = HistoryLogic.removeTitle(history, base)
            if (updated.size == history.size) return
            history = updated
            publishHistoryLocked()
            flushHistoryLocked(immediate = true)
        }
    }

    /** Blocking disk load; called from the IO scope only. */
    private fun reloadHistoryFromDisk() {
        synchronized(historyLock) {
            val stored = cache.readHistory()
            history = stored
            historyLoaded = true
            publishHistoryLocked()
        }
    }

    private fun ensureHistoryLoadedLocked() {
        if (historyLoaded) return
        historyLoaded = true
        val stored = runCatching { cache.readHistory() }.getOrDefault(emptyList())
        if (history.isEmpty()) history = stored
    }

    private fun publishHistoryLocked() {
        _continueWatching.value = HistoryLogic.visibleItems(history)
    }

    /**
     * Persists the current history snapshot. [immediate] writes right away
     * (recordPlay / removeContinue); progress ticks are debounced and written
     * within ~2 s, and shutdown/start pick the snapshot up from memory.
     */
    private fun flushHistoryLocked(immediate: Boolean) {
        val snapshot = history
        if (immediate) {
            historyFlushJob?.cancel()
            historyFlushJob = repoScope.launch { cache.writeHistory(snapshot) }
        } else {
            if (historyFlushJob?.isActive == true) return
            historyFlushJob = repoScope.launch {
                delay(2000L)
                cache.writeHistory(snapshot)
            }
        }
    }

    private fun sanitizeSeconds(value: Double): Double =
        if (value.isNaN() || value.isInfinite() || value < 0.0) 0.0 else value

    // -----------------------------------------------------------------------
    // Network helpers (blocking; always called from Dispatchers.IO)
    // -----------------------------------------------------------------------

    private fun tmdbUrl(path: String, params: List<Pair<String, String>>): String {
        val builder = (TMDB_BASE + path).toHttpUrl().newBuilder()
        builder.addQueryParameter("language", "en-US")
        builder.addQueryParameter("include_adult", "false")
        for ((k, v) in params) builder.addQueryParameter(k, v)
        return builder.build().toString()
    }

    private fun tmdbGet(path: String, params: List<Pair<String, String>> = emptyList()): JSONObject {
        val request = Request.Builder()
            .url(tmdbUrl(path, params))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        client.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw java.io.IOException("TMDB HTTP ${resp.code} for $path")
            return JSONObject(text)
        }
    }

    private fun anilistPost(req: AniListMapper.AniListRequest): JSONObject {
        val payload = JSONObject().put("query", req.query).put("variables", req.variables).toString()
        val request = Request.Builder()
            .url(ANILIST_URL)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val detail = runCatching {
                    JSONObject(text).optJSONArray("errors")?.optJSONObject(0)?.optString("message", "")
                }.getOrNull().orEmpty()
                throw java.io.IOException("AniList HTTP ${resp.code}" + if (detail.isNotBlank()) ": $detail" else "")
            }
            return JSONObject(text)
        }
    }

    /** TMDB shelf: one list endpoint mapped with [defaultKind] (null for mixed trending), NSFW filtered. */
    private fun tmdbShelf(path: String, defaultKind: MediaKind?): List<MediaTitle> {
        val movieMap = genreMap(MediaKind.Movie)
        val seriesMap = genreMap(MediaKind.Series)
        val raw = tmdbGet(path, listOf("page" to "1"))
        val arr = raw.optJSONArray("results") ?: return emptyList()
        val out = ArrayList<MediaTitle>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val kind = TmdbMapper.kindForMediaType(o.text("media_type")) ?: defaultKind ?: continue
            val map = if (kind == MediaKind.Series) seriesMap else movieMap
            val t = TmdbMapper.parseTitle(o, kind, map) ?: continue
            out.add(t)
        }
        return NsfwFilter.filterTitles(out)
    }

    private fun anilistShelf(req: AniListMapper.AniListRequest): List<MediaTitle> {
        val raw = anilistPost(req)
        val (items, _, _) = AniListMapper.parsePage(raw, 1)
        return NsfwFilter.filterTitles(items)
    }

    private fun anilistSeasonShelf(): List<MediaTitle> {
        val cal = Calendar.getInstance()
        val season = AniListMapper.seasonForMonth(cal.get(Calendar.MONTH) + 1)
        val year = cal.get(Calendar.YEAR)
        val seasonal = runCatching { anilistShelf(AniListMapper.popularRequest(season, year, 1, 20)) }.getOrNull()
        if (!seasonal.isNullOrEmpty()) return seasonal
        // Season just started / no data: fall back to all-time popular anime.
        return anilistShelf(AniListMapper.popularRequest(null, null, 1, 20))
    }

    /** Like runCatching but never swallows coroutine cancellation. */
    private inline fun <T> safeFetch(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }

    private fun formatRating(value: Double): String {
        val rounded = kotlin.math.round(value * 10.0) / 10.0
        return if (rounded % 1.0 == 0.0) rounded.toInt().toString() else rounded.toString()
    }

    // -----------------------------------------------------------------------
    // Companion: constants + pure helpers required by the shared contract
    // -----------------------------------------------------------------------

    companion object {
        const val TMDB_BASE = "https://watchwave.pro/api/public/tmdb"
        const val ANILIST_URL = "https://graphql.anilist.co"
        const val USER_AGENT = "CastPanel/0.2"

        const val SHELF_TTL_MS = 6L * 60L * 60L * 1000L
        const val DETAIL_TTL_MS = 24L * 60L * 60L * 1000L
        const val BROWSE_TTL_MS = 30L * 60L * 1000L
        const val SEARCH_TTL_MS = 10L * 60L * 1000L
        const val GENRES_TTL_MS = 7L * 24L * 60L * 60L * 1000L
        const val MAX_PAGE = 500
        const val MAX_SEASONS = 10

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** `"<titleKey>#s<season>e<episode>"`, or `"<titleKey>#w"` for movies/demos and null season/episode. */
        fun historyKey(titleKey: String, season: Int?, episode: Int?): String =
            HistoryLogic.historyKey(titleKey, season, episode)

        /** Pure NSFW decision (adult flag, or blocked keyword in title/overview/extra keywords). */
        fun isNsfw(
            title: String,
            overview: String,
            adult: Boolean,
            extraKeywords: List<String> = emptyList(),
        ): Boolean = NsfwFilter.isNsfw(title, overview, adult, extraKeywords)
    }
}
