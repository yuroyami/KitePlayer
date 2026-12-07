package io.github.yuroyami.kiteplayer.output

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The images the Compose bridge on Android draws for each frame under smooth motion (#696): the
 * new picture alone, or a mix for the refresh that a frame change falls inside and the new picture
 * alone after it.
 */
class SmoothMotionPlanTest {

    private val alone = { target: Long -> SmoothMotionPlan(listOf(SmoothMotionDraw(target, 1f))) }

    /** Plans [count] frames [frameNanos] apart from [firstNanos], each after the one before. */
    private fun plans(frameNanos: Long, refreshNanos: Long, count: Int, firstNanos: Long): List<Pair<Long, SmoothMotionPlan>> {
        val out = mutableListOf<Pair<Long, SmoothMotionPlan>>()
        var shown: Long? = null
        var waiting: Long? = null
        for (index in 0 until count) {
            val target = firstNanos + index * frameNanos
            val plan = planSmoothMotion(shown, target, sameGeneration = true, refreshNanos, edgeAnchorNanos = 0L, waiting)
            out += target to plan
            shown = target
            waiting = plan.draws.last().timestampNanos
        }
        return out
    }

    @Test
    fun filmAt24OnSixtyHertzMixesEverySecondChangeByHalfAndSpreadsTheLightEvenly() {
        val refresh = 16_666_666L
        val frame = 5 * refresh / 2
        val planned = plans(frame, refresh, count = 24, firstNanos = 10 * refresh)
        planned.forEachIndexed { index, (target, plan) ->
            if (index % 2 == 1) {
                val edge = target - refresh / 2
                assertEquals(
                    listOf(SmoothMotionDraw(edge, 0.5f), SmoothMotionDraw(edge + refresh, 1f)),
                    plan.draws,
                    "frame $index",
                )
            } else {
                assertEquals(alone(target), plan, "frame $index falls on an edge and is drawn alone")
            }
        }
        // What each refresh shows: the newest image due by it, as the hand-over picks.
        val images = planned.flatMapIndexed { index, (_, plan) -> plan.draws.map { Triple(it.timestampNanos, index, it.weight) } }
        val light = DoubleArray(planned.size)
        var refreshAt = 10 * refresh
        while (refreshAt < planned.last().first + 3 * refresh) {
            val (_, index, weight) = images.last { it.first <= refreshAt + refresh / 2 }
            light[index] += weight.toDouble()
            if (weight < 1f) light[index - 1] += 1.0 - weight
            refreshAt += refresh
        }
        val middle = light.drop(1).dropLast(1)
        assertTrue(middle.all { abs(it - 2.5) < 1e-6 }, "each frame should get two and a half refreshes of light: ${middle.toList()}")
    }

    @Test
    fun aWholeNumberOfRefreshesIsNeverMixed() {
        val sixty = 16_666_666L
        val fifty = 20_000_000L
        for ((target, plan) in plans(2 * sixty, sixty, count = 12, firstNanos = 10 * sixty + sixty / 3)) {
            assertEquals(alone(target), plan, "30 fps on 60 Hz")
        }
        for ((target, plan) in plans(2 * fifty, fifty, count = 12, firstNanos = 10 * fifty + fifty / 3)) {
            assertEquals(alone(target), plan, "25 fps on 50 Hz")
        }
    }

    @Test
    fun aGenerationChangeIsNeverMixed() {
        val refresh = 16_666_666L
        val next = 13 * refresh + refresh / 2
        val plan = planSmoothMotion(next - 5 * refresh / 2, next, sameGeneration = false, refresh, 0L, null)
        assertEquals(alone(next), plan)
    }

    @Test
    fun anUnknownRefreshOrEdgeIsNeverMixed() {
        val refresh = 16_666_666L
        val next = 13 * refresh + refresh / 2
        val shown = next - 5 * refresh / 2
        assertEquals(alone(next), planSmoothMotion(shown, next, sameGeneration = true, refreshNanos = 0L, 0L, null))
        assertEquals(alone(next), planSmoothMotion(shown, next, sameGeneration = true, refresh, edgeAnchorNanos = null, null))
        assertEquals(alone(next), planSmoothMotion(null, next, sameGeneration = true, refresh, 0L, null), "nothing shown yet")
    }

    @Test
    fun aTargetOnARefreshEdgeIsNeverMixed() {
        val refresh = 16_666_666L
        val next = 13 * refresh
        assertEquals(alone(next), planSmoothMotion(next - 5 * refresh / 2, next, sameGeneration = true, refresh, 0L, null))
    }

    @Test
    fun fiftyFramesOnSixtyHertzReplaceThePictureWaitingAtTheMixesRefresh() {
        val refresh = 16_666_666L
        val planned = plans(frameNanos = 20_000_000L, refresh, count = 12, firstNanos = 10 * refresh + refresh / 4)
        var replaced = 0
        planned.zipWithNext().forEach { (before, after) ->
            val plan = after.second
            if (plan.replacesWaiting) {
                replaced++
                assertEquals(2, plan.draws.size, "only a mix replaces a waiting picture")
                assertEquals(before.second.draws.last().timestampNanos, plan.draws.first().timestampNanos)
            }
        }
        assertTrue(replaced > 0, "50 fps on 60 Hz must put a mix on the refresh of the picture before it")
        assertTrue(planned.drop(1).all { it.second.draws.size == 2 }, "every change of 50 fps on 60 Hz falls inside a refresh")
    }
}
