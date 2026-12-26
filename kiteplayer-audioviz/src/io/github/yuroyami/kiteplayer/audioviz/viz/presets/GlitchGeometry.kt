package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.drawMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.ownOr
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.GlitchFields.Companion.GROUPS
import io.github.yuroyami.kiteplayer.audioviz.viz.redSafe
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The picture of [Glitch]: two scan fields of horizontal tracks around a black centre band, and
 * the white trace across that band.
 *
 * Each track is fixed on the screen and shows the history at its own age, so the signal flows
 * outward from the centre while no track moves. Where the interpolated level crosses the track's
 * threshold, the track shows a run: a dim carrier under a brighter mark. A tear shifts the part of
 * a few tracks past a slanted cut and shows a thin red and cyan edge in the gap only. The centre
 * band is filled after the fields, so nothing of the fields reaches it.
 */
internal class GlitchGeometry {

    /** The fields as last built, in the pixels of the view. */
    val picture = TriangleMesh(maxVertices = MOST_VERTICES, maxIndices = MOST_INDICES)

    /** The layout of the last [layout] call. */
    var width = 0f
        private set
    var height = 0f
        private set

    /** The shorter reference side: the height of a 16:9 view of the same width, or the height itself. */
    var base = 0f
        private set
    var centreTop = 0f
        private set
    var centreBottom = 0f
        private set

    /** The pitch of one track, in whole pixels, and how many tracks each field holds. */
    var spacing = 3
        private set
    var tracksUp = 0
        private set
    var tracksDown = 0
        private set

    /** Heard seconds from the innermost track to the outermost. */
    var span = SPAN_WIDE
        private set

    private val values = FloatArray(GROUPS)
    private val samples = FloatArray(MOST_SAMPLES)
    private val gapFrom = FloatArray(MOST_GAPS)
    private val gapTo = FloatArray(MOST_GAPS)
    private var gaps = 0
    private val path = Path()
    private var stroke = Stroke(1f)
    private var echoStroke = Stroke(1f)
    private val bins = FloatArray(LIGHT_BINS)
    private var swellNow = false
    private var markNow = false
    private var swell = 0

    // The colours of the last palette and light, as packed ARGB.
    private var coloursFor: VizPalette? = null
    private var coloursLight = Float.NaN
    var ground = Color.Black
        private set
    private var groundArgb = 0
    private var carrier = 0
    private var mark = 0
    private var bright = 0
    private var warm = 0
    private var red = 0
    private var redEcho = 0
    private var cyan = 0
    var traceColour = Color.White
        private set

    /** Fits the bands, the tracks and the history span to a view of [w] by [h] at [persistence]. */
    fun layout(w: Float, h: Float, persistence: Float) {
        width = w
        height = h
        base = min(h, w * REFERENCE_ASPECT).coerceAtLeast(1f)
        val half = (CENTRE_HALF * base).roundToInt().toFloat()
        centreTop = (h * 0.5f - half).roundToInt().toFloat().coerceAtLeast(0f)
        centreBottom = (h * 0.5f + half).roundToInt().toFloat().coerceAtMost(h)
        // The pitch follows the shorter side, so a tall phone keeps tracks as fine as a wide view.
        spacing = (PITCH * sqrt(min(w, h) / REFERENCE_HEIGHT)).roundToInt().coerceAtLeast(2)
        tracksUp = ceil(centreTop / spacing).toInt().coerceAtLeast(1)
        tracksDown = ceil((h - centreBottom) / spacing).toInt().coerceAtLeast(1)
        // A tall view extends the fields and covers a shorter history.
        val portrait = h > w
        val thin = (base / TRACE_DIVISOR).coerceIn(1f, 2f)
        if (echoStroke.width != thin) echoStroke = Stroke(thin)
        span = ((if (portrait) SPAN_TALL else SPAN_WIDE) * persistence).coerceIn(0.4f, MOST_SPAN)
    }

    /** The heard age of track [track] of a field with [tracks] tracks. */
    fun ageOf(track: Float, tracks: Int): Double = (track * span / tracks.coerceAtLeast(1)).toDouble()

