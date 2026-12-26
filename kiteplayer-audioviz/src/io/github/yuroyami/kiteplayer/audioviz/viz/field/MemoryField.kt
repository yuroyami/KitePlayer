package io.github.yuroyami.kiteplayer.audioviz.viz.field

import io.github.yuroyami.kiteplayer.audioviz.viz.PixelImage
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderProgram
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A small grid of ink that a flow carries, fades, and that the signal is written into every frame.
 *
 * This is the memory of a drawing: the last seconds of sound as shape, transported through space.
 * Each cell keeps how much ink it holds and how old that ink is. A frame advects the grid along a
 * [Flow] with one bilinear read per cell, as Marble's tray does, fades it by a half life, and then
 * the drawing writes lines, discs and rings into it. The grid goes to the shader as one picture, ink
 * in red and age in green, and the shader reads it sharp with `fieldAt`, `fieldSlope` and `isoLine`.
 *
 * Positions are centred units: 0,0 is the middle and one unit is half the screen height. y points
 * down the screen, as `centred()` in the shader header does: y = -1 is the top edge and the first
 * row of the picture. The grid covers the whole screen, [rows] cells tall and as many columns as the
 * aspect ratio asks for, so a cell is square on any screen. A screen so wide that the columns would
 * pass [MOST_COLUMNS] gets fewer rows instead, so the ink still lands where it was put (#1464).
 */
internal class MemoryField(rows: Int = 108, private val withExtra: Boolean = false) {
    private val fullRows = rows
    var rows: Int = rows
        private set
    var columns: Int = (rows * 16 / 9)
        private set
    var aspect: Float = 16f / 9f
        private set

    /** Seconds for the ink to fade to half. */
    var halfLife: Float = 1f

    /** Reads the ink with a cubic when a flow carries it, so thin layers stay apart. It costs more per cell. */
    var sharp: Boolean = false

    private var ink = FloatArray(columns * rows)
    private var age = FloatArray(columns * rows)
    private var spareInk = FloatArray(columns * rows)
    private var spareAge = FloatArray(columns * rows)

    /**
     * A third channel carried with the ink and faded with it, or null, such as the lace of [LaceReaction].
     * It goes to the shader in the blue channel.
     */
    var extra: FloatArray? = if (withExtra) FloatArray(columns * rows) else null
        private set
    private var spareExtra: FloatArray? = if (withExtra) FloatArray(columns * rows) else null
    /** What the picture shows of the ink when its flicker is held, or null when it shows the ink as it is. */
    private var steady: SteadyInk? = null
    private var texture = PixelImage(columns, rows)
    private val flowOut = FloatArray(2)
    private var dirty = true

    /**
     * Sets the grid for a screen of this width over height. A change reads the old grid into the new
     * one, so a screen whose size animates keeps its ink (#1464).
     */
    fun size(aspect: Float) {
        if (aspect == this.aspect || !(aspect > 0f)) return
        val oldRows = rows
        val oldColumns = columns
        val oldAspect = this.aspect
        val oldInk = ink
        val oldAge = age
        val oldExtra = extra
        rows = fullRows.coerceAtMost((MOST_COLUMNS / aspect).toInt()).coerceAtLeast(2)
        columns = (rows * aspect).roundToInt().coerceIn(LEAST_COLUMNS, MOST_COLUMNS)
        this.aspect = aspect
        ink = FloatArray(columns * rows)
        age = FloatArray(columns * rows)
        spareInk = FloatArray(columns * rows)
        spareAge = FloatArray(columns * rows)
        if (withExtra) {
            extra = FloatArray(columns * rows)
            spareExtra = FloatArray(columns * rows)
        }
        for (row in 0 until rows) {
            val fromY = (yOf(row) + 1f) * oldRows * 0.5f
            for (column in 0 until columns) {
                val fromX = (xOf(column) + oldAspect) * oldRows * 0.5f
                // A part of the screen that the old grid did not cover starts empty.
                if (fromX < 0f || fromX > oldColumns) continue
                val cell = row * columns + column
                ink[cell] = sample(oldInk, fromX, fromY, oldColumns, oldRows)
                age[cell] = sample(oldAge, fromX, fromY, oldColumns, oldRows)
                extra?.let { new -> oldExtra?.let { new[cell] = sample(it, fromX, fromY, oldColumns, oldRows) } }
            }
        }
        texture = PixelImage(columns, rows)
        if (steady != null) steady = SteadyInk(ink.copyOf(), age.copyOf(), columns)
        dirty = true
    }

    /**
     * Works out the ink with a limit on how often a cell may go dark, so ink that streams past never
     * flickers. Call it once a step, after the ink is written. The shader reads the result as the extra
     * channel, and the ink itself does not change. A field with an extra channel of its own cannot use it.
     */
    fun settle(heardSeconds: Float) {
        check(!withExtra) { "The extra channel is taken" }
        if (heardSeconds <= 0f) return
        val held = steady ?: SteadyInk(ink.copyOf(), age.copyOf(), columns).also { steady = it }
        held.follow(ink, age, heardSeconds)
        dirty = true
    }

    /** Carries the ink, its age and the extra channel along [flow] for [heardSeconds], and fades them. Nothing happens for zero. */
    fun advance(flow: Flow, heardSeconds: Float) {
        if (heardSeconds <= 0f) return
        val keep = 2f.pow(-heardSeconds / max(halfLife, 0.01f))
        val cellsPerUnit = rows * 0.5f
        val extraNow = extra
        val extraNext = spareExtra
        for (row in 0 until rows) {
            val y = (row + 0.5f) / cellsPerUnit - 1f
            for (column in 0 until columns) {
                val x = (column + 0.5f) / cellsPerUnit - aspect
                flow.at(x, y, aspect, flowOut)
                // Where this cell's ink was a step ago, in cells, clamped so a wild flow cannot read nowhere.
                val backX = (column + 0.5f - flowOut[0] * heardSeconds * cellsPerUnit)
                val backY = (row + 0.5f - flowOut[1] * heardSeconds * cellsPerUnit)
                val cell = row * columns + column
                spareInk[cell] = (if (sharp) sampleSharp(ink, backX, backY) else sample(ink, backX, backY)) * keep
                spareAge[cell] = sample(age, backX, backY) + heardSeconds
                if (extraNow != null && extraNext != null) extraNext[cell] = sample(extraNow, backX, backY) * keep
            }
        }
        swap()
        dirty = true
    }

    /** The spare set becomes the field, and the field becomes the spare set. */
    private fun swap() {
        val oldInk = ink
        ink = spareInk
        spareInk = oldInk
        val oldAge = age
        age = spareAge
        spareAge = oldAge
        val oldExtra = extra
        extra = spareExtra
        spareExtra = oldExtra
    }

    /** A polyline of [count] points, [width] cells wide, inked at [ink] with an age of zero. */
    fun line(xs: FloatArray, ys: FloatArray, count: Int, width: Float, ink: Float) {
        for (i in 0 until count - 1) {
            segment(xs[i], ys[i], xs[i + 1], ys[i + 1], width, ink)
        }
    }

    /** A filled disc of [radius] units. */
    fun disc(x: Float, y: Float, radius: Float, ink: Float) {
        splat(toCellX(x), toCellY(y), radius * rows * 0.5f, ink)
    }

    /** A ring of [radius] units and [width] cells, drawn as 96 short segments. */
    fun ring(x: Float, y: Float, radius: Float, width: Float, ink: Float) {
        var px = x + radius
        var py = y
        for (i in 1..96) {
            val a = i / 96f * 6.2831855f
            val nx = x + radius * kotlin.math.cos(a)
            val ny = y + radius * kotlin.math.sin(a)
            segment(px, py, nx, ny, width, ink)
            px = nx; py = ny
        }
    }

    /**
     * A drop of [ink], [radius] centred units across, at [x], [y], the way paint lands on a marbling
     * tray: every point outside the drop moves outward to the square root of its distance squared plus
     * the radius squared, so the old ink closes into rings round the new drop and keeps its area. The
     * drop's own ink is new, with an age of zero, and the extra channel is cleared inside it.
     */
    fun drop(x: Float, y: Float, radius: Float, ink: Float) {
        val cx = toCellX(x)
        val cy = toCellY(y)
        val r = radius * rows * 0.5f
        val squared = r * r
        val extraNow = extra
        val extraNext = spareExtra
        for (row in 0 until rows) {
            for (column in 0 until columns) {
                val cell = row * columns + column
                val dx = column + 0.5f - cx
                val dy = row + 0.5f - cy
                val distance = sqrt(dx * dx + dy * dy)
                if (distance > 1e-4f && distance * distance > squared) {
                    val shrink = sqrt(1f - squared / (distance * distance))
                    val fromX = cx + dx * shrink
                    val fromY = cy + dy * shrink
                    spareInk[cell] = sample(this.ink, fromX, fromY)
                    spareAge[cell] = sample(age, fromX, fromY)
                    if (extraNow != null && extraNext != null) extraNext[cell] = sample(extraNow, fromX, fromY)
                } else {
                    spareInk[cell] = 0f
                    spareAge[cell] = 0f
                    if (extraNext != null) extraNext[cell] = 0f
                }
                // New ink fills the drop, blended across its edge cell so the circle stays round.
                val inside = (r - distance + 0.5f).coerceIn(0f, 1f)
                if (inside > 0f) {
                    spareInk[cell] += (ink - spareInk[cell]) * inside
                    spareAge[cell] *= 1f - inside
                    if (extraNext != null) extraNext[cell] *= 1f - inside
                }
            }
        }
        swap()
        dirty = true
    }

    /** The ink at a point, 0 to 1, read between cells. */
    fun inkAt(x: Float, y: Float): Float = sample(ink, toCellX(x), toCellY(y))

    /** The age of the ink at a point, in heard seconds. */
    fun ageAt(x: Float, y: Float): Float = sample(age, toCellX(x), toCellY(y))

    /** The extra channel at a point, or 0 for a field without one. */
    fun extraAt(x: Float, y: Float): Float {
        val values = extra ?: return 0f
        return sample(values, toCellX(x), toCellY(y))
    }

    /** Marks the field for upload after something other than the field wrote into it, such as a reaction. */
    fun markChanged() {
        dirty = true
    }

    /** The centred x of the middle of [column]. */
    fun xOf(column: Int): Float = (column + 0.5f) / (rows * 0.5f) - aspect

    /** The centred y of the middle of [row]; -1 is the top of the screen. */
    fun yOf(row: Int): Float = (row + 0.5f) / (rows * 0.5f) - 1f

    /** Uploads the grid when it changed and hands it to [program] as `uField` with `uFieldSize`. */
    fun bindTo(program: ShaderProgram) {
        if (dirty) {
            val age = steady?.age ?: age
            // The extra channel, or what the picture holds of the ink.
            val third = steady?.shown ?: extra
            for (cell in ink.indices) {
                val r = (ink[cell].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                val g = ((age[cell] / MOST_AGE).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                val b = ((third?.get(cell) ?: 0f).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                texture.pixels[cell] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
            }
            texture.upload()
            dirty = false
        }
        program.child("uField", texture.image)
        program.uniform("uFieldSize", columns.toFloat(), rows.toFloat())
    }

    /** Empties the grid. */
    fun clear() {
        ink.fill(0f)
        age.fill(0f)
        extra?.fill(0f)
        steady = null
        dirty = true
    }

    private fun toCellX(x: Float): Float = (x + aspect) * rows * 0.5f
    private fun toCellY(y: Float): Float = (y + 1f) * rows * 0.5f

    /** Walks a segment in half cell steps and splats a disc at each step, so a line has no gaps. */
    private fun segment(x0: Float, y0: Float, x1: Float, y1: Float, width: Float, ink: Float) {
        val ax = toCellX(x0); val ay = toCellY(y0)
        val bx = toCellX(x1); val by = toCellY(y1)
        val length = sqrt((bx - ax) * (bx - ax) + (by - ay) * (by - ay))
        val steps = max(1, (length * 2f).toInt())
        val radius = width * 0.5f
        for (s in 0..steps) {
            val t = s.toFloat() / steps
            splat(ax + (bx - ax) * t, ay + (by - ay) * t, radius, ink)
        }
    }

    /** Writes a soft disc, keeping whichever is more: the ink already there or the new ink. */
    private fun splat(cx: Float, cy: Float, radius: Float, value: Float) {
        val reach = radius + 1f
        val left = (cx - reach).toInt().coerceAtLeast(0)
        val right = (cx + reach).toInt().coerceAtMost(columns - 1)
        val top = (cy - reach).toInt().coerceAtLeast(0)
        val bottom = (cy + reach).toInt().coerceAtMost(rows - 1)
        for (row in top..bottom) {
            for (column in left..right) {
                val dx = column + 0.5f - cx
                val dy = row + 0.5f - cy
                val away = sqrt(dx * dx + dy * dy)
                // Full inside the radius, gone one cell past it.
                val cover = (radius + 1f - away).coerceIn(0f, 1f) * value
                if (cover <= 0f) continue
                val cell = row * columns + column
                if (cover > ink[cell]) {
                    ink[cell] = cover
                    age[cell] = 0f
                }
            }
        }
        dirty = true
    }

    private fun sample(field: FloatArray, x: Float, y: Float, columns: Int = this.columns, rows: Int = this.rows): Float {
        val px = (x - 0.5f).coerceIn(0f, columns - 1f)
        val py = (y - 0.5f).coerceIn(0f, rows - 1f)
        val left = px.toInt().coerceAtMost(columns - 2)
        val top = py.toInt().coerceAtMost(rows - 2)
        val tx = px - left
        val ty = py - top
        val a = top * columns + left
        return field[a] * (1f - tx) * (1f - ty) + field[a + 1] * tx * (1f - ty) +
            field[a + columns] * (1f - tx) * ty + field[a + columns + 1] * tx * ty
    }

    /** A Catmull-Rom read held between the four cells round the point, so it neither blurs nor rings. */
    private fun sampleSharp(field: FloatArray, x: Float, y: Float): Float {
        val px = x - 0.5f
        val py = y - 0.5f
        if (!(px >= 1f && py >= 1f && px < columns - 2f && py < rows - 2f)) return sample(field, x, y)
        val left = px.toInt()
        val top = py.toInt()
        val at = top * columns + left
        val a = field[at]
        val b = field[at + 1]
        val c = field[at + columns]
        val d = field[at + columns + 1]
        val low = min(min(a, b), min(c, d))
        val high = max(max(a, b), max(c, d))
        // Flat or empty water needs no better read.
        if (high - low < 0.004f) return a
        val tx = px - left
        val ty = py - top
        var sum = 0f
        for (row in -1..2) {
            val k = at + row * columns
            sum += cubic(field[k - 1], field[k], field[k + 1], field[k + 2], tx) * weight(row, ty)
        }
        return sum.coerceIn(low, high)
    }

    private fun cubic(a: Float, b: Float, c: Float, d: Float, t: Float): Float =
        b + 0.5f * t * (c - a + t * (2f * a - 5f * b + 4f * c - d + t * (3f * (b - c) + d - a)))

    private fun weight(row: Int, t: Float): Float = when (row) {
        -1 -> 0.5f * t * (-1f + t * (2f - t))
        0 -> 1f + 0.5f * t * t * (-5f + 3f * t)
        1 -> 0.5f * t * (1f + t * (4f - 3f * t))
        else -> 0.5f * t * t * (t - 1f)
    }

    companion object {
        /** Seconds of age the texture can carry. Older ink reads as this. */
        const val MOST_AGE = 8f

        /** The fewest columns, for a sliver of a view, and the most, for a very wide one. */
        private const val LEAST_COLUMNS = 8
        private const val MOST_COLUMNS = 256
    }
}
