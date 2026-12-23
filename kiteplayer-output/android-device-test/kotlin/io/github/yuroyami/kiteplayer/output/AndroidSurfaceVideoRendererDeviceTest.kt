package io.github.yuroyami.kiteplayer.output

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On the named emulator: a real SurfaceView hosted only by [RendererTestActivity],
 * one asymmetric red-left/blue-right frame observed through PixelCopy with black letterbox, the
 * same frame at 90 degrees with the axes swapped, then Surface destruction with the next present
 * refusing plus one SurfaceLost, without touching audio. The renderer is closed before the
 * Activity gives the Surface back, which is the caller contract the KDoc states.
 */
@RunWith(AndroidJUnit4::class)
class AndroidSurfaceVideoRendererDeviceTest {

    private class DeviceFrame(
        width: Int,
        height: Int,
        override val rotationDegrees: Int,
    ) : VideoFrame {
        override val pts: Pts = Pts(0)
        override val duration: Pts? = null
        override val size: VideoSize = VideoSize(width, height)
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Rgba
        override val colorSpace: ColorSpaceInfo = ColorSpaceInfo.Unspecified
        override val hardwareSurface: HwSurfaceKind? = null
        override val generation: Generation = Generation(0)
        override fun close() = Unit
    }

    /** Left half red, right half blue, tightly packed RGBA in the frame's own orientation. */
    private fun redLeftBlueRight(frame: VideoFrame): ByteArray {
        val w = frame.size.width
        val h = frame.size.height
        val out = ByteArray(w * h * 4)
        var at = 0
        for (y in 0 until h) for (x in 0 until w) {
            if (x < w / 2) {
                out[at] = -1 /* 0xFF red */
            } else {
                out[at + 2] = -1 /* 0xFF blue */
            }
            out[at + 3] = -1
            at += 4
        }
        return out
    }

    private fun pixelCopy(view: android.view.SurfaceView): Bitmap {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val done = CountDownLatch(1)
        var result = -1
        PixelCopy.request(view, bitmap, { copyResult ->
            result = copyResult
            done.countDown()
        }, Handler(Looper.getMainLooper()))
        assertTrue(done.await(5, TimeUnit.SECONDS), "PixelCopy must complete")
        assertEquals(PixelCopy.SUCCESS, result)
        return bitmap
    }

    private fun assertNear(expected: Int, actual: Int, what: String) {
        /* The software canvas filters when scaling; centre samples stay saturated but not exact. */
        assertTrue(
            abs(Color.red(expected) - Color.red(actual)) <= 24 &&
                abs(Color.green(expected) - Color.green(actual)) <= 24 &&
                abs(Color.blue(expected) - Color.blue(actual)) <= 24,
            "$what: expected ~${Integer.toHexString(expected)}, got ${Integer.toHexString(actual)}",
        )
    }

