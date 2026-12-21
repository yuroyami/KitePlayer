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
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreGraphics.CGSizeMake
import platform.Metal.MTLCommandBufferProtocol
import platform.Metal.MTLCreateSystemDefaultDevice
import platform.Metal.MTLDeviceProtocol
import platform.Metal.MTLRegionMake2D
import platform.Metal.MTLTextureProtocol
import platform.QuartzCore.CAMetalLayer
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Smooth motion on the Metal renderer (#696): the mix of two finished pictures in linear light,
 * a renderer that mixes the refresh a frame change falls inside, and a renderer with smooth motion
 * off that draws exactly the picture it drew before.
 */
class MetalSmoothMotionTest {

    private class TestFrame(override val generation: Generation = Generation.Initial) : VideoFrame {
        override val pts: Pts = Pts.Zero
        override val duration: Pts? = null
        override val size: VideoSize = VideoSize(SIZE, SIZE, 1, 1)
        override val colorSpace: ColorSpaceInfo = ColorSpaceInfo(ColorMatrix.Bt709, ColorPrimaries.Bt709, ColorTransfer.Bt709, fullRange = false)
        override val rotationDegrees: Int = 0
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Nv12
        override val hardwareSurface: HwSurfaceKind? = null
        override fun close() = Unit
    }

    /** A flat grey picture of studio luma [y]. */
    private fun grey(y: Int): MetalPicture.SoftwarePlanes = MetalPicture.SoftwarePlanes(
        width = SIZE,
        height = SIZE,
        format = PlayerPixelFormat.Nv12,
        planes = listOf(
            MetalPicture.SoftwarePlanes.Plane(ByteArray(SIZE * SIZE) { y.toByte() }, SIZE, SIZE),
            MetalPicture.SoftwarePlanes.Plane(ByteArray(SIZE * SIZE / 2) { 128.toByte() }, SIZE, SIZE / 2),
        ),
    )

    private fun device(): MTLDeviceProtocol = MTLCreateSystemDefaultDevice() ?: error("this host has no Metal device")

    /** The BGRA bytes of [texture], copied through a shared texture so any storage can be read. */
    private fun read(device: MTLDeviceProtocol, texture: MTLTextureProtocol): ByteArray {
        val width = texture.width.toInt()
        val height = texture.height.toInt()
        val copy = device.makeTargetTexture(width, height, texture.pixelFormat)
        val queue = checkNotNull(device.newCommandQueue())
        val commands = checkNotNull(queue.commandBuffer())
        val blit = checkNotNull(commands.blitCommandEncoder())
        blit.copyFromTexture(texture, toTexture = copy)
        blit.endEncoding()
        commands.commit()
        commands.waitUntilCompleted()
        val bytes = ByteArray(width * height * 4)
        bytes.usePinned { pinned ->
            copy.getBytes(
                pinned.addressOf(0),
                bytesPerRow = (width * 4).toULong(),
                fromRegion = MTLRegionMake2D(0u, 0u, width.toULong(), height.toULong()),
                mipmapLevel = 0u,
            )
        }
        return bytes
    }

    private fun centre(bytes: ByteArray): IntArray {
        val at = ((SIZE / 2) * SIZE + SIZE / 2) * 4
        return IntArray(3) { bytes[at + it].toInt() and 0xFF }
    }

    private fun toLight(v: Double): Double = if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)

    private fun fromLight(v: Double): Double = if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1.0 / 2.4) - 0.055

    /** The eight-bit value of [a] and [b] mixed by [weight] in linear light. */
    private fun lightMix(a: Int, b: Int, weight: Double): Int =
        (fromLight(toLight(a / 255.0) * (1 - weight) + toLight(b / 255.0) * weight) * 255.0).roundToInt()

    @Test
    fun twoSolidPicturesMixInLinearLight() {
        val device = device()
        val composer = MetalFrameComposer(device)
        try {
            val dark = device.makeTargetTexture(SIZE, SIZE)
            val light = device.makeTargetTexture(SIZE, SIZE)
            composer.encode(dark, TestFrame(), grey(40), null, SIZE, SIZE).waitUntilCompleted()
            composer.encode(light, TestFrame(), grey(200), null, SIZE, SIZE).waitUntilCompleted()
            val a = centre(read(device, dark))
            val b = centre(read(device, light))
            val weight = 0.3
            val target = device.makeTargetTexture(SIZE, SIZE)
            composer.encodeMix(target, dark, light, weight.toFloat(), null, SIZE, SIZE).waitUntilCompleted()
            val mixed = read(device, target)
            for (channel in 0..2) {
                val expected = lightMix(a[channel], b[channel], weight)
                val codeMix = (a[channel] * (1 - weight) + b[channel] * weight).roundToInt()
                // The two rules differ by far more than the tolerance here, so the test tells them apart.
                assertTrue(abs(expected - codeMix) > 10, "the pictures do not tell a light mix from a code mix")
                for (y in 0 until SIZE step 7) for (x in 0 until SIZE step 7) {
                    val got = mixed[(y * SIZE + x) * 4 + channel].toInt() and 0xFF
                    assertTrue(abs(got - expected) <= 1, "channel $channel at $x,$y is $got, expected $expected in linear light from ${a[channel]} and ${b[channel]}")
                }
            }
        } finally {
            composer.close()
        }
    }

    /** One drawable the renderer encoded: the next frame's weight, null for an arrival draw, and its centre. */
    private class Drawn(val weight: Float?, val pixel: IntArray, val bytes: ByteArray)

    private class Rig(val layer: CAMetalLayer, val renderer: MetalVideoRenderer, val drawn: MutableList<Drawn>)

    private fun rig(device: MTLDeviceProtocol, pictures: Map<Generation, MetalPicture.SoftwarePlanes>, refresh: Long?, firstPicture: () -> MetalPicture.SoftwarePlanes): Rig {
        val layer = CAMetalLayer()
        layer.device = device as objcnames.protocols.MTLDeviceProtocol
        layer.setDrawableSize(CGSizeMake(SIZE.toDouble(), SIZE.toDouble()))
        // The drawables are read back, which a layer only allows when they are not framebuffer only.
        layer.framebufferOnly = false
        var first = true
        val renderer = MetalVideoRenderer(
            layer,
            MetalPictureResolver { frame ->
                if (first) {
                    first = false
                    firstPicture()
                } else {
                    pictures.getValue(frame.generation)
                }
            },
            dimFlashingLights = { false },
            headroomSource = null,
            refreshSource = { refresh },
        )
        val drawn = mutableListOf<Drawn>()
        val lock = kotlinx.atomicfu.locks.SynchronizedObject()
        renderer.drawnTap = { target: MTLTextureProtocol, commands: MTLCommandBufferProtocol, weight: Float? ->
            commands.waitUntilCompleted()
            val bytes = read(device, target)
            kotlinx.atomicfu.locks.synchronized(lock) { drawn += Drawn(weight, centre(bytes), bytes) }
        }
        return Rig(layer, renderer, drawn)
    }

    private suspend fun waitFor(what: () -> String, check: () -> Boolean) {
        withTimeoutOrNull(10.seconds) { while (!check()) delay(2) }
        assertTrue(check(), what())
    }

    @Test
    fun withSmoothMotionOffEachFrameDrawsAtOnceAsThePlainPicture() = runBlocking {
        val device = device()
        val rig = rig(device, emptyMap(), refresh = REFRESH) { grey(120) }
        try {
            val renderer = rig.renderer
            assertEquals(REFRESH, renderer.presentLeadNanos, "smooth motion off still asks for one refresh, to aim each drawable (#738)")
            val target = AppleHostClock.nanos() + 2_000_000_000L
            renderer.present(TestFrame(), target)
            waitFor({ "the frame was not drawn" }) { rig.drawn.isNotEmpty() }
            assertTrue(AppleHostClock.nanos() < target, "the frame waited for its target")
            assertEquals(null, rig.drawn.single().weight, "the frame was not drawn as it arrived")
            assertEquals(0L, renderer.mixedRefreshes)

            // The same picture through the composer alone, with the arguments the renderer has always passed.
            val composer = MetalFrameComposer(device)
            try {
                val reference = device.makeTargetTexture(SIZE, SIZE)
                composer.encode(
                    reference, TestFrame(), grey(120), null, SIZE, SIZE,
                    qualityUniforms = packQualityUniforms(RenderQuality.Off, targetBits = 8, sourceWidth = SIZE, sourceHeight = SIZE),
                    toneMapped = true,
                    convertsStandardGamut = !tagsStandardRangeLayer,
                ).waitUntilCompleted()
                assertContentEquals(read(device, reference), rig.drawn.single().bytes, "the drawn picture is not the plain picture")
            } finally {
                composer.close()
            }
        } finally {
            rig.renderer.close()
        }
    }

    @Test
    fun withSmoothMotionOnTheRefreshOfAFrameChangeShowsBothFramesMixed() = runBlocking {
        val device = device()
        val next = Generation.Initial
        val rig = rig(device, mapOf(next to grey(200)), refresh = REFRESH) { grey(40) }
        try {
            val renderer = rig.renderer
            renderer.setRenderQuality(RenderQuality(smoothMotion = true))
            assertTrue(renderer.blendsFrames)
            assertEquals(REFRESH, renderer.presentLeadNanos, "smooth motion asks for each frame one refresh early")
            val first = AppleHostClock.nanos()
            renderer.present(TestFrame(), first)
            waitFor({ "the first frame was not drawn" }) { rig.drawn.isNotEmpty() }
            // A whole number and a half of refreshes later, so the change falls inside a refresh. At
            // least two refreshes from now, because a slow host can take that long to draw the first.
            val refreshes = (AppleHostClock.nanos() + 2 * REFRESH - first + REFRESH - 1) / REFRESH
            renderer.present(TestFrame(next), first + refreshes * REFRESH + REFRESH / 2)
            waitFor({ "the second frame was not drawn alone: ${rig.drawn.map { it.weight }}, presented ${renderer.presentedFrames}, failed ${renderer.failedFrames}, superseded ${renderer.supersededFrames}, mixed ${renderer.mixedRefreshes}" }) { rig.drawn.size >= 3 }
            val drawn = rig.drawn.toList()
            assertEquals(1f, drawn[0].weight, "the first frame was not drawn alone")
            val mix = drawn[1]
            val weight = checkNotNull(mix.weight)
            assertTrue(weight > 0f && weight < 1f, "the refresh of the change was not mixed: $weight")
            assertEquals(1f, drawn[2].weight, "the frame after the mix was not drawn alone")
            assertEquals(1L, renderer.mixedRefreshes)
            for (channel in 0..2) {
                val expected = lightMix(drawn[0].pixel[channel], drawn[2].pixel[channel], weight.toDouble())
                assertTrue(
                    abs(mix.pixel[channel] - expected) <= 1,
                    "channel $channel of the mix is ${mix.pixel[channel]}, expected $expected at weight $weight",
                )
            }
        } finally {
            rig.renderer.close()
        }
    }

    @Test
    fun aFrameFromAfterASeekIsNeverMixed() = runBlocking {
        val device = device()
        val seeked = Generation.Initial.next()
        val rig = rig(device, mapOf(seeked to grey(200)), refresh = REFRESH) { grey(40) }
        try {
            val renderer = rig.renderer
            renderer.setRenderQuality(RenderQuality(smoothMotion = true))
            val first = AppleHostClock.nanos()
            renderer.present(TestFrame(), first)
            waitFor({ "the first frame was not drawn" }) { rig.drawn.isNotEmpty() }
            renderer.present(TestFrame(seeked), first + 5 * REFRESH / 2)
            waitFor({ "the frame after the seek was not drawn" }) { rig.drawn.size >= 2 }
            delay(REFRESH / 1_000_000L)
            assertEquals(listOf<Float?>(1f, 1f), rig.drawn.map { it.weight }, "a refresh mixed two sides of a seek")
            assertEquals(0L, renderer.mixedRefreshes)
        } finally {
            rig.renderer.close()
        }
    }

    @Test
    fun aDisplayWithNoRateMixesNothingAndAsksForNoLead() {
        val layer = CAMetalLayer()
        val renderer = MetalVideoRenderer(layer, MetalPictureResolver { null }, dimFlashingLights = { false }, refreshSource = { null }, headroomSource = null)
        try {
            renderer.setRenderQuality(RenderQuality(smoothMotion = true))
            assertFalse(renderer.blendsFrames)
            assertEquals(0L, renderer.presentLeadNanos)
        } finally {
            renderer.close()
        }
    }

    private companion object {
        const val SIZE = 64

        /**
         * A slow display, 5 refreshes a second, so the test's timing has room. The renderer skips a
         * mix when its thread wakes a whole refresh late, and a CI host once woke 40 ms late.
         */
        const val REFRESH = 200_000_000L
    }
}
