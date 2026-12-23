package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.toArgb
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.ChoiceGene
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Gestures
import io.github.yuroyami.kiteplayer.audioviz.viz.lightFor
import kotlin.math.roundToInt

/** How many of something a choice gene asks for: [base] plus [step] for each option. */
internal fun ChoiceGene.count(base: Int, step: Int = 1): Int = base + step * value

/** A palette colour packed for a mesh. */
internal fun VizPalette.argb(position: Float, saturation: Float = 0.85f, value: Float = 1f, alpha: Float = 1f): Int =
    cycled(position, saturation, value, alpha.coerceIn(0f, 1f)).toArgb()

/**
 * The last few seconds of a row of values, such as the bands or a trace, so a drawing can show
 * where the music has been.
 *
 * Times are heard seconds, which stand still while the player is paused. A row is kept only when
 * at least a sixtieth of a heard second has passed since the last one, so 200 rows always reach
 * back more than three seconds, whatever the refresh rate.
 */
internal class History(private val rows: Int = 200) {
    private var width = 0
    private var data = FloatArray(0)
    private val times = DoubleArray(rows)
    private var newest = -1
    private var count = 0

    /** Stores [values] as the row for [time], heard seconds, unless the last row is too near in time. */
    fun push(values: FloatArray, time: Double) {
        if (values.isEmpty()) return
        if (count > 0 && width == values.size && time - times[newest] < MIN_GAP) return
        if (values.size != width) {
            width = values.size
            data = FloatArray(rows * width)
            newest = -1
            count = 0
        }
        newest = (newest + 1) % rows
        values.copyInto(data, newest * width)
        times[newest] = time
        if (count < rows) count++
    }

    /** The row stored about [ago] seconds back, or the oldest one kept. -1 while empty. */
    fun row(ago: Float): Int {
        if (count == 0) return -1
        // A microsecond of slack, so float steps that add up a hair past a whole second do not skip its row.
        val target = times[newest] - ago - 1e-6
        var row = newest
        for (step in 1 until count) {
            val older = (row - 1 + rows) % rows
            if (times[older] < target) break
            row = older
        }
        return row
    }

    /** The value at [position], 0 to 1 along [row], blending neighbours. */
    fun sample(row: Int, position: Float): Float {
        if (row < 0 || width == 0) return 0f
        val at = position.coerceIn(0f, 1f) * (width - 1)
        val index = at.toInt().coerceAtMost(width - 1)
        val next = (index + 1).coerceAtMost(width - 1)
        val share = at - index
        return data[row * width + index] * (1f - share) + data[row * width + next] * share
    }

    /** The newest row, -1 while empty. */
    val newestRow: Int get() = newest

    /** The row stored just before [row], or -1 when [row] is the oldest kept. */
    fun older(row: Int): Int {
        if (row < 0 || count == 0) return -1
        val oldest = (newest - count + 1 + rows) % rows
        return if (row == oldest) -1 else (row - 1 + rows) % rows
    }

    /** The time [row] was pushed with. */
    fun time(row: Int): Double = times[row]

    /** How far back the kept rows reach, in the units of the times they were pushed with. 0 while fewer than two. */
    fun span(): Double {
        if (count < 2) return 0.0
        val oldest = (newest - count + 1 + rows) % rows
        return times[newest] - times[oldest]
    }

    fun clear() {
        newest = -1
        count = 0
    }

    private companion object {
        /** A little under a sixtieth, so every frame of a 60 Hz screen is kept. */
        const val MIN_GAP = 0.0165
    }
}

/** The fractional part, so a share of the screen wraps round to the other side. */
internal fun wrap(value: Float): Float = value - kotlin.math.floor(value)

/** A bar from [foot] to [head] in pixels, coloured [low] at its foot and [high] at its head. */
internal fun TriangleMesh.bar(left: Float, right: Float, head: Float, foot: Float, high: Int, low: Int) {
    val a = vertex(left, head, high)
    val b = vertex(right, head, high)
    val c = vertex(right, foot, low)
    val d = vertex(left, foot, low)
    quad(a, b, c, d)
}

/**
 * How many things this frame's body transients should spawn, for a [base] count at full strength.
 *
 * The count follows how hard the hits were, so a quiet hit still shows and a hard one shows more.
 * A hit always spawns at least one thing, and several hits in one frame are capped together.
 */
internal fun Gestures.snareSpawn(base: Int): Int = spawn(base, snareAccent)

/** How many things this frame's high transients should spawn. See [snareSpawn]. */
internal fun Gestures.hatSpawn(base: Int): Int = spawn(base, hatAccent)

private fun spawn(base: Int, accent: Float): Int =
    if (accent <= 0f) 0 else (base * accent).roundToInt().coerceAtLeast(1)

/**
 * How much light the main parts give: a little under a calm pad, nearly all of it under drums.
 *
 * It follows how loud the music is, not how hard it pushes. Drive mixes in mood and density, which
 * are character rather than level, so a passage 12 dB down still read most of the way up on it and
 * the picture hid how loud the music was. Speed uses drive; light uses this.
 *
 * The floor is what the picture shows when nothing is playing, so it stays small.
 */
internal val VizRenderState.lift: Float get() = lightFor(frame.level) * lightScale
