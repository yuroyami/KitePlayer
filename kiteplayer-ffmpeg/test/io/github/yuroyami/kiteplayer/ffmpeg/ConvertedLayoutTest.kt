package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which software layouts the decoder converts before a renderer sees them (#740). */
class ConvertedLayoutTest {

    @Test
    fun paletteAndGreyLayoutsConvertToRgba() {
        for (name in listOf("pal8", "gray", "gray10le", "gray16be", "grayf32le", "ya8", "ya16le", "monowhite", "monoblack")) {
            assertEquals("rgba", convertedLayoutFor(name), name)
        }
    }

    @Test
    fun modelledAndHardwareLayoutsPassAsTheyAre() {
        for (name in listOf("yuv420p", "yuvj420p", "gbrp", "nv12", "p010le", "rgba", "bgra", "rgb24", "videotoolbox_vld", "mediacodec", "d3d11")) {
            assertNull(convertedLayoutFor(name), name)
        }
    }

    @Test
    fun deepYuvLayoutsWaitForTheColourTagsOfTheGraphInput() {
        for (name in listOf("yuv444p10le", "yuv420p12le", "yuvj440p", "yuva420p")) {
            assertNull(convertedLayoutFor(name), name)
        }
    }

    @Test
    fun onlyLayoutsDeeperThanEightBitsLoseBits() {
        for (name in listOf("gray10le", "gray16be", "grayf32le", "ya16be")) assertTrue(deeperThanEightBits(name), name)
        for (name in listOf("gray", "ya8", "pal8", "monoblack")) assertFalse(deeperThanEightBits(name), name)
    }
}
