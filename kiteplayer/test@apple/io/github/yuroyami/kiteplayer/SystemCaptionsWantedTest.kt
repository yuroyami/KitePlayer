package io.github.yuroyami.kiteplayer

import kotlin.test.Test
import kotlin.test.assertEquals

/** Apple's caption display types, as the player names them (#1333). */
class SystemCaptionsWantedTest {
    @Test
    fun eachDisplayTypeHasItsAnswer() {
        assertEquals(CaptionsWanted.No, captionsWantedOf(0))
        assertEquals(CaptionsWanted.OtherLanguage, captionsWantedOf(1))
        assertEquals(CaptionsWanted.Always, captionsWantedOf(2))
    }
}
