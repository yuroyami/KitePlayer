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
        assertEquals(7 to 5, assertNotNull(decodePicture(bytes)).let { it.width to it.height })
    }
}
