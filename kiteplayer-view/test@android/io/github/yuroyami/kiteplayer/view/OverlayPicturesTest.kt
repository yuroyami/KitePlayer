package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.subtitle.CoverageMask
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/** The bitmaps of the subtitle layer are made with the overlay and not in the draw (#1420). */
class OverlayPicturesTest {
    private val uploaded = mutableListOf<String>()
    private val pictures = OverlayPictures(
        uploadCoverage = { coverage, width, height -> "${width}x$height of coverage ${coverage.size}".also { uploaded += it } },
        upload = { rgba, width, height -> "${width}x$height from ${rgba.size}".also { uploaded += it } },
    )

    private fun overlay(hash: Long, vararg bitmaps: RgbaBitmap) = SubtitleOverlay(
        images = bitmaps.map { OverlayImage(x = 0, y = 0, bitmap = it) },
        viewportWidth = 100,
        viewportHeight = 50,
        contentHash = hash,
    )

    @Test
    fun everyPictureIsReadyBeforeTheViewGetsTheOverlay() {
        val prepared = assertNotNull(pictures.prepare(overlay(1, RgbaBitmap(4, 2, ByteArray(32)), RgbaBitmap(1, 1, ByteArray(4)))))
        assertEquals(listOf<String?>("4x2 from 32", "1x1 from 4"), prepared.pictures)
    }

    /** One row more than the picture needs, as an array from a pool has. */
    @Test
    fun aLongerArrayIsDrawn() {
        val prepared = assertNotNull(pictures.prepare(overlay(1, RgbaBitmap(4, 2, ByteArray(48)))))
        assertEquals(listOf<String?>("4x2 from 48"), prepared.pictures)
    }

    @Test
    fun theSameContentIsUploadedOnceAndMovesWithItsNewOverlay() {
        val first = assertNotNull(pictures.prepare(overlay(7, RgbaBitmap(4, 2, ByteArray(32)))))
        val moved = overlay(7, RgbaBitmap(4, 2, ByteArray(32)))
        val second = assertNotNull(pictures.prepare(moved))
        assertSame(first.pictures, second.pictures)
        assertSame(moved, second.overlay)
        assertEquals(1, uploaded.size)
        assertNull(pictures.prepare(null))
        pictures.prepare(moved)
        assertEquals(2, uploaded.size, "nothing is kept once the overlay is gone")
    }

    /** A sign that stands still keeps its picture while a line beside it moves (#1378). */
    @Test
    fun aStillSignIsUploadedOnce() {
        val sign = RgbaBitmap(4, 2, ByteArray(32))
        val first = assertNotNull(pictures.prepare(overlay(1, sign, RgbaBitmap(1, 1, ByteArray(4)))))
        val second = assertNotNull(pictures.prepare(overlay(2, RgbaBitmap(2, 1, ByteArray(8)), sign)))
        assertEquals(listOf("4x2 from 32", "1x1 from 4", "2x1 from 8"), uploaded)
        assertSame(first.pictures[0], second.pictures[1])
    }

    /** A typeset image goes up as one byte for each pixel, and its colour is the paint's (#1378). */
    @Test
    fun anImageOfOneColourIsUploadedAsCoverage() {
        val sign = RgbaBitmap(4, 2, CoverageMask(ByteArray(8), color = 0x80FF0000.toInt()))
        assertNotNull(pictures.prepare(overlay(1, sign, RgbaBitmap(1, 1, ByteArray(4)))))
        assertEquals(listOf("4x2 of coverage 8", "1x1 from 4"), uploaded)
    }
}