    /**
     * The Android device proof for subtitles: a white cue composites ABOVE the
     * picture with non-black pixels at its spot, while the picture beside it stays the picture.
     */
    @Test
    fun overlayPixelsCompositeAboveThePicture(): Unit = runBlocking {
        val scenario = ActivityScenario.launch(RendererTestActivity::class.java)
        try {
            var activity: RendererTestActivity? = null
            scenario.onActivity { activity = it }
            val host = activity!!
            assertTrue(host.surfaceCreated.await(10, TimeUnit.SECONDS), "the Surface must be created")

            val renderer = AndroidSurfaceVideoRenderer(
                surface = host.surfaceView.holder.surface,
                convert = ::redLeftBlueRight,
            )
            val view = host.surfaceView
            /* The cue: a white bar authored against the view's own size, sitting mid-picture. */
            val cueWidth = view.width / 4
            val cueHeight = view.height / 8
            val cueX = (view.width - cueWidth) / 2
            val cueY = view.height / 2 - cueHeight / 2
            renderer.setOverlay(
                io.github.yuroyami.kiteplayer.spi.SubtitleOverlay(
                    images = listOf(
                        io.github.yuroyami.kiteplayer.spi.OverlayImage(
                            x = cueX,
                            y = cueY,
                            bitmap = io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap(
                                cueWidth,
                                cueHeight,
                                ByteArray(cueWidth * cueHeight * 4) { -1 },
                            ),
                        ),
                        // A typeset image above the first: one colour and its coverage (#1378).
                        io.github.yuroyami.kiteplayer.spi.OverlayImage(
                            x = cueX,
                            y = 0,
                            bitmap = io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap(
                                cueWidth,
                                cueHeight,
                                io.github.yuroyami.kiteplayer.subtitle.CoverageMask(
                                    ByteArray(cueWidth * cueHeight) { -1 },
                                    Color.GREEN,
                                ),
                            ),
                        ),
                    ),
                    viewportWidth = view.width,
                    viewportHeight = view.height,
                    contentHash = 4711L,
                ),
            )
            /* A full-canvas frame, so the cue provably sits ABOVE picture rather than letterbox. */
            assertTrue(renderer.present(DeviceFrame(view.width, view.height, rotationDegrees = 0), 0))
            val started = System.nanoTime()
            while (renderer.presentedFrames < 1 && System.nanoTime() - started < 5_000_000_000L) {
                Thread.sleep(10)
            }
            assertEquals(1L, renderer.presentedFrames)
            Thread.sleep(100) /* one composition */

            val composed = pixelCopy(view)
            assertNear(
                Color.WHITE,
                composed.getPixel(view.width / 2, view.height / 2),
                "the cue centre is white above the picture",
            )
            assertNear(
                Color.GREEN,
                composed.getPixel(view.width / 2, cueHeight / 2),
                "the coverage is drawn in its own colour",
            )
            assertNear(
                Color.RED,
                composed.getPixel(view.width / 8, view.height / 2),
                "the picture's red half survives beside the cue",
            )
            assertNear(
                Color.BLUE,
                composed.getPixel(view.width - view.width / 8, view.height / 2),
                "the picture's blue half survives beside the cue",
            )
            renderer.close()
        } finally {
            scenario.close()
        }
    }

    @Test
    fun drawsAsymmetricFrameRotatesAndSurvivesSurfaceLoss(): Unit = runBlocking {
        val scenario = ActivityScenario.launch(RendererTestActivity::class.java)
        try {
            var activity: RendererTestActivity? = null
            scenario.onActivity { activity = it }
            val host = activity!!
            assertTrue(host.surfaceCreated.await(10, TimeUnit.SECONDS), "the Surface must be created")

            val renderer = AndroidSurfaceVideoRenderer(
                surface = host.surfaceView.holder.surface,
                convert = ::redLeftBlueRight,
            )
            /* A 2:1 frame on a portrait-ish canvas letterboxes top and bottom. */
            assertTrue(renderer.present(DeviceFrame(320, 160, rotationDegrees = 0), 0))
            val started = System.nanoTime()
            while (renderer.presentedFrames < 1 && System.nanoTime() - started < 5_000_000_000L) {
                Thread.sleep(10)
            }
            assertEquals(1L, renderer.presentedFrames)
            Thread.sleep(100) /* one composition */

            val view = host.surfaceView
            val flat = pixelCopy(view)
            val cx = view.width / 2
            val cy = view.height / 2
            val quarter = view.width / 4
            assertNear(Color.RED, flat.getPixel(cx - quarter, cy), "left half is red")
            assertNear(Color.BLUE, flat.getPixel(cx + quarter, cy), "right half is blue")
            assertNear(Color.BLACK, flat.getPixel(cx, 2), "the letterbox above is black")
            assertNear(Color.BLACK, flat.getPixel(cx, view.height - 3), "the letterbox below is black")

            /* The same picture turned 90 degrees clockwise: red moves to the TOP half. */
            assertTrue(renderer.present(DeviceFrame(320, 160, rotationDegrees = 90), 0))
            while (renderer.presentedFrames < 2 && System.nanoTime() - started < 10_000_000_000L) {
                Thread.sleep(10)
            }
            assertEquals(2L, renderer.presentedFrames)
            Thread.sleep(100)
            val turned = pixelCopy(view)
            val quarterY = view.height / 4
            assertNear(Color.RED, turned.getPixel(cx, cy - quarterY), "after 90 degrees red is on top")
            assertNear(Color.BLUE, turned.getPixel(cx, cy + quarterY), "after 90 degrees blue is below")

            /* Destroy the Surface out from under the renderer: refusal plus one SurfaceLost. */
            scenario.onActivity { it.setContentView(android.view.View(it)) }
            assertTrue(host.surfaceDestroyed.await(10, TimeUnit.SECONDS), "the Surface must be destroyed")
            assertFalse(renderer.present(DeviceFrame(320, 160, rotationDegrees = 0), 0))
            withTimeout(5_000) {
                renderer.events.filterIsInstance<RendererEvent.SurfaceLost>().first()
            }
            /* Close the renderer before the Activity finishes releasing everything: the caller
             * contract, honored by the test exactly as an application must. */
            renderer.close()
        } finally {
            scenario.close()
        }
    }

