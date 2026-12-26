package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import io.github.yuroyami.kiteplayer.audioviz.viz.HeardRows
import io.github.yuroyami.kiteplayer.audioviz.viz.responseOf
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where Silk's scarf lies this frame: everything that shapes it, gathered by the drawing from the
 * music and read by [SilkCloth.build]. Sizes are shares of D, the shorter side of the view.
 */
internal class SilkPose {
    /** Integrated twist drive, in radians of the twist's phase. */
    var twistPhase = 0f

    /** The form's turn of the whole cloth toward or away from broadside, in radians. */
    var broadside = 0f

    /** Where along the length the broad S fold crosses the page plane, 0 to 1. */
    var foldAt = 0.4f

    /** The guide curve's four control points as (x, y) shares of a wide view. [SilkDrape] holds each form's own. */
    val guide = SilkCloth.WIDE.copyOf()

    /** How far the cloth turns over along its length, in radians. */
    var turns = 2.8f

    /** How much wider the cloth opens toward its end. */
    var fan = SilkCloth.FAN

    /** The phase of the guide curve's slow sway, which the music carries. */
    var sway = 0f

    /** How far the guide curve sways, as a share of the view. */
    var swayReach = 0f

    /** The drop's unfurl and the breakdown's gather, 1 at rest. */
    var widthScale = 1f

    /** The mids through F, 0 to 1, which widen the cloth. */
    var mid = 0f

    /** How deep the pleats run, 0 for none; 1 is the plan's 0.012 D. */
    var pleatDepth = 1f

    /** The pleats' phase, which the mids carry slowly along the cloth. */
    var pleatPhase = 0f

    /** The Drape control: how strongly the broad fold swings toward the viewer, 0 to 1. */
    var drape = 0.6f

    /** The coordinate of the seeded noise along its third axis, carried by heard time. */
    var drift = 0f

    /** How far a crest may travel across the cloth, 0.5 to 1 of the width. Reduced motion shortens it. */
    var reach = 1f

    /** Scales every crest, below 1 under reduced motion. */
    var crestScale = 1f
}

/**
 * The spectrum's recent past in heard time: 16 rows a second, each row the bands grouped onto
 * [columns] places along the cloth (#1054).
 *
 * Rows are written at exact heard-time steps, each mixed from the previous input and the new one, so
 * a fast or slow screen keeps the same history. Age 0 is the live input. A pause writes nothing.
 */
internal class SilkRows(val columns: Int = COLUMNS, capacity: Int = CAPACITY, rate: Float = RATE) {
    private val rows = HeardRows(columns, rate, capacity)
    private val live = FloatArray(columns)

    /** Seconds since the newest stored row, 0 to one row period. */
    val carry: Double get() = rows.carry

    /** How many rows are stored. */
    val stored: Int get() = rows.count

    /** Takes [values] as the input after [seconds] of heard time. */
    fun push(values: FloatArray, seconds: Float) {
        // A long gap is a discontinuity: the past starts again from this input.
        if (seconds > LONG_GAP) rows.clear()
        values.copyInto(live, 0, 0, columns)
        rows.push(live, seconds.toDouble())
    }

    /** The value [age] heard seconds ago at [position], 0 to 1 along the cloth. */
    fun sample(position: Float, age: Float): Float {
        val at = position.coerceIn(0f, 1f) * (columns - 1)
        val c0 = at.toInt().coerceAtMost(columns - 1)
        val c1 = (c0 + 1).coerceAtMost(columns - 1)
        // Past the stored rows the cloth keeps the oldest one, so a fresh start has no step in it.
        val ago = if (rows.count == 0) 0.0 else min(age.toDouble(), rows.carry + (rows.count - 1) * rows.period)
        val a = rows.read(ago, c0, live)
        return a + (rows.read(ago, c1, live) - a) * (at - c0)
    }

    fun clear() {
        rows.clear()
        live.fill(0f)
    }

    companion object {
        const val COLUMNS = 24
        /** 48 aged rows and one neighbour to read between. */
        const val CAPACITY = 49
        const val RATE = 16f
        /** How far back the cloth reaches across its width, in heard seconds. */
        const val SPAN = 3f
        const val LONG_GAP = 0.5f
    }
}

/**
 * The low hits travelling across the cloth: up to [MOST] crests, each starting at one hem and
 * reaching the other in [CROSSING] heard seconds.
 */
