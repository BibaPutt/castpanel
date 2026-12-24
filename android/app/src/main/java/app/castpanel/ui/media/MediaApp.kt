package app.castpanel.ui.media

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.castpanel.ui.CastPanelState

/** Where a stream should play: this phone (ExoPlayer) or the TV (Pi link lane). */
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
    /**
     * TV only: just re-open the remote for the stream already playing on the
     * Pi — do not send session.start again.
     */
    val reattach: Boolean = false,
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
 * Movies & TV section: the real WatchWave site (https://watchwave.pro/) as-is
 * in a WebView, with "Play on phone" / "Play on TV" added for the streams it
 * plays. Entry point from CastPanelApp.
 */
@Composable
fun MediaApp(
    state: CastPanelState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    WatchWaveBrowser(state = state, onBack = onBack, modifier = modifier)
}
