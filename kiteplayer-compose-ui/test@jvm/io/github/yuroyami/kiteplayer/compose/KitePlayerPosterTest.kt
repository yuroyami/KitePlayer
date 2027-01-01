@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** The poster of the Compose view before anything is open (#1728). `PosterPlaybackTest` of `kiteplayer` plays real films. */
class KitePlayerPosterTest {
    @Test
    fun thePosterStandsBeforeAnythingIsOpenAndTakesTheWholeVideo() = runComposeUiTest {
        setContent {
            Box(Modifier.size(64.dp, 36.dp).background(Color.White)) {
                KitePlayerPoster(null) { Box(Modifier.fillMaxSize().background(Color.Red).testTag("poster")) }
            }
        }
        onNodeWithTag("poster").assertExists()
        assertEquals(Color.Red, onRoot().captureToImage().toPixelMap()[32, 18])
    }

    @Test
    fun anItemWithoutACoverShowsNoBlackBoxInItsPlace() = runComposeUiTest {
        setContent { Box(Modifier.size(64.dp, 36.dp).background(Color.White)) { KitePlayerPoster(null) } }
        assertEquals(Color.White, onRoot().captureToImage().toPixelMap()[32, 18])
    }

    @Test
    fun theBytesOfACoverBecomeAPicture() {
        val bytes = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(7, 5, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()
        assertEquals(7 to 5, assertNotNull(decodePreview(bytes)).let { it.width to it.height })
    }

    /** A file of a few kilobytes can hold a picture that Android cannot draw. */
    @Test
    fun aPictureTooLargeToDrawIsNotDecoded() {
        fun image(type: Int, format: String, width: Int, height: Int) = java.io.ByteArrayOutputStream().also {
            check(javax.imageio.ImageIO.write(java.awt.image.BufferedImage(width, height, type), format, it))
        }.toByteArray()
        val gray = java.awt.image.BufferedImage.TYPE_BYTE_BINARY
        val color = java.awt.image.BufferedImage.TYPE_INT_RGB
        kotlin.test.assertNull(decodePreview(image(gray, "png", 6400, 6400)))
        for (format in listOf("png", "jpg", "gif", "bmp")) {
            val bytes = image(color, format, 321, 45)
            assertEquals(androidx.compose.ui.unit.IntSize(321, 45), pictureSize(bytes), format)
            assertNotNull(decodePreview(bytes), format)
            for (length in 0 until minOf(bytes.size, 700)) pictureSize(bytes.copyOf(length))
        }
    }
}