    /** The y of the trace for a sample [value] in [-1, 1]. */
    fun traceY(value: Float): Float = height * 0.5f - TRACE_REACH * base * value

    /**
     * Builds the fields from [scene]. [tracking] varies the thresholds, [faultDepth] scales a tear,
     * [motion] is the reduced-motion scale and [carrierOn] is false when a tile drops the carrier.
     */
    fun build(scene: GlitchScene, tracking: Float, faultDepth: Float, motion: Float, carrierOn: Boolean) {
        picture.clear()
        if (width <= 0f || height <= 0f) return
        val reach = scene.carrierReach()
        val share = scene.markShare()
        val gapCount = scene.gapCount()
        val roll = scene.rollOffset
        for (upper in BOTH) {
            val tracks = if (upper) tracksUp else tracksDown
            val fieldHeight = if (upper) centreTop else height - centreBottom
            if (fieldHeight < 1f) continue
            val rolled = (roll * fieldHeight).roundToInt()
            val torn = scene.tearShift > 0f && faultDepth > 0f
            // The torn run is centred at tearAt and split into groups of tearHeight, each with its own shift.
            val runHalf = scene.tearSpan * fieldHeight * 0.5f
            val runCentre = (scene.tearAt * fieldHeight).coerceIn(runHalf, max(runHalf, fieldHeight - runHalf))
            val groupFrom = runCentre - runHalf
            val groupTo = runCentre + runHalf
            val group = max(1f, scene.tearHeight * height)
            for (track in 0 until tracks) {
                val age = ageOf(track.toFloat(), tracks)
                scene.fields.read(age, upper, values)
                val row = scene.fields.rowAt(age)
                // The slot's distance from the inner edge, moved outward by a roll and wrapped.
                val inner = wrapInt(track * spacing + rolled, fieldHeight.toInt().coerceAtLeast(1)).toFloat()
                val slotTop = if (upper) centreTop - inner - spacing else centreBottom + inner
                val centreOfSlot = (track + 0.5f) * spacing
                var shift = 0f
                if (torn && centreOfSlot in groupFrom..groupTo) {
                    val index = ((centreOfSlot - groupFrom) / group).toInt() + if (upper) 0 else 32
                    val calm = if (motion < 1f) CALM_TEAR else 1f
                    shift = (scene.tearShift * faultDepth * calm * scene.tearStep(index) * width).roundToInt().toFloat()
                }
                val cut = width * (CUT_AT + CUT_SLANT * (0.5f - (slotTop + spacing * 0.5f) / height))
                // A low hit swells the newest tracks: their dark lines fill with a dim glow under the marks.
                swellNow = track < (scene.lowHit * SWELL_TRACKS).roundToInt()
                track(scene, row, track, values, tracking, reach, share, gapCount, slotTop, shift, cut, carrierOn)
            }
        }
        addFamily(scene)
    }

    /** One track: its carrier and its marks, split by its seeded gaps and by a tear. */
    private fun track(
        scene: GlitchScene, row: Double, track: Int, values: FloatArray, tracking: Float, reach: Float,
        share: Float, gapCount: Float, slotTop: Float, shift: Float, cut: Float, carrierOn: Boolean,
    ) {
        val count = min(MOST_SAMPLES, max(MIN_SAMPLES, (width / SAMPLE_PX).toInt()))
        val drift = TRACKING_DRIFT * tracking * GlitchFields.smoothNoise(row / DRIFT_ROWS, DRIFT_SEED)
        val threshold = THRESHOLD + drift
        for (index in 0 until count) {
            val x = index / (count - 1f)
            var level = levelAt(values, x)
            // A few dark notches along the inner edge, from a threshold raised in places.
            if (track < NOTCH_TRACKS) level -= notch(x, row, track, tracking)
            samples[index] = level
        }
        seedGaps(row, gapCount)
        if (carrierOn) runs(count, threshold - reach, threshold, slotTop, shift, cut, carrier = true, share)
        runs(count, threshold, threshold, slotTop, shift, cut, carrier = false, share)
        if (shift >= 2f * edgeWidth() + 1f) addEdges(slotTop, shift, cut)
    }

