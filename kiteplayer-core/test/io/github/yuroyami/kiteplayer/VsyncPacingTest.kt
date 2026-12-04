package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * The schedule paces frames against the display's refresh (#738), driven by a scripted clock.
 *
 * A renderer that gives an interval and the time of one refresh edge gets every target on a
 * refresh edge, and a renderer that asks for a lead gets each frame that much before its target.
 * Without an anchor the targets stay where they were before any of this existed.
 */
class VsyncPacingTest {

    private class AimingRenderer(
        private val clock: TestClock,
        private val interval: Long?,
        private val anchor: Long?,
        override val presentLeadNanos: Long,
    ) : VideoRenderer {
        val targets = mutableListOf<Long>()
        val handOvers = mutableListOf<Long>()

        override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean {
            targets += targetNanos
            handOvers += clock.nanos()
            frame.close()
            return true
        }

        override fun vsyncIntervalNanos(): Long? = interval
        override fun vsyncAnchorNanos(): Long? = anchor
        override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> = emptySet()
        override fun supports(format: PlayerPixelFormat): Boolean = true
        override suspend fun setOverlay(overlay: SubtitleOverlay?) = Unit
        override fun setViewport(width: Int, height: Int, scale: Float) = Unit
        override fun close() = Unit
        override val events: Flow<RendererEvent> = emptyFlow()
    }

    /** What the video clock read right after each frame was handed over, in microseconds. */
    private class Run(val renderer: AimingRenderer, val positionsUs: List<Long>)

    /**
     * Plays [frames] frames of 23.976 fps video with no master clock, moving the clock by each
     * wait the schedule asks for, as the scheduler lane does.
     */
    private suspend fun play(interval: Long?, anchor: Long?, lead: Long, frames: Int = 48): Run {
        val clock = TestClock()
        val renderer = AimingRenderer(clock, interval, anchor, lead)
        val video = VideoPlayback(
            renderer = renderer,
            clock = clock,
            containerFrameRate = 24_000.0 / 1_001.0,
            queueCapacity = 4,
            dropPolicy = FrameDropPolicy.LateOnly,
        )
        video.vsyncIntervalNanos = interval
        val positions = mutableListOf<Long>()
        var submitted = 0
        var steps = 0
        while (renderer.targets.size < frames) {
            check(++steps < 10_000) { "the schedule stopped handing frames over" }
            while (submitted < frames && video.trySubmit(FakeVideoFrame(Pts(ptsUs(submitted))))) submitted++
            val before = renderer.targets.size
            val wait = video.tick(null)
            if (renderer.targets.size > before) positions += video.position()!!.micros
            if (wait > Duration.ZERO) clock.advance(wait)
        }
        video.close()
        return Run(renderer, positions)
    }

    private fun ptsUs(index: Int): Long = index * 1_001_000L / 24

    @Test
    fun `every target lands on a refresh edge and comes the lead early`() = runTest {
        val run = play(interval = REFRESH_60, anchor = -REFRESH_60 / 4, lead = 2 * REFRESH_60)
        val renderer = run.renderer
        // The first frame starts the schedule at once, so the check starts at the second.
        for (index in 1 until renderer.targets.size) {
            val target = renderer.targets[index]
            assertEquals(
                0L,
                (target + REFRESH_60 / 4).mod(REFRESH_60),
                "frame $index is aimed at $target, between two refresh edges",
            )
            val early = target - renderer.handOvers[index]
            assertTrue(
                early in (2 * REFRESH_60 - 1_000)..(2 * REFRESH_60),
                "frame $index was handed over $early ns before its target, not two refreshes",
            )
        }
    }

    @Test
    fun `film on a 60 Hz display keeps a steady 3 to 2 cadence`() = runTest {
        val run = play(interval = REFRESH_60, anchor = -REFRESH_60 / 4, lead = 2 * REFRESH_60)
        val targets = run.renderer.targets
        val refreshes = (2 until targets.size).map { index ->
            val gap = targets[index] - targets[index - 1]
            assertEquals(0L, gap % REFRESH_60, "the gap before frame $index is not whole refreshes")
            gap / REFRESH_60
        }
        assertEquals(setOf(2L, 3L), refreshes.toSet(), "each frame stays for two or three refreshes: $refreshes")
        refreshes.zipWithNext().forEachIndexed { index, (first, second) ->
            assertTrue(first != second, "the cadence broke at frame ${index + 3}: $refreshes")
        }
    }

    @Test
    fun `with no anchor the targets stay on the ideal times`() = runTest {
        val plain = play(interval = null, anchor = null, lead = 0).renderer
        val led = play(interval = REFRESH_60, anchor = null, lead = 2 * REFRESH_60)
        assertEquals(plain.targets, led.renderer.targets, "a lead with no anchor moved the targets")
        for (index in 1 until plain.targets.size) {
            val early = led.renderer.targets[index] - led.renderer.handOvers[index]
            assertTrue(
                early in (2 * REFRESH_60 - 1_000)..(2 * REFRESH_60),
                "frame $index was handed over $early ns before its target, not two refreshes",
            )
        }
        // The frame handed over early is not on screen yet, so the video clock still reads the
        // frame before it. Anchored at the hand-over, the clock ran ahead of the picture by the lead.
        for (index in 1 until led.positionsUs.size) {
            assertTrue(
                led.positionsUs[index] < ptsUs(index),
                "the video clock read ${led.positionsUs[index]} us when frame $index at ${ptsUs(index)} us " +
                    "was handed over, before it was shown",
            )
        }
    }

    private companion object {
        const val REFRESH_60 = 16_666_667L
    }
}
