package io.github.yuroyami.kiteplayer

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/** Android's caption switch and language, as the player reads them (#1333). */
class SystemCaptionsWantedTest {
    @Test
    fun theSwitchAndTheLanguageBecomeTheAnswer() {
        assertEquals(SystemCaptions(CaptionsWanted.Always, listOf("fr-CA")), captionsWantedOf(true, Locale.CANADA_FRENCH, Locale.US))
        assertEquals(SystemCaptions(CaptionsWanted.No, listOf("fr-CA")), captionsWantedOf(false, Locale.CANADA_FRENCH, Locale.US))
        assertEquals(SystemCaptions(CaptionsWanted.Always, listOf("en-US")), captionsWantedOf(true, null, Locale.US), "no language chosen is the device's")
    }
}
