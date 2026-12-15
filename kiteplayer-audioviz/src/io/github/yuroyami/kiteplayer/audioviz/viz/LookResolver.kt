package io.github.yuroyami.kiteplayer.audioviz.viz

import io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame

/**
 * The concrete palette that [wanted] means for [visualization].
 *
 * Only the [VizPalette.Artist] object itself is replaced, by the drawing's own look, or by
 * [VizPalette.Prism] for a drawing without one. Any other palette, Prism included, is an explicit
 * choice and comes back unchanged.
 */
internal fun paletteFor(wanted: VizPalette, visualization: Visualization): VizPalette {
    if (wanted !== VizPalette.Artist) return wanted
    return artistLookOf(visualization)?.palette ?: VizPalette.Prism
}

/**
 * The palette of one display slot: the one drawing that a surface, or one side of a change of
 * drawing, shows.
 *
 * It resolves [VizPalette.Artist] before the render state is built and fades a real change of
 * palette over eight usable pulses or three seconds, as [PaletteFade] does. A drawing's own colours
 * do not lean towards the key. A new drawing in the slot starts on its own colours at once, never
 * on the colours of the drawing before it.
 */
internal class LookResolver {
    private val fade = PaletteFade()
    private var drawing: Visualization? = null

    /** The palette to draw [visualization] with this step. Call it once for each fresh step. */
    fun advance(wanted: VizPalette, visualization: Visualization, frame: SpectrumFrame, deltaSeconds: Float): VizPalette {
        val target = paletteFor(wanted, visualization)
        if (visualization !== drawing) {
            drawing = visualization
            fade.snapTo(target)
        }
        val locked = wanted === VizPalette.Artist && artistLookOf(visualization) != null
        return fade.advance(target, frame, deltaSeconds, lean = !locked)
    }

    /** Forgets the drawing and the fade, for a slot that is about to show a new drawing. */
    fun reset() {
        drawing = null
        fade.reset()
    }
}

/**
 * A copy of this state with another [palette], [deltaSeconds] and [echoSeconds], and every value
 * the surface sets carried over. One copy path, so a new state field is carried everywhere.
 */
internal fun VizRenderState.copied(
    palette: VizPalette = this.palette,
    deltaSeconds: Float = this.deltaSeconds,
    echoSeconds: Float = deltaSeconds,
): VizRenderState = VizRenderState(frame, timeSeconds, deltaSeconds, palette, musicTime, future).also {
    it.motionScale = motionScale
    it.lightScale = lightScale
    it.instant = instant
    it.poolShare = poolShare
    it.echoSeconds = echoSeconds
}

/** This state with [VizPalette.Artist] resolved for [visualization], or the state itself when nothing changes. */
internal fun VizRenderState.resolvedFor(visualization: Visualization): VizRenderState {
    if (palette !== VizPalette.Artist) return this
    return copied(palette = paletteFor(palette, visualization), echoSeconds = echoSeconds)
}

/**
 * The two slots of a directed surface: the drawing on screen and the one arriving.
 *
 * Each slot keeps its own [LookResolver], so during a change each drawing wears its own colours.
 * The arriving slot starts afresh with each new arrival, and on promotion the two swap, so the
 * drawing that arrived carries on with its own fade.
 */
internal class SlotLooks {
    var steady: LookResolver = LookResolver()
        private set
    var arriving: LookResolver = LookResolver()
        private set

    /** A new drawing begins to arrive. */
    fun arrive() {
        arriving.reset()
    }

    /** The arriving drawing is now the one on screen. */
    fun promote() {
        val finished = steady
        steady = arriving
        arriving = finished
        finished.reset()
    }
}
