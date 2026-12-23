package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.colourOf
import io.github.yuroyami.kiteplayer.audioviz.viz.lightFor
import io.github.yuroyami.kiteplayer.audioviz.viz.mostChroma
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.SilkWeave
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.*

/**
 * Linear colour roles and the one exposure and display transfer that the shader, the canvas path
 * and every mesh share.
 *
 * The look is a coast after sunset: an aubergine sky over a berry horizon, an apricot sun with a
 * pale crown, violet wet asphalt, near-black land, a dark violet sea, one cyan rail and amber lamps.
 * Another palette keeps these values and takes only its hues, with the chroma held low, so a neutral
 * palette stays grey. Every role and every finished colour holds less than [RED_LIMIT] of its
 * light in red, so nothing on screen is ever saturated red, whatever moves (#972).
 *
 * The sky's exposure follows the level only a little, the ground and the lights fully. Both ease
 * toward the level over [LIGHT_EASE_SECONDS], so the dip between two drum hits never flashes.
 */
internal class NeonLoFiPaint {
    val roles = FloatArray(ROLES * 3)
    /** The light on the ground, the lamps, the rail and the reflections, in linear light. */
    var exposure = 1f; private set
    /** The light on the sky and the sun, which barely follows the music. */
    var skyExposure = 1f; private set
    /** The display light the exposure stands at, easing toward the level the energy asks for. */
    var light = Float.NaN; private set
    private var paletteFor: VizPalette? = null
    private var vividFor = Float.NaN
    private var quiet = 1f

    private val ownRoles = FloatArray(ROLES * 3)

    fun prepare(state: VizRenderState, world: NeonLoFiWorld) {
        // Light follows the level; a parked car's share holds only in silence, and a pause keeps it.
        if (!state.frame.held) quiet = 1f - state.frame.audible.coerceIn(0f, 1f)
        val wanted = max(IDLE_LIGHT * quiet, lightFor(state.frame.energy))
        val step = if (state.frame.held) 0f else state.deltaSeconds
        light = if (light.isNaN()) wanted else light + (wanted - light) * (1f - exp(-step / LIGHT_EASE_SECONDS))
        val relative = light / LIGHT_REFERENCE
        // The guard's allowance applies once, here, to every light of every path.
        exposure = world.controls[3] * relative.pow(GROUND_GAMMA).coerceAtMost(1.6f) * state.lightScale
        skyExposure = world.controls[3] * relative.pow(SKY_GAMMA).coerceAtMost(1.3f) * state.lightScale
        val vivid = world.controls[12]
        val palette = state.palette
        if (palette === paletteFor && vivid == vividFor) return
        paletteFor = palette; vividFor = vivid
        val own = palette.ownShare
        if (own > 0f) {
            for (role in 0 until ROLES) put(role, ARTIST[role], vivid)
            if (own >= 1f) return
            roles.copyInto(ownRoles)
        }
        put(SKY_TOP, held(palette.background, 0.17f, 0.05f), vivid)
        put(SKY_LOW, held(palette.low, 0.40f, 0.12f), vivid)
        put(SUN_TOP, held(palette.high, 0.90f, 0.11f), vivid)
        put(SUN_LOW, held(palette.mid, 0.78f, 0.15f), vivid)
        put(ASPHALT, held(palette.background, 0.25f, 0.04f), vivid)
        put(LAND, held(palette.background, 0.13f, 0.03f), vivid)
        put(FAR_LAND, held(palette.low, 0.22f, 0.05f), vivid)
        put(SEA, held(palette.low, 0.25f, 0.05f), vivid)
        put(RAIL, held(palette.cap, 0.80f, 0.10f), vivid)
        put(LAMP, held(palette.high, 0.84f, 0.12f), vivid)
        put(WARM, held(palette.mid, 0.74f, 0.15f), vivid)
        put(METAL, held(palette.background, 0.32f, 0.02f), vivid)
        put(PAINT, held(palette.high, 0.82f, 0.02f), vivid)
        // In the middle of a change of palette, each role is on its way between the two (#1463).
        if (own > 0f) for (i in roles.indices) roles[i] += (ownRoles[i] - roles[i]) * own
    }

    /** [colour]'s hue at a fixed [lightness], with its chroma held under [chroma]. */
    private fun held(colour: Color, lightness: Float, chroma: Float): Color {
        val lch = colour.toOklab().toOklch()
        val c = min(lch.chroma, chroma)
        return colourOf(lightness, min(c, mostChroma(lightness, lch.hue) - 0.004f).coerceAtLeast(0f), lch.hue)
    }

    private fun put(role: Int, color: Color, vivid: Float) {
        val safe = SilkWeave.redSafe(color)
        val r = decode(safe.red); val g = decode(safe.green); val b = decode(safe.blue)
        val grey = 0.2126f * r + 0.7152f * g + 0.0722f * b
        roles[role * 3] = max(0f, grey + (r - grey) * vivid)
        roles[role * 3 + 1] = max(0f, grey + (g - grey) * vivid)
        roles[role * 3 + 2] = max(0f, grey + (b - grey) * vivid)
    }

