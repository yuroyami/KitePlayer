@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.DownloadRefusal
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.SourceFailureReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.seconds

// What the controls say of a failed item (#1729).
class FailureWordsTest {
    private val address = "https://secret.test/film.mp4?token=abc"

    private fun source(reason: SourceFailureReason, status: Int? = null) =
        PlaybackError.SourceUnavailable(address, null, "detail xyz", reason, status)

    @Test
    fun noSentenceHoldsAnAddressOrTechnicalText() {
        val errors = SourceFailureReason.entries.map { source(it) } + listOf(
            PlaybackError.SchemeUnsupported(address, "xyz", "detail xyz"),
            PlaybackError.SourceNotSeekable(address),
            PlaybackError.SourceStalled(address, 30.seconds),
            PlaybackError.NotMedia(address, "detail xyz", "text/xyz"),
            PlaybackError.NoPlayableStream(emptyList()),
            PlaybackError.DrmUnsupported(address, "xyz"),
            PlaybackError.DrmKeyMissing(address, "xyz"),
            PlaybackError.StoreFailed(address, null, "detail xyz"),
            PlaybackError.DownloadRefused(address, DownloadRefusal.LiveStream),
            PlaybackError.NotDownloaded(address, "xyz"),
            PlaybackError.DecoderFailed("xyz", "detail xyz"),
            PlaybackError.AudioDeviceUnavailable("xyz", "detail xyz"),
            PlaybackError.ConfigurationInvalid("detail xyz"),
            PlaybackError.RuntimeCompromised("detail xyz"),
            PlaybackError.Internal("detail xyz"),
        )
        for (error in errors) {
            val text = PlayerControlsStrings.Default.failed(error)
            assertTrue(text.length in 10..60, "$error: $text")
            assertFalse("xyz" in text || "secret" in text || "film.mp4" in text, text)
        }
    }

    @Test
    fun theWordsFitTheAnswerOfTheServer() {
        val words = PlayerControlsStrings.Default.failed
        assertEquals("Please sign in again", words(source(SourceFailureReason.NotAllowed, 401)))
        assertEquals("You are not allowed to play this", words(source(SourceFailureReason.NotAllowed, 403)))
        assertEquals("This is not there any more", words(source(SourceFailureReason.NotFound, 410)))
        assertEquals("You are offline", words(source(SourceFailureReason.NoNetwork)))
    }

    @Test
    fun tryingAgainIsOfferedWhereItCanHelp() = runTest {
        val failed = PlayerSnapshot(status = PlaybackStatus.Failed, error = source(SourceFailureReason.NoNetwork))
        val player = ScriptedControlsPlayer(failed)
        val model = PlayerControlsModel(player, backgroundScope, PlayerControlsStrings.Default, 3.seconds, DefaultControlsSpeeds, backgroundScope)
        assertTrue(model.state.value.canRetry)
        player.state.value = failed.copy(error = source(SourceFailureReason.NotFound, 404))
        testScheduler.runCurrent()
        assertFalse(model.state.value.canRetry)
        assertEquals("This is not there any more", model.state.value.errorText)
        model.close()
        // A page in place of the film is often the login of a hotel network.
        assertTrue(retryHelps(PlaybackError.NotMedia(address, null, "text/html")))
        assertFalse(retryHelps(PlaybackError.NotMedia(address, null, null)))
    }
}