internal class SilkCrests {
    private val age = FloatArray(MOST)
    private val strength = FloatArray(MOST)
    private val side = FloatArray(MOST)

    /** How many crests are on the cloth. */
    var count = 0
        private set

    /** Starts a crest of [k] from the hem at t = -1 when [fromLow], else from the hem at t = 1. */
    fun add(k: Float, fromLow: Boolean = true) {
        var slot = count
        if (count == MOST) {
            // Full: the oldest crest gives its place.
            slot = 0
            for (i in 1 until MOST) if (age[i] > age[slot]) slot = i
        } else {
            count++
        }
        age[slot] = 0f
        strength[slot] = k.coerceIn(0f, 1f)
        side[slot] = if (fromLow) 1f else -1f
    }

    /** Moves every crest on by [seconds] and drops the ones that have crossed. */
    fun advance(seconds: Float) {
        if (seconds <= 0f) return
        var i = 0
        while (i < count) {
            age[i] += seconds
            if (age[i] > LIFE) {
                count--
                age[i] = age[count]
                strength[i] = strength[count]
                side[i] = side[count]
            } else {
                i++
            }
        }
    }

    /** Where crest [index] sits across the cloth, 0 at its starting hem and 1 at the other. */
    fun travel(index: Int): Float = age[index] / CROSSING

    /** The summed crest height at [t], -1 to 1 across the cloth, in units of k, under [reach]. */
    fun lift(t: Float, reach: Float): Float {
        var sum = 0f
        for (i in 0 until count) {
            val u = if (side[i] > 0f) (t + 1f) * 0.5f else (1f - t) * 0.5f
            val centre = age[i] / CROSSING
            // A crest fades as it nears the end of its reach, so a shortened one never snaps off.
            val fade = 1f - SilkWeave.smooth(reach - 0.15f, reach + 0.1f, centre)
            if (fade <= 0f) continue
            val d = (u - centre) / WIDTH
            sum += strength[i] * exp(-0.5f * d * d) * fade
        }
        return sum
    }

    fun clear() {
        count = 0
    }

    companion object {
        const val MOST = 6
        const val CROSSING = 0.9f
        const val WIDTH = 0.095f
        const val LIFE = CROSSING * 1.3f
    }
}

/**
 * The scarf's surface: a lattice of [along] samples down its length s, 0 to 1, and [across]
 * samples over its width t, -1 to 1, laid along a cubic guide curve across the view.
 *
 * Each sample sits on the guide curve, out by t times the half width along a width direction that
 * twists from the page plane toward the viewer. A broad S fold and the seeded noise of
 * [AshimaNoise] bend it toward the viewer; the spectrum's past, the travelling crests and the
 * pleats push it along its surface normal. [SilkStage] projects it, and the normal, found from the
 * surface derivatives, gives how squarely each sample faces the viewer.
 */
internal class SilkCloth(private val mostAlong: Int = ALONG, private val mostAcross: Int = ACROSS) {
    var along = mostAlong
        private set
    var across = mostAcross
        private set

    private val size = mostAlong * mostAcross
    private val wx = FloatArray(size)
    private val wy = FloatArray(size)
    private val wz = FloatArray(size)

    /** The crests' summed height at each sample across the width. */
    private val crestLift = FloatArray(mostAcross)

    /** Each sample's screen position after the last [build]. */
    val sx = FloatArray(size)
    val sy = FloatArray(size)

    /** How squarely each sample faces the viewer, 0 at grazing to 1. */
    val facing = FloatArray(size)

    /** How much of the light above the left shoulder each sample turns to the viewer, 0 to 1: the satin's sheen and shade. */
    val lit = FloatArray(size)

    /** The band each sample shows, 0 to 1, for the dye. */
    val loud = FloatArray(size)

    /** The half width in pixels at each sample along the length. */
    val halfWidth = FloatArray(mostAlong)

    private val guideX = FloatArray(4)
    private val guideY = FloatArray(4)

    /** The shorter side of the view at the last build. */
    var shortSide = 0f
        private set

    /** Sets the lattice size, the full one or the low detail one. */
    fun detail(low: Boolean) {
        along = if (low) LOW_ALONG else mostAlong
        across = if (low) LOW_ACROSS else mostAcross
    }

    fun index(i: Int, j: Int): Int = i * across + j

    /** The length coordinate of row [i]. */
    fun s(i: Int): Float = i / (along - 1f)

    /** The width coordinate of column [j]. */
    fun t(j: Int): Float = -1f + 2f * j / (across - 1f)

