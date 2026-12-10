package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.Survey.number
import io.github.yuroyami.kiteplayer.audioviz.viz.VizEnergy
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Things cross the screen: much of it changes every 50 ms, blocks travel, and the actors go from edge to edge.
 *
 * Travel and crossing follow the drawing's anchors, so they mean nothing for a drawing that declares
 * none. Such a drawing fails unless `audioviz-survey-baseline.txt` marks it `anchorless` with a
 * reason, and only then are its travel and crossing left out (#1014).
 *
 * The aims below are the survey's own, not the standard's, so they mark a drawing in the table and
 * fail nothing. The verdict holds each drawing to its own committed reading.
 */
class ScreenMotionTest {

    init { useSkiaGraphics() }

    @Test
    fun thingsCrossTheScreen() {
        val ratchet = Ratchet("motion")
        val unanchored = LinkedHashMap<String, String>()
        var aimed = 0
        println("screen motion under the drum loop | the pad: busy, flow, flow p90, travel, crossing")
        for (row in Survey.rows) {
            val d = row.drums
            val p = row.pad
            val calm = row.bucket == VizEnergy.Calm
            val anchorless = SurveyBaseline.anchorless(row.name)
            if (!row.anchored && !anchorless) unanchored[row.name] = "declares no anchors and is not marked anchorless"
            val crossing = if (calm) d.crossingSlow else d.crossing
            ratchet.read(row.name, "busy", d.busy)
            ratchet.read(row.name, "flow", d.flow)
            ratchet.read(row.name, "flow-p90", d.flowP90)
            ratchet.read(row.name, "pad-busy", p.busy)
            ratchet.read(row.name, "pad-flow", p.flow)
            if (row.anchored) {
                ratchet.read(row.name, "travel", d.travel)
                ratchet.read(row.name, "crossing", crossing)
                ratchet.read(row.name, "pad-travel", p.travel)
                ratchet.read(row.name, "pad-crossing", p.crossing)
            }
            // A drawing only the director reaches for stays at one end of the scale: a calm one is
            // judged under the pad and a lively one under the drum loop. The mood test still makes
            // both answer the music.
            val own = row.name in DIRECTOR_ONLY
            val judgeDrums = !(own && calm)
            val judgePad = !(own && !calm)
            val judgeAnchors = row.anchored
            val problems = ArrayList<String>()
            if (judgeDrums && d.busy < if (calm) 0.35f else 0.5f) problems += "busy ${number(d.busy)}"
            if (judgeDrums && d.flow < if (calm) 0.3f else 0.5f) problems += "flow ${number(d.flow)}"
            if (judgeDrums && d.flowP90 < if (calm) 0.6f else 1f) problems += "flow p90 ${number(d.flowP90)}"
            if (judgeAnchors && judgeDrums && d.travel < if (calm) 0.2f else 0.5f) problems += "travel ${number(d.travel)}"
            if (judgeAnchors && judgeDrums && crossing < 0.75f) problems += "crossing ${number(crossing)}"
            if (judgePad && p.busy < if (calm) 0.06f else 0.1f) problems += "pad busy ${number(p.busy)}"
            if (judgePad && p.flow < 0.05f) problems += "pad flow ${number(p.flow)}"
            if (judgeAnchors && judgePad && p.travel < 0.1f) problems += "pad travel ${number(p.travel)}"
            if (judgeAnchors && judgePad && p.crossing < 0.5f) problems += "pad crossing ${number(p.crossing)}"
            val travel = if (row.anchored) "${number(d.travel)} ${number(crossing)}" else "  no anchors"
            val padTravel = if (row.anchored) "${number(p.travel)} ${number(p.crossing)}" else "  no anchors"
            println(
                "  ${row.name.padEnd(20)} ${number(d.busy)} ${number(d.flow)} ${number(d.flowP90)} $travel  |" +
                    " ${number(p.busy)} ${number(p.flow)} $padTravel  ${number(d.millis)} ms" +
                    if (problems.isEmpty()) "" else "   << ${problems.joinToString()}",
            )
            if (problems.isEmpty()) aimed++
        }
        println("screen motion: $aimed of ${Survey.rows.size} reach the survey's aims")
        val failures = SurveyBaseline.applyKnown("anchors", Survey.rows.map { it.name }, unanchored) + ratchet.verdict()
        if (Survey.strict) assertTrue(failures.isEmpty(), "these move less than they did:\n" + failures.joinToString("\n"))
    }
}

/** Drawings with a deliberate preference for either lively or quiet music. */
private val DIRECTOR_ONLY = emptySet<String>()
