package io.github.yuroyami.kiteplayer.audioviz

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The five deciding clips of the per-cell flash counter (#971), each at 320 by 200 and 60 frames a
 * second. Every clip that must fail has a twin that must pass, so a counter that reads too much
 * cannot pass them all, and one that reads too little cannot either.
 */
class CellFlashClipsTest {

    private val width = 320
    private val height = 200

    /** The light of [seconds] of frames, where [at] gives each pixel's light at a time in seconds. */
    private fun clip(seconds: Float = 4f, at: (x: Int, y: Int, time: Float) -> Float): List<FloatArray> =
        List((seconds * 60).toInt()) { frame ->
            val time = frame / 60f
            FloatArray(width * height) { index -> at(index % width, index / width, time) }
        }

    /** True during the first half of each of [perSecond] periods a second. */
    private fun on(time: Float, perSecond: Int): Boolean = kotlin.math.floor(time * perSecond * 2).toInt() % 2 == 0

    /** Flashes in the busiest second of [frames], read by the counter under test. */
    private fun count(frames: List<FloatArray>): Int {
        val counter = FlashCaptureTest.CellFlashes(width, height)
        var most = 0
        for (frame in frames) {
            counter.add(frame, 1f / 60f)
            most = maxOf(most, counter.recent)
        }
        println("cell flashes: $most")
        return most
    }

    @Test
    fun aFullFieldFlashFourTimesASecondFails() {
        val counted = count(clip { _, _, time -> if (on(time, 4)) HIGH else LOW })
        assertTrue(counted > FlashCaptureTest.MOST, "a full-field flash 4 times a second counted $counted")
    }

    @Test
    fun aFullFieldFlashThreeTimesASecondPasses() {
        val counted = count(clip { _, _, time -> if (on(time, 3)) HIGH else LOW })
        assertTrue(counted <= FlashCaptureTest.MOST, "a full-field flash 3 times a second counted $counted")
    }

    /** 80 by 40 pixels, a twentieth of the picture. The counter of the whole picture's tenth passed it. */
    @Test
    fun aPatchOfFivePercentFlashingFourTimesASecondFails() {
        val counted = count(clip { x, y, time -> if (x in 120 until 200 && y in 80 until 120 && on(time, 4)) HIGH else LOW })
        assertTrue(counted > FlashCaptureTest.MOST, "a 5 % patch flashing 4 times a second counted $counted")
    }

    /** Squares of 5 pixels, finer than a cell of 20 by 22, inverting in place (#783). */
    @Test
    fun aFineCheckerboardInvertingFourTimesASecondFails() {
        val counted = count(clip { x, y, time -> checker(x, y, on(time, 4)) })
        assertTrue(counted > FlashCaptureTest.MOST, "a fine checkerboard inverting 4 times a second counted $counted")
    }

    /** Half of each cell turns up as the other half turns down. That is one leg, not a flash. */
    @Test
    fun aFineCheckerboardInvertingThreeTimesASecondPasses() {
        val counted = count(clip { x, y, time -> checker(x, y, on(time, 3)) })
        assertTrue(counted <= FlashCaptureTest.MOST, "a fine checkerboard inverting 3 times a second counted $counted")
    }

    /** A line 2 pixels wide that sweeps across the picture 4 times a second, moving detail. */
    @Test
    fun aThinLineSweepingFourTimesASecondPasses() {
        val counted = count(clip { x, _, time ->
            val left = ((time * 4f) % 1f * width).toInt()
            if (x - left in 0 until 2) HIGH else LOW
        })
        assertTrue(counted <= FlashCaptureTest.MOST, "a 2 px line sweeping 4 times a second counted $counted")
    }

    private fun checker(x: Int, y: Int, phase: Boolean): Float =
        if (((x / 5) + (y / 5) + (if (phase) 1 else 0)) % 2 == 0) HIGH else LOW

    private companion object {
        const val LOW = 0.05f
        const val HIGH = 0.85f
    }
}
