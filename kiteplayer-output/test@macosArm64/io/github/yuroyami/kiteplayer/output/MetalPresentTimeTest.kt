@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.RenderQuality
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreGraphics.CGSizeMake
import platform.Metal.MTLCreateSystemDefaultDevice
import platform.QuartzCore.CACurrentMediaTime
import platform.QuartzCore.CAMetalLayer
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The Metal renderer aims each drawable at its frame's target (#738): it reports the refresh, an
 * anchor and a lead of one refresh, and asks the layer to show each drawable at the target.
 */
class MetalPresentTimeTest {

    private class TestFrame : VideoFrame {
        override val generation: Generation = Generation.Initial
        override val pts: Pts = Pts.Zero
        override val duration: Pts? = null
        override val size: VideoSize = VideoSize(SIZE, SIZE, 1, 1)
        override val colorSpace: ColorSpaceInfo = ColorSpaceInfo(ColorMatrix.Bt709, ColorPrimaries.Bt709, ColorTransfer.Bt709, fullRange = false)
        override val rotationDegrees: Int = 0
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Nv12
        override val hardwareSurface: HwSurfaceKind? = null
        override fun close() = Unit
    }

    private val picture = MetalPicture.SoftwarePlanes(
        width = SIZE,
        height = SIZE,
        format = PlayerPixelFormat.Nv12,
        planes = listOf(
            MetalPicture.SoftwarePlanes.Plane(ByteArray(SIZE * SIZE) { 100.toByte() }, SIZE, SIZE),
            MetalPicture.SoftwarePlanes.Plane(ByteArray(SIZE * SIZE / 2) { 128.toByte() }, SIZE, SIZE / 2),
        ),
    )

    private fun renderer(refresh: Long?): MetalVideoRenderer {
        val layer = CAMetalLayer()
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        layer.device = device as objcnames.protocols.MTLDeviceProtocol
        layer.setDrawableSize(CGSizeMake(SIZE.toDouble(), SIZE.toDouble()))
        return MetalVideoRenderer(
            layer,
            MetalPictureResolver { picture },
            dimFlashingLights = { false },
            headroomSource = null,
            refreshSource = { refresh },
        )
    }

    @Test
    fun thePresentTimeIsHalfARefreshBeforeTheTargetAndBounded() {
        val now = 1_000_000_000L
        assertEquals(now + REFRESH / 2, presentTimeFor(now + REFRESH, now, REFRESH), "a target one lead ahead")
        assertNull(presentTimeFor(now - 1, now, REFRESH), "a past target shows at once")
        assertNull(presentTimeFor(now + REFRESH / 2, now, REFRESH), "a target within half a refresh shows at once")
        assertEquals(now + 3 * REFRESH / 2, presentTimeFor(now + 2_000_000_000L, now, REFRESH), "a far target is clamped")
        assertNull(presentTimeFor(now + REFRESH, now, 0L), "no refresh known: at once")
    }

    @Test
    fun theOffsetBetweenTheEngineClockAndMediaTimeIsMeasured() {
        val offset = mediaTimeOffsetNanos()
        println("CACurrentMediaTime less AppleHostClock: $offset ns")
        assertTrue(abs(offset) < 1_000_000L, "the two host clocks are $offset ns apart")
        val engine = AppleHostClock.nanos()
        val media = CACurrentMediaTime()
        assertTrue(abs(mediaTimeSeconds(engine) - media) < 0.001, "an engine time converts to ${mediaTimeSeconds(engine)}, media time is $media")
    }

