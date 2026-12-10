package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.Survey.number
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The picture fills the screen under busy music, and still holds a shape under a quiet pad.
 *
 * The floors under the pad are lower than the ones under the drum loop on purpose. A quiet passage
 * that fills as much of the screen as a loud one can only do that by rescaling itself, which is
 * what the standard refuses: it hides how loud the music is. These floors say the picture is not
 * dead. Whether a loud passage looks louder is measured in the loud against quiet render of
 * `MappingQualificationTest`.
 *
 * The floors are survey-only aims, not part of the standard, so they mark a drawing in the table and
 * fail nothing. The verdict holds each drawing to its own committed reading (#1014).
 */
class DensityTest {

    init { useSkiaGraphics() }

    @Test
    fun everyPixelIsDoingSomething() {
        val ratchet = Ratchet("density")
        var aimed = 0
        println("density under the drum loop | the pad: ink, alive, edge, spread")
        for (row in Survey.rows) {
            val d = row.drums
            val p = row.pad
            for ((measure, value) in listOf(
                "ink" to d.ink, "alive" to d.alive, "edge" to d.edge, "spread" to d.spread,
                "pad-ink" to p.ink, "pad-alive" to p.alive, "pad-edge" to p.edge, "pad-spread" to p.spread,
            )) ratchet.read(row.name, measure, value)
            val problems = ArrayList<String>()
            if (d.ink < 0.85f) problems += "ink ${number(d.ink)}"
            if (d.alive < 0.97f) problems += "alive ${number(d.alive)}"
            if (d.edge < 0.45f) problems += "edge ${number(d.edge)}"
            if (d.spread < 0.45f) problems += "spread ${number(d.spread)}"
            if (p.ink < 0.3f) problems += "pad ink ${number(p.ink)}"
            if (p.alive < 0.6f) problems += "pad alive ${number(p.alive)}"
            if (p.edge < 0.25f) problems += "pad edge ${number(p.edge)}"
            if (p.spread < 0.3f) problems += "pad spread ${number(p.spread)}"
            println(
                "  ${row.name.padEnd(20)} ${number(d.ink)} ${number(d.alive)} ${number(d.edge)} ${number(d.spread)}  |" +
                    " ${number(p.ink)} ${number(p.alive)} ${number(p.edge)} ${number(p.spread)}" +
                    if (problems.isEmpty()) "" else "   << ${problems.joinToString()}",
            )
            if (problems.isEmpty()) aimed++
        }
        println("density: $aimed of ${Survey.rows.size} reach the survey's aims")
        val failures = ratchet.verdict()
        if (Survey.strict) assertTrue(failures.isEmpty(), "these leave more of the screen idle than they did:\n" + failures.joinToString("\n"))
    }
}
