package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaItem
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A thumbnail is the picture on screen at its place, the last place of a film included (#1158). */
class ThumbnailPlacesTest {

    @Test
    fun aStripThatReachesTheEndHasEveryPicture() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        // The second one's clock starts at 1400 s.
        for (name in listOf("sync1080p30.mp4", "tsoffset1400.ts")) {
            val strip = Thumbnails.at(MediaItem("$mediaDir/$name"), listOf(0.seconds, 2.seconds, 1000.seconds))
            assertEquals(3, strip.size)
            assertNotEquals(strip[0].bytes.toList(), strip[1].bytes.toList(), name)
            assertNotEquals(strip[1].bytes.toList(), strip[2].bytes.toList(), name)
        }
    }

    @Test
    fun aPlaceInsideALongPictureGivesThatPicture() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val item = MediaItem("$mediaDir/slides.mp4")
        val strip = Thumbnails.at(item, listOf(0.seconds, 3.seconds, 4900.milliseconds, 5.seconds))
        assertEquals(strip[0].bytes.toList(), strip[1].bytes.toList())
        assertEquals(strip[0].bytes.toList(), strip[2].bytes.toList())
        assertNotEquals(strip[0].bytes.toList(), strip[3].bytes.toList())
    }
}
