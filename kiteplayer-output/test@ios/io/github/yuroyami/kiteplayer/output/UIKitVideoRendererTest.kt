package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import platform.CoreFoundation.CFRunLoopRunInMode
import platform.CoreFoundation.kCFRunLoopDefaultMode
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGRectMake
import platform.QuartzCore.CALayer
import platform.QuartzCore.kCAGravityResizeAspect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

@OptIn(ExperimentalForeignApi::class)
class UIKitVideoRendererTest {

    @Test
    fun `a slow main thread gets one block and that block presents the newest image`() = runBlocking {
        val frames = 12
        val firstWidth = 16
        val ledger = LeakLedger()
        val mainQueue = DeferredMainQueue()
        val converted = atomic(0)
        val drawnWidth = atomic(0)
        val renderer = UIKitVideoRenderer(
            convert = { frame ->
                converted.incrementAndGet()
                ByteArray(frame.size.width * frame.size.height * 4)
            },
            enqueueOnMain = mainQueue::enqueue,
            deliverImage = { image ->
                if (image != null) drawnWidth.value = CGImageGetWidth(image).toInt() else drawnWidth.value = 0
            },
        )

        try {
            repeat(frames) { index ->
                val width = firstWidth + index * 2
                assertTrue(
                    renderer.present(
                        FakeVideoFrame(Pts(index * 40_000L), VideoSize(width, 8), ledger = ledger),
                        targetNanos = 0L,
                    ),
                )
                if (index == 0) {
                    awaitTrue("the first delivery block") { mainQueue.enqueued == 1 }
                } else {
                    awaitTrue("image $index to supersede its predecessor") {
                        renderer.supersededFrames == index.toLong()
                    }
                }
            }

            assertEquals(frames, converted.value)
            assertEquals(1, mainQueue.enqueued, "$frames images must leave exactly one queued block")
            assertEquals(0, mainQueue.overwritten, "a second queued block is already unbounded work")
            assertEquals(0L, renderer.presentedFrames)
            assertEquals((frames - 1).toLong(), renderer.supersededFrames)
            assertTrue(mainQueue.runNext())
            assertEquals(firstWidth + (frames - 1) * 2, drawnWidth.value)
            assertEquals(1L, renderer.presentedFrames)
            assertEquals(0L, renderer.failedFrames)
            assertFalse(mainQueue.runNext())
        } finally {
            renderer.close()
        }

        assertEquals(frames, ledger.openCount)
        assertEquals(frames, ledger.closeCount)
        assertEquals(0, ledger.doubleCloseCount)
        assertEquals(0, ledger.liveCount)
    }

    @Test
    fun `concurrent presentation and close account for and close every frame exactly once`() = runBlocking {
        val iterations = 30
        val framesPerIteration = 24
        val ledger = LeakLedger()

        repeat(iterations) { iteration ->
            val renderer = UIKitVideoRenderer(
                convert = { frame -> ByteArray(frame.size.width * frame.size.height * 4) },
                enqueueOnMain = { block -> block() },
                deliverImage = {},
            )
            coroutineScope {
                launch(Dispatchers.Default) {
                    repeat(framesPerIteration) { index ->
                        renderer.present(FakeVideoFrame(Pts(index.toLong()), ledger = ledger), 0L)
                    }
                }
                launch(Dispatchers.Default) {
                    repeat(iteration % 7) { yield() }
                    renderer.close()
                }
            }
            renderer.close()
            assertEquals(
                framesPerIteration.toLong(),
                renderer.presentedFrames + renderer.supersededFrames + renderer.failedFrames,
                "iteration $iteration",
            )
        }

        assertEquals(iterations * framesPerIteration, ledger.openCount)
        assertEquals(ledger.openCount, ledger.closeCount)
        assertEquals(0, ledger.doubleCloseCount)
        assertEquals(0, ledger.liveCount)
    }