    /** Lays the cloth for a [width] by [height] view. */
    fun build(width: Float, height: Float, pose: SilkPose, rows: SilkRows, crests: SilkCrests, stage: SilkStage, seed: Float) {
        val d = min(width, height)
        shortSide = d
        guide(width, height, pose)
        val midWidth = 0.16f + 0.13f * pose.mid
        // The crests run across the cloth, so one row of lifts serves its whole length.
        for (j in 0 until across) crestLift[j] = crests.lift(t(j), pose.reach)
        for (i in 0 until along) {
            val s = s(i)
            // The guide curve and its tangent, in pixels.
            val u = 1f - s
            val b0 = u * u * u
            val b1 = 3f * u * u * s
            val b2 = 3f * u * s * s
            val b3 = s * s * s
            val cx = b0 * guideX[0] + b1 * guideX[1] + b2 * guideX[2] + b3 * guideX[3]
            val cy = b0 * guideY[0] + b1 * guideY[1] + b2 * guideY[2] + b3 * guideY[3]
            var tx = 3f * (u * u * (guideX[1] - guideX[0]) + 2f * u * s * (guideX[2] - guideX[1]) + s * s * (guideX[3] - guideX[2]))
            var ty = 3f * (u * u * (guideY[1] - guideY[0]) + 2f * u * s * (guideY[2] - guideY[1]) + s * s * (guideY[3] - guideY[2]))
            val tl = sqrt(tx * tx + ty * ty).coerceAtLeast(1e-6f)
            tx /= tl
            ty /= tl
            // N lies in the page across the curve; the width direction R turns from N toward the viewer.
            val nx = -ty
            val ny = tx
            val theta = 0.3f + pose.broadside + pose.turns * s + 0.32f * sin(TWO_PI * s + pose.twistPhase)
            val cosT = cos(theta)
            val sinT = sin(theta)
            val fan = 1f + pose.fan * s * s * s
            val w = d * SPREAD * (midWidth + 0.035f * sin(PI_F * s)) * pose.widthScale * fan
            halfWidth[i] = w
            // The broad S fold along the length, toward the viewer.
            // The cloth opens wider toward the fan, so its pleats deepen with it and the fan is never a flat sheet.
            val relief = 1f + RELIEF * s * s
            val fold = pose.drape * FOLD * d * sin(TWO_PI * (s - pose.foldAt))
            for (j in 0 until across) {
                val t = t(j)
                val k = i * across + j
                // The unit normal of the flat twisted ribbon: -sin(theta) N + cos(theta) Z.
                val n0x = -sinT * nx
                val n0y = -sinT * ny
                val n0z = cosT
                val age = (t + 1f) * 0.5f * SilkRows.SPAN
                val band = rows.sample(s, age)
                val heard = responseOf(band, 0.45f)
                loud[k] = heard
                var push = BAND * d * (2f * heard - 1f)
                // Two broad waves ride out along the fan, on the pleats' own clock.
                push += WAVE * d * s * s * sin(TWO_PI * (1.6f * t - 2.1f * s) + 1.7f * pose.pleatPhase + pose.twistPhase)
                // Still at the hems, whose bright edges would sweep over the picture with each kick.
                push += CREST * d * pose.crestScale * crestLift[j] * (1f - t * t * t * t)
                push += PLEAT * d * relief * pose.pleatDepth * sin(TWO_PI * (7f * t + 1.4f * s) + pose.pleatPhase)
                val bend = fold * (1f - 0.35f * t * t) +
                    NOISE * d * AshimaNoise.simplex3(s * 2.2f + seed, t * 0.7f, pose.drift)
                wx[k] = cx + t * w * cosT * nx + push * n0x
                wy[k] = cy + t * w * cosT * ny + push * n0y
                wz[k] = t * w * sinT + bend + push * n0z
                sx[k] = stage.screenX(wx[k], wz[k])
                sy[k] = stage.screenY(wy[k], wz[k])
            }
        }
        normals(stage)
    }

