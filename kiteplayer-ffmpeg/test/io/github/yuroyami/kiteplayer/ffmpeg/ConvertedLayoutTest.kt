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
    fun yuvLayoutsConvertToTheNearestModelledLayoutWithTheSameChroma() {
        val expected = mapOf(
            "yuv420p12le" to "yuv420p10le", "yuv420p9le" to "yuv420p10le", "p016le" to "yuv420p10le", "yuva420p" to "yuv420p",
            "nv21" to "yuv420p", "yuv410p" to "yuv420p",
            "yuv422p12le" to "yuv422p10le", "y210le" to "yuv422p10le", "yuyv422" to "yuv422p", "yuvj411p" to "yuv422p",
            "yuv444p10le" to "yuv444p", "yuv444p16le" to "yuv444p", "yuvj440p" to "yuv444p", "yuv440p" to "yuv444p",
            "nv24" to "yuv444p", "xv30le" to "yuv444p",
        )
        for ((name, layout) in expected) assertEquals(layout, convertedLayoutFor(name), name)
    }

    @Test
    fun rgbLayoutsTheEngineDoesNotModelConvertToRgba() {
        for (name in listOf("bgr24", "argb", "abgr", "rgb0", "bgr0", "0rgb", "gbrp10le", "gbrap", "rgb48le", "rgba64le", "x2rgb10le")) {
            assertEquals("rgba", convertedLayoutFor(name), name)
        }
    }

    @Test
    fun aConversionLosesBitsOnlyWhenTheTargetIsShallower() {
        assertTrue(conversionLosesBits("yuv444p10le", "yuv444p"))
        assertTrue(conversionLosesBits("yuv420p12le", "yuv420p10le"))
        assertFalse(conversionLosesBits("yuv420p9le", "yuv420p10le"))
        assertFalse(conversionLosesBits("yuv440p", "yuv444p"))
        assertTrue(conversionLosesBits("gbrp10le", "rgba"))
        assertFalse(conversionLosesBits("bgr24", "rgba"))
    }

    @Test
    fun onlyLayoutsDeeperThanEightBitsLoseBits() {
        for (name in listOf("gray10le", "gray16be", "grayf32le", "ya16be")) assertTrue(deeperThanEightBits(name), name)
        for (name in listOf("gray", "ya8", "pal8", "monoblack")) assertFalse(deeperThanEightBits(name), name)
    }
}
