package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The tissue of [Iris] in its own polar coordinates, shared by every path that draws it.
 *
 * An angle is in turns, 0 at the top and growing clockwise. The material radius r0 of a sample is
 * the radius, in units of the view's shorter side D, that it has while the pupil rests at
 * [PUPIL_REST]. A wider pupil moves each sample out to [radiusOf]: the inner bundles compress, and
 * the texture from [COMPRESS_END] outward stays where it is.
 *
 * The detail is baked once into an [IrisAtlas] and shared, because it never changes. The sectors
 * of the frequency map, the collar's corrugations and the dormant braided bundles are small tables
 * that the drawing reads at run time.
 */
internal object IrisStroma {
    /** The pupil's radius at rest and at the peak of a full hit, in D units. */
    const val PUPIL_REST = 0.125f
    const val PUPIL_MOST = 0.225f

    /** Where a dilation stops moving the tissue. */
    const val COMPRESS_END = 0.51f

    /** The material radii the atlas covers: from the pupil's rim to past the farthest corner of a 21:9 view. */
    const val OUTER = 1.6f

    /** The collar: its middle and its half span in material radius. */
    const val COLLAR = 0.28f
    const val COLLAR_SPAN = 0.055f

    /** Fibre bundles of unequal width, and how many make one group that the collar pulls into a peak. */
    const val BUNDLES = 30
    const val GROUP = 3
    const val GROUPS = BUNDLES / GROUP

    /** The frequency map: one sector per group of bands, and a quiet gap at the top between its two ends. */
    const val SECTORS = GROUPS
    const val GAP = 0.04f

    /** The braided bundles that a birth reveals, one at a time. */
    const val DORMANT = 6

    const val SEED = 1_207L

    /** The atlas, made on first use and shared by every instance, since it never changes. */
    val atlas: IrisAtlas by lazy { IrisAtlas.bake(SEED) }

    /** The middle of bundle [b], in turns. */
    val bundleCentre = FloatArray(BUNDLES)

    /** The spread of bundle [b], a Gaussian's sigma in turns. */
    val bundleWidth = FloatArray(BUNDLES)

    /** Each group's middle, where the collar pulls its bundles into one peak. */
    val groupCentre = FloatArray(GROUPS)

    /** The two corrugations of the collar: each group's peak height, 0 to 1, and its sharpness. */
    val crownHeight = FloatArray(GROUPS)
    val tornHeight = FloatArray(GROUPS)
    val crownWidth = FloatArray(GROUPS)
    val tornWidth = FloatArray(GROUPS)

    /** Where each dormant braided bundle lies, in turns. */
    val dormantAngle = FloatArray(DORMANT)

    init {
        var at = 0f
        val widths = FloatArray(BUNDLES) { 0.55f + 0.9f * hash(SEED, it) }
        val total = widths.sum()
        for (b in 0 until BUNDLES) {
            val share = widths[b] / total
            bundleCentre[b] = at + share * 0.5f
            bundleWidth[b] = share * (0.22f + 0.12f * hash(SEED, 100 + b))
            at += share
        }
        for (g in 0 until GROUPS) {
            groupCentre[g] = bundleCentre[g * GROUP + 1]
            crownHeight[g] = 0.65f + 0.35f * hash(SEED, 200 + g)
            crownWidth[g] = 0.42f + 0.1f * hash(SEED, 210 + g)
            // The torn collar alternates tall ragged peaks with low ones.
            tornHeight[g] = if (g % 2 == 0) 0.85f + 0.15f * hash(SEED, 220 + g) else 0.25f + 0.2f * hash(SEED, 230 + g)
            tornWidth[g] = 0.25f + 0.12f * hash(SEED, 240 + g)
        }
        // Between two bundles, so a revealed braid reads as new tissue.
        for (k in 0 until DORMANT) {
            val b = (k * 5 + 2) % BUNDLES
            dormantAngle[k] = wrap(bundleCentre[b] + 0.5f * (bundleCentre[(b + 1) % BUNDLES] - bundleCentre[b] + if (b == BUNDLES - 1) 1f else 0f))
        }
    }

    /** The radius of material radius [r0] for a pupil of radius [pupil]. Its slope in r0 stays positive. */
    fun radiusOf(r0: Float, pupil: Float): Float = r0 + (pupil - PUPIL_REST) * (1f - smooth(PUPIL_REST, COMPRESS_END, r0))

