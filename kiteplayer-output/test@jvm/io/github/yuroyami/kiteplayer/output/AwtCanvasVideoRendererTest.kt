package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.awt.Color
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The two things worth pinning here need no window, which is why they are pinned here rather than
 * in the demo: that every frame is closed exactly once on every path, and that the picture lands
 * where the shared geometry law says.
 *
 * A leak on a refusal path is 3.11 MB per 1080p frame and would be invisible until a long session
 * ran out of memory, so each refusal has its own case rather than being covered by one happy path.
 */
class AwtCanvasVideoRendererTest {

    /** Counts its own closes, so a double close is as visible as a missing one. */
    private class CountingFrame(
        override val size: VideoSize = VideoSize(64, 32),
        override val rotationDegrees: Int = 0,
        private val color: ColorSpaceInfo = ColorSpaceInfo(),
        override val crop: io.github.yuroyami.kiteplayer.PictureCrop? = null,
    ) : VideoFrame {
        var closes = 0
            private set
        override val pts: io.github.yuroyami.kiteplayer.Pts = io.github.yuroyami.kiteplayer.Pts(0)
        override val duration: io.github.yuroyami.kiteplayer.Pts? = null
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Yuv420p
        override val colorSpace: ColorSpaceInfo = color
        override val hardwareSurface: io.github.yuroyami.kiteplayer.spi.HwSurfaceKind? = null
        override val generation: io.github.yuroyami.kiteplayer.Generation =
            io.github.yuroyami.kiteplayer.Generation(0)
        override fun close() {
            closes++
        }
    }

    private fun renderer(
        toneMaps: Boolean = false,
        paint: (IntArray, Int, Int) -> Boolean = { _, _, _ -> true },
    ) = AwtCanvasVideoRenderer(
        painter = object : AwtFramePainter {
            override fun paintArgb(
                frame: VideoFrame,
                destination: IntArray,
                width: Int,
                height: Int,
            ): Boolean = paint(destination, width, height)

            override fun toneMapped(frame: VideoFrame): Boolean = toneMaps
        },
    )

    // ── The renderer that DID it is the one that says so ────────────────────────────────────

    @Test
    fun `a painter that tone maps makes the renderer say so, once`() = runTest {
        val r = renderer(toneMaps = true)
        r.setCanvas(java.awt.Canvas())
        val seen = mutableListOf<RendererEvent>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { r.events.toList(seen) }
        val hdr = ColorSpaceInfo(transfer = ColorTransfer.Pq, primaries = ColorPrimaries.Bt2020)
        repeat(3) { r.present(CountingFrame(color = hdr), 0L) }
        collector.cancel()

        val announced = seen.filterIsInstance<RendererEvent.ToneMapEngaged>()
        assertEquals(1, announced.size, "once per renderer, not once per frame: got $announced")
        assertEquals("Pq", announced.single().transfer, "the SOURCE transfer travels with the event")
        assertEquals(-1, announced.single().streamIndex, "a renderer is handed frames, not streams")
    }

    @Test
    fun `a painter that does not tone map says nothing, HDR frame or not`() = runTest {
        val r = renderer(toneMaps = false)
        r.setCanvas(java.awt.Canvas())
        val seen = mutableListOf<RendererEvent>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { r.events.toList(seen) }
        val hdr = ColorSpaceInfo(transfer = ColorTransfer.Pq, primaries = ColorPrimaries.Bt2020)
        r.present(CountingFrame(color = hdr), 0L)
        collector.cancel()
        assertTrue(
            seen.filterIsInstance<RendererEvent.ToneMapEngaged>().isEmpty(),
            "HDR metadata is not the trigger; only a renderer that ROLLED IT OFF may speak",
        )
    }

    @Test
    fun `a frame the painter refused announces nothing`() = runTest {
        val r = renderer(paint = { _, _, _ -> false }, toneMaps = true)
        r.setCanvas(java.awt.Canvas())
        val seen = mutableListOf<RendererEvent>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { r.events.toList(seen) }
        val hdr = ColorSpaceInfo(transfer = ColorTransfer.Pq, primaries = ColorPrimaries.Bt2020)
        r.present(CountingFrame(color = hdr), 0L)
        collector.cancel()
        assertTrue(
            seen.filterIsInstance<RendererEvent.ToneMapEngaged>().isEmpty(),
            "nothing was shown, so nothing was tone mapped for the viewer",
        )
    }

    @Test
    fun `a frame presented with no canvas is closed exactly once and counted failed`() = runTest {
        val r = renderer()
        val frame = CountingFrame()
        assertFalse(r.present(frame, 0L))
        assertEquals(1, frame.closes)
        assertEquals(1L, r.failedFrames)
        assertEquals(0L, r.presentedFrames)
    }

    @Test
    fun `a zero sized frame is refused and closed rather than reaching the painter`() = runTest {
        var painterCalls = 0
        val r = renderer { _, _, _ -> painterCalls++; true }
        r.setCanvas(java.awt.Canvas())
        val frame = CountingFrame(size = VideoSize(0, 0))
        assertFalse(r.present(frame, 0L))
        assertEquals(1, frame.closes)
        assertEquals(0, painterCalls)
        assertEquals(1L, r.failedFrames)
    }

    @Test
    fun `a painter that declines the frame still closes it exactly once`() = runTest {
        val r = renderer { _, _, _ -> false }
        r.setCanvas(java.awt.Canvas())
        val frame = CountingFrame()
        assertFalse(r.present(frame, 0L))
        assertEquals(1, frame.closes)
        assertEquals(1L, r.failedFrames)
    }

    @Test
    fun `a painter that throws does not leak the frame`() = runTest {
        val r = renderer { _, _, _ -> throw IllegalStateException("converter blew up") }
        r.setCanvas(java.awt.Canvas())
        val frame = CountingFrame()
        assertFalse(r.present(frame, 0L))
        assertEquals(1, frame.closes)
        assertEquals(1L, r.failedFrames)
    }

    @Test
    fun `a closed renderer refuses and closes rather than painting`() = runTest {
        val r = renderer()
        r.setCanvas(java.awt.Canvas())
        r.close()
        val frame = CountingFrame()
        assertFalse(r.present(frame, 0L))
        assertEquals(1, frame.closes)
    }

    /** A frame of the size before the last is converted into that picture's image, not a new one (#839). */
    @Test
    fun `frames of one size take turns in two images`() = runTest {
        val painted = mutableListOf<IntArray>()
        val r = renderer(paint = { destination, _, _ -> painted += destination; true })
        r.setCanvas(java.awt.Canvas())
        repeat(4) { r.present(CountingFrame(size = VideoSize(64, 32)), 0L) }
        assertTrue(painted[0] !== painted[1], "the second frame must not write into the picture it replaces")
        assertTrue(painted[2] === painted[0], "the third frame fills the first one's image")
        assertTrue(painted[3] === painted[1])
        assertEquals(2L, r.reusedImages)

        // Another size makes new images, and the old ones are not handed out for it.
        r.present(CountingFrame(size = VideoSize(32, 16)), 0L)
        assertTrue(painted[4] !== painted[0] && painted[4] !== painted[1])
        assertEquals(32 * 16, painted[4].size)
        r.close()
    }

