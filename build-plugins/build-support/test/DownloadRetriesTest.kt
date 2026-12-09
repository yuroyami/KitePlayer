/* Copyright 2026 yuroyami. Apache License, Version 2.0 (see LICENSE). */

package io.github.yuroyami.kiteplayer.build

import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The libass chain download retries a transient failure instead of failing the build (#270). */
class DownloadRetriesTest {

    @Test
    fun `a timeout is retried after a growing wait`() {
        val waits = mutableListOf<Long>()
        val result = withDownloadRetries(DOWNLOAD_RETRY_WAITS_MS, sleep = { waits += it }) { attempt ->
            if (attempt < 3) throw SocketTimeoutException("connect timed out")
            "bytes"
        }
        assertEquals("bytes", result)
        assertEquals(listOf(2_000L, 4_000L), waits)
    }

    @Test
    fun `the last failure ends it with the number of attempts`() {
        var attempts = 0
        val failure = assertFailsWith<BuildFailure> {
            withDownloadRetries(DOWNLOAD_RETRY_WAITS_MS, sleep = {}) {
                attempts++
                throw SocketTimeoutException("connect timed out")
            }
        }
        assertEquals(4, attempts)
        assertTrue("4 attempts" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `a refusal that is not transient is not retried`() {
        var attempts = 0
        assertFailsWith<BuildFailure> {
            withDownloadRetries(DOWNLOAD_RETRY_WAITS_MS, sleep = {}) {
                attempts++
                throw BuildFailure("GET answered HTTP 404")
            }
        }
        assertEquals(1, attempts)
    }

    @Test
    fun `a rate limit and a timeout answer are transient and a missing file is not`() {
        assertTrue(isTransientHttpCode(429))
        assertTrue(isTransientHttpCode(408))
        assertTrue(isTransientHttpCode(503))
        assertTrue(!isTransientHttpCode(404))
        assertTrue(!isTransientHttpCode(403))
    }

    @Test
    fun `a rate limit waits as long as the server asks, up to a minute`() {
        val waits = mutableListOf<Long>()
        withDownloadRetries(DOWNLOAD_RETRY_WAITS_MS, sleep = { waits += it }) { attempt ->
            when (attempt) {
                1 -> throw RetryLater("GET answered HTTP 429", retryAfterMs = 30_000L)
                2 -> throw RetryLater("GET answered HTTP 429", retryAfterMs = 600_000L)
                3 -> throw RetryLater("GET answered HTTP 429", retryAfterMs = null)
                else -> "bytes"
            }
        }
        assertEquals(listOf(30_000L, MAX_RETRY_AFTER_MS, 8_000L), waits)
    }
}
