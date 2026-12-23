package io.github.yuroyami.kiteplayer.audioviz.viz

import androidx.compose.ui.graphics.Color

/**
 * The colours one drawing shows under [VizPalette.Artist].
 *
 * A look holds a [background], three ramp stops from [low] to [high], a [cap] for peak marks and
 * other small bright marks, and optional named [materials] for colours the ramp does not cover.
 * The stops are converted once into the eye-based colour space of [Oklch] and kept in that order,
 * so a look never reorders its colours the way a palette guessed from an album cover can.
 *
 * Each built-in drawing declares its own look next to its code, through [HasArtistLook].
 */
internal class ArtistLook(
    val background: Color,
    val low: Color,
    val mid: Color,
    val high: Color,
    val cap: Color,
    val materials: Map<String, Color> = emptyMap(),
    /** The palette whose hues this look walks, or null for a look whose hue stays still. */
    walks: VizPalette? = null,
) {
    /** The look as a concrete palette, built once. */
    val palette: VizPalette = run {
        val middle = mid.toOklab().toOklch()
        VizPalette(
            ARTIST_NAME,
            low.toOklab().toOklch(),
            middle,
            high.toOklab().toOklch(),
            cap.toOklab().toOklch(),
            background.toOklab().toOklch(),
            baseHue = walks?.baseHue ?: middle.hue,
            hueSpan = walks?.hueSpan ?: 0f,
            ownShare = 1f,
        )
    }

    /** The material named [name], or [fallback] when the look has none by that name. */
    fun material(name: String, fallback: Color): Color = materials[name] ?: fallback

    companion object {
        /** The name every look's palette carries, the same as [VizPalette.Artist]. */
        const val ARTIST_NAME: String = "Artist's palette"
    }
}

/** A drawing with colours of its own. A drawing without this shows [VizPalette.Prism] under Artist. */
internal interface HasArtistLook {
    val artistLook: ArtistLook
}

/** The look [visualization] declares, or null for a drawing with none, such as one from outside this library. */
internal fun artistLookOf(visualization: Visualization): ArtistLook? = (visualization as? HasArtistLook)?.artistLook
