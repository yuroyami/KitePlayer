package io.github.yuroyami.kiteplayer.libass

import org.junit.Test

/**
 * On Android libass has no system font provider, so a Japanese line in a font nobody has draws
 * from a loaded CJK font only through the chain's glyph fallback (#507). See [GlyphFallbackCheck].
 */
class LibassAndroidGlyphFallbackTest {

    @Test
    fun aCjkLineInAMissingFontDrawsFromALoadedCjkFont() {
        GlyphFallbackCheck.assertFallsBackToTheCjkFont()
    }

    /** The same through `/system/fonts`, as a player draws it: Roboto first, then the scan's East Asian face. */
    @Test
    fun aCjkLineInAMissingFontDrawsFromTheSystemFonts() {
        GlyphFallbackCheck.assertFallsBackToASystemFont()
    }
}