    /** The level of [values] at [x], a share of the width, between the group centres. */
    private fun levelAt(values: FloatArray, x: Float): Float {
        val at = (x * GROUPS - 0.5f).coerceIn(0f, GROUPS - 1f)
        val low = at.toInt().coerceAtMost(GROUPS - 1)
        val high = min(low + 1, GROUPS - 1)
        return values[low] + (values[high] - values[low]) * (at - low)
    }

    /** How far the threshold rises at [x] on an inner track: three seeded notches that drift with the row. */
    private fun notch(x: Float, row: Double, track: Int, tracking: Float): Float {
        var sum = 0f
        for (n in 0 until NOTCHES) {
            val centre = wrap(0.5f + 0.5f * GlitchFields.hash(n.toLong(), NOTCH_SEED) + (row * NOTCH_DRIFT).toFloat())
            val open = 0.5f + 0.5f * GlitchFields.smoothNoise(row / NOTCH_ROWS + n * 3.1, NOTCH_SEED + 1)
            val d = (x - centre) / NOTCH_WIDTH
            sum += open * kotlin.math.exp(-0.5f * d * d)
        }
        return NOTCH_DEPTH * (0.4f + tracking) * (1f - track / NOTCH_TRACKS.toFloat()) * sum
    }

    /**
     * The seeded gaps of a track, as pixel ranges, sorted along x. They belong to a block of stored
     * rows, so they travel outward with the signal and never flicker in place.
     */
    private fun seedGaps(row: Double, gapCount: Float) {
        gaps = 0
        // A block of rows about one track tall, so a gap reads as a dash and not as a stacked block.
        val rowsPerTrack = span * GlitchFields.ROWS_PER_SECOND / max(1, max(tracksUp, tracksDown))
        val blockRows = max(GAP_ROWS_LEAST, rowsPerTrack.toDouble())
        val whole = ceil(gapCount).toInt().coerceIn(0, MOST_GAPS)
        for (n in 0 until whole) {
            // Each gap changes blocks at its own phase, so the tracks never all change on one frame.
            val block = floor(row / blockRows + (n * GOLDEN) % 1.0).toLong()
            val weight = min(1f, gapCount - n)
            val open = GlitchFields.hash(block * MOST_GAPS + n, GAP_SEED)
            val wide = GAP_WIDTH * width * weight * (0.25f + 0.75f * (0.5f + 0.5f * open))
            if (wide < 1f) continue
            val centre = (0.5f + 0.5f * GlitchFields.hash(block * MOST_GAPS + n, GAP_SEED + 1)) * width
            var at = gaps
            while (at > 0 && gapFrom[at - 1] > centre - wide / 2f) {
                gapFrom[at] = gapFrom[at - 1]
                gapTo[at] = gapTo[at - 1]
                at--
            }
            gapFrom[at] = (centre - wide / 2f).roundToInt().toFloat()
            gapTo[at] = (centre + wide / 2f).roundToInt().toFloat()
            gaps++
        }
    }

    /** The runs of the samples above [from], each split by the gaps and drawn as a carrier or a mark. */
    private fun runs(count: Int, from: Float, threshold: Float, slotTop: Float, shift: Float, cut: Float, carrier: Boolean, share: Float) {
        var start = -1f
        var sum = 0f
        var n = 0
        for (index in 0 until count) {
            val level = samples[index]
            val x = index * width / (count - 1f)
            val above = level >= from
            if (above && start < 0f) {
                start = if (index == 0) 0f else crossing(index - 1, index, from, count)
                sum = 0f
                n = 0
            }
            if (above) {
                sum += level
                n++
            }
            if (start >= 0f && (!above || index == count - 1)) {
                val end = if (above) x else crossing(index - 1, index, from, count)
                emit(start, end, sum / max(1, n), threshold, slotTop, shift, cut, carrier, share)
                start = -1f
            }
        }
    }

    /** Where the samples between [a] and [b] cross [level], in pixels. */
    private fun crossing(a: Int, b: Int, level: Float, count: Int): Float {
        val va = samples[a]
        val vb = samples[b]
        val t = if (vb == va) 0.5f else ((level - va) / (vb - va)).coerceIn(0f, 1f)
        return (a + t) * width / (count - 1f)
    }

