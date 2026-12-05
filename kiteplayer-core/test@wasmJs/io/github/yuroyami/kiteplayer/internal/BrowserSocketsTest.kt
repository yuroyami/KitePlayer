package io.github.yuroyami.kiteplayer.internal

import kotlin.test.Test
import kotlin.test.assertTrue

/** The page has no sockets of its own, so the proxy setting changes nothing here (#703). */
class BrowserSocketsTest {
    @Test
    fun theBrowserOwnsTheSocketsOfThePlayer() {
        assertTrue(browserOwnsSockets)
    }
}
