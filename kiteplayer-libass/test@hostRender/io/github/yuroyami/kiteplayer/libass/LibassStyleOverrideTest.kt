package io.github.yuroyami.kiteplayer.libass

import io.github.yuroyami.kiteplayer.spi.TypesetFrame
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The viewer's style on a script that libass draws (#1350). */
class LibassStyleOverrideTest {

    private val frame = TypesetFrame(width = 1280, height = 720, videoWidth = 640, videoHeight = 360)
    private val dialogue = "Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,Hello"
    private val sign = "Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,{\\pos(320,100)}Hello"

    /** How many pixels are fully drawn in [rgb], for a script drawn after each of [styles] in turn. */
    private fun count(line: String, rgb: Int, vararg styles: SubtitleStyleOverride?): List<Int> = LibassTypesetter().use { typesetter ->
        typesetter.openDocument((TypesetCorpus.header + line + "\n").encodeToByteArray())
        styles.map { style ->
            typesetter.setStyleOverride(style)
            assertNotNull(typesetter.render(2_000, frame), "a new style is a new picture").sumOf { image ->
                val pixels = image.bitmap.pixels
                (pixels.indices step 4).count { at ->
                    (0..2).all { pixels[at + it].toInt() and 0xFF == rgb shr (16 - 8 * it) and 0xFF } && pixels[at + 3].toInt() == -1
                }
            }
        }
    }

    @Test
    fun aColourReachesDialogueAndNullGivesTheAuthorsBack() {
        val (before, green, after) = count(dialogue, 0x00FF00, null, SubtitleStyleOverride(primaryColor = 0xFF00FF00.toInt()), null)
        assertEquals(0, before)
        assertTrue(green > 200, "$green green pixels")
        assertEquals(0, after)
    }

    @Test
    fun aSignThatPlacesItselfKeepsItsColour() {
        assertEquals(listOf(0), count(sign, 0x00FF00, SubtitleStyleOverride(primaryColor = 0xFF00FF00.toInt())))
    }

    @Test
    fun theBoxTheSizeAndTheWeightReachTheDialogue() {
        val box = SubtitleStyleOverride(backgroundColor = 0xFF0000FF.toInt(), backgroundPaddingPx = 10f)
        val (small, large) = count(dialogue, 0x0000FF, box, box.copy(fontSizePx = 80f, bold = true, fontFamily = "sans-serif"))
        assertTrue(small > 1_000, "$small pixels of the box")
        assertTrue(large > small, "the box is $large pixels behind larger text and $small behind the author's")
    }

    @Test
    fun aStyleSetBeforeTheTrackReachesItToo() {
        LibassTypesetter().use { typesetter ->
            typesetter.setStyleOverride(SubtitleStyleOverride(primaryColor = 0xFF00FF00.toInt()))
            typesetter.openDocument((TypesetCorpus.header + dialogue + "\n").encodeToByteArray())
            val images = assertNotNull(typesetter.render(2_000, frame))
            assertTrue(images.any { image -> (0 until image.bitmap.pixels.size step 4).any { image.bitmap.pixels[it + 1].toInt() == -1 && image.bitmap.pixels[it].toInt() == 0 } })
        }
    }
}