    /** One run from [left] to [right], cut by the gaps and by a tear. */
    private fun emit(left: Float, right: Float, mean: Float, threshold: Float, slotTop: Float, shift: Float, cut: Float, carrier: Boolean, share: Float) {
        val tall: Float
        val colour: Int
        if (carrier) {
            tall = CARRIER_SHARE * spacing
            colour = this.carrier
        } else {
            val strong = GlitchScene.smooth(threshold, threshold + MARK_RANGE, mean)
            tall = min(spacing - if (spacing >= 3) SEPARATOR else 1f, spacing * (LEAST_SHARE + (share - LEAST_SHARE) * strong)).coerceAtLeast(0.3f)
            // The level reads as colour too: a warm dim mark, then the signal, then a white-hot peak.
            val hot = GlitchScene.smooth(threshold + BRIGHT_FROM, threshold + BRIGHT_FULL, mean)
            colour = if (strong < 0.5f) mixArgb(this.carrier, warm, 0.35f + 1.3f * strong)
            else mixArgb(mixArgb(warm, mark, strong * 2f - 1f), bright, BRIGHT_MIX * hot)
        }
        markNow = !carrier
        var a = left
        for (g in 0..gaps) {
            val b = if (g < gaps) min(right, gapFrom[g]) else right
            if (b - a >= 1f) piece(a, b, slotTop, tall, colour, shift, cut)
            if (g < gaps) a = max(a, gapTo[g])
            if (a >= right) break
        }
    }

    /** A piece of a run, its part past the cut shifted sideways by [shift] pixels. */
    private fun piece(a: Float, b: Float, slotTop: Float, tall: Float, colour: Int, shift: Float, cut: Float) {
        if (shift <= 0f) {
            rect(a, b, slotTop, tall, colour)
            return
        }
        if (a < cut) rect(a, min(b, cut), slotTop, tall, colour)
        // The torn piece starts a narrow gap past the cut and repeats the signal from just before it,
        // as a slipped scan line does, so the break is a thin slanted line and not a wide wedge.
        val from = cut - shift + gapOf(shift)
        if (b <= from) return
        // It bleeds over its dark line and pales a little in step with the shift, so the break reads small.
        val torn = sqrt((shift / max(1f, GlitchScene.SHIFT_MOST * width)).coerceIn(0f, 1f))
        // A carrier only slips, or a torn quiet field would show a grey plate.
        val bled = if (markNow) tall + (spacing - tall) * torn else tall
        rect(max(a, from) + shift, min(b + shift, width), slotTop, bled, mixArgb(colour, bright, (if (markNow) TORN_LIFT else 0.5f * TORN_LIFT) * torn))
    }

    /** A mark of [tall] pixels centred in its slot: whole rows, plus one row of averaged coverage. */
    private fun rect(a: Float, b: Float, slotTop: Float, tall: Float, colour: Int) {
        if (b - a < 1f || picture.vertexCount > MOST_VERTICES - 8) return
        val whole = floor(tall)
        val part = tall - whole
        val top = slotTop + floor((spacing - ceil(tall)) * 0.5f)
        val l = a.roundToInt().toFloat()
        val r = b.roundToInt().toFloat()
        if (r <= l) return
        if (swellNow && markNow) picture.bar(l, r, slotTop, slotTop + spacing, swell, swell)
        if (whole >= 1f) picture.bar(l, r, top, top + whole, colour, colour)
        if (part > PART_LEAST) {
            val faded = mixArgb(groundArgb, colour, part)
            picture.bar(l, r, top + whole, top + whole + 1f, faded, faded)
        }
    }

    /** The dark gap a tear of [shift] pixels opens at the cut: a share of the shift, at least three edges wide. */
    private fun gapOf(shift: Float): Float = min(shift, max(3f * edgeWidth(), TEAR_GAP * shift)).roundToInt().toFloat()

    private fun edgeWidth(): Float = max(1f, (EDGE * min(width, height)).roundToInt().toFloat())

