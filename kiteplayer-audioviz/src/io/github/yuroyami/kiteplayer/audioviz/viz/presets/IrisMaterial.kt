package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.colourOf
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.drawMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The pigments of [Iris] in linear light: the near-black space, the cool petrol, the warm copper,
 * the gold of the fold tips, the cool grey-blue of the outer crypts (named lip) and the ember, a
 * deeper copper for the roots and the dark lip round the pupil.
 *
 * Under the Artist palette they are the drawing's own look. Another palette gives the cool pigment
 * its low colour, the copper its middle colour and the gold its high colour, each moved to the
 * lightness of the look's pigment, so the tissue keeps its values and its two temperatures. No
 * pigment holds more than [RED_SHARE_LIMIT] of its light in red, so no mix of them is a saturated red.
 */
internal class IrisPaint {
    val crevice = FloatArray(3)
    val petrol = FloatArray(3)
    val copper = FloatArray(3)
    val gold = FloatArray(3)
    val lip = FloatArray(3)
    val ember = FloatArray(3)

    private var preparedFor: VizPalette? = null

    fun prepare(palette: VizPalette) {
        if (palette === preparedFor) return
        preparedFor = palette
        val own = palette === LOOK.palette
        if (own) {
            CREVICE.into(crevice)
            PETROL.into(petrol)
            COPPER.into(copper)
            GOLD.into(gold)
            LIP.into(lip)
            emberOf(COPPER).into(ember)
            return
        }
        darkFrom(palette.background).into(crevice)
        safe(at(palette.low, PETROL)).into(petrol)
        safe(at(palette.mid, COPPER)).into(copper)
        safe(at(palette.high, GOLD)).into(gold)
        safe(at(palette.low, LIP)).into(lip)
        emberOf(safe(at(palette.mid, COPPER))).into(ember)
    }

    fun reset() {
        preparedFor = null
    }

    internal companion object {
        /** The near-black space and the pupil, the petrol outer threads, the copper roots and the gold fold tips. */
        val CREVICE = Color(0xFF050706)
        val PETROL = Color(0xFF225A59)
        val COPPER = Color(0xFFAE682F)
        val GOLD = Color(0xFFF2BC64)
        val LIP = Color(0xFF6E9A98)

        val LOOK = ArtistLook(
            background = CREVICE, low = PETROL, mid = COPPER, high = GOLD, cap = LIP,
            materials = mapOf("crevice" to CREVICE, "petrol" to PETROL, "copper" to COPPER, "gold" to GOLD, "lip" to LIP),
        )

        /** The most red any pigment may hold: red over R + G + B in linear light, under the 0.8 of the red rule. */
        const val RED_SHARE_LIMIT = 0.74f

        /** [colour] at the lightness of [role], with its own hue and chroma as far as the gamut allows. */
        fun at(colour: Color, role: Color): Color {
            val lab = colour.toOklab().toOklch()
            val target = role.toOklab().toOklch()
            return colourOf(target.lightness, min(lab.chroma, max(target.chroma, 0.04f) * 1.4f), lab.hue)
        }

        /** A deeper, more saturated [copper] for the roots near the pupil, still under the red limit. */
        fun emberOf(copper: Color): Color {
            val lab = copper.toOklab().toOklch()
            return safe(colourOf(lab.lightness * 0.9f, lab.chroma * 1.5f, lab.hue + 10f))
        }

        /** A near-black with a faint tint of [colour]. */
        fun darkFrom(colour: Color): Color {
            val lab = colour.toOklab().toOklch()
            return safe(colourOf(0.11f, min(lab.chroma, 0.012f), lab.hue))
        }

        /** [colour] with its chroma lowered until it holds no saturated red. */
        fun safe(colour: Color): Color {
            if (redShare(colour) <= RED_SHARE_LIMIT) return colour
            val lab = colour.toOklab().toOklch()
            var chroma = lab.chroma
            while (chroma > 0f) {
                chroma = max(0f, chroma - 0.005f)
                val tried = colourOf(lab.lightness, chroma, lab.hue)
                if (redShare(tried) <= RED_SHARE_LIMIT) return tried
            }
            return colourOf(lab.lightness, 0f, lab.hue)
        }

        /** Red over R + G + B in linear light, 0 for black. */
        fun redShare(colour: Color): Float {
            val r = linear(colour.red)
            val sum = r + linear(colour.green) + linear(colour.blue)
            return if (sum > 0f) r / sum else 0f
        }

        fun linear(channel: Float): Float =
            if (channel <= 0.04045f) channel / 12.92f else ((channel + 0.055f) / 1.055f).pow(2.4f)

        private fun Color.into(target: FloatArray) {
            target[0] = linear(red)
            target[1] = linear(green)
            target[2] = linear(blue)
        }

        /** Linear light to an 8 bit sRGB channel, from a table of [ENCODE_STEPS] steps. */
        private const val ENCODE_STEPS = 4096
        private val ENCODE = IntArray(ENCODE_STEPS + 1) { step ->
            val v = step.toFloat() / ENCODE_STEPS
            val e = if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f
            (e * 255f + 0.5f).toInt().coerceIn(0, 255)
        }

        /** Encodes a linear colour; past full scale it scales all three channels down, so a highlight keeps its hue. */
        fun argb(red: Float, green: Float, blue: Float): Int {
            val top = max(red, max(green, blue))
            val k = if (top > 1f) 1f / top else 1f
            return (0xFF shl 24) or (encode(red * k) shl 16) or (encode(green * k) shl 8) or encode(blue * k)
        }

        fun encode(value: Float): Int = ENCODE[(value * ENCODE_STEPS).toInt().coerceIn(0, ENCODE_STEPS)]
    }
}