    /**
     * A red, a green and a blue picture come back in their own colours with an alpha of 0 in every byte
     * quad, and the log gets the time of 300 pictures of 1080p (#1415).
     */
    @Test
    fun eachPrimaryColourComesBackAnd300PicturesAreTimed(): Unit = runBlocking {
        val scenario = ActivityScenario.launch(RendererTestActivity::class.java)
        try {
            var activity: RendererTestActivity? = null
            scenario.onActivity { activity = it }
            val host = activity!!
            assertTrue(host.surfaceCreated.await(10, TimeUnit.SECONDS), "the Surface must be created")
            val view = host.surfaceView
            var channel = 0
            val picture = ByteArray(1920 * 1080 * 4)
            val renderer = AndroidSurfaceVideoRenderer(
                surface = view.holder.surface,
                convert = {
                    for (at in picture.indices) picture[at] = if (at % 4 == channel) -1 else 0
                    picture
                },
            )
            var shown = 0L
            suspend fun show() {
                assertTrue(renderer.present(DeviceFrame(1920, 1080, rotationDegrees = 0), 0))
                shown += 1
                val started = System.nanoTime()
                while (renderer.presentedFrames < shown && System.nanoTime() - started < 5_000_000_000L) Thread.sleep(1)
                assertEquals(shown, renderer.presentedFrames)
            }
            try {
                for ((index, colour) in listOf(Color.RED, Color.GREEN, Color.BLUE).withIndex()) {
                    channel = index
                    show()
                    Thread.sleep(100) /* one composition */
                    val centre = pixelCopy(view).getPixel(view.width / 2, view.height / 2)
                    assertNear(colour, centre, "the centre of picture $index")
                }
            } finally {
                renderer.close()
            }
            /* The converter gives the same array, so the time is the renderer's own. */
            val timed = AndroidSurfaceVideoRenderer(surface = view.holder.surface, convert = { picture })
            try {
                val started = System.nanoTime()
                repeat(300) { index ->
                    assertTrue(timed.present(DeviceFrame(1920, 1080, rotationDegrees = 0), 0))
                    while (timed.presentedFrames < index + 1L) {
                        assertTrue(System.nanoTime() - started < 60_000_000_000L, "300 pictures took over a minute")
                        Thread.yield()
                    }
                }
                android.util.Log.i("KiteSurfaceTiming", "300 pictures of 1080p: ${(System.nanoTime() - started) / 1_000_000} ms")
            } finally {
                timed.close()
            }
        } finally {
            scenario.close()
        }
    }

    /** A ramp of 256 greys keeps its steps. On an RGB 565 Surface at most 32 values of red come back (#1397). */
    @Test
    fun aGreyRampKeepsMoreThan200ValuesOfRed(): Unit = runBlocking {
        val scenario = ActivityScenario.launch(RendererTestActivity::class.java)
        try {
            var activity: RendererTestActivity? = null
            scenario.onActivity { activity = it }
            val host = activity!!
            assertTrue(host.surfaceCreated.await(10, TimeUnit.SECONDS), "the Surface must be created")
            val view = host.surfaceView
            val renderer = AndroidSurfaceVideoRenderer(
                surface = view.holder.surface,
                convert = { frame ->
                    val w = frame.size.width
                    ByteArray(w * frame.size.height * 4) { at ->
                        if (at % 4 == 3) -1 else (at / 4 % w * 256 / w).toByte()
                    }
                },
            )
            try {
                assertTrue(renderer.present(DeviceFrame(view.width, view.height, rotationDegrees = 0), 0))
                val started = System.nanoTime()
                while (renderer.presentedFrames < 1 && System.nanoTime() - started < 5_000_000_000L) Thread.sleep(10)
                assertEquals(1L, renderer.presentedFrames)
                Thread.sleep(100) /* one composition */
                val shown = pixelCopy(view)
                val reds = (0 until view.width).map { Color.red(shown.getPixel(it, view.height / 2)) }.toSet()
                assertTrue(reds.size > 200, "the ramp came back with ${reds.size} values of red")
            } finally {
                renderer.close()
            }
        } finally {
            scenario.close()
        }
    }

