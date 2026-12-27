package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kitecanvas.vector.KitePath
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Reads the `d` attribute of an SVG path, with every command of SVG 1.1.
 *
 * @throws IllegalArgumentException if [data] is not a path.
 */
internal fun parsePathData(data: String): KitePath = PathData(data).read()

private class PathData(private val text: String) {
    private val path = KitePath.Builder()
    private var at = 0
    private var x = 0.0
    private var y = 0.0
    private var startX = 0.0
    private var startY = 0.0

    /** The last control point, for a smooth curve after a curve of the same kind. */
    private var controlX = 0.0
    private var controlY = 0.0
    private var before = ' '

    fun read(): KitePath {
        skipSpace()
        require(at < text.length) { "an icon needs a path, got an empty text" }
        require(text[at] == 'M' || text[at] == 'm') { "a path starts with M or m, got '${text[at]}'" }
        while (at < text.length) {
            val command = text[at]
            require(command in "MmLlHhVvCcSsQqTtAaZz") { "the path has no command at place $at, got '$command'" }
            at++
            if (command == 'Z' || command == 'z') close() else runs(command)
            skipSpace()
        }
        return path.build()
    }

    private fun close() {
        path.close()
        x = startX
        y = startY
        before = 'Z'
    }

    /** One command with every set of numbers after it. */
    private fun runs(command: Char) {
        var next = command
        do {
            run(next)
            // More points after a move are lines.
            if (next == 'M') next = 'L' else if (next == 'm') next = 'l'
        } while (hasNumber())
    }

    private fun run(command: Char) {
        val fromX = if (command.isLowerCase()) x else 0.0
        val fromY = if (command.isLowerCase()) y else 0.0
        val kind = command.uppercaseChar()
        // A subpath that starts right after a close has no move of its own.
        if (before == 'Z' && kind != 'M') path.moveTo(x, y)
        when (kind) {
            'M' -> {
                x = fromX + number()
                y = fromY + number()
                startX = x
                startY = y
                path.moveTo(x, y)
            }
            'L' -> line(fromX + number(), fromY + number())
            'H' -> line(fromX + number(), y)
            'V' -> line(x, fromY + number())
            'C' -> curve(fromX + number(), fromY + number(), fromX + number(), fromY + number(), fromX + number(), fromY + number())
            'S' -> {
                val smooth = before == 'C' || before == 'S'
                curve(
                    if (smooth) 2 * x - controlX else x, if (smooth) 2 * y - controlY else y,
                    fromX + number(), fromY + number(), fromX + number(), fromY + number(),
                )
            }
            'Q' -> quad(fromX + number(), fromY + number(), fromX + number(), fromY + number())
            'T' -> {
                val smooth = before == 'Q' || before == 'T'
                quad(if (smooth) 2 * x - controlX else x, if (smooth) 2 * y - controlY else y, fromX + number(), fromY + number())
            }
            'A' -> arc(number(), number(), number(), flag(), flag(), fromX + number(), fromY + number())
        }
        before = kind
    }

    private fun line(toX: Double, toY: Double) {
        path.lineTo(toX, toY)
        x = toX
        y = toY
    }

    private fun curve(x1: Double, y1: Double, x2: Double, y2: Double, toX: Double, toY: Double) {
        path.curveTo(x1, y1, x2, y2, toX, toY)
        controlX = x2
        controlY = y2
        x = toX
        y = toY
    }

    private fun quad(x1: Double, y1: Double, toX: Double, toY: Double) {
        path.quadTo(x1, y1, toX, toY)
        controlX = x1
        controlY = y1
        x = toX
        y = toY
    }