    /** The warm red edge on the cut and a faint cool registration line on the shifted side, in the gap only. */
    private fun addEdges(slotTop: Float, shift: Float, cut: Float) {
        val edge = edgeWidth()
        val l = cut.roundToInt().toFloat()
        val bottom = slotTop + spacing - 1f
        if (l < width) picture.bar(l, min(l + edge, width), slotTop, bottom, red, red)
        val r = (cut + gapOf(shift)).roundToInt().toFloat()
        if (r - edge < width) picture.bar(r - edge, min(r, width), slotTop, bottom, cyan, cyan)
    }

    /** A birth's family of lines: three thin lines of the signal at its birth, travelling outward with the rows. */
    private fun addFamily(scene: GlitchScene) {
        val born = scene.familyHeard
        if (born.isNaN()) return
        val age = scene.fields.heard - born
        for (line in 0 until FAMILY_LINES) {
            val at = age - line * FAMILY_STEP
            if (at < 0.0 || at > span) continue
            for (upper in BOTH) {
                val tracks = if (upper) tracksUp else tracksDown
                val inner = ((at / span) * tracks * spacing).roundToInt().toFloat()
                // The line sits in the dark row at the edge of a track slot.
                val y = if (upper) centreTop - inner - spacing else centreBottom + inner + spacing - 1f
                if (y < 0f || y >= height || (y >= centreTop && y < centreBottom)) continue
                val offset = if (upper) GROUPS else 0
                var start = -1
                for (group in 0..GROUPS) {
                    val on = group < GROUPS && scene.family[offset + group] >= THRESHOLD
                    if (on && start < 0) start = group
                    if (!on && start >= 0) {
                        picture.bar(start * width / GROUPS, group * width / GROUPS, y, y + 1f, bright, bright)
                        start = -1
                    }
                }
            }
        }
    }

    /** Fills the view: the ground, the fields, the black centre band, then the trace on top. */
    fun DrawScope.drawPicture(scene: GlitchScene, lowHit: Float) {
        drawRect(ground)
        drawMesh(picture)
        drawRect(ground, Offset(0f, centreTop), Size(width, centreBottom - centreTop))
        drawEcho(scene.lateEcho, scene.points, -1f, redEcho, lowHit)
        drawEcho(scene.echo, scene.points, 1f, cyan, lowHit)
        val count = scene.points
        // A curve through the midpoints of the few trace points, so the line reads as one smooth shape.
        path.reset()
        bins.fill(0f)
        var lastX = 0f
        var lastY = 0f
        val step = width / (count - 1f)
        for (point in 0 until count) {
            val x = point * step
            val y = traceY(scene.trace[point])
            when (point) {
                0 -> path.moveTo(x, y)
                count - 1 -> path.lineTo(x, y)
                else -> {
                    val nextY = traceY(scene.trace[point + 1])
                    path.quadraticTo(x, y, x + step * 0.5f, (y + nextY) * 0.5f)
                }
            }
            if (point > 0) {
                val bin = ((x + lastX) * 0.5f / width * LIGHT_BINS).toInt().coerceIn(0, LIGHT_BINS - 1)
                bins[bin] += sqrt((x - lastX) * (x - lastX) + (y - lastY) * (y - lastY))
            }
            lastX = x
            lastY = y
        }
        val thin = (base / TRACE_DIVISOR).coerceIn(1f, 2f)
        val wanted = ((thin * (1f + TRACE_HIT * lowHit)) * 10f).roundToInt() / 10f
        if (abs(stroke.width - wanted) > 0.01f) stroke = Stroke(wanted, cap = StrokeCap.Butt, join = StrokeJoin.Round)
        // Flash safe: the trace's light in its densest strip, spread over one flash cell, stays under
        // CELL_LIGHT. Alpha works on sRGB values, so the linear share is turned back with gamma 2.2.
        val densest = bins.max() / (width / LIGHT_BINS)
        val share = densest * wanted / max(1f, height / FLASH_ROWS)
        val linear = min(1f, CELL_LIGHT / max(share, 1e-3f))
        drawPath(path, traceColour, alpha = linear.pow(1f / 2.2f), style = stroke)
    }

