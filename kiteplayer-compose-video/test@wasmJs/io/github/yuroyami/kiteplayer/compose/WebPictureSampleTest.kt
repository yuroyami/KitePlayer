@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.compose

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.coroutines.test.runTest
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The small copy behind `KitePlayer.pictureColors` of a picture the codec converted (#1668). */
class WebPictureSampleTest {
    private class Frame : VideoFrame {
        override val size: VideoSize = VideoSize(64, 32)
        override val rotationDegrees: Int = 0
        override val hardwareSurface: HwSurfaceKind? = null
        override val pts: Pts = Pts(0)
        override val duration: Pts? = null
        override val pixelFormat: PlayerPixelFormat = PlayerPixelFormat.Yuv420p
        override val colorSpace: ColorSpaceInfo = ColorSpaceInfo()
        override val generation: Generation = Generation(0)
        override fun close() {}
    }

    @Test
    fun thePointsComeFromTheirPlaceInTheStagedPicture() = runTest {
        val renderer = WebKiteVideoRenderer(WebFramePaint(paint = { _, destination -> paintPlaces(destination, 64); true }))
        assertNull(renderer.sampleShown(8, 4), "there is no picture yet")
        renderer.present(Frame(), 0)
        val sample = assertNotNull(renderer.sampleShown(8, 4)).rgba
        for (row in 0 until 4) for (column in 0 until 8) {
            val at = (row * 8 + column) * 4
            // The middle of each field of 8 by 8 pixels. The red is the column and the green the row, both past 127 in places.
            assertEquals(listOf((column * 8 + 4) * 4, (row * 8 + 4) * 8, 7, 255), sample.slice(at until at + 4).map { it.toInt() and 0xFF })
        }
        renderer.close()
    }
}

@JsFun("(d, w) => { for (let i = 0; i < d.length / 4; i++) { d[i * 4] = (i % w) * 4; d[i * 4 + 1] = Math.trunc(i / w) * 8; d[i * 4 + 2] = 7; d[i * 4 + 3] = 255; } }")
private external fun paintPlaces(destination: JsAny, width: Int)
