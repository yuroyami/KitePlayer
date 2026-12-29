package io.github.yuroyami.kiteplayer.internal

import kotlin.math.abs

/** What black bars take from each side of a picture, as shares of its width and height (#1649). */
internal data class BarShares(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val isEmpty: Boolean get() = left == 0f && top == 0f && right == 0f && bottom == 0f

    companion object {
        val None = BarShares(0f, 0f, 0f, 0f)
    }
}

/**
 * Finds the black bars that are part of a film's picture (#1649), from two small copies of each picture that it is given:
 * one with every row of the picture and a few points of each, and one with every column.
 *
 * A dark scene must never be cut. So a picture counts only when most of what lies between its bars is lit, a bar must end in
 * a straight edge, and several pictures in a row must agree. Bars of different width at two opposite sides, bars at all four
 * sides and very wide bars need more pictures, because a dark sky, a logo or a title on black look like them. Light in a part
 * that is cut away brings that part back with the next picture.
 */
internal class BlackBars {
    /** What to cut now. */
    var bars: BarShares = BarShares.None
        private set

    private var agreed: BarShares? = null
    private var pictures = 0

    /** No side is cut further before this many more pictures, after words stood in a bar. */
    private var pause = 0

    fun reset() {
        bars = BarShares.None
        agreed = null
        pictures = 0
        pause = 0
    }

    /**
     * Takes one picture: [lines] with [lineCount] rows of [POINTS] points, and [stacks] with [stackCount] columns of [POINTS]
     * points, both as RGBA from the top left.
     */
    fun look(lines: ByteArray, lineCount: Int, stacks: ByteArray, stackCount: Int) {
        val rows = IntArray(lineCount) { row -> (0 until POINTS).count { lit(lines, (row * POINTS + it) * 4) } }
        val columns = IntArray(stackCount) { column -> (0 until POINTS).count { lit(stacks, (it * stackCount + column) * 4) } }
        val top = rows.indexOfFirst { it > 0 }
        val left = columns.indexOfFirst { it > 0 }
        // A black picture says nothing.
        if (top < 0 || left < 0) return
        val bottom = rows.indexOfLast { it > 0 }
        val right = columns.indexOfLast { it > 0 }
        val seen = BarShares(
            shareOf(left, stackCount), shareOf(top, lineCount),
            shareOf(stackCount - 1 - right, stackCount), shareOf(lineCount - 1 - bottom, lineCount),
        )
        if (pause > 0) pause--
        val whole = isWhole(rows, columns, left, top, right, bottom)
        if (seen.left < bars.left - NEAR || seen.top < bars.top - NEAR || seen.right < bars.right - NEAR || seen.bottom < bars.bottom - NEAR) {
            bars = within(BarShares(minOf(bars.left, seen.left), minOf(bars.top, seen.top), minOf(bars.right, seen.right), minOf(bars.bottom, seen.bottom)))
            agreed = null
            // Words in a bar come and go, and the picture must not jump with each of them.
            if (!whole) pause = PAUSE_AFTER_WORDS
        }
        if (!whole || pause > 0) return
        val before = agreed
        if (before != null && isNear(before, seen)) {
            agreed = BarShares(minOf(before.left, seen.left), minOf(before.top, seen.top), minOf(before.right, seen.right), minOf(before.bottom, seen.bottom))
            pictures++
        } else {
            agreed = seen
            pictures = 1
        }
        val now = within(agreed ?: return)
        val needed = picturesFor(now)
        if (needed != null && pictures >= needed) bars = now
    }

    /** True when most of what lies between the bars is lit and every bar ends in a straight edge. */
    private fun isWhole(rows: IntArray, columns: IntArray, left: Int, top: Int, right: Int, bottom: Int): Boolean {
        // How many of the points of a row can lie between the side bars, and of a column between the other two.
        val across = POINTS * (right - left + 1f) / columns.size
        val down = POINTS * (bottom - top + 1f) / rows.size
        var litRows = 0
        for (row in top..bottom) litRows += rows[row]
        if (litRows < LIT_SHARE * across * (bottom - top + 1)) return false
        fun isStraight(counts: IntArray, edge: Int, inwards: Int, most: Float): Boolean {
            val steps = maxOf(2, counts.size / 60)
            return (0 until steps).any { counts.getOrElse(edge + it * inwards) { 0 } >= EDGE_SHARE * most }
        }
        return (top == 0 || isStraight(rows, top, 1, across)) && (bottom == rows.size - 1 || isStraight(rows, bottom, -1, across)) &&
            (left == 0 || isStraight(columns, left, 1, down)) && (right == columns.size - 1 || isStraight(columns, right, -1, down))
    }

    /** How many pictures must agree before [cut], or null for one that no film has. */
    private fun picturesFor(cut: BarShares): Int? {
        val across = cut.left + cut.right
        val down = cut.top + cut.bottom
        if (across > MOST || down > MOST) return null
        val isEven = abs(cut.left - cut.right) <= EVEN && abs(cut.top - cut.bottom) <= EVEN
        val isUsual = across <= USUAL && down <= USUAL
        return when {
            !isUsual && across > 0f && down > 0f -> null
            !isEven || !isUsual -> UNUSUAL_PICTURES
            across > 0f && down > 0f -> FOUR_SIDED_PICTURES
            else -> PICTURES
        }
    }

    private fun isNear(a: BarShares, b: BarShares): Boolean =
        abs(a.left - b.left) <= NEAR && abs(a.top - b.top) <= NEAR && abs(a.right - b.right) <= NEAR && abs(a.bottom - b.bottom) <= NEAR

    /** [cut] without the sides too thin to matter. */
    private fun within(cut: BarShares): BarShares {
        fun side(share: Float) = if (share < THIN) 0f else share
        return BarShares(side(cut.left), side(cut.top), side(cut.right), side(cut.bottom))
    }

    private fun shareOf(points: Int, of: Int): Float = points.toFloat() / of

    /** Above the noise that compression leaves in a black bar. */
    private fun lit(rgba: ByteArray, at: Int): Boolean {
        val r = rgba[at].toInt() and 0xFF
        val g = rgba[at + 1].toInt() and 0xFF
        val b = rgba[at + 2].toInt() and 0xFF
        return r * 54 + g * 183 + b * 19 > 24 * 256 || maxOf(r, g, b) > 48
    }

    companion object {
        /** How many points a row or a column is judged by. */
        const val POINTS: Int = 16

        /** How long lies between two pictures. Four of them agree in less than a second. */
        const val INTERVAL_NANOS: Long = 200_000_000L

        private const val PICTURES = 4
        private const val FOUR_SIDED_PICTURES = 15
        private const val UNUSUAL_PICTURES = 25
        private const val PAUSE_AFTER_WORDS = 150

        private const val LIT_SHARE = 0.6f
        private const val EDGE_SHARE = 0.6f

        /** Two edges this near each other are one. */
        private const val NEAR = 0.006f
        private const val EVEN = 0.015f
        private const val THIN = 0.01f

        /** The widest film, 2.76 to 1, in a 16 to 9 picture takes 0.36. */
        private const val USUAL = 0.4f

        /** An upright phone film in a 16 to 9 picture takes 0.68. */
        private const val MOST = 0.72f
    }
}