    /** [role] at [power] times the ground's exposure, finished for the screen. */
    fun color(role: Int, power: Float, alpha: Float = 1f): Color = mix(role, role, 0f, power, alpha)

    /** Between [a] and [b] at [t], at [power] times the ground's exposure, finished for the screen. */
    fun mix(a: Int, b: Int, t: Float, power: Float, alpha: Float = 1f): Color =
        finish(a, b, t, power * exposure, alpha)

    /** As [mix], lit by the sky's exposure. */
    fun sky(a: Int, b: Int, t: Float, power: Float, alpha: Float = 1f): Color =
        finish(a, b, t, power * skyExposure, alpha)

    private fun finish(a: Int, b: Int, t: Float, scale: Float, alpha: Float): Color {
        out[0] = (roles[a * 3] * (1f - t) + roles[b * 3] * t) * scale
        out[1] = (roles[a * 3 + 1] * (1f - t) + roles[b * 3 + 1] * t) * scale
        out[2] = (roles[a * 3 + 2] * (1f - t) + roles[b * 3 + 2] * t) * scale
        return display(out, alpha)
    }
    private val out = FloatArray(3)

    fun packed(role: Int, power: Float): Int = color(role, power).toArgb()
    fun reset() { paletteFor = null; quiet = 1f; light = Float.NaN }

    companion object {
        /** The roles, each a linear RGB triple. */
        const val SKY_TOP = 0; const val SKY_LOW = 1; const val SUN_TOP = 2; const val SUN_LOW = 3
        const val ASPHALT = 4; const val LAND = 5; const val FAR_LAND = 6; const val SEA = 7
        const val RAIL = 8; const val LAMP = 9; const val WARM = 10; const val METAL = 11; const val PAINT = 12
        const val ROLES = 13

        // The look: aubergine, berry, apricot, cyan, from the target still.
        val AUBERGINE = Color(0xFF180F29)
        /** The sky's top: the aubergine lifted a little, as the still's sky reads at thumbnail size. */
        val SKY_AUBERGINE = Color(0xFF26163A)
        val BERRY = Color(0xFF8B2849)
        val APRICOT = Color(0xFFFF964D)
        val CROWN = Color(0xFFFFD27A)
        val CYAN = Color(0xFF66D4E0)
        val ASPHALT_VIOLET = Color(0xFF100C1C)
        val LAND_INK = Color(0xFF0D0812)
        val FAR_HILL = Color(0xFF2A1530)
        val SEA_VIOLET = Color(0xFF231C37)
        val AMBER = Color(0xFFFFB45A)
        val METAL_GREY = Color(0xFF3A3442)
        val LANE_PAINT = Color(0xFFCFC6D8)
        private val ARTIST = arrayOf(SKY_AUBERGINE, BERRY, CROWN, APRICOT, ASPHALT_VIOLET, LAND_INK, FAR_HILL,
            SEA_VIOLET, CYAN, AMBER, APRICOT, METAL_GREY, LANE_PAINT)
        val LOOK = ArtistLook(background = AUBERGINE, low = BERRY, mid = APRICOT, high = CROWN, cap = CYAN,
            materials = mapOf("asphalt" to ASPHALT_VIOLET, "land" to LAND_INK, "far land" to FAR_HILL,
                "sea" to SEA_VIOLET, "lamp" to AMBER, "metal" to METAL_GREY, "paint" to LANE_PAINT))

        /** The share of full light a parked car's scene keeps in a silence. */
        const val IDLE_LIGHT = 0.4f
        /** The light the colours are set for, the drum loop's usual level. */
        const val LIGHT_REFERENCE = 0.7f
        const val GROUND_GAMMA = 3.4f
        /** How the sky follows the light: a little gentler than the ground, so quiet still means dimmer. */
        const val SKY_GAMMA = 3.3f
        /**
         * How slowly the exposure follows the level: long enough that the dip between two drum hits
         * stays under the flash step, short enough that a drop still lights the scene within a second.
         */
        const val LIGHT_EASE_SECONDS = 0.4f
        /** Light above this rolls off smoothly to full, scaled on the brightest channel so the hue holds. */
        const val KNEE = 0.75f
        /** No finished colour holds more of its light in red than this; saturated red starts at 0.8. */
        const val RED_LIMIT = 0.74f

        fun decode(x: Float): Float = if (x <= 0.04045f) x / 12.92f else ((x + 0.055f) / 1.055f).pow(2.4f)
        /** The factor that rolls a colour whose brightest channel is [peak] under full light, hue kept. */
        fun shoulder(peak: Float): Float {
            if (peak <= KNEE) return 1f
            val rolled = KNEE + (1f - KNEE) * (1f - exp(-(peak - KNEE) / (1f - KNEE)))
            return rolled / peak
        }
        /** The sRGB display transfer of linear light already inside 0 to 1. */
        fun transfer(t: Float): Float {
            val c = t.coerceIn(0f, 1f)
            return if (c <= 0.0031308f) 12.92f * c else 1.055f * c.pow(1f / 2.4f) - 0.055f
        }
        /** One grey channel of linear light, through the shoulder and the display transfer. */
        fun encode(linear: Float): Float {
            val t = max(0f, linear)
            return transfer(t * shoulder(t))
        }

        /**
         * The finished colour of the linear light in [rgb]: the shoulder, then a lift of green and
         * blue where red would hold more than [RED_LIMIT] of the light, then the display transfer.
         * The shader's `nDisplay` is the same function.
         */
        fun display(rgb: FloatArray, alpha: Float = 1f): Color {
            var r = max(0f, rgb[0]); var g = max(0f, rgb[1]); var b = max(0f, rgb[2])
            val roll = shoulder(max(r, max(g, b)))
            r *= roll; g *= roll; b *= roll
            val sum = r + g + b
            if (sum > 0f && r > RED_LIMIT * sum) {
                // Raise green and blue together until red is RED_LIMIT of the sum.
                val lift = (r / RED_LIMIT - sum) / 2f
                g += lift; b += lift
            }
            return Color(transfer(r), transfer(g), transfer(b), alpha.coerceIn(0f, 1f))
        }
    }
}