    // The flash guard (#500): the renderer measures what it converts and dims a flashing run.
    @Test
    fun `a strobe is dimmed once its run starts`() = runBlocking {
        val shade = atomic(0)
        val clock = atomic(0L)
        val red = atomic(-1)
        val draws = atomic(0)
        val renderer = UIKitVideoRenderer(
            convert = { ByteArray(16 * 16 * 4) { if (it % 4 == 3) -1 else shade.value.toByte() } },
            enqueueOnMain = { block -> block() },
            deliverImage = { image ->
                if (image != null) {
                    red.value = readBack(image).redAndGreenAt(8, 8).first
                    draws.incrementAndGet()
                }
            },
            flashGuard = CpuFlashGuard(systemSetting = { false }, nanos = { clock.value }),
        )
        try {
            renderer.setFlashGuard(io.github.yuroyami.kiteplayer.FlashGuard.On)
            // Black and white, three pictures each at 30 a second: five flashes a second.
            val reds = (0 until 60).map { index ->
                shade.value = if (index / 3 % 2 == 0) 0 else 255
                clock.value = index * 1_000_000_000L / 30
                val before = draws.value
                assertTrue(renderer.present(FakeVideoFrame(Pts(index.toLong()), ledger = LeakLedger()), 0L))
                awaitTrue("picture $index was drawn") { draws.value > before }
                red.value
            }
            // The seventh leg is on picture 21, and from there white comes out at about a third.
            assertEquals(List(21) { if (it / 3 % 2 == 0) 0 else 255 }, reds.take(21), "whole before the run")
            val after = reds.drop(21)
            assertTrue(after.max() in 40..95, "white came out as ${after.max()} once the run started")
            assertEquals(0, after.min())
        } finally {
            renderer.close()
        }
    }

