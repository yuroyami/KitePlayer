package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The survey baseline is read by suites that run once a week, so a mistake in it would surface a
 * week late. This reads it in the gate instead (#1014).
 */
class SurveyBaselineTest {

    init { useSkiaGraphics() }

    private val suites = setOf("density", "change", "motion", "recipe")
    /** The sources of the held-out music, which stand where the other suites name a drawing (#1255). */
    private val sources = setOf("groove", "slakh")
    private val checks = setOf(
        "anchors", "driver-injection", "mapping-silence", "mapping-loud", "mapping-held-tone",
        "mapping-late", "mood-lively", "mood-awake",
    )

    @Test
    fun theCommittedBaselineNamesEveryDrawingAndNothingElse() {
        val baseline = SurveyBaseline.parsed
        val drawings = VizCatalog.create().map { it.name }.toSet()
        for ((suite, _, drawing) in baseline.floors.keys) {
            if (suite == "corpus") {
                assertTrue(drawing in sources, "a corpus floor names the unknown source $drawing")
                continue
            }
            assertTrue(suite in suites, "a floor names the unknown suite $suite")
            assertTrue(drawing in drawings, "a floor names $drawing, which the catalogue does not have")
        }
        for (suite in suites) {
            for (drawing in drawings) {
                assertTrue(
                    baseline.floors.keys.any { it.first == suite && it.third == drawing },
                    "$drawing has no $suite floor: run ./scripts/audioviz-tests.sh baseline",
                )
            }
        }
        for (drawing in baseline.anchorless.keys) {
            assertTrue(drawing in drawings, "an anchorless line names $drawing, which the catalogue does not have")
            val anchors = baseline.floors[Triple("recipe", "anchors", drawing)]
            assertTrue(anchors == null || anchors == 0f, "$drawing is marked anchorless and declares $anchors anchors")
        }
        for ((check, drawing) in baseline.known.keys) {
            assertTrue(check in checks, "a known line names the unknown check $check")
            assertTrue(drawing in drawings, "a known line names $drawing, which the catalogue does not have")
        }
    }

    @Test
    fun aLineIsReadWhateverSpacesTheDrawingsNameHas() {
        val parsed = SurveyBaseline.parse(
            """
            # a comment
            floor motion pad-busy 0.08 Ocean Mist
            anchorless Night Drive: a reason: with a colon
            known mood-lively #12 Ocean Mist: x1.99
            """.trimIndent(),
        )
        assertEquals(0.08f, parsed.floors[Triple("motion", "pad-busy", "Ocean Mist")])
        assertEquals("a reason: with a colon", parsed.anchorless["Night Drive"])
        assertEquals(12, parsed.known["mood-lively" to "Ocean Mist"]?.issue)
    }

    @Test
    fun aBrokenLineStopsTheRead() {
        assertFailsWith<IllegalStateException> { SurveyBaseline.parse("floor motion busy Bars") }
        assertFailsWith<IllegalStateException> { SurveyBaseline.parse("floor motion busy x Bars") }
        assertFailsWith<IllegalStateException> { SurveyBaseline.parse("anchorless Bars") }
        assertFailsWith<IllegalStateException> { SurveyBaseline.parse("known mood-lively 12 Bars: x") }
        assertFailsWith<IllegalStateException> { SurveyBaseline.parse("floors motion busy 0.1 Bars") }
        assertFailsWith<IllegalStateException> {
            SurveyBaseline.parse("floor motion busy 0.1 Bars\nfloor motion busy 0.2 Bars")
        }
    }
}
