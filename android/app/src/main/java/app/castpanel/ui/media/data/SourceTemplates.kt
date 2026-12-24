package app.castpanel.ui.media.data

import app.castpanel.ui.media.MediaKind
import app.castpanel.ui.media.MediaTitle
import app.castpanel.ui.media.StreamSource

/**
 * Pure embed-URL templates for the third-party providers. No network access:
 * these URLs are handed to the phone WebView or to the Pi's link resolver.
 *
 * Order matters: the first source returned is the default (Vidrift first for
 * TMDB and AniList titles).
 */
object SourceTemplates {

    const val SOURCE_DIRECT = "direct"

    /** Single direct stream for bundled titles (`directUrl != null`). */
    fun direct(directUrl: String): List<StreamSource> = listOf(
        StreamSource(
            id = SOURCE_DIRECT,
            name = "Direct stream",
            subtitle = "HLS / MP4",
            embedUrl = directUrl,
            directUrl = directUrl,
        )
    )

    /**
     * TMDB movie sources. [id] is the numeric TMDB id.
     */
    fun movie(id: Int): List<StreamSource> = listOf(
        StreamSource("vidrift", "Vidrift", "Fast embed", "https://embed.vidrift.net/embed/movie/$id"),
        StreamSource("vidbolt", "Vidbolt", "HD embed", "https://vidbolt.pro/movie/$id?theme=e50914&autoPlay=true&audio=english"),
        StreamSource("peachify", "Peachify", "Multi-server", "https://peachify.pro/embed/movie/$id?dub=English&sub=English&autoNext=30&server=iron"),
        StreamSource("filmu", "Filmu", "Embed", "https://embed.filmu.in/movie/$id"),
        StreamSource("videasy", "Videasy", "Embed", "https://player.videasy.net/movie/$id"),
        StreamSource("111movies", "111Movies", "Embed", "https://111movies.com/movie/$id"),
        StreamSource("vidcore", "VidCore", "Embed", "https://vidcore.org/embed/movie/$id"),
        StreamSource("cinesrc", "CineSrc", "Embed", "https://cinesrc.st/embed/movie/$id"),
    )

    /**
     * TMDB series sources. [season] / [episode] default to 1 when null or <= 0.
     */
    fun series(id: Int, season: Int?, episode: Int?): List<StreamSource> {
        val s = if (season != null && season > 0) season else 1
        val e = if (episode != null && episode > 0) episode else 1
        return listOf(
            StreamSource("vidrift", "Vidrift", "S${s}E$e embed", "https://embed.vidrift.net/embed/tv/$id/$s/$e"),
            StreamSource("vidbolt", "Vidbolt", "S${s}E$e HD embed", "https://vidbolt.pro/tv/$id/$s/$e?theme=e50914&autoPlay=true&audio=english"),
            StreamSource("peachify", "Peachify", "S${s}E$e multi-server", "https://peachify.pro/embed/tv/$id/$s/$e?dub=English&sub=English&autoNext=30&server=iron"),
            StreamSource("filmu", "Filmu", "S${s}E$e embed", "https://embed.filmu.in/tv/$id/$s/$e"),
            StreamSource("videasy", "Videasy", "S${s}E$e embed", "https://player.videasy.net/tv/$id/$s/$e"),
            StreamSource("111movies", "111Movies", "S${s}E$e embed", "https://111movies.com/tv/$id/$s/$e"),
            StreamSource("vidcore", "VidCore", "S${s}E$e embed", "https://vidcore.org/embed/tv/$id/$s/$e"),
            StreamSource("cinesrc", "CineSrc", "S${s}E$e embed", "https://cinesrc.st/embed/tv/$id/$s/$e"),
            StreamSource("vidsrc", "VidSrc", "S${s}E$e embed", "https://vidsrc.in/embed/tv/$id/$s/$e"),
        )
    }

    /**
     * AniList anime sources. [id] is the AniList media id, [episode] defaults to 1.
     */
    fun anime(id: Int, episode: Int?): List<StreamSource> {
        val ep = if (episode != null && episode > 0) episode else 1
        return listOf(
            StreamSource("vidrift", "Vidrift", "Episode $ep embed", "https://embed.vidrift.net/embed/anilist/$id/$ep"),
            StreamSource("megaplay", "MegaPlay", "Episode $ep sub", "https://megaplay.buzz/stream/ani/$id/$ep/sub"),
            StreamSource("vidbolt", "Vidbolt", "Episode $ep HD embed", "https://vidbolt.pro/anime/$id/$ep?theme=e50914&autoPlay=true&audio=english&idType=mal"),
            StreamSource("filmu_anime", "Filmu", "Episode $ep embed", "https://embed.filmu.in/anime/$id/1/$ep"),
            StreamSource("animepahe", "AnimePahe", "Episode $ep sub", "https://vidnest.fun/animepahe/$id/$ep/sub"),
            StreamSource("bingr", "Bingr", "Episode $ep embed", "https://bingr.one/watch/anime/$id/$ep"),
        )
    }

    /** Resolves the provider list for any catalog title; never returns an empty list for a known key. */
    fun forTitle(title: MediaTitle, season: Int?, episode: Int?): List<StreamSource> {
        val direct = title.directUrl
        if (!direct.isNullOrBlank()) return direct(direct)
        val id = idFromKey(title.key, title.kind)
        return when (title.kind) {
            MediaKind.Movie -> if (id != null) movie(id) else emptyList()
            MediaKind.Series -> if (id != null) series(id, season, episode) else emptyList()
            MediaKind.Anime -> if (id != null) anime(id, episode) else emptyList()
        }
    }

    /** Parses the numeric id from `"movie:603"` / `"tv:1399"` / `"anime:21"`; any `prefix:id` shape works. */
    fun idFromKey(key: String?, kind: MediaKind? = null): Int? {
        val k = key?.trim().orEmpty()
        val idx = k.indexOf(':')
        if (idx <= 0 || idx >= k.length - 1) return null
        val prefix = k.substring(0, idx).lowercase()
        if (kind == MediaKind.Movie && prefix != "movie") return null
        if (kind == MediaKind.Series && prefix != "tv") return null
        if (kind == MediaKind.Anime && prefix != "anime") return null
        return k.substring(idx + 1).toIntOrNull()?.takeIf { it > 0 }
    }
}
