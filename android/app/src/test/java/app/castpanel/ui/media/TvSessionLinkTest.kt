package app.castpanel.ui.media

import app.castpanel.ui.LinkUiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The TV session must survive tab switches without mistaking another cast for its own. */
class TvSessionLinkTest {

    private fun req(title: String) = PlayRequest(
        title = MediaTitle(key = "movie:27205", kind = MediaKind.Movie, title = title),
        source = StreamSource(
            id = "s",
            name = "s",
            embedUrl = "https://cdn.example/x.m3u8",
            directUrl = "https://cdn.example/x.m3u8",
        ),
        mode = PlayMode.Tv,
    )

    @Test
    fun waitingForPiAckIsOwn() {
        assertTrue(isOwnTvLink(LinkUiState.WaitingPiAck, req("Inception")))
    }

    @Test
    fun playingSameTitleIsOwn() {
        assertTrue(isOwnTvLink(LinkUiState.Playing("Inception"), req("Inception")))
    }

    @Test
    fun playingEpisodeSuffixOfSameTitleIsOwn() {
        assertTrue(isOwnTvLink(LinkUiState.Playing("Breaking Bad · S2E5"), req("Breaking Bad")))
    }

    @Test
    fun anotherCastOnTheTvIsNotOwn() {
        assertFalse(isOwnTvLink(LinkUiState.Playing("Some song from Spotify"), req("Inception")))
        assertFalse(isOwnTvLink(LinkUiState.Playing("Inception 2"), req("Inception")))
    }

    @Test
    fun idleFailedOrMissingRequestIsNotOwn() {
        assertFalse(isOwnTvLink(LinkUiState.Playing("Inception"), null))
        assertFalse(isOwnTvLink(LinkUiState.Idle, req("Inception")))
        assertFalse(isOwnTvLink(LinkUiState.Failed("nope"), req("Inception")))
        assertFalse(isOwnTvLink(LinkUiState.Resolving, req("Inception")))
    }

    @Test
    fun emptyLocalTitleNeverMatches() {
        assertFalse(isOwnTvLink(LinkUiState.Playing("Anything"), req("")))
    }
}
