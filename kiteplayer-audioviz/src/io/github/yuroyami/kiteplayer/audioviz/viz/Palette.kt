package io.github.yuroyami.kiteplayer.audioviz.viz

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.lerp
import kotlin.math.floor

/**
 * The colours a drawing works in.
 *
 * Each palette is three stops through a colour space built on what the eye actually sees, plus a
 * ground to sit on and a bright marker. Working that way rather than in red, green and blue keeps a
 * drawing that cycles its colour from pulsing: walking hue round the circle in the usual way makes
 * the picture pulse, because yellow at a given setting is far lighter than blue at the same
 * setting. Here a full turn keeps its brightness the whole way round.
 *
 * [low] to [high] runs from the bottom of a bar to the top, so a loud bar reaches the hot end of
 * the ramp. [cap] is the falling marker and [background] is what sits behind everything.
 *
 * [baseHue] and [hueSpan] are for the drawings that cycle colour over time. Staying inside a
 * palette's own span is what keeps a rotating hue looking like the same palette rather than like
 * a rainbow that wandered in.
 *
 * Twelve are built in. [fromColors] and [fromImage] build new ones, for example from an album cover.
 *
 * [Artist] is a thirteenth value that is not in [entries]. It asks each drawing to use its own
 * colours. A drawing with no colours of its own shows [Prism] instead.
 */
