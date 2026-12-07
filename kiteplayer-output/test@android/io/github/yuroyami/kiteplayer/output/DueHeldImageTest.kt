package io.github.yuroyami.kiteplayer.output

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Compose bridge on Android holds drawn images and hands each one over at the refresh nearest
 * its target (#738), where it once handed over the newest image as soon as it was drawn.
 */
class DueHeldImageTest {

    private val refresh = 10L

    @Test
    fun theNewestDueImageIsHandedOverNotTheNewestDrawn() {
        assertEquals(1, dueHeldImage(listOf(100L, 200L, 300L), frameTimeNanos = 200L, refresh))
        assertEquals(0, dueHeldImage(listOf(100L, 200L, 300L), frameTimeNanos = 120L, refresh))
    }

    @Test
    fun nothingIsHandedOverBeforeTheRefreshNearestItsTarget() {
        assertEquals(-1, dueHeldImage(listOf(200L), frameTimeNanos = 190L, refresh))
        assertEquals(0, dueHeldImage(listOf(200L), frameTimeNanos = 195L, refresh), "half a refresh early is the nearest refresh")
        assertEquals(-1, dueHeldImage(emptyList(), frameTimeNanos = 0L, refresh))
    }

    @Test
    fun withNoRefreshKnownAnImageIsDueAtItsTarget() {
        assertEquals(-1, dueHeldImage(listOf(200L), frameTimeNanos = 199L, refreshNanos = 0L))
        assertEquals(0, dueHeldImage(listOf(200L), frameTimeNanos = 200L, refreshNanos = 0L))
    }

    /**
     * 24 frames a second on a 60 Hz display, each frame drawn two refreshes before its target, as
     * the renderer's lead asks, with at most three waiting. Each frame must first show at the
     * refresh nearest its target, and the frames must then hold for three and two refreshes in turn.
     */
    @Test
    fun filmOnASixtyHertzDisplayShowsEachFrameAtTheRefreshNearestItsTarget() {
        val refresh = 16_666_667L
        val frame = 41_666_667L
        val lead = 2 * refresh
        val targets = List(48) { 10 * refresh + refresh / 4 + it * frame }
        val held = ArrayDeque<Long>()
        var shown: Long? = null
        var next = 0
        val firstShownAt = mutableMapOf<Long, Long>()
        val shownPerRefresh = mutableListOf<Long?>()
        var refreshAt = 0L
        while (refreshAt < targets.last() + 4 * refresh) {
            while (next < targets.size && targets[next] - lead <= refreshAt) {
                held.addLast(targets[next++])
                while (held.size > 3) held.removeFirst()
            }
            val pick = dueHeldImage(held.toList(), refreshAt, refresh)
            if (pick >= 0) {
                repeat(pick) { held.removeFirst() }
                val chosen = held.removeFirst()
                shown = chosen
                firstShownAt.getOrPut(chosen) { refreshAt }
            }
            shownPerRefresh += shown
            refreshAt += refresh
        }
        for (target in targets) {
            val at = firstShownAt[target] ?: error("the frame aimed at $target was never shown")
            assertTrue(abs(at - target) <= refresh / 2, "the frame aimed at $target first showed at $at")
        }
        val holds = shownPerRefresh.filterNotNull().groupingBy { it }.eachCount()
        val steady = targets.drop(1).dropLast(1).map { holds.getValue(it) }
        assertTrue(steady.all { it == 2 || it == 3 }, "the frames held for $steady refreshes")
        assertTrue(steady.zipWithNext().all { (a, b) -> a != b }, "the 3:2 cadence broke: $steady")
    }
}