    /** The slope of [radiusOf] in r0. */
    fun slopeOf(r0: Float, pupil: Float): Float {
        val t = ((r0 - PUPIL_REST) / (COMPRESS_END - PUPIL_REST)).coerceIn(0f, 1f)
        return 1f - (pupil - PUPIL_REST) * 6f * t * (1f - t) / (COMPRESS_END - PUPIL_REST)
    }

    /** The material radius that lands at radius [r] for a pupil of [pupil]: the inverse of [radiusOf], by clamped Newton steps. */
    fun materialOf(r: Float, pupil: Float): Float {
        var r0 = (r - (pupil - PUPIL_REST)).coerceAtLeast(PUPIL_REST)
        repeat(6) {
            val error = radiusOf(r0, pupil) - r
            r0 = (r0 - error / slopeOf(r0, pupil)).coerceIn(PUPIL_REST, maxOf(PUPIL_REST, r))
        }
        return r0
    }

    /**
     * The pupil's radius for the bass reading [bass] and the hit envelope [hit], each 0 to 1 after
     * the full scale, with the dilation control [dilation].
     */
    fun pupilOf(bass: Float, hit: Float, dilation: Float): Float =
        (PUPIL_REST + dilation * (BASS_DILATION * bass + HIT_DILATION * hit)).coerceIn(PUPIL_REST, PUPIL_MOST)

    const val BASS_DILATION = 0.034f
    const val HIT_DILATION = 0.066f

    /** Where the collar ends at turn [turn], in material radius, between the corrugations by [morph] (0 crown, 1 torn). */
    fun collarEdge(turn: Float, morph: Float): Float {
        var crown = 0f
        var torn = 0f
        // One tooth for each bundle; the bundles of a group share its height, so the groups read as peaks.
        for (b in 0 until BUNDLES) {
            val g = b / GROUP
            val middle = b % GROUP == 1
            val d = abs(wrapSigned(turn - bundleCentre[b])) * BUNDLES
            val own = 0.7f + 0.3f * hash(SEED, 900 + b)
            crown = maxOf(crown, crownHeight[g] * own * (if (middle) 1f else 0.72f) * peak(d / (crownWidth[g] * 1.5f)))
            torn = maxOf(torn, tornHeight[g] * own * (if (middle) 1f else 0.55f + 0.45f * hash(SEED, 950 + b)) * peak(d / (tornWidth[g] * 1.5f)))
        }
        // A ragged edge on the torn form, fixed in the material.
        val rag = 0.25f * sin(2f * PI.toFloat() * 37f * turn).let { it * it } * morph
        val shape = crown + (torn - crown) * morph
        return COLLAR - COLLAR_SPAN * 0.8f + COLLAR_SPAN * 1.8f * (shape + rag * shape).coerceAtMost(1f)
    }

    private fun peak(x: Float): Float = if (x >= 1f) 0f else (1f - x).pow(1.6f)

    /** The middle of sector [sector], in turns. Sector 0 holds the lowest bands, just clockwise of the gap. */
    fun sectorCentre(sector: Int): Float = GAP * 0.5f + (sector + 0.5f) * (1f - GAP) / SECTORS

    /** The sector that turn [turn] lies in, or -1 inside the quiet gap. */
    fun sectorOf(turn: Float): Int {
        val t = wrap(turn) - GAP * 0.5f
        if (t < 0f || t >= 1f - GAP) return -1
        return (t / (1f - GAP) * SECTORS).toInt().coerceIn(0, SECTORS - 1)
    }

    /**
     * Where the material read at screen turn [turn] lies, for a sector narrowed by [energy] (0 to 1).
     * Around the sector's middle the fibres close up by up to [NARROW]; its two ends stay fixed.
     */
    fun materialTurn(turn: Float, energy: Float): Float {
        val sector = sectorOf(turn)
        if (sector < 0 || energy <= 0f) return turn
        val half = (1f - GAP) / SECTORS * 0.5f
        val centre = sectorCentre(sector)
        val inner = half * CORE
        val k = 1f + NARROW * energy.coerceIn(0f, 1f)
        val d = wrapSigned(turn - centre)
        val mapped = when {
            abs(d) <= inner -> d * k
            d > 0f -> inner * k + (d - inner) * (half - inner * k) / (half - inner)
            else -> -inner * k + (d + inner) * (half - inner * k) / (half - inner)
        }
        return wrap(centre + mapped)
    }

