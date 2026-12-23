package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.Generation
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The picture follows the sound to its last sample, over a join and over a hole (#1113). */
class GaplessPictureTest {
    init { useSkiaGraphics() } // before the state, whose catalogue builds drawings

    private val worker = ManualVizDispatcher()
    private val feed = AudioVizFeed(worker)
    private var reading = VizClockReading(0L)
    private val state = AudioVizState(feed) { reading }.also { it.displayDelay = kotlin.time.Duration.ZERO }

    @AfterTest
    fun close() {
        feed.close()
        worker.runAll()
    }

    private fun shownAt(micros: Long, generation: Generation = reading.generation): SpectrumFrame {
        reading = VizClockReading(micros, 1.0, generation)
        return state.nextFrame()
    }

    @Test
    fun aJoinKeepsTheOldSongUntilTheNewOneIsHeard() {
        feed.hear(0L, 2f, afterBlock = worker::runAll)
        val loud = shownAt(1_700_000L)
        assertTrue(loud.level > 0f)
        feed.onContinuation(Generation(1), sameItem = false)
        feed.hear(0L, 0.4f, generation = Generation(1), afterBlock = worker::runAll)
        for (micros in listOf(1_800_000L, 1_900_000L, 1_980_000L)) {
            val shown = shownAt(micros)
            assertEquals(Generation.Initial, shown.generation)
            assertTrue(shown.level > 0f, "the picture is empty at $micros, before the join is heard")
        }
        val next = shownAt(300_000L, Generation(1))
        assertEquals(Generation(1), next.generation)
        assertTrue(next.level > 0f, "the next song shows nothing")
    }

    /** The last blocks of the old song can still be queued when the next one joins. */
    @Test
    fun blocksQueuedBeforeAJoinAreStillAnalysed() {
        feed.hear(0L, 1f, afterBlock = worker::runAll)
        feed.hear(1_000_000L, 0.2f)
        feed.onContinuation(Generation(1), sameItem = false)
        feed.hear(0L, 0.02f, generation = Generation(1))
        worker.runAll()
        assertTrue(shownAt(1_150_000L).level > 0f, "the end of the old song was thrown away")
    }

    @Test
    fun aHoleOfFiveMillisecondsKeepsWhatIsHeardBeforeIt() {
        feed.hear(0L, 2f, afterBlock = worker::runAll)
        assertTrue(shownAt(1_700_000L).level > 0f)
        val from = checkNotNull(feed.timeline.newest()).ptsMicros
        feed.hear(2_005_000L, 0.5f, afterBlock = worker::runAll)
        assertTrue(checkNotNull(feed.timeline.newest()).ptsMicros > from)
        for (micros in 1_800_000L..1_990_000L step 10_000L) assertTrue(shownAt(micros).level > 0f, "the picture is empty at $micros")
        assertTrue(shownAt(2_400_000L).level > 0f, "the sound after the hole shows nothing")
    }

    @Test
    fun aSeekStillDropsWhatWasAnalysed() {
        feed.hear(0L, 2f, afterBlock = worker::runAll)
        assertTrue(shownAt(1_700_000L).level > 0f)
        feed.onDiscontinuity(Generation(1))
        assertEquals(0f, shownAt(1_750_000L).level)
    }
}
