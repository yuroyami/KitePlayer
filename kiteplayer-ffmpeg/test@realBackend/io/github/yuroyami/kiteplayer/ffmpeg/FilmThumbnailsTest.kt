package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoFactory
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.ofBytes
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Seek bar pictures made from the film itself (#1274). The clip has a keyframe at each whole second. */
class FilmThumbnailsTest {
    private val clip = "sync1080p30.mp4"
    private val path get() = "${formatMatrixMediaDir() ?: "testmedia"}/$clip"

    private fun hasClip(): Boolean = (readTestFile(path) != null).also { if (!it) println("skipped: no $path") }

    @Test
    fun eachPlaceGetsTheKeyframeAtOrBeforeIt() = runBlocking {
        if (!hasClip()) return@runBlocking
        val source = KiteFFmpegSourceFactory().open(MediaItem(path))
        try {
            val pictures = assertNotNull(source.thumbnails, "a local film has pictures")
            assertEquals(320 to 180, pictures.set.width to pictures.set.height)
            val images = HashMap<Long, ByteArray>()
            for (millis in listOf(7_400L, 1_200L, 9_900L, 0L, 5_000L, 3_999L, 8_001L, 2_500L, 6_999L, 4_100L)) {
                val picture = assertNotNull(pictures.at(Pts(millis * 1000)), "no picture for $millis ms")
                assertEquals((millis / 1000).seconds, picture.start, "the keyframe before $millis ms")
                assertTrue(picture.end > millis.milliseconds, "the picture stands for the place asked for")
                assertEquals(320 to 180, picture.width to picture.height)
                assertEquals("image/jpeg", picture.mimeType)
                images[millis / 1000] = picture.image
            }
            assertTrue(!images.getValue(1).contentEquals(images.getValue(7)), "two places show two pictures")
            // Asked again, a place gives the kept picture.
            assertTrue(assertNotNull(pictures.at(Pts(7_100_000))).image === images[7])
        } finally {
            source.close()
        }
        assertNull(source.thumbnails?.at(Pts(1_000_000)), "a closed film gives no picture")
    }

    @Test
    fun aFilmFromTheNetworkIsOpenedOnceUnlessTheItemAsks() = runBlocking {
        if (!hasClip()) return@runBlocking
        val bytes = assertNotNull(readTestFile(path))
        var opened = 0
        val served = MediaIoFactory { opened++; MediaIo.ofBytes(bytes).open() }
        val item = MediaItem("https://example.test/film.mp4", io = served)
        val source = KiteFFmpegSourceFactory().open(item)
        assertNull(source.thumbnails)
        source.close()
        assertEquals(1, opened)

        val asked = KiteFFmpegSourceFactory().open(item.copy(thumbnailsFromVideo = true))
        assertEquals(2, opened, "nothing more opens before a picture is asked for")
        assertEquals(3.seconds, asked.thumbnails?.at(Pts(3_300_000))?.start)
        assertEquals(3, opened)
        assertEquals(6.seconds, asked.thumbnails?.at(Pts(6_300_000))?.start)
        assertEquals(3, opened, "one second open for every picture")
        asked.close()

        val refused = KiteFFmpegSourceFactory().open(MediaItem(path, thumbnailsFromVideo = false))
        assertNull(refused.thumbnails)
        refused.close()
    }

    @Test
    fun aSongHasNoFilmPictures() = runBlocking {
        val song = "${formatMatrixMediaDir() ?: "testmedia"}/coverart-song.mp3"
        if (readTestFile(song) == null) return@runBlocking println("skipped: no $song")
        val source = KiteFFmpegSourceFactory().open(MediaItem(song))
        assertNull(source.thumbnails, "its cover is no film")
        source.close()
    }

    @Test
    fun aGridCanTakeTheKeyframes() = runBlocking {
        if (!hasClip()) return@runBlocking
        val places = listOf(4_700.milliseconds, 1_300.milliseconds)
        val near = Thumbnails.at(MediaItem(path), places, exact = false)
        assertEquals(listOf(4.seconds, 1.seconds), near.map { it.position })
        assertEquals(places, Thumbnails.at(MediaItem(path), places).map { it.position })
    }
}