    /** The inverse of [materialTurn]: the screen turn that shows material turn [material]. */
    fun screenTurn(material: Float, energy: Float): Float {
        val sector = sectorOf(material)
        if (sector < 0 || energy <= 0f) return material
        val half = (1f - GAP) / SECTORS * 0.5f
        val centre = sectorCentre(sector)
        val inner = half * CORE
        val k = 1f + NARROW * energy.coerceIn(0f, 1f)
        val m = wrapSigned(material - centre)
        val d = when {
            abs(m) <= inner * k -> m / k
            m > 0f -> inner + (m - inner * k) * (half - inner) / (half - inner * k)
            else -> -inner + (m + inner * k) * (half - inner) / (half - inner * k)
        }
        return wrap(centre + d)
    }

    /** How much the fibres close up at full energy, and the share of a sector's half that closes up. */
    const val NARROW = 0.18f
    const val CORE = 0.5f

    /** The shared sideways wander of the fibres at turn [turn] and material radius [r0], in turns. Periodic in the turn. */
    fun wander(turn: Float, r0: Float): Float {
        val a = 2f * PI.toFloat() * turn
        return 0.0045f * sin(2f * a + 7.0f * r0 + 0.4f) +
            0.0035f * sin(3f * a - 11.0f * r0 + 1.9f) +
            0.0025f * sin(5f * a + 17.0f * r0 + 4.1f) +
            0.0015f * sin(11f * a - 29.0f * r0 + 2.7f)
    }

    fun smooth(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun wrap(turn: Float): Float = turn - floor(turn)

    /** [turn] folded into [-0.5, 0.5). */
    fun wrapSigned(turn: Float): Float = turn - floor(turn + 0.5f)

    /** A repeatable value in [0, 1) for [seed] and [index]. */
    fun hash(seed: Long, index: Int): Float {
        var x = seed * 6_364_136_223_846_793_005L + index * 1_442_695_040_888_963_407L
        x = x xor (x ushr 29)
        x *= -0x4b6d499041670d8dL
        x = x xor (x ushr 32)
        return ((x ushr 40).toInt() and 0xFFFFFF) / 16_777_216f
    }
}

/**
 * The baked detail of the iris: a polar table [AROUND] samples around by [OUT] samples out, periodic
 * in the angle, with a copy of the first column after the last so a read across the seam needs no wrap.
 *
 * Three fields are kept apart. [density] is how much tissue covers a point, low in the dark pockets
 * between the sheets. [relief] is the signed slope of the fibre ridges across the fibres, which the
 * key light reads. [warm] is the pigment mask, 1 copper and 0 petrol. Each has a copy filtered over
 * a few fibres, for a view where single fibres are closer together than about 1.5 pixels.
 */
internal class IrisAtlas private constructor() {
    val density = FloatArray(STRIDE * OUT)
    val relief = FloatArray(STRIDE * OUT)
    val warm = FloatArray(STRIDE * OUT)
    val densityCoarse = FloatArray(STRIDE * OUT)
    val reliefCoarse = FloatArray(STRIDE * OUT)

    /** The bundle density alone, before the fine ridges, for the filaments that ride on the bundles. */
    val bundles = FloatArray(STRIDE * OUT)

    /** How deep a point sits in a crypt, the dark pocket between the fibre ridges: 0 on tissue, 1 at a crypt's middle. */
    val crypt = FloatArray(STRIDE * OUT)

    /** The raised rim round each crypt, 1 on its crest. */
    val rim = FloatArray(STRIDE * OUT)

    /** The fractional row of material radius [r0]. */
    fun rowOf(r0: Float): Float {
        val t = ((r0 - IrisStroma.PUPIL_REST) / (IrisStroma.OUTER - IrisStroma.PUPIL_REST)).coerceIn(0f, 1f)
        return t.pow(1f / RADIAL_POWER) * (OUT - 1)
    }

    /**
     * Reads [field] at turn [turn] and the fractional row [row], blending between neighbouring
     * columns and rows.
     */
    fun read(field: FloatArray, turn: Float, row: Float): Float {
        val x = IrisStroma.wrap(turn) * AROUND
        val c = x.toInt().coerceAtMost(AROUND - 1)
        val fx = x - c
        val r = row.toInt().coerceIn(0, OUT - 2)
        val fy = (row - r).coerceIn(0f, 1f)
        val a = r * STRIDE + c
        val top = field[a] + (field[a + 1] - field[a]) * fx
        val bottom = field[a + STRIDE] + (field[a + STRIDE + 1] - field[a + STRIDE]) * fx
        return top + (bottom - top) * fy
    }