/**
 * What the music sets in the tissue this frame, read by [IrisTissue].
 *
 * Every value is already eased; the tissue only projects it.
 */
internal class IrisDrive {
    /** The pupil's radius in D units. */
    var pupil = IrisStroma.PUPIL_REST

    /** Each sector's band energy after the full scale, 0 to 1. */
    val sector = FloatArray(IrisStroma.SECTORS)

    /** The light of the tissue in the music, and its share in a silence, both already times the allowed light. */
    var lift = 0f
    var ambient = 0f

    /** The warmth the tissue keeps, 1 full and lower after a breakdown. */
    var warmth = 1f

    /** The warm front's radius in D units, below zero when none runs; and the warmth behind it. */
    var front = -1f

    /** Under reduced motion the front is a warm gradient from the middle: how far it has come, 0 to 1. */
    var inner = 0f

    /** 0 crown, 1 torn: the collar's corrugation. */
    var morph = 0f

    /** How far each dormant braided bundle has come out, 0 to 1. */
    val braid = FloatArray(IrisStroma.DORMANT)

    /** The controls: fibre relief and oxidation. */
    var relief = 1f
    var oxidation = 0.5f
}

/**
 * The portable path of [Iris]: the tissue as one polar mesh with a colour at each corner, the
 * fine filaments as thin strips, the collar's crest, then the black pupil and its dark warm lip.
 *
 * The mesh is [STATIONS] angles by [RINGS] material radii, and its corners sit at fixed material
 * coordinates, so the atlas detail travels with the tissue when the pupil moves it. A tile uses
 * [TILE_STATIONS] by [TILE_RINGS] and draws no filaments.
 */
internal class IrisTissue {
    private val mesh = TriangleMesh(maxVertices = STATIONS * RINGS, maxIndices = STATIONS * (RINGS - 1) * 6)
    private val lines = TriangleMesh(maxVertices = FILAMENTS * FILAMENT_POINTS * 2 + STATIONS * 2 + 8, maxIndices = FILAMENTS * (FILAMENT_POINTS - 1) * 6 + STATIONS * 6 + 8)