/** The view's size, the sun's place in pixels, how much of it shows, and the lamps the road reflects. */
internal class NeonLoFiView {
    var width = 1f; private set
    var height = 1f; private set
    /** The horizon's row, in pixels. */
    var horizon = 0f; private set
    /** The sun's centre and radius, in pixels. */
    val sun = FloatArray(3)
    /** The share of the sun above the horizon that the land leaves visible, 0 to 1. */
    var sunVisible = 1f; private set
    /** Up to [LAMPS] lamps on the road: head x and y, distance and light. Light 0 marks an empty slot. */
    val lamps = FloatArray(LAMPS * 4)
    private val point = FloatArray(2)

    fun prepare(drawnWidth: Float, drawnHeight: Float, world: NeonLoFiWorld) {
        // A surface of zero size still gets a whole view, so no share below turns into NaN.
        val width = max(drawnWidth, 1f); val height = max(drawnHeight, 1f)
        this.width = width; this.height = height
        val f = world.flight
        horizon = height * NeonLoFiFlight.horizonFor(width, height)
        val aspect = width / height
        val t = ((aspect - 0.5625f) / (1.7778f - 0.5625f)).coerceIn(0f, 1f)
        val radius = SUN_RADIUS * min(width, height) * world.controls[7]
        // A phone moves the sun right, clear of the wires on the hill side.
        sun[0] = width * (SUN_TALL_X + (SUN_WIDE_X - SUN_TALL_X) * t)
        sun[1] = horizon - SUN_RISE * radius
        sun[2] = radius
        // The visible share, from the same ridge table that both paths draw.
        var shown = 0f; var whole = 0f
        for (k in 0 until 24) {
            val x = sun[0] + radius * ((k + 0.5f) / 24f * 2f - 1f)
            val half = sqrt(max(0f, radius * radius - (x - sun[0]) * (x - sun[0])))
            val top = sun[1] - half
            val bottom = min(sun[1] + half, horizon)
            if (bottom <= top) continue
            val column = ((x / width).coerceIn(0f, 1f) * (NeonLoFiWorld.RIDGE_COLUMNS - 1)).roundToInt()
            val land = horizon - height * max(world.profile[column], world.profile[NeonLoFiWorld.RIDGE_COLUMNS + column])
            whole += bottom - top
            shown += (min(bottom, land) - top).coerceAtLeast(0f)
        }
        sunVisible = if (whole > 0f) (shown / whole).coerceIn(0f, 1f) else 0f
        // The nearest lamps over the road, for the streaks the wet asphalt throws under them.
        lamps.fill(0f)
        var slot = 0
        val first = floor(f.travel / NeonLoFiDecor.LAMP_SPACING).toLong() + 1
        for (k in first until first + 12) {
            if (slot >= LAMPS) break
            if (!NeonLoFiDecor.lampStands(k)) continue
            val d = (k * NeonLoFiDecor.LAMP_SPACING - f.travel).toFloat()
            if (d < 2.5f || d > 140f) continue
            val tall = NeonLoFiDecor.lampHeight(k)
            f.projectLocal(NeonLoFiDecor.LAMP_HEAD_X, tall, d, width, height, point)
            lamps[slot * 4] = point[0] / height; lamps[slot * 4 + 1] = point[1] / height
            lamps[slot * 4 + 2] = d; lamps[slot * 4 + 3] = 1f - NeonLoFiHistory.smooth(90f, 140f, d)
            slot++
        }
    }

    companion object {
        const val LAMPS = 4
        /** The sun's radius as a share of the shorter side, its x in landscape and portrait, and its rise over the horizon in radii. */
        const val SUN_RADIUS = 0.18f
        const val SUN_WIDE_X = 0.55f
        const val SUN_TALL_X = 0.62f
        const val SUN_RISE = 0.70f
    }
}