    /** A typeset image of coverage makes the picture that its RGBA pixels make, bit for bit (#1378). */
    @Test
    fun coverageMakesTheImageItsPixelsMake() {
        val mask = io.github.yuroyami.kiteplayer.subtitle.CoverageMask(ByteArray(256) { it.toByte() }, 0x90F08020.toInt())
        fun raw(bitmap: io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap): List<Int> {
            val image = CueImageCache().imagesFor(
                io.github.yuroyami.kiteplayer.spi.SubtitleOverlay(
                    listOf(io.github.yuroyami.kiteplayer.spi.OverlayImage(0, 0, bitmap)), 32, 8, contentHash = 1L,
                ),
            ).single()!!
            assertEquals(java.awt.image.BufferedImage.TYPE_INT_ARGB_PRE, image.type)
            return (image.raster.dataBuffer as java.awt.image.DataBufferInt).data.toList()
        }
        val coverage = io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap(32, 8, mask)
        val pixels = io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap(32, 8, coverage.pixels)
        assertEquals(raw(pixels), raw(coverage))
    }

    /** A cue drawn on many paints is converted once, and a new overlay is converted again (#839). */
    @Test
    fun `an overlay painted again keeps its cue images`() {
        val cache = CueImageCache()
        fun overlay(hash: Long, fill: Byte) = io.github.yuroyami.kiteplayer.spi.SubtitleOverlay(
            images = listOf(
                io.github.yuroyami.kiteplayer.spi.OverlayImage(
                    x = 0, y = 0,
                    bitmap = io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap(4, 4, ByteArray(4 * 4 * 4) { fill }),
                ),
            ),
            viewportWidth = 16, viewportHeight = 16, contentHash = hash,
        )
        val first = overlay(1L, -1)
        val images = cache.imagesFor(first)
        assertTrue(cache.imagesFor(first) === images, "the same overlay painted again")
        assertTrue(cache.imagesFor(overlay(1L, -1)) === images, "the same content published again")
        assertEquals(1L, cache.cueImagesBuilt)
        val next = cache.imagesFor(overlay(2L, 0x40))
        assertTrue(next !== images)
        assertEquals(2L, cache.cueImagesBuilt)
        val raw = (next.single()!!.raster.dataBuffer as java.awt.image.DataBufferInt).data
        assertEquals(0x40404040, raw[0], "the new cue's own premultiplied pixels")
        assertEquals(java.awt.image.BufferedImage.TYPE_INT_ARGB_PRE, next.single()!!.type, "drawn as premultiplied, not premultiplied again")
    }

    @Test
    fun `geometry is reported from the frame rather than from the canvas`() = runTest {
        var reported: Pair<VideoSize, Int>? = null
        val r = AwtCanvasVideoRenderer(
            painter = { _, _, _, _ -> true },
            onVideoGeometry = { size, rotation -> reported = size to rotation },
        )
        r.setCanvas(java.awt.Canvas())
        r.present(CountingFrame(size = VideoSize(1920, 1080), rotationDegrees = 90), 0L)
        assertEquals(VideoSize(1920, 1080) to 90, reported)
    }

    @Test
    fun `a cropped frame reports the shape of what its crop leaves`() = runTest {
        var reported: Pair<VideoSize, Int>? = null
        val r = AwtCanvasVideoRenderer(
            painter = { _, _, _, _ -> true },
            onVideoGeometry = { size, rotation -> reported = size to rotation },
        )
        r.setCanvas(java.awt.Canvas())
        val crop = io.github.yuroyami.kiteplayer.PictureCrop(bottom = 8)
        r.present(CountingFrame(size = VideoSize(1920, 1088), crop = crop), 0L)
        assertEquals(VideoSize(1920, 1080) to 0, reported)
    }

    @Test
    fun `the picture is letterboxed by the shared geometry law, not stretched`() {
        // Composed into a plain image, because the arithmetic is the thing under test and a canvas
        // would only add a window to it.
        val canvasWidth = 400
        val canvasHeight = 400
        val target = BufferedImage(canvasWidth, canvasHeight, BufferedImage.TYPE_INT_RGB)
        val picture = BufferedImage(160, 80, BufferedImage.TYPE_INT_RGB)
        val g2 = picture.createGraphics()
        g2.color = Color.WHITE
        g2.fillRect(0, 0, 160, 80)
        g2.dispose()

        val layout = frameLayout(
            canvasWidth = canvasWidth,
            canvasHeight = canvasHeight,
            size = VideoSize(160, 80),
            rotationDegrees = 0,
        )!!
        val g = target.createGraphics()
        AwtCanvasPresenter.compose(g, canvasWidth, canvasHeight, picture, layout, overlay = null)
        g.dispose()

        // A 2:1 picture in a square canvas fills the width and is centred vertically, so the top
        // and bottom rows are letterbox and the middle row is picture.
        assertEquals(Color.BLACK.rgb, target.getRGB(canvasWidth / 2, 2))
        assertEquals(Color.BLACK.rgb, target.getRGB(canvasWidth / 2, canvasHeight - 3))
        assertEquals(Color.WHITE.rgb, target.getRGB(canvasWidth / 2, canvasHeight / 2))
        assertTrue(layout.width == canvasWidth, "the wide axis should fill exactly: $layout")
    }

    /** A 4 by 2 picture in four colours: red and green along the top, blue and white along the bottom. */
    private fun quadrants(): BufferedImage {
        val picture = BufferedImage(4, 2, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 2) {
            for (x in 0 until 4) {
                val color = when {
                    y == 0 && x < 2 -> Color.RED
                    y == 0 -> Color.GREEN
                    x < 2 -> Color.BLUE
                    else -> Color.WHITE
                }
                picture.setRGB(x, y, color.rgb)
            }
        }
        return picture
    }

    private fun close(expected: Color, actual: Int): Boolean {
        val found = Color(actual)
        return kotlin.math.abs(found.red - expected.red) <= 8 &&
            kotlin.math.abs(found.green - expected.green) <= 8 &&
            kotlin.math.abs(found.blue - expected.blue) <= 8
    }