    // The layout for the last view: stations, rings and what each reads from the atlas.
    private var laidWidth = -1f
    private var laidHeight = -1f
    private var laidLow = false
    private var stations = 0
    private var rings = 0
    private val turn = FloatArray(STATIONS)
    private val sinTurn = FloatArray(STATIONS)
    private val cosTurn = FloatArray(STATIONS)
    private val stationSector = IntArray(STATIONS)
    private val r0 = FloatArray(RINGS)
    private val row = FloatArray(RINGS)
    private val fine = FloatArray(RINGS)
    private val radiusPx = FloatArray(RINGS)

    // Per frame, per station: the material turn read there, the collar's edge, the facing of the key light, the band gold.
    private val material = FloatArray(STATIONS)
    private val edge = FloatArray(STATIONS)
    private val facing = FloatArray(STATIONS)
    private val bandGold = FloatArray(STATIONS)
    private val braidHere = FloatArray(STATIONS)
    private var edgeMorph = Float.NaN
    private var edgeStations = -1

    /** The key light's direction on the screen: from the upper left. */
    private val lightX = -0.62f
    private val lightY = -0.78f

    /** The radius of the pupil in pixels, as last drawn. */
    var pupilPx = 0f
        private set

    /** The middle of the view and D, as last drawn. */
    var middleX = 0f
        private set
    var middleY = 0f
        private set
    var unit = 0f
        private set

    private fun layout(width: Float, height: Float, low: Boolean) {
        if (width == laidWidth && height == laidHeight && low == laidLow) return
        laidWidth = width
        laidHeight = height
        laidLow = low
        stations = if (low) TILE_STATIONS else STATIONS
        rings = if (low) TILE_RINGS else RINGS
        unit = min(width, height)
        middleX = width / 2f
        middleY = height / 2f
        // Past the farthest corner even for the widest dilation, which only moves the tissue outward.
        val corner = sqrt(middleX * middleX + middleY * middleY) / unit + 0.04f
        val end = min(corner, IrisStroma.OUTER)
        val atlas = IrisStroma.atlas
        for (i in 0 until stations) {
            val t = i.toFloat() / stations
            turn[i] = t
            sinTurn[i] = sin(TAU * t)
            cosTurn[i] = cos(TAU * t)
            stationSector[i] = IrisStroma.sectorOf(t)
            // The tangent of a turn on the screen is (cos, sin); the light lands on slopes that face it.
            facing[i] = -(cosTurn[i] * lightX + sinTurn[i] * lightY)
        }
        for (j in 0 until rings) {
            val share = j.toFloat() / (rings - 1)
            r0[j] = IrisStroma.PUPIL_REST + (end - IrisStroma.PUPIL_REST) * share.pow(1.3f)
            row[j] = atlas.rowOf(r0[j])
            // Fine fibres closer than about 1.5 pixels give way to the filtered field.
            val period = TAU * r0[j] * unit / IrisAtlas.FINE_A
            fine[j] = IrisStroma.smooth(0.9f, 1.8f, period) * if (low) 0f else 1f
        }
        edgeStations = -1
    }

