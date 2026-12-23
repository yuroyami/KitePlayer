package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals

/** Two lyrics lines with one stamp are the original and its translation (#1360). */
class LrcTranslationTest {

    @Test
    fun theOriginalStandsAboveItsTranslation() {
        val cues = LrcParser.parse("[00:10.00]original\n[00:10.00]translation\n[00:12.00]next")
        assertEquals(listOf("original", "translation", "next"), cues.map { it.plainText })
        assertEquals(setOf(CueStacking.LastAtBottom), cues.map { it.layout.stacking }.toSet(), "the last line of the file goes lowest")
    }
}
