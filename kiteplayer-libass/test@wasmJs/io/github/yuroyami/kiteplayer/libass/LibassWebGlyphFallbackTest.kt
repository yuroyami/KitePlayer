@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.libass

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The web module has no system font provider, so a Japanese line in a font nobody has draws from
 * a loaded CJK font only through the chain's glyph fallback (#507). See [GlyphFallbackCheck].
 */
class LibassWebGlyphFallbackTest {

    @Test
    fun aCjkLineInAMissingFontDrawsFromALoadedCjkFont() = runTest {
        // As LibassWebTest loads it: beside the test under node, from the root under karma.
        if (!KiteLibassWeb.isLoaded) {
            runCatching { KiteLibassWeb.load("./kiteass.mjs") }.onFailure { KiteLibassWeb.load("/kiteass.mjs") }
        }
        assertTrue(KiteLibassWeb.isLoaded, "kiteass.mjs did not load")
        GlyphFallbackCheck.assertFallsBackToTheCjkFont()
    }
}
