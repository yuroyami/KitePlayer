package io.github.yuroyami.kiteplayer.audioviz.viz

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The colour split that Android rounds before it builds a chain of effects (#1251). */
class SplitStepTest {
    @Test
    fun theDefaultSplitMovesInFineSteps() {
        val most = PostSpec.Default.aberration
        val steps = (0..200).map { splitStep(2f * most * it / 200f, most) }.toSet()
        assertTrue(steps.size >= 60, "the split has ${steps.size} steps")
        for (share in 1..200) {
            val split = 2f * most * share / 200f
            assertTrue(abs(splitOf(splitStep(split, most), most) - split) <= 2f * most / 64f, "a split of $split was rounded away")
        }
        assertEquals(0, splitStep(0f, most))
        assertEquals(0, splitStep(0.1f, 0f))
    }
}
