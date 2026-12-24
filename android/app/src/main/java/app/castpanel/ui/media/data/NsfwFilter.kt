package app.castpanel.ui.media.data

import app.castpanel.ui.media.MediaTitle
import java.util.Locale

/**
 * Pure-JVM NSFW hard filter. No Android dependencies so it can be unit tested
 * on the JVM (see `NsfwFilterTest`).
 *
 * A title is NSFW when any of these hold:
 *  - the upstream flag says adult (`adult == true`, TMDB `softcore`, AniList `isAdult`),
 *  - its title, overview or genres contain a blocked keyword.
 *
 * The filter is intentionally conservative: a false positive hides one title,
 * a false negative would surface adult content in a family TV app.
 */
object NsfwFilter {

    /** Keywords matched anywhere inside the normalised text (distinctive stems). */
    private val SUBSTRING_KEYWORDS: List<String> = listOf(
        "porn", "xxx", "hentai", "nsfw", "onlyfans", "brazzers", "pornhub", "xhamster",
        "xnxx", "xvideos", "erotic", "erotica", "milf", "camgirl", "sextape", "sex tape",
        "blowjob", "handjob", "deepthroat", "bdsm", "fetish", "threesome", "gangbang",
        "creampie", "cumshot", "nympho", "striptease", "playboy", "rule34", "boobs",
        "titties", "dildo", "vibrator", "masturbat", "incest", "stepsis", "stepbro",
        "stepmom", "stepsister", "stepdaughter", "stepbrother", "jerk off", "orgy",
        "nudity", "stripper", "brothel", "hardcore", "softcore", "pornograph"
    )

    /** Keywords matched as whole words only (avoids hits inside unrelated words). */
    private val WORD_KEYWORDS: List<String> = listOf(
        "adult", "adults", "sex", "sexy", "sexual", "nude", "nudes", "naked", "escort",
        "prostitute", "prostitution", "slut", "whore", "horny", "kinky", "orgasm",
        "orgasms", "rape", "raped", "rapist", "seduction", "lust", "sensual", "fap"
    )

    private val WORD_REGEXES: List<Regex> = WORD_KEYWORDS.map { Regex("\\b" + Regex.escape(it) + "\\b") }

    /** Lowercase, trim and collapse everything that is not a letter/digit into single spaces. */
    internal fun normalize(text: String): String {
        val lower = text.lowercase(Locale.ROOT)
        val sb = StringBuilder(lower.length + 2)
        var pendingSpace = false
        for (ch in lower) {
            if (ch.isLetterOrDigit()) {
                if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                pendingSpace = false
                sb.append(ch)
            } else {
                pendingSpace = true
            }
        }
        return sb.toString()
    }

    /** True when [text] contains any blocked keyword. */
    fun containsBlockedKeyword(text: String): Boolean {
        if (text.isBlank()) return false
        val raw = text.lowercase(Locale.ROOT)
        // "18+" cannot survive normalisation (the '+' is dropped), so check it raw.
        if (raw.contains("18+")) return true
        val norm = normalize(text)
        if (norm.isEmpty()) return false
        for (kw in SUBSTRING_KEYWORDS) {
            if (norm.contains(kw)) return true
        }
        for (regex in WORD_REGEXES) {
            if (regex.containsMatchIn(norm)) return true
        }
        return false
    }

    /**
     * The single NSFW decision used across the data layer.
     *
     * @param adult upstream adult flag (TMDB `adult`, softcore, AniList `isAdult`)
     * @param extraKeywords genres / tags / alternative titles to screen as well
     */
    fun isNsfw(
        title: String,
        overview: String,
        adult: Boolean,
        extraKeywords: List<String> = emptyList(),
    ): Boolean {
        if (adult) return true
        if (containsBlockedKeyword(title)) return true
        if (containsBlockedKeyword(overview)) return true
        for (extra in extraKeywords) {
            if (containsBlockedKeyword(extra)) return true
        }
        return false
    }

    /** Convenience for a mapped [MediaTitle]; genres are screened via `extraKeywords`. */
    fun isNsfwTitle(title: MediaTitle): Boolean =
        isNsfw(title.title, title.overview, title.adult, title.genres)

    /** Drops NSFW entries from [items], preserving order. */
    fun filterTitles(items: List<MediaTitle>): List<MediaTitle> = items.filter { !isNsfwTitle(it) }
}