@Immutable
public class VizPalette internal constructor(
    public val name: String,
    private val lowStop: Oklch,
    private val midStop: Oklch,
    private val highStop: Oklch,
    private val capStop: Oklch,
    private val groundStop: Oklch,
    public val baseHue: Float,
    public val hueSpan: Float,
    /**
     * How much of what a drawing shows is its own look, 1 for the palette of an [ArtistLook] and 0
     * for any other. A fade mixes it, so a drawing with colours of its own fades into them (#1463).
     */
    internal val ownShare: Float = 0f,
    /** The same for a palette that goes round the whole circle, which only [Prism] does. */
    internal val circleShare: Float = if (hueSpan >= 360f) 1f else 0f,
) {
    /** The degrees that the key of the music has turned this palette by (#1474). */
    internal var keyTurn: Float = 0f
        private set

    public val low: Color = lowStop.toColor()
    public val mid: Color = midStop.toColor()
    public val high: Color = highStop.toColor()
    public val cap: Color = capStop.toColor()
    public val background: Color = groundStop.toColor()

    /**
     * The ramp read at [position], 0 at [low] and 1 at [high].
     *
     * Each step is mixed once and kept, because the drawings that use it ask for a colour per bar,
     * per ring or per row, and the conversion is not free. A step that nobody asks for is not mixed:
     * a change of palette makes a new one on every frame (#1308).
     */
    public fun ramp(position: Float): Color {
        val step = (position.coerceIn(0f, 1f) * (RAMP_STEPS - 1)).toInt().coerceIn(0, RAMP_STEPS - 1)
        var argb = table[step]
        if (argb == 0) {
            argb = rampStep(step).toArgb()
            table[step] = argb
        }
        return Color(argb)
    }

    /**
     * A colour from this palette's own span. A rising [position] cycles forever: it crosses the
     * span from 0 to 1 and comes back from 1 to 2, so there is no step where a turn ends. A palette
     * that goes round the whole circle of hues goes on round it instead.
     *
     * [value] sets how light it is and [saturation] how colourful. Two colours asked for at the
     * same [value] look equally bright.
     */
    public fun cycled(
        position: Float,
        saturation: Float = 0.85f,
        value: Float = 1f,
        alpha: Float = 1f,
    ): Color {
        return cycling(position) { hue ->
            colourOf(
                lightness = (0.24f + 0.64f * value).coerceIn(0f, 1f),
                chroma = saturation.coerceIn(0f, 1f) * MOST_CHROMA,
                hue = hue,
                alpha = alpha,
            )
        }
    }

    /**
     * [read] at the hue of [position]: there and back over a span, or on round the whole circle. A
     * fade between a palette of each kind mixes the two readings, because no walk of hues between
     * them is free of a step (#1223).
     */
    internal inline fun cycling(position: Float, read: (Float) -> Color): Color = when {
        circleShare <= 0f -> read(baseHue + thereAndBack(position) * hueSpan)
        circleShare >= 1f -> read(baseHue + (position - floor(position)) * hueSpan)
        else -> lerp(
            read(baseHue + thereAndBack(position) * hueSpan),
            read(baseHue + (position - floor(position)) * hueSpan),
            circleShare,
        )
    }

    /**
     * A colour from this palette's span at the strongest chroma a screen can show for it.
     *
     * [cycled] stops well inside the screen's range so that a full turn keeps one brightness,
     * which is right for a ramp and wrong for a foreground: it is why the drawings read as pastel.
     * This reads the same hue at the lightness where that hue is most colourful (its cusp, see
     * [cuspLightness]) moved by [lift], and pushes the chroma to the limit found by [mostChroma],
     * less [headroom]. Lines sit at a lift of 0 to +0.1 and fills at -0.1 to 0. A foreground that
     * must be dark or near white asks for its lightness with [vividAt] instead.
     */
    internal fun vivid(position: Float, lift: Float = 0f, alpha: Float = 1f, headroom: Float = 0.03f): Color {
        return cycling(position) { hue -> vividColour(hue, lift, alpha, headroom) }
    }

    /** [vivid] at an explicit [lightness], for dark roots and near-white tips. */
    internal fun vividAt(position: Float, lightness: Float, alpha: Float = 1f, headroom: Float = 0.03f): Color {
        return cycling(position) { hue -> vividHue(hue, lightness.coerceIn(0f, 1f), alpha, headroom) }
    }

    private fun vividHue(hue: Float, lightness: Float, alpha: Float, headroom: Float): Color =
        colourOf(lightness, (mostChroma(lightness, hue) - headroom).coerceAtLeast(0f), hue, alpha)

    /**
     * The ramp's hue at [position], at the ramp's own lightness there, at the strongest chroma a
     * screen can show. The ramp's designed stops keep their darkness and lightness; only the
     * greyness goes. Use it where a drawing reads the ramp for a sharp foreground.
     */
    internal fun vividRamp(position: Float, alpha: Float = 1f, headroom: Float = 0.03f): Color {
        val at = position.coerceIn(0f, 1f)
        val stop = if (at < 0.5f) lowStop.blend(midStop, at * 2f) else midStop.blend(highStop, (at - 0.5f) * 2f)
        return colourOf(stop.lightness, (mostChroma(stop.lightness, stop.hue) - headroom).coerceAtLeast(0f), stop.hue, alpha)
    }

    // Every ramp colour is opaque, so 0 stands for a step not mixed yet. Two threads that meet here
    // write the same colour.
    private val table = IntArray(RAMP_STEPS)

    private fun rampStep(step: Int): Color {
        val at = step.toFloat() / (RAMP_STEPS - 1)
        return if (at < 0.5f) {
            lowStop.blend(midStop, at * 2f).toColor()
        } else {
            midStop.blend(highStop, (at - 0.5f) * 2f).toColor()
        }
    }

    /** This palette moved [amount] of the way towards [other], for a change that fades rather than cuts. */
    internal fun mixedWith(other: VizPalette, amount: Float): VizPalette {
        val mix = amount.coerceIn(0f, 1f)
        var turn = other.baseHue - baseHue
        while (turn > 180f) turn -= 360f
        while (turn < -180f) turn += 360f
        return VizPalette(
            other.name,
            lowStop.blend(other.lowStop, mix),
            midStop.blend(other.midStop, mix),
            highStop.blend(other.highStop, mix),
            capStop.blend(other.capStop, mix),
            groundStop.blend(other.groundStop, mix),
            baseHue = baseHue + turn * mix,
            hueSpan = hueSpan + (other.hueSpan - hueSpan) * mix,
            ownShare = ownShare + (other.ownShare - ownShare) * mix,
            circleShare = circleShare + (other.circleShare - circleShare) * mix,
        )
    }

    /** The same palette with every hue turned by [degrees], used to lean it towards the music's key. */
    internal fun turned(degrees: Float): VizPalette = if (degrees == 0f) this else VizPalette(
        name,
        lowStop.copy(hue = lowStop.hue + degrees),
        midStop.copy(hue = midStop.hue + degrees),
        highStop.copy(hue = highStop.hue + degrees),
        capStop.copy(hue = capStop.hue + degrees),
        groundStop.copy(hue = groundStop.hue + degrees),
        baseHue = baseHue + degrees,
        hueSpan = hueSpan,
        ownShare = ownShare,
        circleShare = circleShare,
    ).also { it.keyTurn = keyTurn + degrees }


    override fun toString(): String = name

    public companion object {
        /** The blue and cyan ramp of the players everyone remembers. */
        public val Classic: VizPalette = VizPalette(
            "Classic",
            Oklch(0.30f, 0.12f, 264f),
            Oklch(0.60f, 0.15f, 245f),
            Oklch(0.88f, 0.10f, 212f),
            Oklch(0.98f, 0.01f, 240f),
            Oklch(0.11f, 0.03f, 264f),
            baseHue = 245f,
            hueSpan = 60f,
        )

        /** Green through amber to red, the way a level meter warns you. */
        public val Fire: VizPalette = VizPalette(
            "Fire",
            Oklch(0.44f, 0.13f, 145f),
            Oklch(0.78f, 0.16f, 95f),
            Oklch(0.64f, 0.21f, 32f),
            Oklch(0.95f, 0.05f, 90f),
            Oklch(0.10f, 0.02f, 40f),
            baseHue = 40f,
            hueSpan = 60f,
        )

        /** Deep violet into pink, for the slower drifting drawings. */
        public val Ambience: VizPalette = VizPalette(
            "Ambience",
            Oklch(0.32f, 0.15f, 300f),
            Oklch(0.56f, 0.19f, 330f),
            Oklch(0.80f, 0.15f, 350f),
            Oklch(0.95f, 0.04f, 340f),
            Oklch(0.10f, 0.03f, 300f),
            baseHue = 300f,
            hueSpan = 70f,
        )

        /** The whole circle. Loud, and the right answer for anything that rotates. */
        public val Prism: VizPalette = VizPalette(
            "Prism",
            Oklch(0.38f, 0.17f, 270f),
            Oklch(0.70f, 0.18f, 145f),
            Oklch(0.86f, 0.16f, 100f),
            Oklch(0.99f, 0.00f, 0f),
            Oklch(0.10f, 0.01f, 0f),
            baseHue = 0f,
            hueSpan = 360f,
        )

        /** Teal into pink. Cold at the bottom, hot at the top, nothing in the middle. */
        public val Vapor: VizPalette = VizPalette(
            "Vapor",
            Oklch(0.38f, 0.11f, 195f),
            Oklch(0.65f, 0.14f, 252f),
            Oklch(0.82f, 0.16f, 340f),
            Oklch(0.95f, 0.05f, 330f),
            Oklch(0.11f, 0.03f, 240f),
            baseHue = 195f,
            hueSpan = 150f,
        )

        /** Almost nothing, then coal, then flame. For the drawings that should look hot. */
        public val Ember: VizPalette = VizPalette(
            "Ember",
            Oklch(0.26f, 0.07f, 40f),
            Oklch(0.56f, 0.17f, 50f),
            Oklch(0.86f, 0.14f, 78f),
            Oklch(0.96f, 0.06f, 70f),
            Oklch(0.08f, 0.02f, 40f),
            baseHue = 30f,
            hueSpan = 55f,
        )

        /** Navy into white blue. The quietest palette here, and the right one for a slow track. */
        public val Ice: VizPalette = VizPalette(
            "Ice",
            Oklch(0.32f, 0.10f, 265f),
            Oklch(0.66f, 0.09f, 232f),
            Oklch(0.93f, 0.04f, 215f),
            Oklch(1.00f, 0.00f, 220f),
            Oklch(0.11f, 0.03f, 265f),
            baseHue = 222f,
            hueSpan = 50f,
        )

        /** Green into magenta, which is a jump no daylight ever makes. Deliberately synthetic. */
        public val Acid: VizPalette = VizPalette(
            "Acid",
            Oklch(0.48f, 0.19f, 140f),
            Oklch(0.72f, 0.20f, 112f),
            Oklch(0.68f, 0.24f, 330f),
            Oklch(0.95f, 0.08f, 320f),
            Oklch(0.09f, 0.02f, 150f),
            baseHue = 118f,
            hueSpan = 215f,
        )

        /** One hue and nothing else. Everything is said with lightness, which is oddly restful. */
        public val Mono: VizPalette = VizPalette(
            "Mono",
            Oklch(0.28f, 0.03f, 250f),
            Oklch(0.58f, 0.03f, 250f),
            Oklch(0.92f, 0.02f, 250f),
            Oklch(1.00f, 0.00f, 250f),
            Oklch(0.09f, 0.01f, 250f),
            baseHue = 250f,
            hueSpan = 0f,
        )

        /** The amber of a street light at night. Warm, narrow and slightly sad. */
        public val Sodium: VizPalette = VizPalette(
            "Sodium",
            Oklch(0.32f, 0.09f, 70f),
            Oklch(0.66f, 0.14f, 80f),
            Oklch(0.90f, 0.10f, 92f),
            Oklch(0.97f, 0.05f, 85f),
            Oklch(0.09f, 0.02f, 70f),
            baseHue = 68f,
            hueSpan = 26f,
        )

        /** Violet into electric blue. Everything drawn in it looks like it is glowing from inside. */
        public val Ultraviolet: VizPalette = VizPalette(
            "Ultraviolet",
            Oklch(0.30f, 0.16f, 306f),
            Oklch(0.54f, 0.20f, 290f),
            Oklch(0.78f, 0.16f, 266f),
            Oklch(0.94f, 0.08f, 280f),
            Oklch(0.09f, 0.04f, 300f),
            baseHue = 300f,
            hueSpan = 60f,
        )

        /** Purple, red and gold, in that order, which is the sky doing it. */
        public val Sunset: VizPalette = VizPalette(
            "Sunset",
            Oklch(0.34f, 0.15f, 320f),
            Oklch(0.60f, 0.20f, 25f),
            Oklch(0.86f, 0.15f, 85f),
            Oklch(0.96f, 0.06f, 60f),
            Oklch(0.10f, 0.03f, 320f),
            baseHue = 318f,
            hueSpan = 130f,
        )

        /**
         * The Artist's palette: each drawing shows its own colours.
         *
         * The surfaces and the public render calls recognise this one object by identity and swap
         * in the colours of the drawing they draw. A drawing with no colours of its own gets
         * [Prism]. A palette built elsewhere with the same name is an ordinary palette.
         *
         * Its own stops are neutral greys, for code that reads it directly. It is not in [entries].
         */
        public val Artist: VizPalette = VizPalette(
            "Artist's palette",
            Oklch(0.32f, 0.00f, 0f),
            Oklch(0.62f, 0.00f, 0f),
            Oklch(0.90f, 0.00f, 0f),
            Oklch(0.98f, 0.00f, 0f),
            Oklch(0.10f, 0.00f, 0f),
            baseHue = 0f,
            hueSpan = 0f,
        )

        /** Every built-in palette, in the order a player cycles through them. [Artist] is not one of them. */
        public val entries: List<VizPalette> = listOf(Classic, Fire, Ambience, Prism, Vapor, Ember, Ice, Acid, Mono, Sodium, Ultraviolet, Sunset)

        /**
         * A palette built from a handful of colours, in any order.
         *
         * They are sorted dark to light and the darkest, middle and lightest become the ramp. The
         * ground is a very dark version of the darkest and the marker a near white version of the
         * lightest. The cycling span covers the hues actually present, so a palette built from a
         * blue and orange cover cycles between blue and orange rather than round the whole circle.
         *
         * @throws IllegalArgumentException when [colors] is empty.
         */
        @Throws(IllegalArgumentException::class)
        public fun fromColors(name: String, colors: List<Color>): VizPalette = paletteFromColors(name, colors)

        /**
         * A palette taken from a picture: its main colours, found by grouping similar pixels.
         *
         * Meant for album covers. The picture can be any size: only a grid of a few thousand
         * pixels is read. The call reads and groups pixels, and copies a hardware bitmap once, so
         * make it on a background thread.
         */
        public fun fromImage(name: String, image: ImageBitmap): VizPalette =
            paletteFromColors(name, dominantColors(image))
    }
}

/**
 * Kept outside the class so the ramp table each palette bakes can read it while the palette is
 * still being built.
 */
private const val RAMP_STEPS = 256

/**
 * [own], a drawing's own colour, for [share] of it, and [other], what it reads from the palette, for
 * the rest. The share comes from [VizPalette.ownShare], so a change of palette fades (#1463).
 */
internal inline fun ownOr(share: Float, own: () -> Color, other: () -> Color): Color = when {
    share >= 1f -> own()
    share <= 0f -> other()
    else -> lerp(other(), own(), share)
}

/** [own] and [other] in the same order, mixed as [ownOr] mixes one colour. */
internal fun ownOrStops(share: Float, own: Array<Color>, other: () -> Array<Color>): Array<Color> {
    if (share >= 1f) return own
    val read = other()
    return if (share <= 0f) read else Array(own.size) { lerp(read[it], own[it], share) }
}

/** A walk from 0 to 1 and back as [position] rises by 2, which is [position] itself between 0 and 1. */
internal fun thereAndBack(position: Float): Float {
    val turn = position - 2f * floor(position / 2f)
    return if (turn <= 1f) turn else 2f - turn
}

/** As colourful as anything here gets. Beyond this a screen starts clipping. */
private const val MOST_CHROMA = 0.17f
