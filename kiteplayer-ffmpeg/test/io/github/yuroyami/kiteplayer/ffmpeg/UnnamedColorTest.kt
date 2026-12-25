package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.ColorInfo
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import io.github.yuroyami.kiteffmpeg.ColorMatrix as KiteColorMatrix
import io.github.yuroyami.kiteffmpeg.ColorPrimaries as KiteColorPrimaries
import io.github.yuroyami.kiteffmpeg.ColorTransfer as KiteColorTransfer

/** A file can state a colour by a number that the player has no name for. It then guesses by the size of the picture. */
class UnnamedColorTest {

    private fun stated(matrix: Int, primaries: Int, transfer: Int) = ColorInfo(
        matrix = KiteColorMatrix(matrix),
        primaries = KiteColorPrimaries(primaries),
        transfer = KiteColorTransfer(transfer),
        matrixSpecified = true,
        primariesSpecified = true,
        transferSpecified = true,
    )

    @Test
    fun aNumberWithNoNameIsGuessedByTheSize() {
        val color = stated(matrix = 12, primaries = 22, transfer = 200)

        val small = color.withKnownNames(640, 480).toPlayerColorSpace()
        assertEquals(ColorMatrix.Smpte170m, small.matrix)
        assertEquals(ColorPrimaries.Smpte170m, small.primaries)
        assertEquals(ColorTransfer.Bt709, small.transfer)
        assertFalse(small.matrixSpecified || small.primariesSpecified || small.transferSpecified, "a guess is not the word of the file")

        assertEquals(ColorMatrix.Bt709, color.withKnownNames(1920, 1080).toPlayerColorSpace().matrix)
    }

    @Test
    fun theNamedFieldsBesideItStay() {
        val color = stated(matrix = 12, primaries = 9, transfer = 16).withKnownNames(640, 480).toPlayerColorSpace()
        assertEquals(ColorMatrix.Bt2020Ncl, color.matrix, "an HDR picture has the matrix of BT.2020 at any size")
        assertEquals(ColorPrimaries.Bt2020, color.primaries)
        assertEquals(ColorTransfer.Pq, color.transfer)
        assertTrue(color.primariesSpecified && color.transferSpecified)
    }

    @Test
    fun aColorWithNamesIsLeftAlone() {
        val color = stated(matrix = 5, primaries = 5, transfer = 6)
        assertSame(color, color.withKnownNames(1920, 1080))
    }
}
