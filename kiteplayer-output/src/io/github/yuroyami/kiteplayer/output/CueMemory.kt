package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.PictureArea
import io.github.yuroyami.kiteplayer.subtitle.CueLayout
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.concurrent.Volatile

/**
 * The text cues a rasterizer drew the last time, so that a cue which stays on screen while another
 * comes or goes keeps its image (#1833). A cue is drawn again when anything that shapes it differs:
 * the cue, the viewport, the font scale, the position or the fonts. A cue of the bottom stack that
 * slides when the one below it goes keeps its image too, and only moves.
 *
 * Only the last overlay is kept, and at most one viewport of its pixels. The state is one reference
 * to a map that nothing writes any more, so two players that share a rasterizer can only miss.
 */
internal class CueMemory {

    private data class Settings(
        val viewportWidth: Int,
        val viewportHeight: Int,
        val fontScale: Float,
        val position: Float,
        val fonts: Any?,
    )

    /** An image and how high the stack below it was when it was placed. */
    private class Kept(val image: OverlayImage, val stackedBottom: Int)

    private class Drawn(val settings: Settings, val images: Map<SubtitleCue.Text, Kept>)

    @Volatile
    private var last: Drawn? = null

    /** [rasterizeCues], with [drawText] asked only for the cues that were not drawn the last time. [fonts] stands for the fonts in use, compared by equality. */
    fun rasterize(
        cues: List<SubtitleCue>,
        viewportWidth: Int,
        viewportHeight: Int,
        fontScale: Float,
        position: Float,
        picture: PictureArea?,
        fonts: Any?,
        drawText: (cue: SubtitleCue.Text, stackedBottom: Int, budget: OverlayPixels) -> OverlayImage?,
    ): List<OverlayImage> {
        val settings = Settings(viewportWidth, viewportHeight, fontScale, position, fonts)
        val before = last?.takeIf { it.settings == settings }?.images.orEmpty()
        val images = HashMap<SubtitleCue.Text, Kept>()
        var room = viewportWidth.toLong() * viewportHeight
        try {
            val rowPx = CueMetrics(CueLayout(), viewportWidth, viewportHeight, fontScale).rowHeight(CueStyle())
            return rasterizeCues(cues, viewportWidth, viewportHeight, picture, rowPx) { cue, stackedBottom, budget ->
                val kept = before[cue]
                val image = when {
                    kept == null -> drawText(cue, stackedBottom, budget)
                    // The budget counts a kept image as it counted the drawn one.
                    budget.take(kept.image.bitmap.width, kept.image.bitmap.height) -> kept.at(stackedBottom, cue)
                    else -> null
                }
                if (image != null) {
                    room -= image.bitmap.width.toLong() * image.bitmap.height
                    if (room >= 0) images[cue] = Kept(image, stackedBottom)
                }
                image
            }
        } finally {
            last = Drawn(settings, images)
        }
    }

    /** The image where [cueOrigin] puts it above a stack of [stackedBottom] pixels. */
    private fun Kept.at(stackedBottom: Int, cue: SubtitleCue.Text): OverlayImage =
        if (stackedBottom == this.stackedBottom || !cue.layout.usesImplicitBottomStack) {
            image
        } else {
            image.copy(y = image.y + this.stackedBottom - stackedBottom)
        }
}
