package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The picture that the app gives an item (#1681): beside the file's own, in its place, and changed while it plays. */
class ItemCoverTest {

    private val png = "\u0089PNG\r\n\u001A\n".map { it.code.toByte() }.toByteArray()
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1)
    private val song = MediaScript(durationUs = 60_000_000, videoIsCoverArt = true)
    private val plain = MediaScript(durationUs = 60_000_000, hasVideo = false)

    private fun item(cover: CoverSource?, io: MediaIoFactory? = null) = MediaItem("scripted://media", cover = cover, io = io)

    private suspend fun TestScope.opened(item: MediaItem, script: MediaScript): CoreHarness {
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.open(item)
        harness.run(500.milliseconds)
        return harness
    }

    private fun CoreHarness.unread() =
        core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.CoverUnreadable>()

    @Test
    fun theAppsPictureShowsWithAndWithoutOneInTheFile() = runTest {
        for (script in listOf(song, plain)) {
            val harness = opened(item(CoverSource.ofBytes(png)), script)
            val cover = assertNotNull(harness.core.coverArt.value)
            assertContentEquals(png, cover.bytes)
            assertEquals("image/png", cover.mimeType)
            harness.core.stop()
            harness.run(100.milliseconds)
            assertNull(harness.core.coverArt.value, "the picture stayed after the item")
            harness.close()
        }
    }

    @Test
    fun theFilesPictureWinsWhenTheAppSaysSo() = runTest {
        val wanted = CoverSource.ofBytes(png).copy(preferFile = true)
        val both = opened(item(wanted), song)
        assertFalse(png.contentEquals(assertNotNull(both.core.coverArt.value).bytes), "the app's picture hid the file's")
        both.close()
        val one = opened(item(wanted), plain)
        assertContentEquals(png, one.core.coverArt.value?.bytes)
        one.close()
    }

    @Test
    fun aPictureThatNobodyMissesDoesNotWarn() = runTest {
        val broken = CoverSource.ofBytes("no picture".encodeToByteArray()).copy(preferFile = true)
        for ((script, warnings) in listOf(song to 0, plain to 1)) {
            val harness = opened(item(broken), script)
            harness.run(1.seconds)
            assertEquals(warnings, harness.unread().size)
            harness.close()
        }
    }

    @Test
    fun aSlowPictureHoldsNothingUpAndTheFilesOwnStandsUntilItComes() = runTest {
        val arrives = CompletableDeferred<Unit>()
        val slow = CoverSource.ofBytes { arrives.await(); png }
        val harness = opened(item(slow), song)
        harness.core.play()
        harness.run(1.seconds)
        assertTrue(harness.core.position() > 500.milliseconds, "the film waited for its picture: ${harness.core.position()}")
        assertFalse(png.contentEquals(assertNotNull(harness.core.coverArt.value).bytes))
        arrives.complete(Unit)
        harness.run(200.milliseconds)
        assertContentEquals(png, harness.core.coverArt.value?.bytes)
        harness.close()
    }

    @Test
    fun aPictureThatCannotBeReadLeavesTheFilesOwn() = runTest {
        for (bad in listOf(CoverSource.ofBytes { error("offline") }, CoverSource.ofBytes("<html>".encodeToByteArray()))) {
            val harness = opened(item(bad), song)
            assertNotNull(harness.core.coverArt.value, "the file's picture went")
            assertEquals(1, harness.unread().size, "${harness.core.warningHistory()}")
            harness.close()
        }
    }

    @Test
    fun anAddressIsReadThroughTheReaderOfTheItem() = runTest {
        val asked = mutableListOf<String>()
        val io = MediaIoFactory {
            val root = MediaIo.ofBytes(ByteArray(8)).open()!!
            object : MediaIo by root {
                override suspend fun openRelated(uri: String): MediaIo? {
                    asked += uri
                    return MediaIo.ofBytes(jpeg).open()
                }
            }
        }
        val harness = opened(item(CoverSource("https://cdn.test/cover"), io), plain)
        assertEquals("image/jpeg", harness.core.coverArt.value?.mimeType)
        assertEquals(listOf("https://cdn.test/cover"), asked)
        harness.close()
    }

    @Test
    fun aRadioChangesItsPictureWithoutANewOpen() = runTest {
        val harness = opened(item(CoverSource.ofBytes(png)), plain)
        harness.core.play()
        harness.run(1.seconds)
        val opens = harness.backend.sessions.size
        val arrives = CompletableDeferred<Unit>()
        val next = CoverSource.ofBytes { arrives.await(); jpeg }
        harness.core.setItemCover(next)
        assertEquals(next, harness.core.snapshots.value.media?.cover)
        harness.run(200.milliseconds)
        assertContentEquals(png, harness.core.coverArt.value?.bytes, "the old picture went before the new one came")
        arrives.complete(Unit)
        harness.run(200.milliseconds)
        assertContentEquals(jpeg, harness.core.coverArt.value?.bytes)
        harness.core.setItemCover(CoverSource.ofBytes { error("offline") })
        harness.run(200.milliseconds)
        assertContentEquals(jpeg, harness.core.coverArt.value?.bytes, "a failed change took the picture away")
        harness.core.setItemCover(null)
        harness.run(200.milliseconds)
        assertNull(harness.core.coverArt.value)
        assertEquals(opens, harness.backend.sessions.size)
        harness.core.stop()
        assertFailsWith<IllegalStateException> { harness.core.setItemCover(null) }
        harness.close()
    }

    @Test
    fun theNextItemBringsItsOwnPicture() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 3_000_000, hasVideo = false))
        harness.attachRenderer()
        harness.core.openQueue(
            listOf(
                MediaItem("scripted://one", cover = CoverSource.ofBytes(png)),
                MediaItem("scripted://two", cover = CoverSource.ofBytes(jpeg)),
                MediaItem("scripted://three"),
            ),
            0,
        )
        harness.core.play()
        val seen = mutableListOf<String?>()
        repeat(90) {
            harness.run(100.milliseconds)
            val type = harness.core.coverArt.value?.mimeType
            if (seen.isEmpty() || seen.last() != type) seen += type
        }
        val station = CoverSource("https://example.com/station.png", io = MediaIo.ofBytes(png))
        harness.core.setItemCover(station)
        assertEquals(station, harness.core.snapshots.value.queue.last().cover)
        assertEquals(listOf("image/png", "image/jpeg", null), seen.dropWhile { it == null }.distinct())
        harness.close()
    }

    @Test
    fun closeEndsAPictureStillBeingRead() = runTest {
        var cancelled = false
        val harness = opened(item(CoverSource.ofBytes { try { awaitCancellation() } finally { cancelled = true } }), plain)
        harness.close()
        assertTrue(cancelled)
    }

    @Test
    fun aMementoKeepsAnAddressAndNoReader() {
        fun roundTrip(cover: CoverSource) = PlayerMemento(
            queue = listOf(MediaItem("a.mp3", cover = cover)),
            queueIndex = 0, position = 1.seconds, speed = 1.0, preservePitch = true, volume = 1f, muted = false,
            loop = LoopMode.Off, shuffle = false, subtitleDelay = 0.seconds, audioDelay = 0.seconds,
            audioLanguage = null, subtitleLanguage = null, subtitlesOff = false,
        ).let { PlayerMemento.fromProperties(it.asProperties()).queue.single().cover }
        val address = CoverSource("https://example.com/a.png", preferFile = true)
        assertEquals(address, roundTrip(address))
        assertNull(roundTrip(CoverSource.ofBytes(png)))
    }
}