    /** An arc between two points, as section F.6 of SVG 1.1 finds its centre, drawn as curves of a quarter turn or less. */
    private fun arc(radiusX: Double, radiusY: Double, turned: Double, large: Boolean, sweep: Boolean, toX: Double, toY: Double) {
        var rx = abs(radiusX)
        var ry = abs(radiusY)
        if (x == toX && y == toY) return
        if (rx == 0.0 || ry == 0.0) return line(toX, toY)
        val cosine = cos(turned * PI / 180)
        val sine = sin(turned * PI / 180)
        val halfX = (x - toX) / 2
        val halfY = (y - toY) / 2
        val px = cosine * halfX + sine * halfY
        val py = -sine * halfX + cosine * halfY
        val stretch = px * px / (rx * rx) + py * py / (ry * ry)
        if (stretch > 1) {
            rx *= sqrt(stretch)
            ry *= sqrt(stretch)
        }
        val below = rx * rx * py * py + ry * ry * px * px
        val share = sqrt(((rx * rx * ry * ry - below) / below).coerceAtLeast(0.0)) * if (large == sweep) -1 else 1
        val cx = share * rx * py / ry
        val cy = -share * ry * px / rx
        val centreX = cosine * cx - sine * cy + (x + toX) / 2
        val centreY = sine * cx + cosine * cy + (y + toY) / 2
        val start = angle(1.0, 0.0, (px - cx) / rx, (py - cy) / ry)
        var span = angle((px - cx) / rx, (py - cy) / ry, (-px - cx) / rx, (-py - cy) / ry)
        if (!sweep && span > 0) span -= 2 * PI
        if (sweep && span < 0) span += 2 * PI
        val pieces = ceil(abs(span) / (PI / 2) - 1e-9).toInt().coerceAtLeast(1)
        val step = span / pieces
        val reach = 4.0 / 3 * tan(step / 4)
        fun placeX(u: Double, v: Double) = centreX + cosine * rx * u - sine * ry * v
        fun placeY(u: Double, v: Double) = centreY + sine * rx * u + cosine * ry * v
        for (piece in 0 until pieces) {
            val a = start + piece * step
            val b = a + step
            val u1 = cos(a) - reach * sin(a)
            val v1 = sin(a) + reach * cos(a)
            val u2 = cos(b) + reach * sin(b)
            val v2 = sin(b) - reach * cos(b)
            val last = piece == pieces - 1
            path.curveTo(
                placeX(u1, v1), placeY(u1, v1), placeX(u2, v2), placeY(u2, v2),
                if (last) toX else placeX(cos(b), sin(b)), if (last) toY else placeY(cos(b), sin(b)),
            )
        }
        x = toX
        y = toY
    }

    private fun angle(ux: Double, uy: Double, vx: Double, vy: Double): Double {
        val size = sqrt((ux * ux + uy * uy) * (vx * vx + vy * vy))
        val turn = acos(((ux * vx + uy * vy) / size).coerceIn(-1.0, 1.0))
        return if (ux * vy - uy * vx < 0) -turn else turn
    }

    private fun skipSpace() {
        while (at < text.length && (text[at].isWhitespace() || text[at] == ',')) at++
    }

    private fun hasNumber(): Boolean {
        skipSpace()
        return at < text.length && (text[at].isAsciiDigit() || text[at] in "+-.")
    }

    /** The flags of an arc are one digit each and may stand with no space after them. */
    private fun flag(): Boolean {
        skipSpace()
        val digit = text.getOrNull(at)
        require(digit == '0' || digit == '1') { "an arc needs a flag of 0 or 1 at place $at" }
        at++
        return digit == '1'
    }

    private fun number(): Double {
        require(hasNumber()) { "the path needs a number at place $at" }
        val from = at
        if (text[at] == '+' || text[at] == '-') at++
        while (at < text.length && text[at].isAsciiDigit()) at++
        if (at < text.length && text[at] == '.') {
            at++
            while (at < text.length && text[at].isAsciiDigit()) at++
        }
        if (at < text.length && (text[at] == 'e' || text[at] == 'E')) {
            var end = at + 1
            if (end < text.length && (text[end] == '+' || text[end] == '-')) end++
            if (end < text.length && text[end].isAsciiDigit()) {
                while (end < text.length && text[end].isAsciiDigit()) end++
                at = end
            }
        }
        return requireNotNull(text.substring(from, at).toDoubleOrNull()?.takeIf { it.isFinite() }) {
            "the path has a broken number at place $from"
        }
    }

    private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'
}
