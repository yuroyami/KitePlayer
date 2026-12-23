package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.parseThumbnailVtt
import io.github.yuroyami.kiteplayer.spi.PlayerThumbnails
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Seek bar pictures (#433): the stream's own, which the player lists and asks for a position, and
 * an item's WebVTT thumbnail file, whose cues name a region of a sprite image for each stretch.
 * Times count from the item's start, a clipped item's too.
 */
class ThumbnailsTest {

    /** A stream's pictures: one tile of 160x90 for each 10 s, ten to an image, as the issue lays them out. */
    private class StreamPictures : PlayerThumbnails {
        val asked = mutableListOf<Long>()
        override val set = ThumbnailSet(width = 160, height = 90, interval = 10.seconds)

        override suspend fun at(position: Pts): StreamThumbnail {
            asked += position.micros
            val index = position.micros / 10_000_000L
            return StreamThumbnail(
                image = byteArrayOf((index / 10).toByte()),
                mimeType = "image/jpeg",
                x = (index % 10).toInt() * 160,
                y = 0,
                width = 160,
                height = 90,
                start = (index * 10).seconds,
                end = (index * 10 + 10).seconds,
            )
        }
    }

    private val vtt = """
        WEBVTT

        00:00.000 --> 00:10.000
        sprite.jpg#xywh=0,0,160,90

        1
        00:00:10.000 --> 00:00:20.000
        sprite.jpg#xywh=160,0,160,90

        00:00:20.000 --> 00:00:30.000
        sprite.jpg#xywh=320,0,160,90

        00:00:30.000 --> 00:00:40.000
        sprite.jpg#xywh=480,0,160,90

        00:00:40.000 --> 00:00:50.000
        other/whole.png
    """.trimIndent()

    private val sprite = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 7)

    /** A thumbnail file read through a reader of its own, which also reads the images it names. */
    private class ThumbnailFiles(private val text: String, private val images: Map<String, ByteArray>) {
        val opened = mutableListOf<String>()
        val factory = MediaIoFactory {
            val root = MediaIo.ofBytes(text.encodeToByteArray()).open()!!
            object : MediaIo by root {
                override suspend fun openRelated(uri: String): MediaIo? {
                    opened += uri
                    return images[uri]?.let { MediaIo.ofBytes(it).open() }
                }
            }
        }
    }

    private suspend fun TestScope.opened(item: MediaItem, script: MediaScript = MediaScript(durationUs = 60_000_000)): CoreHarness {
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.open(item)
        return harness
    }

    private suspend fun CoreHarness.runUntil(limit: Duration, condition: () -> Boolean): Boolean {
        var waited = Duration.ZERO
        while (!condition()) {
            if (waited >= limit) return false
            run(10.milliseconds)
            waited += 10.milliseconds
        }
        return true
    }

    /** A drag cancels each question before it is answered, and the image downloads once all the same (#1365). */
    @Test
    fun aDragThatGivesUpEachQuestionDownloadsAnImageOnce() = runTest {
        var reading = 0
        var overlapped = false
        val started = mutableListOf<Long>()
        val slow = object : PlayerThumbnails {
            val inner = StreamPictures()
            override val set = inner.set
            override suspend fun at(position: Pts): StreamThumbnail {
                if (reading++ > 0) overlapped = true
                started += position.micros
                kotlinx.coroutines.delay(300)
                reading--
                return inner.at(position)
            }
        }
        val harness = opened(MediaItem("scripted://media"), MediaScript(durationUs = 60_000_000, thumbnails = slow))
        for (step in 1..10) {
            val question = launch { harness.core.thumbnailAt(step.seconds) }
            harness.run(16.milliseconds)
            question.cancel()
        }
        assertEquals(StreamThumbnail::class, harness.core.thumbnailAt(15.seconds)?.let { it::class })
        assertEquals(listOf(1_000_000L, 15_000_000L), started, "the questions given up before their turn read nothing")
        assertFalse(overlapped)
        harness.close()
    }

    /** A picture made from the film is worth its decode for the newest place only (#1274). */
    @Test
    fun ofTheAsksThatWaitForAFilmPictureOnlyTheNewestGetsOne() = runTest {
        val made = mutableListOf<Long>()
        val film = object : PlayerThumbnails {
            val inner = StreamPictures()
            override val set = inner.set
            override val newestOnly = true
            override suspend fun at(position: Pts): StreamThumbnail? {
                made += position.micros
                kotlinx.coroutines.delay(200)
                return inner.at(position)
            }
        }
        val harness = opened(MediaItem("scripted://media"), MediaScript(durationUs = 60_000_000, thumbnails = film))
        val answers = arrayOfNulls<StreamThumbnail>(20)
        val asks = List(20) { step ->
            launch { answers[step] = harness.core.thumbnailAt((step + 1).seconds) }.also { harness.run(5.milliseconds) }
        }
        asks.forEach { it.join() }
        assertEquals(listOf(1_000_000L, 20_000_000L), made, "the first ask ran, and of those that waited the last")
        assertNotNull(answers.first())
        assertNotNull(answers.last())
        assertTrue(answers.slice(1..18).all { it == null })
        harness.close()
    }

    @Test
    fun aStreamsPicturesAreListedAndAnswerForAPosition() = runTest {
        val pictures = StreamPictures()
        val harness = opened(MediaItem("scripted://media"), MediaScript(durationUs = 60_000_000, thumbnails = pictures))
        assertEquals(ThumbnailSet(160, 90, 10.seconds), harness.core.snapshots.value.tracks.thumbnails)
        val picture = assertNotNull(harness.core.thumbnailAt(35.seconds))
        assertEquals(480, picture.x, "the fourth tile")
        assertEquals(30.seconds, picture.start)
        assertEquals(40.seconds, picture.end)
        assertNull(harness.core.thumbnailAt(70.seconds), "nothing past the item's end")
        harness.close()
    }

    @Test
    fun aClippedItemsPicturesCountFromItsStart() = runTest {
        val pictures = StreamPictures()
        val harness = opened(
            MediaItem("scripted://media", clip = MediaClip(start = 25.seconds, end = 45.seconds)),
            MediaScript(durationUs = 60_000_000, thumbnails = pictures),
        )
        val picture = assertNotNull(harness.core.thumbnailAt(10.seconds))
        assertEquals(listOf(35_000_000L), pictures.asked, "the item's 10 s is the file's 35 s")
        assertEquals(5.seconds, picture.start, "the file's 30 s is the item's 5 s")
        assertEquals(15.seconds, picture.end)
        val first = assertNotNull(harness.core.thumbnailAt(Duration.ZERO))
        assertEquals(Duration.ZERO, first.start, "a tile that began before the clip starts with it")
        assertNull(harness.core.thumbnailAt(20.seconds), "the clip's end is the item's end")
        harness.close()
    }

    @Test
    fun aThumbnailFileAnswersBeforeTheStreamsOwnPictures() = runTest {
        val files = ThumbnailFiles(vtt, mapOf("https://cdn.test/thumbs/sprite.jpg" to sprite))
        val harness = opened(
            MediaItem("scripted://media", thumbnails = ThumbnailSource("https://cdn.test/thumbs/index.vtt", io = files.factory)),
            MediaScript(durationUs = 60_000_000, thumbnails = StreamPictures()),
        )
        assertTrue(
            harness.runUntil(5.seconds) { harness.core.snapshots.value.tracks.thumbnails == ThumbnailSet(160, 90, 10.seconds) },
            "the file's pictures were not listed: ${harness.core.snapshots.value.tracks.thumbnails}",
        )
        val picture = assertNotNull(harness.core.thumbnailAt(35.seconds))
        assertContentEquals(sprite, picture.image)
        assertEquals("image/jpeg", picture.mimeType)
        assertEquals(listOf(480, 0, 160, 90), listOf(picture.x, picture.y, picture.width, picture.height))
        assertEquals(30.seconds, picture.start)
        assertEquals(40.seconds, picture.end)
        harness.core.thumbnailAt(5.seconds)
        assertEquals(listOf("https://cdn.test/thumbs/sprite.jpg"), files.opened, "the sprite was read once")
        harness.close()
    }

    @Test
    fun aThumbnailFileThatHoldsNoPictureWarnsAndTheStreamsOwnStand() = runTest {
        val files = ThumbnailFiles("WEBVTT\n\nNOTE nothing here\n", emptyMap())
        val harness = opened(
            MediaItem("scripted://media", thumbnails = ThumbnailSource("https://cdn.test/thumbs/index.vtt", io = files.factory)),
            MediaScript(durationUs = 60_000_000, thumbnails = StreamPictures()),
        )
        assertTrue(
            harness.runUntil(5.seconds) {
                harness.core.warningHistory().any { it.warning is PlaybackWarning.ThumbnailsUnreadable }
            },
            "the empty file did not warn",
        )
        assertEquals(ThumbnailSet(160, 90, 10.seconds), harness.core.snapshots.value.tracks.thumbnails)
        assertEquals(480, harness.core.thumbnailAt(35.seconds)?.x)
        harness.close()
    }

    @Test
    fun aCueWithoutARegionIsTheWholeImageAndAddressesResolveAgainstTheFile() {
        val cues = parseThumbnailVtt(vtt, "https://cdn.test/thumbs/index.vtt")
        assertEquals(5, cues.size)
        assertEquals("https://cdn.test/thumbs/other/whole.png", cues.last().image)
        assertEquals(listOf(0, 0, 0, 0), cues.last().let { listOf(it.x, it.y, it.width, it.height) })
        assertEquals(40_000_000L, cues.last().startUs)
    }

    /** Close ends a thumbnail file's read still under way, rather than leaving it to read on (#796). */
    @Test
    fun closeEndsAThumbnailReadStillUnderWay() = runTest {
        var reading = false
        var cancelled = false
        val stalled = MediaIoFactory {
            object : MediaIo {
                override val size: Long? = null
                override val seekable: Boolean = false
                override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
                    reading = true
                    try {
                        kotlinx.coroutines.awaitCancellation()
                    } finally {
                        cancelled = true
                    }
                }
                override suspend fun seek(position: Long) = Unit
                override fun close() = Unit
            }
        }
        val harness = opened(MediaItem("scripted://media", thumbnails = ThumbnailSource("https://cdn.test/thumbs/index.vtt", io = stalled)))
        assertTrue(harness.runUntil(2.seconds) { reading }, "the thumbnail file was never read")
        harness.close()
        harness.run(100.milliseconds)
        assertTrue(cancelled, "the read went on after close")
    }
}
