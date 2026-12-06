@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFRelease
import platform.CoreGraphics.CGDataProviderCopyData
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageGetAlphaInfo
import platform.CoreGraphics.CGImageGetDataProvider
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRelease
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** The Apple renderers' overlay image: the cue's premultiplied bytes, kept as they are. */
class OverlayCgImageTest {

    @Test
    fun `an overlay becomes a premultiplied image of its own bytes`() {
        val bytes = byteArrayOf(0x40, 0x20, 0x10, 0x40, 0, 0, 0, 0)
        val image = assertNotNull(overlayCgImage(RgbaBitmap(2, 1, bytes)))
        try {
            assertEquals(2uL, CGImageGetWidth(image))
            assertEquals(1uL, CGImageGetHeight(image))
            assertEquals(CGImageAlphaInfo.kCGImageAlphaPremultipliedLast, CGImageGetAlphaInfo(image), "premultiplied, not premultiplied again")
            val data = assertNotNull(CGDataProviderCopyData(CGImageGetDataProvider(image)))
            try {
                val stored = CFDataGetBytePtr(data)!!
                assertEquals(listOf<Byte>(0x40, 0x20, 0x10, 0x40), List(4) { stored[it].toByte() })
            } finally {
                CFRelease(data)
            }
        } finally {
            CGImageRelease(image)
        }
    }
}
