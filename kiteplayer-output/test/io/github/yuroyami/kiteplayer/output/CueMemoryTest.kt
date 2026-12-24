package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlayLimitException
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** A cue that stays on screen while another comes or goes is not drawn again (#1833). */
class CueMemoryTest {

    private val memory = CueMemory()
    private val drawn = mutableListOf<String>()

    private fun cue(text: String) = SubtitleCue.Text(0, 1_000_000, listOf(StyledSpan(text, CueStyle())))

    private fun draw(
        vararg texts: String,
        width: Int = 640,
        height: Int = 360,
        scale: Float = 1f,
        position: Float = 1f,
        fonts: Any? = null,
        imageHeight: Int = 20,
    ): Pair<List<String>, List<OverlayImage>> {
        drawn.clear()
        val images = memory.rasterize(texts.map(::cue), width, height, scale, position, null, fonts) { cue, stacked, budget ->
            drawn += cue.plainText
            if (budget.take(width, imageHeight)) {
                OverlayImage(0, height - stacked - imageHeight, RgbaBitmap(width, imageHeight, ByteArray(width * imageHeight * 4)))
            } else {
                null
            }
        }
        return drawn.toList() to images
    }

    @Test
    fun onlyTheNewCueIsDrawn() {
        val first = draw("a", "b")
        assertEquals(listOf("a", "b"), first.first)
        val second = draw("a", "b", "c")
        assertEquals(listOf("c"), second.first)
        assertSame(first.second[0].bitmap, second.second[0].bitmap)
        assertEquals(first.second.map { it.y }, second.second.take(2).map { it.y })
        assertEquals(emptyList(), draw("a", "b", "c").first)
    }

    @Test
    fun aCueThatMovesInTheStackKeepsItsImage() {
        val before = draw("a", "b").second
        val (redrawn, images) = draw("b")
        assertEquals(emptyList(), redrawn)
        assertSame(before[1].bitmap, images.single().bitmap)
        assertEquals(340, images.single().y)
    }

    @Test
    fun anythingThatShapesTheTextDrawsItAgain() {
        draw("a")
        assertEquals(listOf("a"), draw("a", width = 641).first)
        assertEquals(listOf("a"), draw("a", width = 641, height = 361).first)
        assertEquals(listOf("a"), draw("a", scale = 2f).first)
        assertEquals(listOf("a"), draw("a", scale = 2f, position = 0.5f).first)
        assertEquals(listOf("a"), draw("a", scale = 2f, position = 0.5f, fonts = 1).first)
        assertEquals(emptyList(), draw("a", scale = 2f, position = 0.5f, fonts = 1).first)
    }

    @Test
    fun aCueThatLeftIsForgotten() {
        draw("a")
        draw()
        assertEquals(listOf("a"), draw("a").first)
    }

    @Test
    fun keptImagesCountAgainstTheBudget() {
        val names = Array(40) { "cue $it" }
        val skipped = assertFailsWith<SubtitleOverlayLimitException> { draw(*names, imageHeight = 180) }.skipped
        assertEquals(skipped, assertFailsWith<SubtitleOverlayLimitException> { draw(*names, imageHeight = 180) }.skipped)
    }
}
