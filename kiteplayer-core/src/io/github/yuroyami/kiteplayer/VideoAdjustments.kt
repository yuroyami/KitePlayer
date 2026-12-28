package io.github.yuroyami.kiteplayer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * The picture controls a viewer expects from a real player: brightness, contrast, saturation, hue
 * and gamma, live, without touching the decoder (mpv's `eq`). The engine owns the value and every
 * attached renderer is told it, exactly like [VideoScale]; the renderers apply it per drawn frame,
 * which is why a change is instant and free of pipeline work.
 *
 * Brightness, contrast, saturation and hue compose into a single affine colour transform, and
 * [toColorMatrix] is the ONE place that transform is written down, so no two renderers can
 * disagree about what saturation means. [gamma] is a power curve, which no matrix can express, so
 * it is a second step that runs on the matrix's output.
 *
 * Not every renderer can apply every control:
 * - The Metal renderer, the Android renderers, the Apple Core Graphics renderers and the Compose
 *   video draw apply all five. The Android view applies none while MediaCodec draws straight to its
 *   Surface.
 * - The desktop AWT renderer, the web canvas renderer and the sample-buffer renderer apply none.
 *
 * A control that the attached renderer does not draw is told by
 * [PlaybackWarning.PictureControlsUnavailable].
 */
public class VideoAdjustments @Throws(IllegalArgumentException::class) constructor(
    /** Additive lift, -1 to 1. 0 is neutral; positive lightens. */
    public val brightness: Float = 0f,
    /** Scale about mid-grey, 0 to 2. 1 is neutral; 0 is flat grey. */
    public val contrast: Float = 1f,
    /** Colourfulness, 0 to 2. 1 is neutral; 0 is greyscale by the BT.709 weights. */
    public val saturation: Float = 1f,
    /** Rotation about the luma axis in degrees, -180 to 180. 0 is neutral. */
    public val hueDegrees: Float = 0f,
    /** Power curve on each channel, 0.5 to 2. 1 is neutral; above 1 lifts the mid tones. */
    public val gamma: Float = 1f,
    /**
     * A colour matrix after the controls above and before [gamma], such as a correction for a colour blind viewer
     * ([VideoColorMatrix.forColorBlindness]), grey, sepia or a mix of your own (#1655).
     */
    public val colors: VideoColorMatrix = VideoColorMatrix.Identity,
) {
    /** The constructor from before [colors], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public constructor(
        brightness: Float = 0f,
        contrast: Float = 1f,
        saturation: Float = 1f,
        hueDegrees: Float = 0f,
        gamma: Float = 1f,
    ) : this(brightness, contrast, saturation, hueDegrees, gamma, colors = VideoColorMatrix.Identity)

    init {
        require(brightness.isFinite() && brightness in -1f..1f) {
            "brightness must be within -1..1, was ${brightness}"
        }
        require(contrast.isFinite() && contrast in 0f..2f) {
            "contrast must be within 0..2, was ${contrast}"
        }
        require(saturation.isFinite() && saturation in 0f..2f) {
            "saturation must be within 0..2, was ${saturation}"
        }
        require(hueDegrees.isFinite() && hueDegrees in -180f..180f) {
            "hue must be within -180..180 degrees, was ${hueDegrees}"
        }
        require(gamma.isFinite() && gamma in 0.5f..2f) { "gamma must be within 0.5..2, was $gamma" }
    }

    /** True for the neutral value, which renderers use to skip every step entirely. */
    public val isIdentity: Boolean
        get() = brightness == 0f && contrast == 1f && saturation == 1f && hueDegrees == 0f &&
            gamma == 1f && colors.isIdentity

    /**
     * Brightness, contrast, saturation, hue and [colors] as one 4x5 row-major colour matrix over
     * non-premultiplied RGBA in the UNIT domain: `r' = m[0]r + m[1]g + m[2]b + m[3]a + m[4]`, rows
     * r, g, b, a. Offsets are in 0..1; a consumer whose convention offsets in 0..255 (Android's
     * ColorMatrix, Compose's) multiplies the fifth column by 255 and changes nothing else.
     *
     * [gamma] is not in the matrix. A renderer that applies it raises each channel of the matrix's
     * clamped output to the power `1 / gamma`.
     *
     * Order, applied to a pixel: saturation and hue about the luma axis first, then contrast
     * about mid-grey, then the brightness lift, then [colors]. Grey stays grey under saturation and hue alone,
     * because both are rotations and scalings AROUND the luma axis, never along it.
     */
    public fun toColorMatrix(): FloatArray {
        // Saturation: blend between the luma projection and identity.
        val s = saturation
        var rr = LUMA_R * (1f - s) + s; var rg = LUMA_G * (1f - s);      var rb = LUMA_B * (1f - s)
        var gr = LUMA_R * (1f - s);      var gg = LUMA_G * (1f - s) + s; var gb = LUMA_B * (1f - s)
        var br = LUMA_R * (1f - s);      var bg = LUMA_G * (1f - s);      var bb = LUMA_B * (1f - s) + s

        if (hueDegrees != 0f) {
            // Haeberli's luma-preserving hue rotation, composed onto the saturation matrix.
            val angle = (hueDegrees * PI / 180.0)
            val c = cos(angle).toFloat()
            val n = sin(angle).toFloat()
            val h00 = LUMA_R + c * (1f - LUMA_R) - n * LUMA_R
            val h01 = LUMA_G - c * LUMA_G - n * LUMA_G
            val h02 = LUMA_B - c * LUMA_B + n * (1f - LUMA_B)
            val h10 = LUMA_R - c * LUMA_R + n * 0.143f
            val h11 = LUMA_G + c * (1f - LUMA_G) + n * 0.140f
            val h12 = LUMA_B - c * LUMA_B - n * 0.283f
            val h20 = LUMA_R - c * LUMA_R - n * (1f - LUMA_R)
            val h21 = LUMA_G - c * LUMA_G + n * LUMA_G
            val h22 = LUMA_B + c * (1f - LUMA_B) + n * LUMA_B
            val nrr = h00 * rr + h01 * gr + h02 * br
            val nrg = h00 * rg + h01 * gg + h02 * bg
            val nrb = h00 * rb + h01 * gb + h02 * bb
            val ngr = h10 * rr + h11 * gr + h12 * br
            val ngg = h10 * rg + h11 * gg + h12 * bg
            val ngb = h10 * rb + h11 * gb + h12 * bb
            val nbr = h20 * rr + h21 * gr + h22 * br
            val nbg = h20 * rg + h21 * gg + h22 * bg
            val nbb = h20 * rb + h21 * gb + h22 * bb
            rr = nrr; rg = nrg; rb = nrb
            gr = ngr; gg = ngg; gb = ngb
            br = nbr; bg = nbg; bb = nbb
        }

        // Contrast about mid-grey, then the brightness lift, both on every colour row alike.
        val scale = contrast
        val offset = 0.5f * (1f - contrast) + brightness

        val matrix = floatArrayOf(
            rr * scale, rg * scale, rb * scale, 0f, offset,
            gr * scale, gg * scale, gb * scale, 0f, offset,
            br * scale, bg * scale, bb * scale, 0f, offset,
            0f, 0f, 0f, 1f, 0f,
        )
        if (colors.isIdentity) return matrix
        val controls = VideoColorMatrix(List(12) { matrix[it / 4 * 5 + if (it % 4 == 3) 4 else it % 4] })
        controls.then(colors).values.forEachIndexed { at, value -> matrix[at / 4 * 5 + if (at % 4 == 3) 4 else at % 4] = value }
        return matrix
    }

    public companion object {
        /** The neutral value every player starts at. */
        public val Identity: VideoAdjustments = VideoAdjustments()

        // BT.709 luma weights, the ones the rest of this engine's colour work uses.
        private const val LUMA_R = 0.2126f
        private const val LUMA_G = 0.7152f
        private const val LUMA_B = 0.0722f
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VideoAdjustments) return false
        return brightness.compareTo(other.brightness) == 0 &&
            contrast.compareTo(other.contrast) == 0 &&
            saturation.compareTo(other.saturation) == 0 &&
            hueDegrees.compareTo(other.hueDegrees) == 0 &&
            gamma.compareTo(other.gamma) == 0 &&
            colors == other.colors
    }

    override fun hashCode(): Int {
        var result = brightness.hashCode()
        result = 31 * result + contrast.hashCode()
        result = 31 * result + saturation.hashCode()
        result = 31 * result + hueDegrees.hashCode()
        result = 31 * result + gamma.hashCode()
        result = 31 * result + colors.hashCode()
        return result
    }

    override fun toString(): String =
        "VideoAdjustments(brightness=$brightness, contrast=$contrast, saturation=$saturation, " +
            "hueDegrees=$hueDegrees, gamma=$gamma, colors=$colors)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        brightness: Float = this.brightness,
        contrast: Float = this.contrast,
        saturation: Float = this.saturation,
        hueDegrees: Float = this.hueDegrees,
        gamma: Float = this.gamma,
        colors: VideoColorMatrix = this.colors,
    ): VideoAdjustments = VideoAdjustments(
        brightness = brightness,
        contrast = contrast,
        saturation = saturation,
        hueDegrees = hueDegrees,
        gamma = gamma,
        colors = colors,
    )

    /** The copy from before [colors], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public fun copy(
        brightness: Float = this.brightness,
        contrast: Float = this.contrast,
        saturation: Float = this.saturation,
        hueDegrees: Float = this.hueDegrees,
        gamma: Float = this.gamma,
    ): VideoAdjustments = copy(brightness, contrast, saturation, hueDegrees, gamma, colors = colors)
}
