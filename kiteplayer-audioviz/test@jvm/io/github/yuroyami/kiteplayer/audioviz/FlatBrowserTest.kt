package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The browser on a phone and on a desktop. The pictures are kept in build/flat-browser for a person to look at. */
class FlatBrowserTest {
    init { useSkiaGraphics() }

    @Test fun flatPickerComposesAtPhoneAndDesktopSizes() {
        val directory = File("build/flat-browser").apply { mkdirs() }
        for ((width, height) in listOf(360 to 800, 960 to 720)) {
            val state = AudioVizState(clock = { VizClockReading(0L) })
            state.framesPerSecond = 60
            val scene = ImageComposeScene(width, height, Density(1f), content = {
                AudioVizBrowser(state, Modifier.fillMaxSize())
            })
            try {
                scene.render(0L).close()
                scene.render(100_000_000L).use { image ->
                    val pixels = with(RenderHarness) { image.toComposeImageBitmap().toBufferedImage() }
                    ImageIO.write(pixels, "png", File(directory, "picker-${width}x$height.png"))
                    // The grid is lazy, so it holds the tiles that fit, in catalogue order.
                    val names = state.catalogue.map { it.name }
                    val tiles = scene.nodes().filter { node -> node.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text in names }
                    val shown = tiles.map { it.config[SemanticsProperties.Text].single().text }
                    assertEquals(names.take(shown.size), shown, "$width by $height")
                    val columns = tiles.count { it.boundsInRoot.top == tiles.first().boundsInRoot.top }
                    // The panel keeps 20 px on each side and a tile is at least 160 wide.
                    assertEquals((width - 40) / 160, columns, "columns at $width by $height")
                    assertTrue(tiles.size >= columns * 3, "only ${tiles.size} tiles at $width by $height")
                    // A tile made ahead of a scroll has no place on the screen yet.
                    for (tile in tiles.filter { !it.boundsInRoot.isEmpty && it.boundsInRoot.bottom <= height }) {
                        val bounds = tile.boundsInRoot
                        assertTrue(bounds.left >= 20f && bounds.right <= width - 20f, "${tile.config[SemanticsProperties.Text]} leaves the panel at $bounds")
                        // The picture is above its name. A tile that never drew is one plain colour.
                        val colours = HashSet<Int>()
                        for (x in 0 until 140 step 3) for (y in 8 until 80 step 3) colours += pixels.getRGB(bounds.left.toInt() + x, (bounds.top.toInt() - y).coerceAtLeast(0))
                        assertTrue(colours.size > 1, "the tile of ${tile.config[SemanticsProperties.Text]} is one plain colour")
                    }
                }
            } finally {
                scene.close()
            }
        }
    }

    private fun ImageComposeScene.nodes(): List<SemanticsNode> {
        val out = ArrayList<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            out += node
            node.children.forEach(::walk)
        }
        semanticsOwners.forEach { walk(it.unmergedRootSemanticsNode) }
        return out
    }
}