    @Test
    fun `quarter turns swap dimensions and move every source pixel`() = runBlocking {
        val width = 4
        val height = 2
        val source = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val at = (y * width + x) * 4
                source[at] = (10 + x * 40).toByte()
                source[at + 1] = (10 + y * 40).toByte()
                source[at + 3] = -1
            }
        }
        val landings: List<Pair<Int, (Int, Int) -> Pair<Int, Int>>> = listOf(
            0 to { x, y -> x to y },
            90 to { x, y -> (height - 1 - y) to x },
            180 to { x, y -> (width - 1 - x) to (height - 1 - y) },
            270 to { x, y -> y to (width - 1 - x) },
            45 to { x, y -> x to y },
        )

        for ((rotation, landing) in landings) {
            val ledger = LeakLedger()
            val drawn = atomic<DrawnPixels?>(null)
            val renderer = UIKitVideoRenderer(
                convert = { source },
                enqueueOnMain = { block -> block() },
                deliverImage = { image -> drawn.value = image?.let(::readBack) },
            )
            try {
                assertTrue(renderer.present(FakeVideoFrame(Pts(0), VideoSize(width, height), rotation, ledger), 0L))
                awaitTrue("the $rotation degree image") { drawn.value != null }
                val pixels = assertNotNull(drawn.value)
                val quarterTurned = rotation == 90 || rotation == 270
                assertEquals(if (quarterTurned) height else width, pixels.width)
                assertEquals(if (quarterTurned) width else height, pixels.height)
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        val (toX, toY) = landing(x, y)
                        val at = (y * width + x) * 4
                        assertEquals(
                            (source[at].toInt() and 0xFF) to (source[at + 1].toInt() and 0xFF),
                            pixels.redAndGreenAt(toX, toY),
                            "$rotation degrees: ($x, $y) must land at ($toX, $toY)",
                        )
                    }
                }
                assertEquals(1L, renderer.presentedFrames)
            } finally {
                renderer.close()
            }
            assertEquals(1, ledger.closeCount)
            assertEquals(0, ledger.doubleCloseCount)
        }
    }

    @Test
    fun `a mirrored frame is mirrored left to right before it turns`() = runBlocking {
        val width = 4
        val height = 2
        val source = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val at = (y * width + x) * 4
                source[at] = (10 + x * 40).toByte()
                source[at + 1] = (10 + y * 40).toByte()
                source[at + 3] = -1
            }
        }
        // The stored pixel (x, y) mirrored to (width - 1 - x, y) first, then turned as above.
        val landings: List<Pair<Int, (Int, Int) -> Pair<Int, Int>>> = listOf(
            0 to { x, y -> (width - 1 - x) to y },
            90 to { x, y -> (height - 1 - y) to (width - 1 - x) },
            180 to { x, y -> x to (height - 1 - y) },
            270 to { x, y -> y to x },
        )
        for ((rotation, landing) in landings) {
            val ledger = LeakLedger()
            val drawn = atomic<DrawnPixels?>(null)
            val renderer = UIKitVideoRenderer(
                convert = { source },
                enqueueOnMain = { block -> block() },
                deliverImage = { image -> drawn.value = image?.let(::readBack) },
            )
            try {
                val frame = FakeVideoFrame(Pts(0), VideoSize(width, height), rotation, ledger, mirrored = true)
                assertTrue(renderer.present(frame, 0L))
                awaitTrue("the mirrored $rotation degree image") { drawn.value != null }
                val pixels = assertNotNull(drawn.value)
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        val (toX, toY) = landing(x, y)
                        val at = (y * width + x) * 4
                        assertEquals(
                            (source[at].toInt() and 0xFF) to (source[at + 1].toInt() and 0xFF),
                            pixels.redAndGreenAt(toX, toY),
                            "mirrored at $rotation degrees: ($x, $y) must land at ($toX, $toY)",
                        )
                    }
                }
            } finally {
                renderer.close()
            }
            assertEquals(1, ledger.closeCount)
        }
    }

    /**
     * The simulator proof for subtitles: a white cue composites ABOVE the red
     * picture in the delivered image, in display space, and the picture survives beside it.
     */
    @Test
    fun `an overlay composites above the picture in the delivered image`() = runBlocking {
        val width = 64
        val height = 32
        val red = ByteArray(width * height * 4).also {
            var at = 0
            while (at < it.size) {
                it[at] = -1     /* R */
                it[at + 3] = -1 /* A */
                at += 4
            }
        }
        val ledger = LeakLedger()
        val drawn = atomic<DrawnPixels?>(null)
        val renderer = UIKitVideoRenderer(
            convert = { red },
            enqueueOnMain = { block -> block() },
            deliverImage = { image -> drawn.value = image?.let(::readBack) },
        )
        try {
            renderer.setOverlay(
                io.github.yuroyami.kiteplayer.spi.SubtitleOverlay(
                    images = listOf(
                        io.github.yuroyami.kiteplayer.spi.OverlayImage(
                            x = 24,
                            y = 12,
                            bitmap = io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap(
                                16,
                                8,
                                ByteArray(16 * 8 * 4) { -1 },
                            ),
                        ),
                    ),
                    viewportWidth = width,
                    viewportHeight = height,
                    contentHash = 4711L,
                ),
            )
            assertTrue(renderer.present(FakeVideoFrame(Pts(0), VideoSize(width, height), 0, ledger), 0L))
            awaitTrue("the composited image") { drawn.value != null }
            val pixels = assertNotNull(drawn.value)
            assertEquals(
                255 to 255,
                pixels.redAndGreenAt(31, 15),
                "the cue centre must be white above the picture",
            )
            assertEquals(
                255 to 0,
                pixels.redAndGreenAt(2, 2),
                "the picture must stay red beside the cue",
            )
        } finally {
            renderer.close()
        }
        assertEquals(1, ledger.closeCount)
    }

    @Test
    fun `a clear delivers a transparent picture that keeps the cues until a frame comes back`() = runBlocking {
        val width = 64
        val height = 32
        val red = ByteArray(width * height * 4).also {
            var at = 0
            while (at < it.size) {
                it[at] = -1     /* R */
                it[at + 3] = -1 /* A */
                at += 4
            }
        }
        val ledger = LeakLedger()
        val drawn = atomic<DrawnPixels?>(null)
        val renderer = UIKitVideoRenderer(
            convert = { red },
            enqueueOnMain = { block -> block() },
            deliverImage = { image -> drawn.value = image?.let(::readBack) },
        )
        try {
            assertTrue(renderer.present(FakeVideoFrame(Pts(0), VideoSize(width, height), 0, ledger), 0L))
            awaitTrue("the picture") { drawn.value?.redAndGreenAt(2, 2) == (255 to 0) }
            renderer.setOverlay(
                io.github.yuroyami.kiteplayer.spi.SubtitleOverlay(
                    images = listOf(
                        io.github.yuroyami.kiteplayer.spi.OverlayImage(
                            x = 24,
                            y = 12,
                            bitmap = io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap(
                                16,
                                8,
                                ByteArray(16 * 8 * 4) { -1 },
                            ),
                        ),
                    ),
                    viewportWidth = width,
                    viewportHeight = height,
                    contentHash = 4711L,
                ),
            )

            awaitTrue("the cue over the picture") { drawn.value?.redAndGreenAt(31, 15) == (255 to 255) }
            val presented = renderer.presentedFrames

            renderer.clearPicture()
            awaitTrue("the background") { drawn.value?.redAndGreenAt(2, 2) == (0 to 0) }
            val cleared = assertNotNull(drawn.value)
            assertEquals(width, cleared.width, "the background takes the overlay's viewport")
            assertEquals(255 to 255, cleared.redAndGreenAt(31, 15), "the cue stays where it was")
            assertEquals(presented, renderer.presentedFrames, "a background is not a presented frame")

            assertTrue(renderer.present(FakeVideoFrame(Pts(40_000), VideoSize(width, height), 0, ledger), 0L))
            awaitTrue("the picture back") { drawn.value?.redAndGreenAt(2, 2) == (255 to 0) }
            assertEquals(255 to 255, assertNotNull(drawn.value).redAndGreenAt(31, 15))
        } finally {
            renderer.close()
        }
        assertEquals(2, ledger.closeCount)
        assertEquals(0, ledger.doubleCloseCount)
    }

    @Test
    fun `a clear lets go of a frame still waiting to convert and a clear after close does nothing`() = runBlocking {
        val ledger = LeakLedger()
        val queue = DeferredMainQueue()
        val delivered = atomic(0)
        val renderer = UIKitVideoRenderer(
            convert = { frame -> ByteArray(frame.size.width * frame.size.height * 4) },
            enqueueOnMain = queue::enqueue,
            deliverImage = { image -> if (image != null) delivered.incrementAndGet() },
        )
        renderer.present(FakeVideoFrame(Pts(0), ledger = ledger), 0L)
        awaitTrue("one queued delivery") { queue.enqueued == 1 }

        renderer.clearPicture()
        awaitTrue("the waiting picture displaced by the background") { renderer.supersededFrames == 1L }
        assertTrue(queue.runNext())
        assertEquals(1, delivered.value, "only the background reached the layer")
        assertEquals(0L, renderer.presentedFrames)
        assertEquals(0L, renderer.failedFrames)

        renderer.close()
        renderer.clearPicture()
        assertFalse(queue.runNext())
        assertEquals(1, ledger.closeCount)
        assertEquals(0, ledger.doubleCloseCount)
    }

    @Test
    fun `pixel aspect is baked into image geometry before rotation`() = runBlocking {
        val size = VideoSize(width = 6, height = 4, pixelAspectNumerator = 2, pixelAspectDenominator = 1)
        for ((rotation, expected) in listOf(0 to (12 to 4), 90 to (4 to 12), 270 to (4 to 12))) {
            val ledger = LeakLedger()
            val dimensions = atomic<Pair<Int, Int>?>(null)
            val renderer = UIKitVideoRenderer(
                convert = { ByteArray(size.width * size.height * 4) },
                enqueueOnMain = { block -> block() },
                deliverImage = { image ->
                    if (image == null) {
                        dimensions.value = null
                    } else {
                        dimensions.value = CGImageGetWidth(image).toInt() to CGImageGetHeight(image).toInt()
                    }
                },
            )
            try {
                renderer.present(FakeVideoFrame(Pts(0), size, rotation, ledger), 0L)
                awaitTrue("the aspect-correct $rotation degree image") { dimensions.value != null }
                assertEquals(expected, dimensions.value)
            } finally {
                renderer.close()
            }
            assertEquals(1, ledger.closeCount)
            assertEquals(0, ledger.doubleCloseCount)
        }
    }

    @Test
    fun `invalid images fail safely and the renderer advertises only software formats`() = runBlocking {
        val contract = UIKitVideoRenderer(
            convert = { ByteArray(0) },
            enqueueOnMain = { block -> block() },
            deliverImage = {},
        )
        try {
            assertEquals(emptySet(), contract.supportedHardwareSurfaces())
            for (format in PlayerPixelFormat.entries) {
                assertEquals(format != PlayerPixelFormat.Opaque, contract.supports(format), format.name)
            }
            assertNull(contract.vsyncIntervalNanos())
            contract.setViewport(320, 240, 2f)
            contract.setOverlay(null)
            assertNull(withTimeoutOrNull(20) { contract.events.firstOrNull() })
        } finally {
            contract.close()
        }

        val cases = listOf(
            VideoSize(0, 8) to { _: VideoFrame -> ByteArray(0) },
            VideoSize(Int.MAX_VALUE, Int.MAX_VALUE) to { _: VideoFrame -> ByteArray(0) },
            VideoSize(1, 1, Int.MAX_VALUE, 1) to { _: VideoFrame -> ByteArray(4) },
            VideoSize(8, 8) to { _: VideoFrame -> ByteArray(8 * 8 * 4 - 1) },
            VideoSize(8, 8) to { _: VideoFrame -> ByteArray(8 * 8 * 4 + 1) },
            VideoSize(8, 8) to { _: VideoFrame -> error("conversion refused") },
        )
        for ((index, case) in cases.withIndex()) {
            val ledger = LeakLedger()
            val renderer = UIKitVideoRenderer(
                convert = case.second,
                enqueueOnMain = { block -> block() },
                deliverImage = { fail("invalid case $index must not deliver") },
            )
            try {
                assertTrue(renderer.present(FakeVideoFrame(Pts(index.toLong()), case.first, ledger = ledger), 0L))
                awaitTrue("invalid case $index to fail") { renderer.failedFrames == 1L }
                assertEquals(0L, renderer.presentedFrames)
            } finally {
                renderer.close()
            }
            assertEquals(1, ledger.closeCount)
            assertEquals(0, ledger.doubleCloseCount)
        }
    }

    @Test
    fun `close drains a waiting image clears the seam and makes its queued block inert`() = runBlocking {
        val ledger = LeakLedger()
        val queue = DeferredMainQueue()
        val borrowedPresent = atomic(false)
        val clearCalls = atomic(0)
        val renderer = UIKitVideoRenderer(
            convert = { frame -> ByteArray(frame.size.width * frame.size.height * 4) },
            enqueueOnMain = queue::enqueue,
            deliverImage = { image ->
                if (image == null) clearCalls.incrementAndGet() else borrowedPresent.value = true
            },
        )
        renderer.present(FakeVideoFrame(Pts(0), ledger = ledger), 0L)
        awaitTrue("one queued delivery") { queue.enqueued == 1 }

        renderer.close()
        renderer.close()
        assertFalse(renderer.present(FakeVideoFrame(Pts(1), ledger = ledger), 0L))
        assertEquals(1, clearCalls.value, "only the first close clears deterministic seam bookkeeping")
        assertFalse(borrowedPresent.value)
        assertEquals(2L, renderer.failedFrames, "the drained image and rejected post-close frame both fail")
        assertTrue(queue.runNext(), "the already queued block still exists")
        assertFalse(borrowedPresent.value, "a queued block cannot deliver after close returns")
        assertFalse(queue.runNext())
        assertEquals(2, ledger.closeCount)
        assertEquals(0, ledger.doubleCloseCount)
    }

    @Test
    fun `a rejected main enqueue releases its image and leaves the worker usable`() = runBlocking {
        val ledger = LeakLedger()
        val enqueueCalls = atomic(0)
        val renderer = UIKitVideoRenderer(
            convert = { frame -> ByteArray(frame.size.width * frame.size.height * 4) },
            enqueueOnMain = {
                enqueueCalls.incrementAndGet()
                error("queue refused")
            },
            deliverImage = { fail("nothing was enqueued") },
        )
        try {
            repeat(2) { index ->
                assertTrue(renderer.present(FakeVideoFrame(Pts(index.toLong()), ledger = ledger), 0L))
                awaitTrue("enqueue rejection ${index + 1}") { renderer.failedFrames == (index + 1).toLong() }
            }
            assertEquals(2, enqueueCalls.value)
            assertEquals(0L, renderer.presentedFrames)
        } finally {
            renderer.close()
        }
        assertEquals(2, ledger.closeCount)
        assertEquals(0, ledger.doubleCloseCount)
    }

    @Test
    fun `the production callback fills a real caller layer and close leaves those contents intact`() = runBlocking {
        val layer = CALayer()
        val ledger = LeakLedger()
        val renderer = UIKitVideoRenderer(layer, convert = { frame ->
            ByteArray(frame.size.width * frame.size.height * 4) { index ->
                if (index % 4 == 3) -1 else (index and 0x7F).toByte()
            }
        })
        renderer.present(FakeVideoFrame(Pts(0), VideoSize(10, 6), ledger = ledger), 0L)
        awaitTrue("the real CALayer contents", pumpMainRunLoop = true) { layer.contents != null }
        assertEquals(kCAGravityResizeAspect, layer.contentsGravity)
        assertEquals(1L, renderer.presentedFrames)

        renderer.close()
        assertNotNull(layer.contents, "the caller-owned layer retains its last image after renderer close")
        assertEquals(1, ledger.closeCount)
        assertEquals(0, ledger.doubleCloseCount)
        layer.contents = null
    }

    /**
     * Draws one [width] by [height] picture whose left half is [left] and right half is [right]
     * after each of [before], and returns the renderer's [flag] with the red channel just right of
     * the centre of each drawn image (#722).
     */
    private suspend fun centreAfter(
        width: Int,
        height: Int,
        left: Int,
        right: Int,
        flag: (UIKitVideoRenderer) -> Boolean,
        vararg before: (UIKitVideoRenderer) -> Unit,
    ): Pair<Boolean, List<Int>> {
        val drawn = atomic<DrawnPixels?>(null)
        val renderer = UIKitVideoRenderer(
            convert = {
                ByteArray(width * height * 4) { at ->
                    when {
                        at % 4 == 3 -> -1
                        at / 4 % width < width / 2 -> left.toByte()
                        else -> right.toByte()
                    }
                }
            },
            enqueueOnMain = { block -> block() },
            deliverImage = { image -> drawn.value = image?.let(::readBack) },
        )
        try {
            return flag(renderer) to before.mapIndexed { index, step ->
                step(renderer)
                drawn.value = null
                assertTrue(renderer.present(FakeVideoFrame(Pts(index.toLong()), VideoSize(width, height), ledger = LeakLedger()), 0L))
                awaitTrue("picture $index was drawn") { drawn.value != null }
                val pixels = assertNotNull(drawn.value)
                pixels.redAndGreenAt(pixels.width / 2 + 1, pixels.height / 2).first
            }
        } finally {
            renderer.close()
        }
    }

    @Test
    fun `appliesAdjustments says whether a brighter picture is drawn`() = runBlocking {
        val (applies, read) = centreAfter(
            16, 16, 128, 128,
            { it.appliesAdjustments },
            { it.setAdjustments(io.github.yuroyami.kiteplayer.VideoAdjustments()) },
            { it.setAdjustments(io.github.yuroyami.kiteplayer.VideoAdjustments(brightness = 0.3f)) },
        )
        val (plain, brighter) = read
        assertEquals(applies, brighter != plain, "appliesAdjustments is $applies and the picture read $plain then $brighter")
    }

    @Test
    fun `projects says whether the view turns the picture`() = runBlocking {
        // Dark on the left half of the sphere, light on the right: the front view and the view
        // behind look at different halves only when the view is drawn.
        val whole = io.github.yuroyami.kiteplayer.VideoProjection(io.github.yuroyami.kiteplayer.ProjectionKind.Equirectangular)
        val (projects, read) = centreAfter(
            64, 32, 40, 220,
            { it.projects(whole.kind) },
            { it.setProjection(whole, io.github.yuroyami.kiteplayer.SphericalView(yaw = 90f, fieldOfView = 60f)) },
            { it.setProjection(whole, io.github.yuroyami.kiteplayer.SphericalView(yaw = -90f, fieldOfView = 60f)) },
        )
        val (front, behind) = read
        assertEquals(projects, front != behind, "projects is $projects and the two views read $front and $behind")
    }

    private fun readBack(image: CGImageRef): DrawnPixels {
        val width = CGImageGetWidth(image).toInt()
        val height = CGImageGetHeight(image).toInt()
        val bytes = ByteArray(width * height * 4)
        val colorSpace = CGColorSpaceCreateDeviceRGB() ?: fail("no RGB colour space")
        try {
            bytes.usePinned { pinned ->
                val context = CGBitmapContextCreate(
                    data = pinned.addressOf(0),
                    width = width.toULong(),
                    height = height.toULong(),
                    bitsPerComponent = 8u,
                    bytesPerRow = (width * 4).toULong(),
                    space = colorSpace,
                    bitmapInfo = CGImageAlphaInfo.kCGImageAlphaNoneSkipLast.value,
                ) ?: fail("no read-back context")
                try {
                    CGContextDrawImage(context, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), image)
                } finally {
                    CGContextRelease(context)
                }
            }
        } finally {
            CGColorSpaceRelease(colorSpace)
        }
        return DrawnPixels(width, height, bytes)
    }

    private suspend fun awaitTrue(
        what: String,
        pumpMainRunLoop: Boolean = false,
        condition: () -> Boolean,
    ) {
        repeat(5_000) {
            if (condition()) return
            if (pumpMainRunLoop) CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.001, true)
            delay(1)
        }
        fail("waited five seconds for $what")
    }

    private class DrawnPixels(val width: Int, val height: Int, private val rgba: ByteArray) {
        fun redAndGreenAt(x: Int, y: Int): Pair<Int, Int> {
            val at = (y * width + x) * 4
            return (rgba[at].toInt() and 0xFF) to (rgba[at + 1].toInt() and 0xFF)
        }
    }

    private class DeferredMainQueue {
        private val waiting = atomic<Delivery?>(null)
        private val queued = atomic(0)
        private val replaced = atomic(0)

        val enqueued: Int get() = queued.value
        val overwritten: Int get() = replaced.value

        fun enqueue(block: () -> Unit) {
            if (waiting.getAndSet(Delivery(block)) != null) replaced.incrementAndGet()
            queued.incrementAndGet()
        }

        fun runNext(): Boolean {
            val delivery = waiting.getAndSet(null) ?: return false
            delivery.block()
            return true
        }
    }

    private class Delivery(val block: () -> Unit)

    private class LeakLedger {
        private val opened = atomic(0)
        private val closed = atomic(0)
        private val doubleClosed = atomic(0)

        fun onOpen() {
            opened.incrementAndGet()
        }

        fun onClose(alreadyClosed: Boolean) {
            if (alreadyClosed) doubleClosed.incrementAndGet() else closed.incrementAndGet()
        }

        val openCount: Int get() = opened.value
        val closeCount: Int get() = closed.value
        val doubleCloseCount: Int get() = doubleClosed.value
        val liveCount: Int get() = opened.value - closed.value
    }

    private class FakeVideoFrame(
        override val pts: Pts,
        override val size: VideoSize = VideoSize(16, 16),
        override val rotationDegrees: Int = 0,
        private val ledger: LeakLedger,
        override val generation: Generation = Generation.Initial,
        override val duration: Pts? = null,
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Yuv420p,
        override val colorSpace: ColorSpaceInfo = ColorSpaceInfo.guessFor(size.width, size.height),
        override val hardwareSurface: Nothing? = null,
        override val mirrored: Boolean = false,
    ) : VideoFrame {
        private val isClosed = atomic(false)

        init {
            ledger.onOpen()
        }

        override fun close() {
            ledger.onClose(alreadyClosed = !isClosed.compareAndSet(expect = false, update = true))
        }
    }
}