    fun DrawScope.drawTissue(paint: IrisPaint, drive: IrisDrive, low: Boolean) {
        layout(size.width, size.height, low)
        val atlas = IrisStroma.atlas
        val pupil = drive.pupil
        pupilPx = pupil * unit
        if (edgeStations != stations || edgeMorph != drive.morph) {
            edgeStations = stations
            edgeMorph = drive.morph
            for (i in 0 until stations) edge[i] = IrisStroma.collarEdge(turn[i], drive.morph)
        }
        for (i in 0 until stations) {
            val sector = stationSector[i]
            val energy = if (sector < 0) 0f else drive.sector[sector]
            material[i] = IrisStroma.materialTurn(turn[i], energy)
            bandGold[i] = energy
            var b = 0f
            for (k in 0 until IrisStroma.DORMANT) {
                if (drive.braid[k] <= 0.002f) continue
                val d = IrisStroma.wrapSigned(material[i] - IrisStroma.dormantAngle[k]) / BRAID_WIDTH
                if (d * d < 1f) b = max(b, drive.braid[k] * (1f - d * d) * (1f - d * d))
            }
            braidHere[i] = b
        }
        for (j in 0 until rings) radiusPx[j] = IrisStroma.radiusOf(r0[j], pupil) * unit

        val warmth = drive.warmth
        val front = drive.front
        val oxidation = drive.oxidation
        val relief = drive.relief
        val light = tissueLight(drive) * EXPOSURE
        mesh.clear()
        for (j in 0 until rings) {
            val radius = radiusPx[j]
            val rr = r0[j]
            val rowAt = row[j]
            val fineShare = fine[j]
            val screenR = radius / unit
            val furrow = 0.06f + 0.94f * IrisStroma.smooth(0.128f, 0.185f, rr)
            val outerFade = 1f - 0.78f * IrisStroma.smooth(0.7f, 1.15f, rr)
            val nearPupil = 1f - IrisStroma.smooth(0.15f, 0.42f, rr)
            // A loud group lights its whole sector out to the lace, so the bands read at a glance.
            val bandReach = 1f - IrisStroma.smooth(0.45f, 0.95f, rr)
            // The warmth the tissue holds here: behind a running front it is whole again, with a glow on the front.
            val heldWarm = when {
                front >= 0f && screenR <= front -> 1f
                drive.inner > 0f -> warmth + (1f - warmth) * (1f - IrisStroma.smooth(0f, 1f, (rr - 0.125f) / (drive.inner * 1.2f + 1e-3f)))
                else -> warmth
            }
            val frontGlow = if (front >= 0f) FRONT_GLOW * bump((screenR - front) / FRONT_WIDTH) else 0f
            val lace = IrisStroma.smooth(0.3f, 0.5f, rr) * (1f - IrisStroma.smooth(0.62f, 0.85f, rr))
            val outside = IrisStroma.smooth(0.55f, 0.8f, rr)
            val rootWarm = ROOT_WARM * (1f - IrisStroma.smooth(0.38f, 0.62f, rr))
            for (i in 0 until stations) {
                val m = material[i]
                val dFine = atlas.read(atlas.density, m, rowAt)
                val dCoarse = atlas.read(atlas.densityCoarse, m, rowAt)
                val rFine = atlas.read(atlas.relief, m, rowAt)
                val rCoarse = atlas.read(atlas.reliefCoarse, m, rowAt)
                var d = dCoarse + (dFine - dCoarse) * fineShare
                val rel = (rCoarse + (rFine - rCoarse) * fineShare) * relief
                var w = atlas.read(atlas.warm, m, rowAt)
                w = (w * (0.55f + 0.9f * oxidation) + (oxidation - 0.5f) * 0.25f).coerceIn(0f, 1f)
                w += (1f - w) * rootWarm
                val rim = atlas.read(atlas.rim, m, rowAt)
                val e = edge[i]
                val inside = 1f - IrisStroma.smooth(e - 0.03f, e + 0.012f, rr)
                val crest = bump((rr - (e - 0.008f)) / 0.02f)
                val gap = bump((rr - (e + 0.03f)) / 0.032f) * (1f - inside)
                val braid = braidHere[i] * braidAt(rr, m)
                d = min(1f, d + braid * 0.6f)
                val warm = w * heldWarm
                var goldShare = crest * 0.75f + inside * d * d * d * 0.08f + bandGold[i] * BAND_GOLD * nearPupil + braid * 0.5f + lace * d * d * d * 0.3f + outside * d * d * 0.22f + RIM_GOLD * rim
                goldShare = (goldShare * (0.25f + 0.75f * warm) + frontGlow).coerceIn(0f, 1f)
                // The pigment: petrol to copper by the warm mask, then towards gold on the fold tips.
                // The cool side of the tissue is petrol lifted towards the lip's grey-blue, as in the lace pockets.
                val cr0 = paint.petrol[0] + (paint.lip[0] - paint.petrol[0]) * COOL_LIFT
                val cg0 = paint.petrol[1] + (paint.lip[1] - paint.petrol[1]) * COOL_LIFT
                val cb0 = paint.petrol[2] + (paint.lip[2] - paint.petrol[2]) * COOL_LIFT
                // The warm side deepens to ember towards the pupil.
                val deep = EMBER_SHARE * (1f - IrisStroma.smooth(0.4f, 0.75f, rr))
                val wr = paint.copper[0] + (paint.ember[0] - paint.copper[0]) * deep
                val wg = paint.copper[1] + (paint.ember[1] - paint.copper[1]) * deep
                val wb = paint.copper[2] + (paint.ember[2] - paint.copper[2]) * deep
                val pr = cr0 + (wr - cr0) * warm
                val pg = cg0 + (wg - cg0) * warm
                val pb = cb0 + (wb - cb0) * warm
                val ar = pr + (paint.gold[0] - pr) * goldShare
                val ag = pg + (paint.gold[1] - pg) * goldShare
                val ab = pb + (paint.gold[2] - pb) * goldShare
                val cover = (1.7f * d.pow(1.35f) * (1f + 0.3f * inside)).coerceAtMost(1.7f)
                val value = cover * (1f - 0.45f * gap) * furrow * outerFade * (1f + LACE_LIFT * lace) * (1f + BAND_LIFT * bandGold[i] * bandReach) *
                    (1f + COLLAR_GLOW * crest + RIM_GLOW * rim)
                // One grazing key light from the upper left picks out the slopes across the fibres.
                val shade = (0.75f + 0.9f * rel * facing[i]).coerceIn(0.1f, 1.8f) * value * light
                // The crypts are near black in the lace and hold a dim grey-blue towards the rim.
                val pocket = POCKET * atlas.read(atlas.crypt, m, rowAt) * outside * (1f - w)
                val cr = (paint.crevice[0] + (paint.lip[0] * 0.5f - paint.crevice[0]) * pocket) * light
                val cg = (paint.crevice[1] + (paint.lip[1] * 0.5f - paint.crevice[1]) * pocket) * light
                val cb = (paint.crevice[2] + (paint.lip[2] * 0.5f - paint.crevice[2]) * pocket) * light
                val argb = IrisPaint.argb(cr + (ar - cr) * shade, cg + (ag - cg) * shade, cb + (ab - cb) * shade)
                mesh.vertex(middleX + sinTurn[i] * radius, middleY - cosTurn[i] * radius, argb)
            }
        }
        for (j in 0 until rings - 1) {
            val a = j * stations
            val b = a + stations
            for (i in 0 until stations) {
                val next = if (i + 1 == stations) 0 else i + 1
                mesh.quad(a + i, a + next, b + next, b + i)
            }
        }
        drawMesh(mesh)
        drawLines(paint, drive, low)
        // The pupil: an exact black disc, then a narrow dark warm lip just outside it.
        drawCircle(Color(paint.crevice[0].enc(), paint.crevice[1].enc(), paint.crevice[2].enc()), pupilPx, androidx.compose.ui.geometry.Offset(middleX, middleY))
        val lipWidth = max(1f, unit * LIP_WIDTH)
        val k = LIP_LIGHT * light
        drawCircle(
            Color(IrisPaint.encode(paint.ember[0] * k) / 255f, IrisPaint.encode(paint.ember[1] * k) / 255f, IrisPaint.encode(paint.ember[2] * k) / 255f),
            pupilPx + lipWidth * 0.5f, androidx.compose.ui.geometry.Offset(middleX, middleY), style = lipStroke(lipWidth),
        )
    }