    /**
     * Shows one picture whose left half is [left] and right half is [right] after each of
     * [before], and returns the renderer's [flag] with the red channel just right of the centre of
     * each screen (#722).
     */
    private fun centreAfter(
        left: Int,
        right: Int,
        flag: (AndroidSurfaceVideoRenderer) -> Boolean,
        vararg before: (AndroidSurfaceVideoRenderer) -> Unit,
    ): Pair<Boolean, List<Int>> {
        val scenario = ActivityScenario.launch(RendererTestActivity::class.java)
        try {
            var activity: RendererTestActivity? = null
            scenario.onActivity { activity = it }
            val host = activity!!
            assertTrue(host.surfaceCreated.await(10, TimeUnit.SECONDS), "the Surface must be created")
            val view = host.surfaceView
            val renderer = AndroidSurfaceVideoRenderer(
                surface = view.holder.surface,
                convert = { frame ->
                    val w = frame.size.width
                    ByteArray(w * frame.size.height * 4) { at ->
                        when {
                            at % 4 == 3 -> -1
                            at / 4 % w < w / 2 -> left.toByte()
                            else -> right.toByte()
                        }
                    }
                },
            )
            try {
                return flag(renderer) to before.mapIndexed { index, step ->
                    step(renderer)
                    assertTrue(runBlocking { renderer.present(DeviceFrame(view.width, view.height, rotationDegrees = 0), 0) })
                    val started = System.nanoTime()
                    while (renderer.presentedFrames < index + 1 && System.nanoTime() - started < 5_000_000_000L) {
                        Thread.sleep(10)
                    }
                    assertEquals(index + 1L, renderer.presentedFrames)
                    Thread.sleep(100) /* one composition */
                    Color.red(pixelCopy(view).getPixel(view.width / 2 + 2, view.height / 2))
                }
            } finally {
                renderer.close()
            }
        } finally {
            scenario.close()
        }
    }

    /** The canvas path's flag matches what reaches the screen: grey 128 with a brightness of 0.3. */
    @Test
    fun appliesAdjustmentsSaysWhetherABrighterPictureReachesTheScreen() {
        val (applies, read) = centreAfter(
            128, 128,
            { it.appliesAdjustments },
            { it.setAdjustments(io.github.yuroyami.kiteplayer.VideoAdjustments()) },
            { it.setAdjustments(io.github.yuroyami.kiteplayer.VideoAdjustments(brightness = 0.3f)) },
        )
        val (plain, brighter) = read
        assertEquals(applies, brighter != plain, "appliesAdjustments is $applies and the screen read $plain then $brighter")
    }

    /** The flag matches the screen: a two-tone sphere seen from the front and from behind. */
    @Test
    fun projectsSaysWhetherTheViewTurnsThePicture() {
        val whole = io.github.yuroyami.kiteplayer.VideoProjection(io.github.yuroyami.kiteplayer.ProjectionKind.Equirectangular)
        val (projects, read) = centreAfter(
            40, 220,
            { it.projects(whole.kind) },
            { it.setProjection(whole, io.github.yuroyami.kiteplayer.SphericalView(yaw = 90f, fieldOfView = 60f)) },
            { it.setProjection(whole, io.github.yuroyami.kiteplayer.SphericalView(yaw = -90f, fieldOfView = 60f)) },
        )
        val (front, behind) = read
        assertEquals(projects, front != behind, "projects is $projects and the two views read $front and $behind")
    }
}
