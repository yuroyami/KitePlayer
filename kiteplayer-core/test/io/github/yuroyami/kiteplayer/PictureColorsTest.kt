package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.PictureSample
import io.github.yuroyami.kiteplayer.internal.PictureSamples
import io.github.yuroyami.kiteplayer.spi.ShownSample
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The colours an app follows the picture with (#1668). */
@OptIn(ExperimentalCoroutinesApi::class)
class PictureColorsTest {
    private val red = 0xFFFF0000.toInt()
    private val green = 0xFF00FF00.toInt()
    private val blue = 0xFF0000FF.toInt()
    private val white = 0xFFFFFFFF.toInt()

    /** Red, green, blue and white from the top left, row after row. */
    private fun corners(columns: Int, rows: Int): ByteArray = ByteArray(columns * rows * 4).also { rgba ->
        for (row in 0 until rows) for (column in 0 until columns) {
            val right = column >= columns / 2
            val low = row >= rows / 2
            val colour = if (low) (if (right) white else blue) else if (right) green else red
            val at = (row * columns + column) * 4
            for (channel in 0 until 3) rgba[at + channel] = (colour shr (16 - 8 * channel)).toByte()
            rgba[at + 3] = -1
        }
    }

    private inner class ColouredFrame(
        private val readable: Boolean = true,
        override val crop: PictureCrop? = null,
        override val rotationDegrees: Int = 0,
        override val mirrored: Boolean = false,
    ) : VideoFrame by FakeVideoFrame(Pts.Zero, size = VideoSize(1280, 720)) {
        var asked = 0
        override fun sampledRgba(columns: Int, rows: Int): ByteArray? {
            asked++
            return if (readable) corners(columns, rows) else null
        }
    }

    private class AnsweringRenderer(val answer: (Int, Int) -> ShownSample?) : VideoRenderer by RecordingRenderer() {
        var asked = 0
        override suspend fun sampleShown(columns: Int, rows: Int): ShownSample? {
            asked++
            return answer(columns, rows)
        }
    }

    private var now = 0L

    private fun TestScope.samples() = PictureSamples({ now }, backgroundScope)

    private fun TestScope.follow(samples: PictureSamples, columns: Int = 2, rows: Int = 2, redraw: () -> Unit = {}): List<PictureColors> {
        val seen = mutableListOf<PictureColors>()
        backgroundScope.launch { samples.follow(100, redraw).collect { seen += it.colors(columns, rows) } }
        runCurrent()
        return seen
    }

    @Test
    fun eachFieldHasTheColourOfItsCorner() = runTest {
        val samples = samples()
        val seen = follow(samples)
        assertNull(samples.offer(ColouredFrame(), stays = false, always = false))
        runCurrent()
        assertEquals(listOf(red, green, blue, white), seen.single().toArgb().toList())
        assertEquals(green, seen.single().colorAt(1, 0))
        assertFailsWith<IllegalArgumentException> { seen.single().colorAt(2, 0) }
    }

    @Test
    fun aMeanIsTakenInLight() {
        val rgba = ByteArray(8) { if (it < 4) 0 else -1 }
        val colours = PictureSample(2, 1, rgba, 0f, 0f, 1f, 1f, 0, false).colors(1, 1)
        // Half the light of white is code 188, where the mean of the codes would be 128.
        assertEquals(0xFFBCBCBC.toInt(), colours.average)
    }

    @Test
    fun theGridIsTurnedAndMirroredAsThePictureIsShown() = runTest {
        val samples = samples()
        val seen = follow(samples)
        samples.offer(ColouredFrame(rotationDegrees = 90), stays = false, always = true)
        runCurrent()
        samples.offer(ColouredFrame(mirrored = true), stays = false, always = true)
        runCurrent()
        samples.turn(VideoTransform(rotationDegrees = 90))
        samples.offer(ColouredFrame(rotationDegrees = 90), stays = false, always = true)
        runCurrent()
        assertEquals(
            listOf(listOf(blue, red, white, green), listOf(green, red, white, blue), listOf(white, blue, green, red)),
            seen.map { it.toArgb().toList() },
        )
    }

    @Test
    fun whatTheFileCutsAwayIsLeftOut() = runTest {
        val samples = samples()
        val seen = follow(samples)
        samples.offer(ColouredFrame(crop = PictureCrop(left = 640)), stays = false, always = false)
        runCurrent()
        assertEquals(listOf(green, green, white, white), seen.single().toArgb().toList())
    }

    @Test
    fun nothingIsReadWithoutAListenerAndNotMoreOftenThanAsked() = runTest {
        val samples = samples()
        val frame = ColouredFrame()
        samples.offer(frame, stays = false, always = true)
        assertEquals(0, frame.asked)
        follow(samples)
        for (at in 0 until 1000 step 10) {
            now = at.toLong()
            samples.offer(frame, stays = false, always = false)
        }
        assertEquals(10, frame.asked)
    }

    @Test
    fun aListenerThatComesLateGetsThePictureThatStays() = runTest {
        val samples = samples()
        samples.offer(ColouredFrame(), stays = true, always = false)
        var redraws = 0
        val seen = follow(samples) { redraws++ }
        assertEquals(1, seen.size)
        assertEquals(0, redraws)
        samples.clear()
        val later = follow(samples) { redraws++ }
        assertEquals(0, later.size)
        assertEquals(1, redraws)
    }

    @Test
    fun aRendererIsAskedForWhatTheFrameCannotGive() = runTest {
        val samples = samples()
        val seen = follow(samples)
        val facts = assertNotNull(
            samples.offer(ColouredFrame(readable = false, crop = PictureCrop(left = 640), rotationDegrees = 90), stays = false, always = false),
        )
        // A copy that the system turned already: the picture's left is its top now, so the cut is at the top.
        val renderer = AnsweringRenderer { columns, rows -> ShownSample(corners(columns, rows), isTurned = true) }
        samples.shown(facts, renderer)
        samples.shown(facts, renderer)
        runCurrent()
        assertEquals(1, renderer.asked, "one question at a time")
        assertEquals(listOf(blue, white, blue, white), seen.single().toArgb().toList())
    }

    @Test
    fun aRendererThatFailsEndsNothing() = runTest {
        val samples = samples()
        val seen = follow(samples)
        val facts = assertNotNull(samples.offer(ColouredFrame(readable = false), stays = false, always = false))
        samples.shown(facts, AnsweringRenderer { _, _ -> throw IllegalStateException("the surface left") })
        runCurrent()
        samples.shown(facts, AnsweringRenderer { columns, rows -> ShownSample(corners(columns, rows)) })
        runCurrent()
        assertEquals(1, seen.size)
    }
}
