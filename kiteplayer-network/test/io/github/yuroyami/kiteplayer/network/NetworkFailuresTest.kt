package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.ktor.client.network.sockets.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** What a failure of the HTTP library becomes in words of this module (#1802). */
class NetworkFailuresTest {

    @Test
    fun aFetchThatFailedInABrowserIsNamedToo() {
        // The HTTP library's browser half throws exactly this type.
        val failure = assertIs<KtorMediaIoException>(Error("Fail to fetch").inOwnWords("film.mkv", null))
        assertEquals("cannot reach the server of film.mkv: the request failed", failure.message)
        assertEquals(true, failure.retryable)
    }

    @Test
    fun anErrorOfTheRuntimeStaysAsItIs() {
        val broken = NotImplementedError("a fault of the code")
        assertSame(broken, broken.inOwnWords("film.mkv", null))
    }

    @Test
    fun aTimeLimitOfTheHttpLibraryIsNoAnswer() {
        val failure = assertIs<KtorMediaIoException>(SocketTimeoutException("late", null).inOwnWords("film.mkv", null))
        assertEquals(SourceFailureReason.NoAnswer, failure.reason)
    }
}