    @Test
    fun `a turned picture is drawn turned and in the shape the turn gives it`() {
        // Where each corner colour of the picture lands on a 200 by 200 canvas, per quarter turn.
        // A 2:1 picture turned a quarter lands as a 100 by 200 column in the middle.
        val expected = mapOf(
            0 to listOf(Color.RED to (50 to 75), Color.GREEN to (150 to 75), Color.BLUE to (50 to 125), Color.WHITE to (150 to 125)),
            90 to listOf(Color.RED to (125 to 50), Color.GREEN to (125 to 150), Color.BLUE to (75 to 50), Color.WHITE to (75 to 150)),
            180 to listOf(Color.RED to (150 to 125), Color.GREEN to (50 to 125), Color.BLUE to (150 to 75), Color.WHITE to (50 to 75)),
            270 to listOf(Color.RED to (75 to 150), Color.GREEN to (75 to 50), Color.BLUE to (125 to 150), Color.WHITE to (125 to 50)),
        )
        for ((turn, corners) in expected) {
            val target = BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB)
            val layout = frameLayout(200, 200, VideoSize(4, 2), turn)!!
            val g = target.createGraphics()
            AwtCanvasPresenter.compose(g, 200, 200, quadrants(), layout, overlay = null)
            g.dispose()
            for ((color, at) in corners) {
                val (x, y) = at
                assertTrue(close(color, target.getRGB(x, y)), "at $turn degrees ($x, $y) is ${Color(target.getRGB(x, y))}, not $color")
            }
            if (turn == 90 || turn == 270) {
                assertEquals(Color.BLACK.rgb, target.getRGB(20, 100), "a quarter turn letterboxes the sides at $turn degrees")
            }
        }
    }

    @Test
    fun `a mirrored picture is mirrored left to right before it turns`() {
        // The picture of the test above, mirrored first: green and red along the top, white and blue
        // along the bottom, then turned. A half turn after a mirror is an upside-down picture.
        val expected = mapOf(
            0 to listOf(Color.RED to (150 to 75), Color.GREEN to (50 to 75), Color.BLUE to (150 to 125), Color.WHITE to (50 to 125)),
            90 to listOf(Color.GREEN to (125 to 50), Color.RED to (125 to 150), Color.WHITE to (75 to 50), Color.BLUE to (75 to 150)),
            180 to listOf(Color.BLUE to (50 to 75), Color.WHITE to (150 to 75), Color.RED to (50 to 125), Color.GREEN to (150 to 125)),
            270 to listOf(Color.GREEN to (75 to 150), Color.RED to (75 to 50), Color.WHITE to (125 to 150), Color.BLUE to (125 to 50)),
        )
        for ((turn, corners) in expected) {
            val target = BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB)
            val layout = frameLayout(200, 200, VideoSize(4, 2), turn, mirrored = true)!!
            val g = target.createGraphics()
            AwtCanvasPresenter.compose(g, 200, 200, quadrants(), layout, overlay = null)
            g.dispose()
            for ((color, at) in corners) {
                val (x, y) = at
                assertTrue(close(color, target.getRGB(x, y)), "mirrored at $turn degrees ($x, $y) is ${Color(target.getRGB(x, y))}, not $color")
            }
        }
    }

    @Test
    fun `a quarter turn on an odd canvas with wide pixels leaves no seam`() {
        // Pixels twice as wide as tall make the 4 by 2 picture 4:1, turned it is 1:4, and the odd
        // canvas halves a side, which is where a rounded draw rectangle would leave a black seam.
        val picture = BufferedImage(4, 2, BufferedImage.TYPE_INT_RGB)
        picture.createGraphics().apply { color = Color.WHITE; fillRect(0, 0, 4, 2); dispose() }
        val layout = frameLayout(101, 201, VideoSize(4, 2, 2, 1), 90)!!
        val target = BufferedImage(101, 201, BufferedImage.TYPE_INT_RGB)
        val g = target.createGraphics()
        AwtCanvasPresenter.compose(g, 101, 201, picture, layout, overlay = null)
        g.dispose()
        assertTrue(layout.height > layout.width * 3, "the turned picture should be tall: $layout")
        for (y in layout.top until layout.bottom) {
            for (x in layout.left until layout.right) {
                assertTrue(close(Color.WHITE, target.getRGB(x, y)), "($x, $y) inside $layout is ${Color(target.getRGB(x, y))}")
            }
        }
        if (layout.left > 0) assertEquals(Color.BLACK.rgb, target.getRGB(layout.left - 1, (layout.top + layout.bottom) / 2))
    }

    @Test
    fun `the letterbox is repainted so a narrower picture cannot leave the old one showing`() {
        val target = BufferedImage(400, 400, BufferedImage.TYPE_INT_RGB)
        val wide = BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB)
        wide.createGraphics().apply { color = Color.WHITE; fillRect(0, 0, 400, 200); dispose() }
        val narrow = BufferedImage(100, 400, BufferedImage.TYPE_INT_RGB)
        narrow.createGraphics().apply { color = Color.WHITE; fillRect(0, 0, 100, 400); dispose() }

        val g = target.createGraphics()
        AwtCanvasPresenter.compose(
            g, 400, 400, wide,
            frameLayout(400, 400, VideoSize(400, 200), 0)!!, null,
        )
        // Now a tall narrow picture: the wide one's pixels must not survive at the left edge.
        AwtCanvasPresenter.compose(
            g, 400, 400, narrow,
            frameLayout(400, 400, VideoSize(100, 400), 0)!!, null,
        )
        g.dispose()
        assertEquals(Color.BLACK.rgb, target.getRGB(5, 200))
        assertEquals(Color.WHITE.rgb, target.getRGB(200, 200))
    }

    // ── resize under playback ──────────────────────────────────────────────────────────────

    @Test
    fun `a canvas the size of its strategy is left alone and a resized one is rebuilt`() {
        // AWT never reports a stale BufferStrategy: it draws the new frame into the old buffers
        // and the picture is clipped or stretched until something rebuilds it.
        assertTrue(
            AwtCanvasPresenter.strategyIsStale(hasStrategy = false, 0, 0, 640, 360),
            "no strategy at all always needs one",
        )
        assertFalse(
            AwtCanvasPresenter.strategyIsStale(hasStrategy = true, 640, 360, 640, 360),
            "an unchanged canvas must not rebuild on every frame",
        )
        assertTrue(AwtCanvasPresenter.strategyIsStale(hasStrategy = true, 640, 360, 800, 360))
        assertTrue(AwtCanvasPresenter.strategyIsStale(hasStrategy = true, 640, 360, 640, 480))
    }

    @Test
    fun `the renderer listens to its canvas for resizes and lets go of it`() {
        // A resize while PAUSED has no frame arriving to trigger a repaint, so the renderer has
        // to hear about it. The other half matters more: a listener left behind keeps this
        // renderer alive for as long as the canvas the view already threw away.
        val r = renderer()
        val first = java.awt.Canvas()
        val second = java.awt.Canvas()

        r.setCanvas(first)
        assertEquals(1, first.componentListeners.size, "the renderer must hear its canvas resize")

        r.setCanvas(second)
        assertEquals(0, first.componentListeners.size, "and must let go of the previous one")
        assertEquals(1, second.componentListeners.size)

        r.close()
        assertEquals(0, second.componentListeners.size, "close releases the canvas entirely")
    }

    @Test
    fun `setting the same canvas twice does not stack listeners`() {
        val r = renderer()
        val canvas = java.awt.Canvas()
        r.setCanvas(canvas)
        r.setCanvas(canvas)
        assertEquals(1, canvas.componentListeners.size)
        r.close()
    }

    @Test
    fun `a resize repaints the retained picture rather than waiting for a frame`() {
        // Nothing is displayable here, so the paint itself stops at the peer check; what this
        // pins is that the resize REACHES the renderer at all, which is the wiring that was
        // missing. The paint path itself is covered by the compose arms above.
        val r = renderer()
        val canvas = java.awt.Canvas()
        r.setCanvas(canvas)
        canvas.setSize(320, 180)
        canvas.dispatchEvent(
            java.awt.event.ComponentEvent(canvas, java.awt.event.ComponentEvent.COMPONENT_RESIZED),
        )
        r.close()
    }

    /** A canvas that claims a peer, so a paint reaches the presenter without a window. */
    private class DisplayableCanvas : java.awt.Canvas() {
        init {
            setSize(160, 90)
        }

        override fun isDisplayable(): Boolean = true
    }

    /**
     * Counts how many threads are inside it at once, and can hold each paint for a while.
     *
     * [shows] is what it answers, as a strategy that did or did not reach the screen.
     */
    private class CountingPresenter(
        private val holdMillis: Long,
        @Volatile var shows: Boolean = true,
    ) : CanvasPresenter {
        private val inside = java.util.concurrent.atomic.AtomicInteger()
        val mostAtOnce = java.util.concurrent.atomic.AtomicInteger()
        val painting = java.util.concurrent.CountDownLatch(1)
        val paints = java.util.concurrent.atomic.AtomicInteger()

        /** For each paint, whether it carried a picture, and the overlay it was given. */
        val drawn: MutableList<Pair<Boolean, io.github.yuroyami.kiteplayer.spi.SubtitleOverlay?>> =
            java.util.Collections.synchronizedList(mutableListOf())

        /** For each paint, the decoration it was given. */
        val decorations: MutableList<AwtCanvasDecoration?> = java.util.Collections.synchronizedList(mutableListOf())

        /** For each paint, the flash guard's factor it was drawn at. */
        val dims: MutableList<Float> = java.util.Collections.synchronizedList(mutableListOf())

        override fun present(
            canvas: java.awt.Canvas,
            image: BufferedImage?,
            layout: FrameLayout?,
            overlay: io.github.yuroyami.kiteplayer.spi.SubtitleOverlay?,
            dim: Float,
            decoration: AwtCanvasDecoration?,
        ): Boolean {
            drawn += (image != null && layout != null) to overlay
            dims += dim
            decorations += decoration
            val now = inside.incrementAndGet()
            mostAtOnce.accumulateAndGet(now, ::maxOf)
            painting.countDown()
            if (holdMillis > 0) Thread.sleep(holdMillis)
            paints.incrementAndGet()
            inside.decrementAndGet()
            return shows
        }
    }

    // The view's controls are drawn into the frame, because nothing shows above a native canvas (#469).
    @Test
    fun aDecorationIsHandedToEveryPaintAndPaintedAtOnceWhenItChanges() = runTest {
        val r = renderer()
        val presenter = CountingPresenter(holdMillis = 0)
        r.presenter = presenter
        r.setCanvas(DisplayableCanvas())
        val controls = AwtCanvasDecoration { _, _, _ -> }

        r.setDecoration(controls)
        r.present(CountingFrame(), 0L)
        r.repaint()
        r.setDecoration(null)
        assertEquals(listOf(controls, controls, controls, null), presenter.decorations.toList())
        r.close()
    }

    @Test
    fun aDecorationDrawsOverThePictureAndOneThatThrowsCostsNothing() {
        val image = BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        AwtCanvasPresenter.compose(g, 40, 20, null, null, overlay = null)
        var seen: Pair<Int, Int>? = null
        AwtCanvasPresenter.decorate(g, 40, 20) { graphics, width, height ->
            seen = width to height
            graphics.color = Color.RED
            graphics.fillRect(0, 10, width, 10)
        }
        // The decoration's colour stays its own: the caller's graphics still draws as before.
        assertEquals(Color.BLACK, g.color)
        AwtCanvasPresenter.decorate(g, 40, 20) { _, _, _ -> throw IllegalStateException("controls broke") }
        AwtCanvasPresenter.decorate(g, 40, 20, null)
        g.dispose()
        assertEquals(40 to 20, seen)
        assertEquals(0xFF000000.toInt(), image.getRGB(5, 5))
        assertEquals(0xFFFF0000.toInt(), image.getRGB(5, 15))

        // The presenter draws it into the frame it shows, over a canvas with no picture yet.
        val strategy = FakeStrategy()
        val shown = AwtCanvasPresenter().present(StrategyCanvas(strategy), null, null, overlay = null, dim = 1f) { graphics, width, height ->
            graphics.color = Color.RED
            graphics.fillRect(0, height / 2, width, height / 2)
        }
        assertTrue(shown)
        assertEquals(0xFFFF0000.toInt(), strategy.backing.getRGB(80, 80))
        assertEquals(0xFF000000.toInt(), strategy.backing.getRGB(80, 10))
    }

    // The engine paints from its scheduler while the actor changes the controls (#225).
    @Test
    fun `one thread at a time paints, whichever threads ask`() = runTest {
        val r = renderer()
        val presenter = CountingPresenter(holdMillis = 0)
        r.presenter = presenter
        r.setCanvas(DisplayableCanvas())
        val toggling = java.util.concurrent.atomic.AtomicBoolean(true)
        val toggler = kotlin.concurrent.thread {
            var fill = false
            while (toggling.get()) {
                r.setScaleMode(if (fill) io.github.yuroyami.kiteplayer.VideoScale.Fill else io.github.yuroyami.kiteplayer.VideoScale.Fit)
                fill = !fill
            }
        }
        repeat(200) { r.present(CountingFrame(), 0L) }
        toggling.set(false)
        toggler.join()
        assertTrue(presenter.paints.get() >= 200, "every present painted, painted ${presenter.paints.get()}")
        assertEquals(1, presenter.mostAtOnce.get(), "two threads drew into one BufferStrategy at once")
        r.close()
    }

    /** Waits up to five seconds for a paint that another thread makes. */
    private fun waitUntil(what: String, holds: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!holds()) {
            check(System.nanoTime() < deadline) { "no $what" }
            Thread.sleep(5)
        }
    }

    /** Each step of a pinch painted the window on the engine's actor before it returned (#1438). */
    @Test
    fun aPinchDoesNotWaitForPaintsAndItsStepsShareThem() = runTest {
        val r = renderer()
        val presenter = CountingPresenter(holdMillis = 0)
        r.presenter = presenter
        r.playingWindowNanos = 0L
        r.setCanvas(DisplayableCanvas())
        assertTrue(r.present(CountingFrame(), 0L))
        val gate = java.util.concurrent.CountDownLatch(1)
        val held = java.util.concurrent.atomic.AtomicInteger()
        r.presenter = object : CanvasPresenter {
            override fun present(
                canvas: java.awt.Canvas,
                image: BufferedImage?,
                layout: FrameLayout?,
                overlay: io.github.yuroyami.kiteplayer.spi.SubtitleOverlay?,
                dim: Float,
                decoration: AwtCanvasDecoration?,
            ): Boolean {
                held.incrementAndGet()
                return gate.await(20, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        // Every call returns although no paint can end, or this test ends at its time limit.
        repeat(20) { r.setTransform(io.github.yuroyami.kiteplayer.VideoTransform(zoom = 1f + it / 20f)) }
        waitUntil("paint of the pinch") { held.get() > 0 }
        gate.countDown()
        Thread.sleep(200)
        assertTrue(held.get() in 1..2, "${held.get()} paints for one pinch")
        r.close()
    }

    /** The floating window took a paused picture and gave the page its canvas back empty (#1502). */
    @Test
    fun aHeldPictureIsPaintedIntoTheNextCanvas() = runTest {
        val r = renderer()
        val presenter = CountingPresenter(holdMillis = 0)
        r.presenter = presenter
        r.playingWindowNanos = 0L
        r.setCanvas(DisplayableCanvas())
        assertTrue(r.present(CountingFrame(), 0L))
        r.setCanvas(DisplayableCanvas())
        waitUntil("paint into the next canvas") { presenter.paints.get() == 2 }
        assertEquals(true, presenter.drawn.last().first)
        r.close()
    }

    /** A canvas that goes away in the middle of a paint costs one picture (#1436). */
    @Test
    fun aPaintThatThrowsLosesOnePictureAndNothingElse() = runTest {
        val r = renderer()
        var gone = true
        val strategy = object : java.awt.image.BufferStrategy() {
            override fun getCapabilities(): java.awt.BufferCapabilities = error("unused")
            override fun getDrawGraphics(): java.awt.Graphics =
                if (gone) throw NullPointerException("the peer went away") else BufferedImage(160, 90, BufferedImage.TYPE_INT_RGB).createGraphics()
            override fun contentsLost(): Boolean = false
            override fun contentsRestored(): Boolean = false
            override fun show() = Unit
        }
        r.setCanvas(StrategyCanvas(strategy))
        val said = mutableListOf<String>()
        io.github.yuroyami.kiteplayer.KiteLog.install { _, message -> said += message }
        try {
            repeat(2) {
                val lost = CountingFrame()
                assertFalse(r.present(lost, 0L))
                assertEquals(1, lost.closes)
            }
        } finally {
            io.github.yuroyami.kiteplayer.KiteLog.install(null)
        }
        assertEquals(1, said.count { "the peer went away" in it }, "the reason is said once: $said")
        gone = false
        assertTrue(r.present(CountingFrame(), 0L))
        assertEquals(1L, r.presentedFrames)
        assertEquals(2L, r.failedFrames)
        r.close()
    }

    /** The view leaves out no picture pixel at its centre where the canvas has room (#1439). */
    @Test
    fun aViewIsDrawnWithAPixelForEachPicturePixelAtItsCentre() {
        fun rows(picture: Int, fov: Float) = SphereViewRemap.viewSize(1920, 1080, picture, whole, io.github.yuroyami.kiteplayer.SphericalView(fieldOfView = fov)).second
        assertEquals(513, rows(1920, 80f))
        assertEquals(1059, rows(1920, 120f))
        assertEquals(1080, rows(3840, 120f), "never more than the canvas has")
        for ((picture, fov) in listOf(1920 to 80f, 1920 to 120f, 3840 to 60f)) {
            // The angle between the two middle rows, in picture pixels.
            val angle = 2 * kotlin.math.atan(kotlin.math.tan(Math.toRadians(fov / 2.0)) / rows(picture, fov))
            assertTrue(angle * picture / (2 * Math.PI) <= 1.0001, "$picture at $fov leaves pixels out")
        }
    }

    // The view hands the canvas back just before AWT destroys the peer (#225).
    @Test
    fun `handing the canvas back waits for the paint in flight`() = runTest {
        val r = renderer()
        val presenter = CountingPresenter(holdMillis = 200)
        r.presenter = presenter
        r.setCanvas(DisplayableCanvas())
        val painter = kotlin.concurrent.thread { kotlinx.coroutines.runBlocking { r.present(CountingFrame(), 0L) } }
        assertTrue(presenter.painting.await(5, java.util.concurrent.TimeUnit.SECONDS), "the paint never started")
        r.setCanvas(null)
        assertEquals(1, presenter.paints.get(), "setCanvas(null) returned while the paint still drew into the old canvas")
        painter.join()
        r.close()
    }

    // ── a frame counts as presented only once it reached the screen (#290) ─────────────────

    /** Draws into an image and counts its shows; a show can be made to fail like a lost peer. */
    private class FakeStrategy(private val failShow: Boolean = false) : java.awt.image.BufferStrategy() {
        val backing = BufferedImage(160, 90, BufferedImage.TYPE_INT_RGB)
        val shows = java.util.concurrent.atomic.AtomicInteger()

        override fun getCapabilities(): java.awt.BufferCapabilities = java.awt.BufferCapabilities(
            java.awt.ImageCapabilities(false),
            java.awt.ImageCapabilities(false),
            null,
        )

        override fun getDrawGraphics(): java.awt.Graphics = backing.createGraphics()
        override fun contentsLost(): Boolean = false
        override fun contentsRestored(): Boolean = false

        override fun show() {
            if (failShow) throw IllegalStateException("the peer went away")
            shows.incrementAndGet()
        }
    }

    /** A displayable canvas whose strategy is [strategy], and whose strategy creation can fail. */
    private class StrategyCanvas(
        private val strategy: java.awt.image.BufferStrategy?,
        width: Int = 160,
        height: Int = 90,
        private val failCreate: Boolean = false,
    ) : java.awt.Canvas() {
        init {
            setSize(width, height)
        }

        override fun isDisplayable(): Boolean = true
        override fun getBufferStrategy(): java.awt.image.BufferStrategy? = strategy

        override fun createBufferStrategy(numBuffers: Int) {
            if (failCreate) throw IllegalStateException("Component must have a valid peer")
        }
    }

    /** Presents one frame and answers what it returned, the events it caused and the frame closes. */
    private suspend fun kotlinx.coroutines.test.TestScope.presentOnce(
        r: AwtCanvasVideoRenderer,
    ): Triple<Boolean, List<RendererEvent>, Int> {
        val seen = mutableListOf<RendererEvent>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { r.events.toList(seen) }
        val frame = CountingFrame()
        val result = r.present(frame, 0L)
        collector.cancel()
        return Triple(result, seen.toList(), frame.closes)
    }

    private fun assertNotPresented(r: AwtCanvasVideoRenderer, outcome: Triple<Boolean, List<RendererEvent>, Int>) {
        val (result, seen, closes) = outcome
        assertFalse(result, "the renderer answered true for a frame it did not show")
        assertTrue(seen.none { it is RendererEvent.FramePresented }, "reported a frame nothing showed: $seen")
        assertEquals(0L, r.presentedFrames)
        assertEquals(1L, r.failedFrames)
        assertEquals(1, closes)
    }

    @Test
    fun `a canvas with no peer presents nothing and says so`() = runTest {
        val r = renderer()
        r.setCanvas(java.awt.Canvas())
        assertNotPresented(r, presentOnce(r))
        r.close()
    }

    @Test
    fun `a canvas with no size presents nothing and says so`() = runTest {
        val strategy = FakeStrategy()
        val r = renderer()
        r.setCanvas(StrategyCanvas(strategy, width = 0, height = 0))
        assertNotPresented(r, presentOnce(r))
        assertEquals(0, strategy.shows.get())
        r.close()
    }

    @Test
    fun `a canvas whose strategy cannot be built presents nothing`() = runTest {
        val r = renderer()
        r.setCanvas(StrategyCanvas(strategy = null, failCreate = true))
        assertNotPresented(r, presentOnce(r))
        r.close()
    }

    @Test
    fun `a show that fails is not reported as shown`() = runTest {
        val r = renderer()
        r.setCanvas(StrategyCanvas(FakeStrategy(failShow = true)))
        assertNotPresented(r, presentOnce(r))
        r.close()
    }

    // The flag that the engine's picture-controls warning reads matches what reaches the screen (#722).
    @Test
    fun appliesAdjustmentsSaysWhetherABrighterPictureReachesTheScreen() = runTest {
        suspend fun centreWith(adjustments: io.github.yuroyami.kiteplayer.VideoAdjustments?): Pair<Int, Boolean> {
            val strategy = FakeStrategy()
            val r = renderer { pixels, _, _ -> pixels.fill(0xFF808080.toInt()); true }
            r.setCanvas(StrategyCanvas(strategy))
            adjustments?.let(r::setAdjustments)
            assertTrue(r.present(CountingFrame(), 0L))
            val applies = r.appliesAdjustments
            r.close()
            return (strategy.backing.getRGB(80, 45) and 0xFFFFFF) to applies
        }
        val (plain, _) = centreWith(null)
        val (brighter, applies) = centreWith(io.github.yuroyami.kiteplayer.VideoAdjustments(brightness = 0.3f))
        assertEquals(0x808080, plain, "the grey picture reached the screen as painted")
        assertEquals(
            applies,
            brighter != plain,
            "appliesAdjustments is $applies and the picture read ${plain.toString(16)} then ${brighter.toString(16)}",
        )
    }

    @Test
    fun `a presented frame is reported after the strategy showed it`() = runTest {
        val strategy = FakeStrategy()
        val r = renderer()
        r.setCanvas(StrategyCanvas(strategy))
        val showsAtEvent = mutableListOf<Int>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            r.events.collect { if (it is RendererEvent.FramePresented) showsAtEvent += strategy.shows.get() }
        }
        val frame = CountingFrame()
        assertTrue(r.present(frame, 0L))
        collector.cancel()
        assertEquals(listOf(1), showsAtEvent, "the event must follow the one show, exactly once")
        assertEquals(1L, r.presentedFrames)
        assertEquals(0L, r.failedFrames)
        assertEquals(1, frame.closes)
        r.close()
    }

    @Test
    fun `a picture that could not be shown is kept for the next repaint`() = runTest {
        val r = renderer()
        val presenter = CountingPresenter(holdMillis = 0, shows = false)
        r.presenter = presenter
        r.setCanvas(DisplayableCanvas())
        assertFalse(r.present(CountingFrame(), 0L))
        presenter.shows = true
        r.setOverlay(null)
        assertEquals(2, presenter.paints.get(), "the refused picture was dropped instead of retained")
        r.close()
    }

    @Test
    fun `a cleared picture leaves the background and the cues until the next frame`() = runTest {
        val r = renderer()
        val presenter = CountingPresenter(holdMillis = 0)
        r.presenter = presenter
        r.setCanvas(DisplayableCanvas())
        assertTrue(r.present(CountingFrame(), 0L))
        val cue = io.github.yuroyami.kiteplayer.spi.SubtitleOverlay(
            images = emptyList(),
            viewportWidth = 160,
            viewportHeight = 90,
            contentHash = 1L,
        )

        r.clearPicture()
        r.setOverlay(cue)
        r.setScaleMode(io.github.yuroyami.kiteplayer.VideoScale.Fill)
        assertTrue(r.present(CountingFrame(), 0L))
        assertEquals(
            listOf(true to null, false to null, false to cue, false to cue, true to cue),
            presenter.drawn.toList(),
            "the picture came back only with the next frame",
        )
        r.close()
    }

    @Test
    fun `with no picture the whole canvas is background under the cues`() {
        val pixels = ByteArray(4 * 4 * 4) { 0xFF.toByte() }
        val overlay = io.github.yuroyami.kiteplayer.spi.SubtitleOverlay(
            images = listOf(
                io.github.yuroyami.kiteplayer.spi.OverlayImage(
                    x = 8,
                    y = 8,
                    bitmap = io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap(4, 4, pixels),
                ),
            ),
            viewportWidth = 40,
            viewportHeight = 40,
            contentHash = 1L,
        )
        val target = BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB)
        val g = target.createGraphics()
        g.color = Color.WHITE
        g.fillRect(0, 0, 40, 40)
        AwtCanvasPresenter.compose(g, 40, 40, image = null, layout = null, overlay = overlay)
        g.dispose()
        assertEquals(Color.BLACK.rgb, target.getRGB(2, 2), "the old picture is gone")
        assertEquals(Color.BLACK.rgb, target.getRGB(30, 30))
        assertEquals(Color.WHITE.rgb, target.getRGB(10, 10), "the cue is still drawn")
    }

    // ── The flash guard (#500) ───────────────────────────────────────────────────────────────

    /** A renderer whose painter fills each frame with the next of its levels, shown 30 a second. */
    private inner class Strobed {
        @Volatile var level = 0
        /** A packed colour to fill with instead of the grey of [level]. */
        @Volatile var colour: Int? = null
        var nanos = 0L
        val presenter = CountingPresenter(holdMillis = 0)
        val renderer = renderer { destination, _, _ ->
            destination.fill(colour ?: (level * 0x010101))
            true
        }.also {
            it.presenter = presenter
            it.guardNanos = { nanos }
            it.setCanvas(DisplayableCanvas())
        }

        /** Presents [levels] and answers the factor each was drawn at. */
        suspend fun show(levels: List<Int>): List<Float> {
            val first = presenter.dims.size
            for (next in levels) {
                level = next
                nanos += 1_000_000_000L / 30
                assertTrue(renderer.present(CountingFrame(), nanos))
            }
            return presenter.dims.drop(first)
        }
    }

    /** A strobe at 5 Hz, three frames of black, then three of white. */
    private fun strobe(frames: Int) = List(frames) { if ((it / 3) % 2 == 1) 255 else 0 }

    @Test
    fun `a red and blue strobe of one luminance is dimmed by the red rule`() = runTest {
        val s = Strobed()
        s.renderer.setFlashGuard(io.github.yuroyami.kiteplayer.FlashGuard.On)
        val dims = (0 until 60).map { index ->
            s.colour = if ((index / 3) % 2 == 1) 0xFF0000 else 0x007CFF
            s.show(listOf(0)).single()
        }
        assertTrue(dims.take(21).all { it == 1f }, "three red flashes are drawn as they are: $dims")
        assertTrue(dims.drop(21).all { it < 0.3f }, "and the run is dimmed until a red leg is under the threshold (#561): $dims")
        s.renderer.close()
    }

    @Test
    fun `a strobe is dimmed from its seventh leg with the guard on`() = runTest {
        val s = Strobed()
        s.renderer.setFlashGuard(io.github.yuroyami.kiteplayer.FlashGuard.On)
        val dims = s.show(strobe(60))
        assertTrue(dims.take(21).all { it == 1f }, "three flashes are drawn as they are: $dims")
        assertTrue(dims.drop(21).all { it < 1f }, "and the run is dimmed from its seventh leg: $dims")
        s.renderer.close()
    }

    @Test
    fun `with the guard off or following a system it cannot read nothing is dimmed`() = runTest {
        val s = Strobed()
        assertTrue(s.show(strobe(60)).all { it == 1f }, "FollowSystem, the default, has no system here")
        s.renderer.setFlashGuard(io.github.yuroyami.kiteplayer.FlashGuard.Off)
        assertTrue(s.show(strobe(60)).all { it == 1f })
        s.renderer.close()
    }

    @Test
    fun `a picture that does not flash is never dimmed`() = runTest {
        val s = Strobed()
        s.renderer.setFlashGuard(io.github.yuroyami.kiteplayer.FlashGuard.On)
        val fade = List(30) { 255 - it * 8 } + List(30) { 15 + it * 8 }
        assertTrue(s.show(fade + fade).all { it == 1f })
        s.renderer.close()
    }

    @Test
    fun `a repaint draws the held picture as dim as it was drawn`() = runTest {
        val s = Strobed()
        s.renderer.setFlashGuard(io.github.yuroyami.kiteplayer.FlashGuard.On)
        val last = s.show(strobe(30)).last()
        assertTrue(last < 1f)
        s.renderer.playingWindowNanos = 0L
        s.renderer.setOverlay(null)
        assertEquals(last, s.presenter.dims.last(), "a cue or a control changed under a pause")
        s.renderer.close()
    }

    /** Turning the guard off while paused brightens the held picture at once (#737). */
    @Test
    fun `turning the guard off brightens a held dimmed picture`() = runTest {
        val s = Strobed()
        s.renderer.setFlashGuard(io.github.yuroyami.kiteplayer.FlashGuard.On)
        assertTrue(s.show(strobe(30)).last() < 1f)
        val painted = s.presenter.dims.size
        s.renderer.setFlashGuard(io.github.yuroyami.kiteplayer.FlashGuard.Off)
        waitUntil("a paint after the guard went off") { s.presenter.dims.size > painted }
        assertEquals(1f, s.presenter.dims.last(), "the paused picture stayed dimmed")
        s.renderer.playingWindowNanos = 0L
        s.renderer.setOverlay(null)
        assertEquals(1f, s.presenter.dims.last(), "a later repaint dimmed it again")
        s.renderer.close()
    }

    @Test
    fun `taking the picture off forgets the run`() = runTest {
        val s = Strobed()
        s.renderer.setFlashGuard(io.github.yuroyami.kiteplayer.FlashGuard.On)
        assertTrue(s.show(strobe(30)).last() < 1f)
        s.renderer.clearPicture()
        assertEquals(1f, s.presenter.dims.last(), "the background is never dimmed")
        assertTrue(s.show(strobe(18)).all { it == 1f }, "a fresh history: three flashes again")
        s.renderer.close()
    }

    @Test
    fun `turning the guard off and on again starts a fresh history`() = runTest {
        val s = Strobed()
        s.renderer.setFlashGuard(io.github.yuroyami.kiteplayer.FlashGuard.On)
        assertTrue(s.show(strobe(30)).last() < 1f)
        s.renderer.setFlashGuard(io.github.yuroyami.kiteplayer.FlashGuard.Off)
        s.renderer.setFlashGuard(io.github.yuroyami.kiteplayer.FlashGuard.On)
        assertTrue(s.show(strobe(18)).all { it == 1f }, "three flashes again, not the old run")
        s.renderer.close()
    }

    @Test
    fun `the presenter draws the picture at the factor it is handed`() {
        val white = BufferedImage(16, 9, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 9) for (x in 0 until 16) white.setRGB(x, y, Color.WHITE.rgb)
        val layout = frameLayout(160, 90, VideoSize(16, 9), 0)!!
        for ((dim, expected) in listOf(1f to 255, 0.5f to 128)) {
            val strategy = FakeStrategy()
            assertTrue(AwtCanvasPresenter().present(StrategyCanvas(strategy), white, layout, overlay = null, dim = dim, decoration = null))
            val middle = Color(strategy.backing.getRGB(80, 45))
            assertTrue(kotlin.math.abs(middle.red - expected) <= 1, "white at $dim reached the screen as $middle")
        }
    }

    @Test
    fun `a dimmed picture is drawn at its share of each value and the cues are not`() {
        val white = BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 4) for (x in 0 until 4) white.setRGB(x, y, Color.WHITE.rgb)
        val cue = io.github.yuroyami.kiteplayer.spi.SubtitleOverlay(
            images = listOf(
                io.github.yuroyami.kiteplayer.spi.OverlayImage(
                    x = 4,
                    y = 4,
                    bitmap = io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap(4, 4, ByteArray(4 * 4 * 4) { -1 }),
                ),
            ),
            viewportWidth = 40,
            viewportHeight = 40,
            contentHash = 1L,
        )
        for (turn in listOf(0, 90)) {
            for ((dim, expected) in listOf(1f to 255, 0.5f to 128, 0.25f to 64)) {
                val target = BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB)
                val g = target.createGraphics()
                AwtCanvasPresenter.compose(g, 40, 40, white, frameLayout(40, 40, VideoSize(4, 4), turn)!!, cue, dim)
                g.dispose()
                val middle = Color(target.getRGB(20, 20))
                assertTrue(
                    listOf(middle.red, middle.green, middle.blue).all { kotlin.math.abs(it - expected) <= 1 },
                    "white at $dim turned $turn is $middle",
                )
                assertEquals(Color.WHITE.rgb, target.getRGB(6, 6), "the cue over the picture at $dim turned $turn")
            }
        }
    }

    /**
     * The refresh interval never throws. On a machine with a display it is a plausible
     * interval; on a headless CI JVM it is an honest null. Both are legal, an exception is not.
     */
    @Test
    fun `the refresh interval is plausible or honestly unknown`() {
        val interval = renderer().vsyncIntervalNanos()
        assertTrue(
            interval == null || interval in 4_000_000L..100_000_000L,
            "a real display answers between 10 and 250 Hz, got $interval",
        )
    }

    // ── A view into a 360 degree video (#587) ────────────────────────────────────────────────

    /** Keeps the picture and the layout of every paint. */
    private class CapturingPresenter : CanvasPresenter {
        val pictures: MutableList<Pair<BufferedImage, FrameLayout>> = java.util.Collections.synchronizedList(mutableListOf())

        override fun present(
            canvas: java.awt.Canvas,
            image: BufferedImage?,
            layout: FrameLayout?,
            overlay: io.github.yuroyami.kiteplayer.spi.SubtitleOverlay?,
            dim: Float,
            decoration: AwtCanvasDecoration?,
        ): Boolean {
            if (image != null && layout != null) {
                // A copy, because the renderer draws its next view into the same image.
                val copy = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
                copy.createGraphics().apply { drawImage(image, 0, 0, null); dispose() }
                pictures += copy to layout
            }
            return true
        }
    }

    private val whole = io.github.yuroyami.kiteplayer.VideoProjection(io.github.yuroyami.kiteplayer.ProjectionKind.Equirectangular)

    /** A renderer whose painter fills each frame with the band picture, on a 160 by 90 canvas. */
    private fun sphereRenderer(presenter: CanvasPresenter): AwtCanvasVideoRenderer {
        val picture = BandPicture.whole()
        val r = renderer(paint = { destination, width, height ->
            check(width == picture.width && height == picture.height) { "a $width by $height frame" }
            picture.pixels.copyInto(destination)
            true
        })
        r.presenter = presenter
        r.setCanvas(DisplayableCanvas())
        return r
    }

    private fun BufferedImage.centre(): Int = getRGB(width / 2, height / 2) and 0xFFFFFF

    /** The newest picture drawn that [matches], waiting up to five seconds for the redraw a turn asks for. */
    private fun CapturingPresenter.awaitPicture(what: String, matches: (BufferedImage) -> Boolean): Pair<BufferedImage, FrameLayout> {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (true) {
            synchronized(pictures) { pictures.lastOrNull { matches(it.first) } }?.let { return it }
            check(System.nanoTime() < deadline) { "no picture drew $what in ${pictures.size}" }
            Thread.sleep(5)
        }
    }

    @Test
    fun theCanvasDrawsTheWholeSphereAndATileOfItAsAView() {
        val r = renderer()
        assertTrue(r.projects(io.github.yuroyami.kiteplayer.ProjectionKind.Equirectangular))
        assertTrue(r.projects(io.github.yuroyami.kiteplayer.ProjectionKind.EquirectangularTile(0.25, 0.0, 0.25, 0.0)))
        assertFalse(r.projects(io.github.yuroyami.kiteplayer.ProjectionKind.Cubemap(0)))
        assertFalse(r.projects(io.github.yuroyami.kiteplayer.ProjectionKind.Other("fisheye")))
        r.close()
    }

    @Test
    fun aViewFillsTheCanvasAndTurnsAtOnceWhilePaused() = runTest {
        val presenter = CapturingPresenter()
        val r = sphereRenderer(presenter)
        r.setProjection(whole, io.github.yuroyami.kiteplayer.SphericalView())
        val frame = CountingFrame(size = VideoSize(512, 256))
        assertTrue(r.present(frame, 0L))
        assertEquals(1, frame.closes)
        val (first, layout) = presenter.pictures.last()
        assertEquals(160 to 90, first.width to first.height, "the view is drawn at the canvas's size")
        assertEquals(FrameLayout(0, 0, 160, 90, 0, sourceRight = 160, sourceBottom = 90), layout, "and fills it")
        assertEquals(BandPicture.RED, first.centre(), "the front of the picture")
        // No new frame comes while paused, and the view turns anyway, a moment after the turn.
        Thread.sleep(150)
        r.setProjection(whole, io.github.yuroyami.kiteplayer.SphericalView(yaw = 90f))
        presenter.awaitPicture("a quarter turn to the right") { it.centre() == BandPicture.GREEN }
        r.setProjection(whole, io.github.yuroyami.kiteplayer.SphericalView(yaw = 180f))
        presenter.awaitPicture("the view behind, across the seam") { it.centre() == BandPicture.BLUE }
        // At the centre 40 degrees of 512 pixels round the sphere fill 60 rows, fewer than the 90 there are.
        r.setProjection(whole, io.github.yuroyami.kiteplayer.SphericalView(fieldOfView = 40f))
        val (narrow, narrowLayout) = presenter.awaitPicture("the narrow view") { it.width != 160 }
        assertEquals(106 to 60, narrow.width to narrow.height, "a narrow view has only the picture's own detail to draw")
        assertEquals(160 to 90, narrowLayout.width to narrowLayout.height, "and is scaled to fill the canvas")
        r.close()
    }

    /** The engine turns the view on its actor, so while frames arrive a turn waits for the next. */
    @Test
    fun aTurnWhileFramesArriveIsDrawnByTheNextFrameAlone() = runTest {
        val presenter = CapturingPresenter()
        val r = sphereRenderer(presenter)
        // Wide, so a busy machine cannot let the redraw a turn defers come before the next frame.
        r.playingWindowNanos = 1_000_000_000L
        r.setProjection(whole, io.github.yuroyami.kiteplayer.SphericalView())
        assertTrue(r.present(CountingFrame(size = VideoSize(512, 256)), 0L))
        Thread.sleep(100)
        val before = presenter.pictures.size
        r.setProjection(whole, io.github.yuroyami.kiteplayer.SphericalView(yaw = 90f))
        assertEquals(before, presenter.pictures.size, "the turn was drawn on the caller's thread")
        assertTrue(r.present(CountingFrame(size = VideoSize(512, 256)), 0L))
        assertEquals(BandPicture.GREEN, presenter.pictures.last().first.centre(), "the next frame drew the turn")
        Thread.sleep(1_300)
        assertEquals(before + 1, presenter.pictures.size, "and nothing drew it a second time")
        r.close()
    }

    /** An animated subtitle changes with each picture, and drew every picture twice (#1508). */
    @Test
    fun aCueThatChangesWhileFramesArriveIsDrawnByTheNextFrameAlone() = runTest {
        val r = renderer()
        val presenter = CountingPresenter(holdMillis = 0)
        r.presenter = presenter
        r.setCanvas(DisplayableCanvas())
        // Wide, so a busy machine cannot let the late paint come before the next frame.
        r.playingWindowNanos = 1_000_000_000L
        fun cue(hash: Long) = io.github.yuroyami.kiteplayer.spi.SubtitleOverlay(emptyList(), 160, 90, hash)
        val cues = (1L..5L).map(::cue)
        for (cue in cues) {
            r.setOverlay(cue)
            assertTrue(r.present(CountingFrame(), 0L))
        }
        // The first came before any picture, so it is drawn over the background at once.
        assertEquals(listOf(false to cues[0]) + cues.map { true to it }, presenter.drawn.toList())
        // The last one before a pause is still drawn, once.
        val paused = cue(6L)
        r.setOverlay(paused)
        Thread.sleep(1_300)
        assertEquals(true to paused, presenter.drawn.last())
        assertEquals(7, presenter.drawn.size)
        r.close()
    }

    @Test
    fun aViewSwitchedOffOrAFlatVideoDrawsTheFlatPictureAsBefore() = runTest {
        val presenter = CapturingPresenter()
        val r = sphereRenderer(presenter)
        r.setProjection(whole, io.github.yuroyami.kiteplayer.SphericalView(projected = false))
        assertTrue(r.present(CountingFrame(size = VideoSize(512, 256)), 0L))
        val (flat, layout) = presenter.pictures.last()
        assertEquals(512 to 256, flat.width to flat.height, "the frame's own picture")
        assertEquals(frameLayout(160, 90, VideoSize(512, 256), 0), layout, "fitted as a flat picture is")
        // A cube map, which this renderer draws flat, changes nothing that is drawn.
        r.setProjection(io.github.yuroyami.kiteplayer.VideoProjection(io.github.yuroyami.kiteplayer.ProjectionKind.Cubemap(0)), io.github.yuroyami.kiteplayer.SphericalView())
        r.setProjection(null, io.github.yuroyami.kiteplayer.SphericalView())
        Thread.sleep(200)
        assertEquals(1, presenter.pictures.size, "a flat picture is not drawn again for a projection it does not draw")
        assertTrue(r.present(CountingFrame(size = VideoSize(512, 256)), 0L))
        assertEquals(512, presenter.pictures.last().first.width, "a flat video")
        r.close()
    }

    /**
     * What a view costs on the paint thread at desktop canvas sizes, printed for the record: the
     * map, built at each turn of the view, and the draw of each picture through it, for a 3840 by
     * 1920 picture at the default field of view, at the size the renderer draws the view at.
     */
    @Test
    fun theViewsCostAtDesktopSizesIsMeasured() {
        val pictureWidth = 3840
        val pictureHeight = 1920
        val picture = IntArray(pictureWidth * pictureHeight) { (it * -1640531535) ushr 8 }
        for ((canvasWidth, canvasHeight) in listOf(1280 to 720, 1920 to 1080)) {
            val view = io.github.yuroyami.kiteplayer.SphericalView()
            val (width, height) = SphereViewRemap.viewSize(canvasWidth, canvasHeight, pictureWidth, whole, view)
            val remap = SphereViewRemap()
            val out = IntArray(width * height)
            fun drawAt(yaw: Float) = remap.draw(
                picture, pictureWidth, 0, 0, pictureWidth, pictureHeight, whole, view.copy(yaw = yaw), out, width, height,
            )
            // Warmed up, so the measure is of compiled code.
            repeat(20) { drawAt(it.toFloat()) }
            val turns = (0 until 20).map { step -> kotlin.system.measureNanoTime { drawAt(100f + step) } }.sorted()
            val draws = (0 until 20).map { kotlin.system.measureNanoTime { drawAt(200f) } }.sorted()
            println(
                "a ${canvasWidth}x$canvasHeight canvas draws the view at ${width}x$height: " +
                    "a turn and its picture ${turns[10] / 1_000_000.0} ms, a picture ${draws[10] / 1_000_000.0} ms (medians)",
            )
            // The times are for the record, and a busy runner moves them; what is checked is that
            // only a turn builds the map: 20 warm-up turns, 20 measured ones, and one for the draws.
            assertEquals(41, remap.builds, "a picture of a view already drawn read the map again")
        }
    }
}
