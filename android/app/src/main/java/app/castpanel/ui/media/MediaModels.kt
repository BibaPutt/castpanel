package app.castpanel.ui.media

/**
 * Shared models for the WatchWave-style Movies & TV section.
 *
 * These types are the contract between the media data layer
 * (`app.castpanel.ui.media.data.MediaRepository`) and the media UI
 * (`MediaApp.kt` + sibling screens). Keep this file dependency-free so
 * JVM unit tests can use it without Android.
 */
enum class MediaKind(val label: String) {
    Movie("Movies"),
    Series("Series"),
    Anime("Anime"),
}

/** One catalog entry. [key] is the stable identity used for cache + history. */
data class MediaTitle(
    /** "movie:603", "tv:1399", "anime:21", or "demo:<slug>" for bundled free titles. */
    val key: String,
    val kind: MediaKind,
    val title: String,
    val overview: String = "",
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val year: String = "",
    val rating: Double = 0.0,
    val genres: List<String> = emptyList(),
    val language: String = "",
    /** Catalog origin: "TMDB", "AniList" or "Public Domain". */
    val source: String = "TMDB",
    val adult: Boolean = false,
    /** Direct HLS/MP4 URL when the title ships one (bundled free titles). */
    val directUrl: String? = null,
)

/** A horizontal row on the media home screen. */
data class MediaShelf(
    val id: String,
    val title: String,
    val items: List<MediaTitle>,
)

data class MediaEpisode(
    val season: Int,
    val episode: Int,
    val name: String,
    val overview: String = "",
    val stillUrl: String? = null,
    val airDate: String = "",
    val runtimeMin: Int = 0,
)

data class MediaSeason(
    val season: Int,
    val name: String,
    val episodes: List<MediaEpisode>,
)

data class MediaDetail(
    val title: MediaTitle,
    val runtimeMin: Int = 0,
    val seasons: List<MediaSeason> = emptyList(),
    val cast: List<String> = emptyList(),
    val similar: List<MediaTitle> = emptyList(),
    val status: String = "",
    val tagline: String = "",
)

/** Browse filters. `null` means "any". */
data class MediaFilters(
    val genreId: Int? = null,
    val yearFrom: Int? = null,
    val yearTo: Int? = null,
    /** ISO 639-1 code ("en", "hi", "ja", ...). */
    val language: String? = null,
    val minRating: Double? = null,
    /** Catalog source: "TMDB", "AniList" or null for all. */
    val source: String? = null,
)

data class BrowsePage(
    val items: List<MediaTitle>,
    val page: Int,
    val totalPages: Int,
    val source: String = "",
)

/**
 * One playable provider for a title. Embed providers (Vidrift, MegaPlay, ...)
 * only expose [embedUrl]; direct sources (bundled free titles, HLS links)
 * carry [directUrl].
 */
data class StreamSource(
    val id: String,
    val name: String,
    val subtitle: String = "",
    val embedUrl: String,
    val directUrl: String? = null,
    /** Per-source request headers for direct streams (Referer / User-Agent / Origin ...). */
    val headers: Map<String, String> = emptyMap(),
) {
    val url: String get() = directUrl ?: embedUrl
    val isDirect: Boolean get() = !directUrl.isNullOrBlank()
}

/** "Continue watching" row entry persisted by the repository. */
data class ContinueItem(
    val title: MediaTitle,
    val season: Int? = null,
    val episode: Int? = null,
    val episodeTitle: String = "",
    val positionSec: Double = 0.0,
    val durationSec: Double = 0.0,
    val updatedAt: Long = 0L,
    /** Where it was last played: "phone" or "tv". */
    val target: String = "phone",
)

data class GenreOption(val id: Int?, val name: String)

/**
 * One entry of the bundled "Sources & apps" catalog
 * (`assets/media/sources_apps.json`): a streaming / anime / IPTV / media app
 * or one of WatchWave's embed providers. Metadata only: entries link out to
 * their own repo / download page; CastPanel bundles and installs nothing.
 */
data class SourceApp(
    val id: String,
    val name: String,
    val description: String = "",
    val icon: String = "",
    val category: String = "",
    val platform: String = "",
    val repo: String = "",
    val download: String = "",
    val packageName: String = "",
    /** "provider", "streaming", "anime", "iptv", "media" or "other". */
    val group: String = "other",
    /** "orion", "research" or "watchwave". */
    val origin: String = "orion",
    val stars: Int = 0,
    val stack: String = "",
    val license: String = "",
    /** Provider content kinds ("movie", "tv"). Empty for non-providers. */
    val kinds: List<String> = emptyList(),
    /** Provider embed URL templates keyed by kind ("movie", "tv"). */
    val templates: Map<String, String> = emptyMap(),
) {
    val isProvider: Boolean get() = group == "provider"
    val hasRepo: Boolean get() = repo.startsWith("http://") || repo.startsWith("https://")
    val hasDownload: Boolean get() = download.startsWith("http://") || download.startsWith("https://")
    val hasLinks: Boolean get() = hasRepo || hasDownload

    /** First usable external link: repo, else download, else null. */
    val primaryUrl: String?
        get() = when {
            hasRepo -> repo
            hasDownload -> download
            else -> null
        }
}