    private var lipStrokeWidth = -1f
    private var lipStrokeCached = androidx.compose.ui.graphics.drawscope.Stroke(1f)

    private fun lipStroke(width: Float): androidx.compose.ui.graphics.drawscope.Stroke {
        if (width != lipStrokeWidth) {
            lipStrokeWidth = width
            lipStrokeCached = androidx.compose.ui.graphics.drawscope.Stroke(width)
        }
        return lipStrokeCached
    }

    private fun Float.enc(): Float = IrisPaint.encode(this) / 255f

    /** The fine filaments that ride the bundles, and the collar's crest, as thin strips added to the light. */
    private fun DrawScope.drawLines(paint: IrisPaint, drive: IrisDrive, low: Boolean) {
        lines.clear()
        val light = tissueLight(drive)
        val pupil = drive.pupil
        // The crest of the collar: a hair of gold along its torn edge.
        val crestWidth = max(0.8f, unit * CREST_WIDTH)
        val crestLight = CREST_LIGHT * light * (0.3f + 0.7f * drive.warmth)
        val first = lines.vertexCount
        for (i in 0 until stations) {
            val r = IrisStroma.radiusOf(edge[i] - 0.004f, pupil) * unit
            val bundle = IrisStroma.atlas.read(IrisStroma.atlas.bundles, material[i], IrisStroma.atlas.rowOf(edge[i]))
            val k = crestLight * bundle * bundle * (0.4f + 0.6f * IrisStroma.smooth(0.0f, 0.8f, (edge[i] - IrisStroma.COLLAR + IrisStroma.COLLAR_SPAN) / IrisStroma.COLLAR_SPAN))
            val argb = IrisPaint.argb(paint.gold[0] * k, paint.gold[1] * k, paint.gold[2] * k)
            lines.vertex(middleX + sinTurn[i] * (r - crestWidth), middleY - cosTurn[i] * (r - crestWidth), argb)
            lines.vertex(middleX + sinTurn[i] * (r + crestWidth), middleY - cosTurn[i] * (r + crestWidth), OUTSIDE)
        }
        for (i in 0 until stations) {
            val next = if (i + 1 == stations) 0 else i + 1
            lines.quad(first + i * 2, first + next * 2, first + next * 2 + 1, first + i * 2 + 1)
        }
        if (!low) {
            val width = max(0.55f, unit * FILAMENT_WIDTH) * 0.5f
            val f = IrisFilaments
            for (fil in 0 until FILAMENTS) {
                val base = lines.vertexCount
                if (base + FILAMENT_POINTS * 2 > lines.maxVertices) break
                val sector = IrisStroma.sectorOf(f.turn[fil * FILAMENT_POINTS])
                val energy = if (sector < 0) 0f else drive.sector[sector]
                for (p in 0 until FILAMENT_POINTS) {
                    val at = fil * FILAMENT_POINTS + p
                    val screen = IrisStroma.screenTurn(f.turn[at], energy)
                    val s = sin(TAU * screen)
                    val c = cos(TAU * screen)
                    val r = IrisStroma.radiusOf(f.r0[at], pupil) * unit
                    val warm = f.warm[at] * (drive.warmth + (1f - drive.warmth) * if (drive.front >= 0f && r / unit <= drive.front) 1f else 0f)
                    val k = f.light[at] * light * FILAMENT_LIGHT
                    val red = (paint.lip[0] + (paint.gold[0] - paint.lip[0]) * warm) * k
                    val green = (paint.lip[1] + (paint.gold[1] - paint.lip[1]) * warm) * k
                    val blue = (paint.lip[2] + (paint.gold[2] - paint.lip[2]) * warm) * k
                    val argb = IrisPaint.argb(red, green, blue)
                    // Across the filament is the tangent of its turn.
                    lines.vertex(middleX + s * r - c * width, middleY - c * r - s * width, argb)
                    lines.vertex(middleX + s * r + c * width, middleY - c * r + s * width, argb)
                }
                for (p in 0 until FILAMENT_POINTS - 1) {
                    val a = base + p * 2
                    lines.quad(a, a + 2, a + 3, a + 1)
                }
            }
        }
        drawMesh(lines, BlendMode.Plus)
    }

