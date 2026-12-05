package io.github.yuroyami.kiteplayer.internal

import kotlin.test.Test
import kotlin.test.assertFalse

/** The JVM makes its own connections, so the proxy setting applies here (#703). */
class BrowserSocketsTest {
    @Test
    fun theJvmOwnsTheSocketsOfThePlayer() {
        assertFalse(browserOwnsSockets)
    }
}
