package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The software decoder converts a layout the engine does not model only where FFmpeg builds a
 * filter graph (#740). The web builds none, and its painter converts every layout itself, so there
 * the decoder passes every frame as it came.
 */
class PlatformLayoutConversionTest {

    private val web = conformancePlatformName() in setOf("js", "wasm-js")

    @Test
    fun theWebConvertsNoLayoutAndEveryOtherPlatformConvertsToTheModelledOne() {
        for ((name, modelled) in listOf("yuv444p10le" to "yuv444p", "pal8" to "rgba")) {
            assertEquals(if (web) null else modelled, platformConvertedLayoutFor(name), "$name on ${conformancePlatformName()}")
        }
    }
}