    /** Two strands that twist round each other along the radius, within the lace. */
    private fun braidAt(r0: Float, material: Float): Float {
        if (r0 < 0.2f || r0 > 0.8f) return 0f
        val span = IrisStroma.smooth(0.2f, 0.28f, r0) * (1f - IrisStroma.smooth(0.65f, 0.8f, r0))
        val twist = 0.5f + 0.5f * cos(TAU * 11f * r0 + material * 900f)
        return span * (0.55f + 0.45f * twist)
    }

    fun forget() {
        laidWidth = -1f
        edgeStations = -1
    }

    internal companion object {
        /** A steeper curve than the shared light, so a calm passage reads clearly darker than a loud one. */
        fun tissueLight(drive: IrisDrive): Float {
            val shared = drive.lift + drive.ambient
            return 0.15f * shared + 0.85f * shared.pow(3f)
        }

        const val STATIONS = 448
        const val RINGS = 72
        const val TILE_STATIONS = 144
        const val TILE_RINGS = 24
        const val FILAMENTS = 340
        const val FILAMENT_POINTS = 12
        const val TAU = (2.0 * PI).toFloat()

        /** Widths in D units. */
        const val LIP_WIDTH = 0.006f
        const val CREST_WIDTH = 0.0045f
        const val FILAMENT_WIDTH = 0.0028f

        const val LIP_LIGHT = 0.06f
        const val CREST_LIGHT = 0.8f
        const val FILAMENT_LIGHT = 0.5f
        const val BAND_GOLD = 0.12f
        const val BAND_LIFT = 1.6f
        const val FRONT_GLOW = 0.35f
        const val FRONT_WIDTH = 0.05f
        const val BRAID_WIDTH = 0.012f
        const val EXPOSURE = 2.8f
        const val POCKET = 0.6f
        const val COLLAR_GLOW = 1.4f
        const val RIM_GOLD = 0.35f
        const val RIM_GLOW = 0.6f
        const val COOL_LIFT = 0.6f
        const val EMBER_SHARE = 1f
        const val ROOT_WARM = 0.9f
        const val LACE_LIFT = 0.95f
        private val OUTSIDE = 0xFF000000.toInt()

        /** A smooth bump over [-1, 1]. */
        fun bump(t: Float): Float {
            val u = 1f - t * t
            return if (u <= 0f) 0f else u * u
        }
    }
}

