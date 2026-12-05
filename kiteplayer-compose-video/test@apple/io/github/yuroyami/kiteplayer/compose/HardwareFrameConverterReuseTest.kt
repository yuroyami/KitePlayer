@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.compose

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.output.MetalPicture
import io.github.yuroyami.kiteplayer.output.MetalPictureReader
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryCreate
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.kCVPixelBufferIOSurfacePropertiesKey
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVReturnSuccess
import platform.Metal.MTLCreateSystemDefaultDevice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** The Apple converter writes each frame into the array of the frame before (#1002). */
class HardwareFrameConverterReuseTest {

    private class TestFrame : VideoFrame {
        override val pts = Pts.Zero
        override val duration: Pts? = null
        override val size = VideoSize(SIDE, SIDE, 1, 1)
        override val colorSpace = ColorSpaceInfo.Unspecified
        override val pixelFormat = PlayerPixelFormat.Bgra
        override val hardwareSurface: HwSurfaceKind? = HwSurfaceKind.CoreVideoPixelBuffer
        override val generation = Generation.Initial
        override fun close() = Unit
    }

    /** A packed BGRA buffer on an IOSurface, which is what a hardware frame is. Create rule. */
    private fun pixelBuffer(): CVPixelBufferRef = memScoped {
        val surface = CFDictionaryCreate(
            null, null, null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr,
        )
        val keys = allocArrayOf(kCVPixelBufferIOSurfacePropertiesKey)
        val values = allocArrayOf(surface)
        val attributes = CFDictionaryCreate(
            null, keys.reinterpret(), values.reinterpret(), 1,
            kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr,
        )
        val out = alloc<CVPixelBufferRefVar>()
        val rc = CVPixelBufferCreate(null, SIDE.toULong(), SIDE.toULong(), kCVPixelFormatType_32BGRA, attributes, out.ptr)
        CFRelease(attributes)
        CFRelease(surface)
        check(rc == kCVReturnSuccess) { "CVPixelBufferCreate failed: $rc" }
        checkNotNull(out.value)
    }

    @Test
    fun hardwareFramesOfOneSizeShareOneArray() {
        if (MTLCreateSystemDefaultDevice() == null) return // No Metal on this simulator host.
        val buffer = pixelBuffer()
        try {
            val picture = MetalPicture.CorePixelBuffer(buffer as COpaquePointer)
            val converter = HardwareFrameConverter(::MetalPictureReader)
            val software: (ByteArray?) -> ByteArray = { error("a hardware frame took the CPU path") }
            val first = converter.convert(TestFrame(), picture, software)
            val second = converter.convert(TestFrame(), picture, software)
            assertEquals(SIDE * SIDE * 4, second.size)
            assertSame(first, second, "the reader fills the array of the frame before")
            converter.close()
        } finally {
            CFRelease(buffer)
        }
    }

    @Test
    fun theCpuConverterIsGivenTheArrayOfTheFrameBefore() {
        val given = mutableListOf<ByteArray?>()
        val converter = HardwareFrameConverter { error("this machine has no Metal device") }
        val software: (ByteArray?) -> ByteArray = { reuse ->
            given += reuse
            reuse ?: ByteArray(SIDE * SIDE * 4)
        }
        val first = converter.convert(TestFrame(), picture = null, software)
        val second = converter.convert(TestFrame(), picture = null, software)
        assertNull(given[0], "the first frame has no array to fill")
        assertSame(first, given[1], "the second frame is given the first one's array")
        assertSame(first, second)
        converter.close()
    }

    @Test
    fun aSoftwareFrameAfterAHardwareFrameFillsTheSameArray() {
        if (MTLCreateSystemDefaultDevice() == null) return // No Metal on this simulator host.
        val buffer = pixelBuffer()
        try {
            val picture = MetalPicture.CorePixelBuffer(buffer as COpaquePointer)
            val converter = HardwareFrameConverter(::MetalPictureReader)
            val hardware = converter.convert(TestFrame(), picture) { error("a hardware frame took the CPU path") }
            var given: ByteArray? = null
            converter.convert(TestFrame(), picture = null) { reuse ->
                given = reuse
                reuse ?: ByteArray(SIDE * SIDE * 4)
            }
            assertSame(hardware, given, "both paths fill one array")
            converter.close()
        } finally {
            CFRelease(buffer)
        }
    }

    private companion object {
        const val SIDE = 16
    }
}