    /** A dim copy of the trace that hangs behind it. A low hit pulls it to the [side], as a slipped colour does. */
    private fun DrawScope.drawEcho(values: FloatArray, count: Int, side: Float, argb: Int, lowHit: Float) {
        val step = width / (count - 1f)
        val slip = side * base * ECHO_SLIP * lowHit
        path.reset()
        path.moveTo(slip, traceY(values[0]))
        for (point in 1 until count - 1) {
            path.quadraticTo(point * step + slip, traceY(values[point]), (point + 0.5f) * step + slip, (traceY(values[point]) + traceY(values[point + 1])) * 0.5f)
        }
        path.lineTo(width + slip, traceY(values[count - 1]))
        drawPath(path, Color(argb), alpha = ECHO_LIGHT, style = echoStroke)
    }

    /** Works out the colours for [palette] at [light], once per change. */
    fun prepare(palette: VizPalette, light: Float) {
        if (palette === coloursFor && light == coloursLight) return
        coloursFor = palette
        coloursLight = light
        val own = palette.ownShare
        val groundBase = ownOr(own, { DIRTY_BLACK }, { mixed(DIRTY_BLACK, palette.background, 0.35f) })
        val markBase = ownOr(own, { ACID }, { redSafe(mixed(palette.mid, palette.high, 0.35f)) })
        val carrierBase = ownOr(own, { OLIVE }, { mixed(groundBase, markBase, 0.22f) })
        val brightBase = ownOr(own, { PAPER_WHITE }, { redSafe(mixed(palette.high, Color.White, 0.5f)) })
        val traceBase = ownOr(own, { PAPER_WHITE }, { mixed(palette.cap, Color.White, 0.65f) })
        ground = lit(groundBase, light)
        groundArgb = ground.toArgb()
        carrier = lit(carrierBase, light).toArgb()
        mark = lit(markBase, light).toArgb()
        bright = lit(brightBase, light).toArgb()
        warm = lit(ownOr(own, { WARM }, { mixed(carrierBase, markBase, 0.55f) }), light).toArgb()
        red = lit(TEAR_RED, light).toArgb()
        // The echo is long, so its red stays under the share that counts as saturated.
        redEcho = lit(redSafe(TEAR_RED, ECHO_RED), light).toArgb()
        cyan = lit(mixed(DIRTY_BLACK, REGISTRATION, 0.45f), light).toArgb()
        swell = lit(mixed(groundBase, markBase, SWELL_MIX), light).toArgb()
        traceColour = lit(traceBase, light)
    }

