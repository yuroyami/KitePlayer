package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** Why a source could not be reached, from the exception of its reader to the error of the player (#1802). */
class SourceFailureTest {

    private class Refused : Exception("no"), SourceFailure {
        override val reason get() = SourceFailureReason.ServerBusy
        override val httpStatus get() = 503
        override val retryAfterMillis get() = 20_000L
    }

    @Test
    fun theErrorOfAnOpenSaysWhatTheReaderKnew() = runTest {
        val harness = CoreHarness(this)
        harness.backend.openFailureFor = { IllegalStateException("the bridge broke", Refused()) }
        val thrown = assertFailsWith<PlaybackException> { harness.open() }
        for (error in listOf(thrown.error, harness.core.snapshots.value.error)) {
            val unavailable = assertIs<PlaybackError.SourceUnavailable>(error)
            assertEquals(SourceFailureReason.ServerBusy, unavailable.reason)
            assertEquals(503, unavailable.httpStatus)
            assertEquals(20.seconds, unavailable.retryAfter)
            assertEquals(20_000, unavailable.retryAfterMillis)
        }
        harness.close()
    }

    @Test
    fun aFailureThatSaysNothingIsOther() {
        val error = PlaybackError.SourceUnavailable("https://example.com/film.mkv", IllegalStateException("x"))
        assertEquals(SourceFailureReason.Other, error.reason)
        assertEquals(null, error.httpStatus)
        assertEquals(null, error.retryAfter)
        assertEquals(SourceFailureReason.Other, PlaybackError.SourceUnavailable("x", null).reason)
    }

    @Test
    fun eachHttpAnswerHasItsReason() {
        val reasons = mapOf(
            SourceFailureReason.NotFound to listOf(404, 410),
            SourceFailureReason.NotAllowed to listOf(401, 402, 403, 407, 451),
            SourceFailureReason.ServerBusy to listOf(408, 429, 500, 502, 503, 504),
            SourceFailureReason.Other to listOf(400, 416, 501, 505, 200),
        )
        for ((reason, answers) in reasons) for (answer in answers) assertEquals(reason, SourceFailureReason.ofHttpStatus(answer), "$answer")
    }
}