/**
 * The fine filaments of [IrisTissue], placed once on the bundles of the atlas: each a path of
 * material turns and radii with its warmth and light at each point. Shared by every instance.
 */
internal object IrisFilaments {
    private const val COUNT = IrisTissue.FILAMENTS
    private const val POINTS = IrisTissue.FILAMENT_POINTS

    val turn = FloatArray(COUNT * POINTS)
    val r0 = FloatArray(COUNT * POINTS)
    val warm = FloatArray(COUNT * POINTS)
    val light = FloatArray(COUNT * POINTS)

    init {
        val s = IrisStroma
        val atlas = s.atlas
        for (fil in 0 until COUNT) {
            val h = { k: Int -> s.hash(s.SEED + 77L, fil * 8 + k) }
            // Most filaments start inside the collar and run out through the lace; some live only outside.
            // Only inside the lace: long hairs in the outer field read as streaks.
            val start = 0.15f + 0.25f * h(1)
            val length = 0.04f + 0.1f * h(2)
            val b = (h(3) * s.BUNDLES).toInt().coerceAtMost(s.BUNDLES - 1)
            val base = s.bundleCentre[b] + (h(4) - 0.5f) * s.bundleWidth[b] * 2.4f
            val drift = (h(5) - 0.5f) * 0.006f
            val bright = 0.5f + 0.5f * h(6)
            for (p in 0 until POINTS) {
                val t = p.toFloat() / (POINTS - 1)
                val rr = start + length * t
                val m = s.wrap(base + s.wander(base, rr) + drift * t)
                val at = fil * POINTS + p
                turn[at] = m
                r0[at] = rr
                val row = atlas.rowOf(rr)
                warm[at] = atlas.read(atlas.warm, m, row)
                // Each filament fades in and out along its length and follows the bundle under it.
                val ends = sin(PI.toFloat() * t)
                light[at] = bright * ends * (0.35f + 0.65f * atlas.read(atlas.bundles, m, row))
            }
        }
    }
}