    internal companion object {
        // The look: dirty black, olive carrier, acid yellow signal and a warm white trace.
        val DIRTY_BLACK = Color(0xFF090908)
        val OLIVE = Color(0xFF383927)
        val ACID = Color(0xFFF7F207)
        val PAPER_WHITE = Color(0xFFFFFCF1)

        /** The signal at half strength. */
        val WARM = Color(0xFFA8920A)

        /** The warm red of the cut and the cool registration line, shown only in a tear's gap. */
        val TEAR_RED = Color(0xFFD9402B)
        val REGISTRATION = Color(0xFF6FD6E8)

        /** A 16:9 view's height over its width. */
        const val REFERENCE_ASPECT = 0.5625f
        const val REFERENCE_HEIGHT = 234f

        /** Half the centre band, and the trace's reach for a full-scale sample, as shares of the base. */
        const val CENTRE_HALF = 0.16f
        const val TRACE_REACH = 0.135f

        /** The track pitch at the reference size, in pixels. 26 or 27 tracks a field there. */
        const val PITCH = 2.9f

        /** Heard seconds the fields cover across their tracks in a wide and a tall view, and the most. */
        const val SPAN_WIDE = 1.8f
        const val SPAN_TALL = 1.25f
        const val MOST_SPAN = 2.4f

        /** The level a mark needs, how far the threshold drifts with the row, and over how many rows. */
        const val THRESHOLD = 0.3f
        const val TRACKING_DRIFT = 0.09f
        const val DRIFT_ROWS = 5.0
        const val DRIFT_SEED = 41

        /** The notches of the inner tracks. */
        const val NOTCH_TRACKS = 3
        const val NOTCHES = 3
        const val NOTCH_WIDTH = 0.015f
        const val NOTCH_DEPTH = 0.45f
        const val NOTCH_ROWS = 4.0
        const val NOTCH_DRIFT = 0.002
        const val NOTCH_SEED = 77

        /** The seeded gaps: the most on a track, their widest share of the width, and the fewest rows that share them. */
        const val MOST_GAPS = 12
        const val GAP_WIDTH = 0.012f
        const val GAP_ROWS_LEAST = 0.5
        const val GOLDEN = 0.6180339887498949
        const val GAP_SEED = 913

        /** The carrier's share of a slot, the least mark's share, and the level range a mark grows over. */
        const val CARRIER_SHARE = 0.25f
        const val LEAST_SHARE = 0.25f
        const val MARK_RANGE = 0.42f

        /** The least dark line between two full tracks, in pixels: a thin line of part coverage. */
        const val SEPARATOR = 0.45f

        /** A mark this far over its threshold takes some of the white. */
        const val BRIGHT_FROM = 0.42f
        const val BRIGHT_FULL = 0.68f
        const val BRIGHT_MIX = 0.45f

        /** A partial row lighter than this is not drawn. */
        const val PART_LEAST = 0.08f

        /** The slanted cut: x / W = CUT_AT + CUT_SLANT (0.5 - y / H). */
        const val CUT_AT = 0.68f
        const val CUT_SLANT = 0.24f

        /** Under reduced motion a tear is local registration only. */
        const val CALM_TEAR = 0.35f

        /** Each coloured edge of a tear is at most this share of the shorter side. */
        const val EDGE = 0.0069f

        /** The trace is base / 180 wide, 1 to 2 pixels, and a low hit adds up to 0.8 of that. */
        const val TRACE_DIVISOR = 180f
        const val TRACE_HIT = 0.8f

        /** How bright an echo of the trace is, and how far a full low hit slips it, as a share of the base. */
        const val ECHO_LIGHT = 0.55f

        /** The most of its light that the red echo holds in red. */
        const val ECHO_RED = 0.65f
        const val ECHO_SLIP = 0.03f

        /**
         * The trace's light is checked in [LIGHT_BINS] strips across and against a cell [FLASH_ROWS]
         * rows of the view tall, the grid of the flash measure. [CELL_LIGHT] is the most linear light
         * the trace may give one cell, under the 0.10 step that counts as a flash.
         */
        const val LIGHT_BINS = 16

        /** A full low hit swells this many of the newest tracks of each field, in a glow this far toward the mark. */
        const val SWELL_TRACKS = 6f
        const val SWELL_MIX = 0.3f

        /** How far toward the bright colour the torn piece goes at the largest shift; it falls as the root of the shift. */
        const val TORN_LIFT = 0.45f

        /** The share of a tear's shift that shows as the dark gap at the cut. */
        const val TEAR_GAP = 0.3f
        const val FLASH_ROWS = 9f
        const val CELL_LIGHT = 0.08f

        const val FAMILY_LINES = 3
        const val FAMILY_STEP = 0.15

        const val SAMPLE_PX = 2f
        const val MIN_SAMPLES = 64
        const val MOST_SAMPLES = 512

        const val MOST_VERTICES = 32_000
        const val MOST_INDICES = 48_000

        val BOTH = booleanArrayOf(true, false)

        fun mixed(a: Color, b: Color, t: Float): Color =
            Color(a.red + (b.red - a.red) * t, a.green + (b.green - a.green) * t, a.blue + (b.blue - a.blue) * t)

        fun lit(colour: Color, light: Float): Color =
            Color(colour.red * light, colour.green * light, colour.blue * light)

        fun mixArgb(a: Int, b: Int, t: Float): Int {
            fun channel(shift: Int): Int {
                val x = (a ushr shift) and 0xFF
                val y = (b ushr shift) and 0xFF
                return (x + (y - x) * t.coerceIn(0f, 1f)).roundToInt().coerceIn(0, 255)
            }
            return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
        }

        private fun wrapInt(value: Int, modulo: Int): Int = ((value % modulo) + modulo) % modulo
    }
}