    /** How squarely each sample faces the viewer, from the derivatives of the surface. */
    private fun normals(stage: SilkStage) {
        for (i in 0 until along) {
            val i0 = if (i > 0) i - 1 else i
            val i1 = if (i < along - 1) i + 1 else i
            for (j in 0 until across) {
                val j0 = if (j > 0) j - 1 else j
                val j1 = if (j < across - 1) j + 1 else j
                val a0 = i0 * across + j
                val a1 = i1 * across + j
                val c0 = i * across + j0
                val c1 = i * across + j1
                val ax = wx[a1] - wx[a0]
                val ay = wy[a1] - wy[a0]
                val az = wz[a1] - wz[a0]
                val bx = wx[c1] - wx[c0]
                val by = wy[c1] - wy[c0]
                val bz = wz[c1] - wz[c0]
                var nx = ay * bz - az * by
                var ny = az * bx - ax * bz
                var nz = ax * by - ay * bx
                val length = sqrt(nx * nx + ny * ny + nz * nz)
                val k = i * across + j
                if (length < 1e-6f) {
                    facing[k] = 1f
                    lit[k] = LIGHT_Z
                    continue
                }
                nx /= length
                ny /= length
                nz /= length
                facing[k] = stage.facing(nx, ny, nz)
                val toward = if (nz < 0f) -1f else 1f
                lit[k] = (toward * (nx * LIGHT_X + ny * LIGHT_Y + nz * LIGHT_Z)).coerceIn(0f, 1f)
            }
        }
    }

    /** The guide curve's control points in pixels. A tall view reads the same curve mirrored, from its foot to its head. */
    private fun guide(width: Float, height: Float, pose: SilkPose) {
        val tall = height > width
        for (p in 0..3) {
            val inner = if (p == 1 || p == 2) 1f else 0.45f
            val x = pose.guide[p * 2] + pose.swayReach * inner * sin(pose.sway + p * 1.9f)
            val y = pose.guide[p * 2 + 1] + pose.swayReach * inner * sin(pose.sway * 0.77f + p * 2.6f + 1f)
            guideX[p] = (if (tall) 1f - y else x) * width
            guideY[p] = (if (tall) 1f - x else y) * height
        }
    }

    /** The screen distance between neighbouring threads at sample [i], [j], for [threads] across the width. */
    fun threadSpacing(i: Int, j: Int, threads: Int): Float {
        val j0 = if (j > 0) j - 1 else j
        val j1 = if (j < across - 1) j + 1 else j
        val a = i * across + j0
        val b = i * across + j1
        val dx = sx[b] - sx[a]
        val dy = sy[b] - sy[a]
        val perStep = sqrt(dx * dx + dy * dy) / (j1 - j0).coerceAtLeast(1)
        return perStep * (across - 1) / threads.toFloat()
    }

    /** The screen bounds of the last build, as left, top, right and bottom, into [into]. */
    fun bounds(into: FloatArray) {
        var l = Float.MAX_VALUE
        var t = Float.MAX_VALUE
        var r = -Float.MAX_VALUE
        var b = -Float.MAX_VALUE
        for (k in 0 until along * across) {
            l = min(l, sx[k]); t = min(t, sy[k])
            r = maxOf(r, sx[k]); b = maxOf(b, sy[k])
        }
        into[0] = l; into[1] = t; into[2] = r; into[3] = b
    }

    companion object {
        const val ALONG = 129
        const val ACROSS = 49
        const val LOW_ALONG = 65
        const val LOW_ACROSS = 25

        /** The guide curve of the Drift drape as (x, y) shares of the view, four control points. */
        val WIDE = floatArrayOf(-0.16f, 1.03f, 0.24f, 0.19f, 0.55f, 0.94f, 1.17f, -0.14f)

        // Sizes as shares of D. *Judgement*, from the plan's starting values.
        const val BAND = 0.035f
        // A crest twice as high gave four flashes a second on a drum loop, one over the limit (#1919).
        const val CREST = 0.0425f
        const val PLEAT = 0.012f
        const val FOLD = 0.12f

        /** The two broad waves of the fan, and how much deeper the pleats run at the fan's end. */
        const val WAVE = 0.02f
        const val RELIEF = 0.45f

        /** The light above the left shoulder, a unit direction with z toward the viewer. */
        const val LIGHT_X = -0.44f
        const val LIGHT_Y = -0.58f
        const val LIGHT_Z = 0.686f
        const val NOISE = 0.03f
        /** The plan's half width scaled up, so one scarf fills the frame as the target still does. */
        const val SPREAD = 2.4f

        /** How much wider the cloth opens toward its end, the fan at the upper right. */
        const val FAN = 0.8f

        private const val PI_F = PI.toFloat()
        private const val TWO_PI = 2f * PI_F

        /** The plan's G. */
        fun gauss(d: Float, s: Float): Float = exp(-0.5f * (d / s) * (d / s))
    }
}