    /** A layer with no size drops the first picture of a player opened paused, and shows it later (#1501). */
    @Test
    fun aPictureThatCameBeforeTheLayerHadASizeIsDrawnWhenItGetsOne() = runBlocking {
        val layer = CAMetalLayer()
        val device = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")
        layer.device = device as objcnames.protocols.MTLDeviceProtocol
        layer.setDrawableSize(CGSizeMake(0.0, 0.0))
        val renderer = MetalVideoRenderer(
            layer, MetalPictureResolver { picture }, dimFlashingLights = { false }, headroomSource = null, refreshSource = { null },
        )
        try {
            assertTrue(renderer.present(TestFrame(), 0L))
            assertNotNull(withTimeoutOrNull(5.seconds) { while (renderer.failedFrames == 0L) delay(5) }, "the layer drew with no size")
            assertTrue(renderer.holdsPicture, "the only picture was let go")
        } finally {
            renderer.close()
        }
    }

    @Test
    fun aKnownRefreshGivesTheIntervalTheLeadAndAnAnchor() {
        val renderer = renderer(REFRESH)
        try {
            assertEquals(REFRESH, renderer.vsyncIntervalNanos())
            assertEquals(REFRESH, renderer.presentLeadNanos, "the lead is one refresh")
            assertNull(renderer.vsyncAnchorNanos(), "nothing shown yet: no anchor")
            renderer.notePresented(5_000_000_000L)
            assertEquals(5_000_000_000L, renderer.vsyncAnchorNanos(), "the last shown time is the anchor")
            renderer.setRenderQuality(RenderQuality(smoothMotion = true))
            assertEquals(REFRESH, renderer.presentLeadNanos, "smooth motion keeps one refresh of lead")
            assertNull(renderer.vsyncAnchorNanos(), "smooth motion takes no anchor, so frame changes fall inside refreshes")
        } finally {
            renderer.close()
        }
    }

    @Test
    fun anUnknownRefreshGivesNoPacing() {
        val renderer = renderer(null)
        try {
            renderer.notePresented(5_000_000_000L)
            assertNull(renderer.vsyncIntervalNanos())
            assertEquals(0L, renderer.presentLeadNanos)
            assertNull(renderer.vsyncAnchorNanos())
        } finally {
            renderer.close()
        }
    }

    @Test
    fun eachDrawableIsAskedToShowAtItsFramesTarget() = runBlocking {
        val renderer = renderer(REFRESH)
        val asked = mutableListOf<Pair<Long, Long?>>()
        val lock = kotlinx.atomicfu.locks.SynchronizedObject()
        renderer.presentTap = { target, at -> kotlinx.atomicfu.locks.synchronized(lock) { asked += target to at } }
        suspend fun presentAndWait(target: Long): Pair<Long, Long?> {
            val before = kotlinx.atomicfu.locks.synchronized(lock) { asked.size }
            renderer.present(TestFrame(), target)
            withTimeoutOrNull(10.seconds) { while (kotlinx.atomicfu.locks.synchronized(lock) { asked.size } == before) delay(2) }
            return kotlinx.atomicfu.locks.synchronized(lock) { asked.getOrNull(before) } ?: error("the frame was not drawn")
        }
        try {
            // Handed over two refreshes early, so the render thread has 1.5 refreshes to draw it.
            val onTime = AppleHostClock.nanos() + 2 * REFRESH
            val (_, onTimeAt) = presentAndWait(onTime)
            assertEquals(onTime - REFRESH / 2, onTimeAt, "the drawable was not asked to show at its frame's target")

            val late = AppleHostClock.nanos() - REFRESH
            assertNull(presentAndWait(late).second, "a frame whose target has passed shows at once")

            val start = AppleHostClock.nanos()
            val far = start + 2_000_000_000L
            val farAt = assertNotNull(presentAndWait(far).second, "a far frame was asked to show at once")
            val end = AppleHostClock.nanos()
            assertTrue(farAt in (start + REFRESH)..(end + 3 * REFRESH / 2), "a far target was not clamped to one lead and half a refresh: ${farAt - start} ns ahead")
        } finally {
            renderer.close()
        }
    }

    private companion object {
        const val SIZE = 64

        /** A slow display, 25 refreshes a second, so the test's timing has room. */
        const val REFRESH = 40_000_000L
    }
}
