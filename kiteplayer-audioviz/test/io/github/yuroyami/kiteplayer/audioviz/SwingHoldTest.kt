package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.FlashGuard
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.CalmLight
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.SwingHold
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A value that a picture follows swings at most three times a second, however often the music does (#1456). */
class SwingHoldTest {

    private val step = 1f / 60f

    private fun busiest(shown: List<Float>): Int {
        val counter = FlashGuard(mostPerSecond = 1_000)
        return shown.maxOf {
            counter.limit(it * 0.75f, 0f, step)
            counter.recent
        }
    }

    @Test
    fun aFastSwingIsHeldToThreeInASecond() {
        for (rate in 3..12) {
            val wanted = List(600) { 0.5f + 0.5f * sin(2f * PI.toFloat() * rate * it * step) }
            val hold = SwingHold(0.1f)
            val shown = wanted.map { hold.of(it, step) }
            assertTrue(busiest(shown) <= 3, "$rate swings a second: ${busiest(shown)} flashes")
            assertTrue(wanted.zip(shown).all { (asked, seen) -> seen >= asked }, "$rate swings a second: a rise was held back")
        }
    }

    @Test
    fun aSwingInsideTheRateIsNotTouched() {
        val wanted = List(600) { if (it / 15 % 2 == 0) 1f else 0f }
        val hold = SwingHold(0.1f)
        assertEquals(wanted, wanted.map { hold.of(it, step) })
    }

    @Test
    fun aHeldValueComesDownWhenTheMusicStops() {
        val hold = SwingHold(0.1f)
        repeat(300) { hold.of(if (it / 4 % 2 == 0) 1f else 0f, step) }
        val after = List(70) { hold.of(0f, step) }
        assertEquals(0f, after.last())
    }

    @Test
    fun aCalmLightRisesAtOnceAndFallsInsideAStep() {
        val light = CalmLight()
        light.next(0.2f, step)
        assertEquals(1f, light.next(1f, step), 1e-3f, "a hit lands at once")
        var before = 1f
        repeat(18) { before = light.next(0.1f, step) }
        assertTrue(1f - before.pow(2.2f) in 0.05f..0.1f, "the light fell by ${1f - before.pow(2.2f)} in 0.3 seconds")
        repeat(600) { before = light.next(0.1f, step) }
        assertEquals(0.1f, before, 1e-3f, "it reaches the level in the end")
    }
}