    internal companion object {
        const val AROUND = 1024
        const val OUT = 192
        const val STRIDE = AROUND + 1

        /** Rows crowd towards the pupil, where the detail is densest: r0 grows as the row share to this power. */
        const val RADIAL_POWER = 1.6f

        /** The fine fibres per turn of the two ridged fields, and of the crossing threads outside. */
        const val FINE_A = 118
        const val FINE_B = 172
        const val WEAVE = 96

        /** How many columns the coarse copy averages, a little over one fine fibre. */
        const val COARSE = 9

        /** The crypts cut into the lace and the outer field. */
        const val CRYPTS = 130

        fun r0OfRow(row: Int): Float {
            val t = row.toFloat() / (OUT - 1)
            return IrisStroma.PUPIL_REST + (IrisStroma.OUTER - IrisStroma.PUPIL_REST) * t.pow(RADIAL_POWER)
        }

        fun bake(seed: Long): IrisAtlas {
            val atlas = IrisAtlas()
            val s = IrisStroma
            val strands = s.BUNDLES * 2
            val centres = FloatArray(strands)
            val sigmas = FloatArray(strands)
            val weights = FloatArray(strands)
            // Each bundle forks once or twice in the lace zone: its two strands part and join again round a dark pocket.
            val forkFrom = FloatArray(s.BUNDLES * 2)
            val forkTo = FloatArray(s.BUNDLES * 2)
            val forkWide = FloatArray(s.BUNDLES * 2)
            val drift = FloatArray(s.BUNDLES)
            val driftPhase = FloatArray(s.BUNDLES)
            for (b in 0 until s.BUNDLES) {
                for (f in 0 until 2) {
                    val start = 0.31f + 0.12f * s.hash(seed, 300 + b * 2 + f) + 0.17f * f
                    forkFrom[b * 2 + f] = start
                    forkTo[b * 2 + f] = start + 0.13f + 0.13f * s.hash(seed, 340 + b * 2 + f)
                    forkWide[b * 2 + f] = (0.45f + 0.5f * s.hash(seed, 380 + b * 2 + f)) / s.BUNDLES
                }
                drift[b] = (0.08f + 0.12f * s.hash(seed, 420 + b)) / s.BUNDLES
                driftPhase[b] = 6.283f * s.hash(seed, 440 + b)
            }
            // Crypts sit in the gaps between bundles: closed lenses, longer along the radius, smaller towards the rim.
            val cryptTurn = FloatArray(CRYPTS)
            val cryptR = FloatArray(CRYPTS)
            val cryptWide = FloatArray(CRYPTS)
            val cryptLong = FloatArray(CRYPTS)
            for (k in 0 until CRYPTS) {
                val gap = k % s.BUNDLES
                val ring = s.hash(seed, 700 + k)
                cryptR[k] = 0.34f + 0.8f * ring.pow(1.3f)
                cryptTurn[k] = s.bundleCentre[gap] + (0.5f + 0.5f * (s.hash(seed, 760 + k) - 0.5f)) / s.BUNDLES
                val wideD = (0.011f + 0.013f * s.hash(seed, 820 + k)) * (1.15f - 0.35f * s.smooth(0.4f, 1.1f, cryptR[k]))
                cryptWide[k] = wideD / (6.283f * cryptR[k])
                cryptLong[k] = (0.045f + 0.055f * s.hash(seed, 880 + k)) * (1.1f - 0.3f * s.smooth(0.4f, 1.1f, cryptR[k]))
            }
            val cryptRow = FloatArray(AROUND)
            val rimRow = FloatArray(AROUND)
            val row = FloatArray(AROUND)
            val bundleRow = FloatArray(AROUND)
            val pocketRow = FloatArray(AROUND)
            val height = FloatArray(AROUND)
            val phaseA = 6.283f * s.hash(seed, 500)
            val phaseB = 6.283f * s.hash(seed, 501)
            for (j in 0 until OUT) {
                val r0 = r0OfRow(j)
                // How strongly the collar pulls the bundles of a group together here.
                val pull = 0.55f * gauss(r0 - s.COLLAR - 0.01f, 0.045f)
                for (b in 0 until s.BUNDLES) {
                    val group = b / s.GROUP
                    var c = s.bundleCentre[b] + s.wander(s.bundleCentre[b], r0) +
                        drift[b] * sin(9f * r0 + driftPhase[b])
                    c += s.wrapSigned(s.groupCentre[group] - c) * pull
                    var sep = 0f
                    for (f in 0 until 2) {
                        val from = forkFrom[b * 2 + f]
                        val to = forkTo[b * 2 + f]
                        if (r0 in from..to) sep = maxOf(sep, forkWide[b * 2 + f] * sin(PI.toFloat() * (r0 - from) / (to - from)))
                    }
                    // Bundles thin out where the collar gathers them, and spread in the outer field.
                    val sigma = s.bundleWidth[b] * (1f - 0.35f * pull) * (0.8f + 0.5f * s.smooth(0.4f, 1.0f, r0))
                    centres[b * 2] = c - sep * 0.5f
                    centres[b * 2 + 1] = c + sep * 0.5f
                    sigmas[b * 2] = sigma * (if (sep > 0f) 0.55f else 1f)
                    sigmas[b * 2 + 1] = sigmas[b * 2]
                    weights[b * 2] = if (sep > 0f) 1f else 0.7f
                    weights[b * 2 + 1] = weights[b * 2]
                }
                bundleRow.fill(0f)
                for (k in 0 until strands) {
                    val reach = (sigmas[k] * 2.6f * AROUND).toInt() + 1
                    val middle = s.wrap(centres[k]) * AROUND
                    val first = middle.toInt() - reach
                    for (step in 0..reach * 2) {
                        val column = first + step
                        val d = (column + 0.5f - middle) / AROUND / sigmas[k]
                        if (d * d > 6.76f) continue
                        val index = ((column % AROUND) + AROUND) % AROUND
                        bundleRow[index] += weights[k] * bell(d / 2.6f)
                    }
                }
                // The dark pockets: a lens between the two strands of each fork.
                pocketRow.fill(0f)
                for (b in 0 until s.BUNDLES) {
                    val half = s.wrapSigned(centres[b * 2 + 1] - centres[b * 2]) * 0.5f
                    if (half <= sigmas[b * 2] * 0.6f) continue
                    val middle = s.wrap(centres[b * 2] + half) * AROUND
                    val open = (half - sigmas[b * 2] * 0.6f) * AROUND
                    val reach = open.toInt() + 1
                    for (step in -reach..reach) {
                        val column = middle.toInt() + step
                        val t = (column + 0.5f - middle) / open
                        val index = ((column % AROUND) + AROUND) % AROUND
                        pocketRow[index] = maxOf(pocketRow[index], bell(t) * minOf(1f, open / 6f))
                    }
                }
                cryptRow.fill(0f)
                rimRow.fill(0f)
                for (k in 0 until CRYPTS) {
                    val u = (r0 - cryptR[k]) / cryptLong[k]
                    if (u * u >= 1.6f) continue
                    val reach = (cryptWide[k] * 1.4f * AROUND).toInt() + 1
                    val middle = s.wrap(cryptTurn[k]) * AROUND
                    for (step in -reach..reach) {
                        val column = middle.toInt() + step
                        val t = (column + 0.5f - middle) / AROUND / cryptWide[k]
                        val e = sqrt(u * u + t * t)
                        val index = ((column % AROUND) + AROUND) % AROUND
                        cryptRow[index] = maxOf(cryptRow[index], 1f - s.smooth(0.7f, 1f, e))
                        rimRow[index] = maxOf(rimRow[index], (1f - abs(e - 1.1f) / 0.28f).coerceAtLeast(0f))
                    }
                }
                for (i in 0 until AROUND) cryptRow[i] = maxOf(cryptRow[i], pocketRow[i])
                // Tissue between the bundles: fairly full near the pupil and in the lace, a thin weave outside.
                val floor = 0.42f - 0.14f * s.smooth(0.24f, 0.4f, r0) - 0.16f * s.smooth(0.6f, 0.8f, r0)
                val weaveShare = s.smooth(0.5f, 0.85f, r0)
                for (i in 0 until AROUND) {
                    val turn = (i + 0.5f) / AROUND
                    val bundle = minOf(1f, bundleRow[i])
                    val w = turn + s.wander(turn, r0) * 0.6f
                    val ridgeA = ridge(FINE_A * w + 0.9f * sin(13f * r0 + phaseA + 6.283f * 3f * turn), 3.2f)
                    val ridgeB = ridge(FINE_B * (w + 0.0011f * sin(31f * r0 + 6.283f * 7f * turn)) + phaseB, 4.5f)
                    // Outside, the threads crimp from side to side and cross their neighbours now and then.
                    val crimp = w + 0.0026f * sin(41f * r0 + 6.283f * 13f * turn) + 0.0016f * sin(83f * r0 - 6.283f * 29f * turn)
                    val cross = 0.55f * ridge(WEAVE * crimp + 0.3f * sin(23f * r0 + 6.283f * 5f * turn), 2.6f) +
                        0.45f * ridge(FINE_B * crimp + 0.5f * sin(37f * r0 - 6.283f * 11f * turn), 3.5f)
                    val fine = (0.6f * ridgeA + 0.4f * ridgeB) * (1f - weaveShare) + cross * weaveShare
                    // A crypt cuts the tissue away, and its rim stands up as a bright ridge.
                    val hole = cryptRow[i]
                    val rim = rimRow[i] * (1f - hole)
                    val cover = (floor + (1f - floor) * bundle) * (1f - 0.92f * hole) + 0.45f * rim
                    row[i] = (cover * (0.05f + 0.95f * fine) + 0.25f * rim).coerceAtMost(1.2f)
                    height[i] = bundle * 0.7f + fine * (0.35f + 0.35f * bundle) + 0.6f * rim - 0.5f * hole
                    bundleRow[i] = bundle
                }
                val base = j * STRIDE
                for (i in 0 until AROUND) {
                    atlas.density[base + i] = row[i]
                    atlas.bundles[base + i] = bundleRow[i]
                    val slope = (height[(i + 1) % AROUND] - height[(i + AROUND - 1) % AROUND]) * RELIEF_GAIN
                    atlas.relief[base + i] = slope.coerceIn(-1f, 1f)
                    val turn = (i + 0.5f) / AROUND
                    atlas.warm[base + i] = warmAt(seed, turn, r0, bundleRow[i]) * (1f - 0.85f * cryptRow[i] * s.smooth(0.45f, 0.8f, r0))
                    atlas.crypt[base + i] = cryptRow[i]
                    atlas.rim[base + i] = rimRow[i] * (1f - cryptRow[i])
                }
                for (i in 0 until AROUND) {
                    var sumD = 0f
                    var sumR = 0f
                    for (k in -COARSE / 2..COARSE / 2) {
                        val at = base + ((i + k) % AROUND + AROUND) % AROUND
                        sumD += atlas.density[at]
                        sumR += atlas.relief[at]
                    }
                    atlas.densityCoarse[base + i] = sumD / COARSE
                    atlas.reliefCoarse[base + i] = sumR / COARSE
                }
                for (field in listOf(atlas.density, atlas.relief, atlas.warm, atlas.densityCoarse, atlas.reliefCoarse, atlas.bundles, atlas.crypt, atlas.rim)) {
                    field[base + AROUND] = field[base]
                }
            }
            return atlas
        }

        /** The copper share: full inside the collar, along the bundles through the lace, patchy rust in the petrol outside. */
        private fun warmAt(seed: Long, turn: Float, r0: Float, bundle: Float): Float {
            val s = IrisStroma
            val a = 6.283f * turn
            val patch = 0.5f + 0.5f * sin(4f * a + 5f * r0 + 6.283f * s.hash(seed, 600)) * sin(7f * a - 3f * r0 + 6.283f * s.hash(seed, 601))
            val inner = 1f - s.smooth(0.3f, 0.46f, r0)
            val lace = (0.55f + 0.45f * bundle) * (1f - s.smooth(0.5f, 0.8f, r0))
            val outer = (0.5f + 0.45f * patch) * s.smooth(0.4f, 0.7f, r0)
            return (maxOf(inner, lace * 0.9f, outer) + 0.15f * (patch - 0.5f)).coerceIn(0f, 1f)
        }

        /** The slope of the fibre height across one column, scaled so a fine ridge's flank reads about 0.8. */
        const val RELIEF_GAIN = 3f

        /** A ridge with [count] crests a unit: 1 on a crest, folding to 0 between, sharpened by [power]. */
        private fun ridge(x: Float, power: Float): Float = (1f - abs(sin(PI.toFloat() * x))).pow(power)

        private fun gauss(d: Float, s: Float): Float = kotlin.math.exp(-0.5f * (d / s) * (d / s))

        /** A smooth bump over [-1, 1]. */
        private fun bell(t: Float): Float {
            val u = 1f - t * t
            return if (u <= 0f) 0f else u * u
        }
    }
}
