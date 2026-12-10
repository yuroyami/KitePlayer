package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.Survey.number
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The picture does not settle into one recipe. Two long exposures eight seconds apart must put their
 * brightest third in different places and differ overall, which moving in place cannot do.
 *
 * The overlap and difference aims are the survey's own, not the standard's, so they mark a drawing
 * in the table and fail nothing. The verdict holds each drawing to its own committed reading (#1014).
 */
class ChangeTest {

    init { useSkiaGraphics() }

    @Test
    fun twoExposuresEightSecondsApartDiffer() {
        val ratchet = Ratchet("change")
        var aimed = 0
        println("change under the drum loop: exposure overlap, exposure difference")
        for (row in Survey.rows) {
            val d = row.drums
            ratchet.read(row.name, "overlap", d.changeOverlap, Ratchet.Better.Lower)
            ratchet.read(row.name, "difference", d.changeDiff)
            val problems = ArrayList<String>()
            if (d.changeOverlap > 0.5f) problems += "overlap ${number(d.changeOverlap)}"
            if (d.changeDiff < 0.06f) problems += "difference ${number(d.changeDiff)}"
            println(
                "  ${row.name.padEnd(20)} ${number(d.changeOverlap)} ${number(d.changeDiff)}" +
                    if (problems.isEmpty()) "" else "   << ${problems.joinToString()}",
            )
            if (problems.isEmpty()) aimed++
        }
        println("change: $aimed of ${Survey.rows.size} reach the survey's aims")
        val failures = ratchet.verdict()
        if (Survey.strict) assertTrue(failures.isEmpty(), "these change less than they did:\n" + failures.joinToString("\n"))
    }
}
