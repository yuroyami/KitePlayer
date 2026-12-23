package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.Generation
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The door to the analysis for an application without Compose (#1325). */
class AudioAnalysisTest {
    private val worker = ManualVizDispatcher()
    private val feed = AudioVizFeed(worker).apply { unwatchedOutputs = 0 }
    private val sessions = AudioVizSessions<String>(attach = { _, _ -> }, detach = { _, _ -> }, create = { feed })

    private var at: Long? = null
    private var rate = 1.0
    private var generation = Generation.Initial

    private fun analysis() = AudioAnalysis(sessions.acquire("player")) {
        HeardMoment(at, rate, generation)
    }

    private fun hear(fromMicros: Long, seconds: Float) = feed.hear(fromMicros, seconds, generation = generation, afterBlock = worker::runAll)

    @AfterTest
    fun close() {
        feed.close()
        worker.runAll()
    }

    @Test
    fun theLevelIsThatOfTheSoundHeardNow() {
        val analysis = analysis()
        assertNull(analysis.latest(), "nothing plays yet")
        hear(0L, 4f)
        at = 3_000_000L
        val now = assertNotNull(analysis.latest())
        assertEquals(assertNotNull(feed.timeline.interpolated(3_000_000L)).level, now.level)
        assertTrue(now.level > 0.1f, "the drum loop reads ${now.level}")
        assertTrue(now.ptsMicros in 2_990_000L..3_000_000L, "the reading is of ${now.ptsMicros}, not of the newest sound")
        assertTrue(now.scope.any { it != 0f }, "the analyser must fill the waveform while an analysis listens")
    }

    @Test
    fun eachKickIsReportedOnce() {
        val analysis = analysis()
        hear(0L, 6f)
        at = 2_000_000L
        analysis.latest()
        val kicks = ArrayList<Long>()
        for (step in 1..180) {
            at = 2_000_000L + step * 1_000_000L / 60
            val now = assertNotNull(analysis.latest())
            if (now.kick > 0f) kicks += now.ptsMicros
            // A second call at the same moment has nothing new to say.
            assertEquals(0f, assertNotNull(analysis.latest()).kick)
        }
        // Three seconds at 130 beats a minute, with a kick on each beat.
        assertTrue(kicks.size in 5..8, "heard kicks at $kicks")
    }

    @Test
    fun twoReadersOfOnePlayerShareTheWorkAndBothHearTheHits() {
        val first = analysis()
        val second = analysis()
        hear(0L, 4f)
        var heardFirst = 0
        var heardSecond = 0
        for (step in 0..60) {
            at = 2_000_000L + step * 1_000_000L / 60
            if (assertNotNull(first.latest()).kick > 0f) heardFirst++
            if (assertNotNull(second.latest()).kick > 0f) heardSecond++
        }
        assertTrue(heardFirst > 0)
        assertEquals(heardFirst, heardSecond)
        first.close()
        assertNull(first.latest())
        assertFalse(feed.isClosed, "the second reader still listens")
        assertNotNull(second.latest())
        second.close()
        assertTrue(feed.isClosed)
    }

    @Test
    fun aPauseHoldsTheLevelAndGivesNoHits() {
        val analysis = analysis()
        hear(0L, 4f)
        at = 3_000_000L
        val playing = assertNotNull(analysis.latest())
        rate = 0.0
        repeat(3) {
            val paused = assertNotNull(analysis.latest())
            assertEquals(playing.level, paused.level)
            assertTrue(paused.held)
            assertEquals(0f, paused.kick)
        }
    }

    @Test
    fun aSeekReportsNothingUntilTheNewSoundIsAnalysed() {
        val analysis = analysis()
        hear(0L, 2f)
        at = 1_500_000L
        assertNotNull(analysis.latest())
        generation = Generation(1)
        at = 60_000_000L
        assertNull(analysis.latest())
        hear(60_000_000L, 2f)
        at = 61_000_000L
        assertNotNull(analysis.latest())
    }

    @Test
    fun aClosedPlayerReportsNothing() {
        val analysis = AudioAnalysis(null) { error("a closed player has no clock to read") }
        assertNull(analysis.latest())
        analysis.close()
        analysis.close()
    }
}
