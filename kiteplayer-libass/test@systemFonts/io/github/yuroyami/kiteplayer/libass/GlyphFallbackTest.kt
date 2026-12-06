package io.github.yuroyami.kiteplayer.libass

import kotlin.test.Test

/**
 * A Japanese line in a font nobody has draws from a loaded CJK font, not as empty boxes, on the
 * JVM and native builds of Linux (#507). See [GlyphFallbackCheck].
 */
class GlyphFallbackTest {

    @Test
    fun aCjkLineInAMissingFontDrawsFromALoadedCjkFont() {
        // macOS and Windows: CoreText and DirectWrite find the glyph themselves, so this proves nothing there.
        if (!KiteLibass.needsSystemFontFiles) return
        GlyphFallbackCheck.assertFallsBackToTheCjkFont()
    }
}
