package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.parseBif
import io.github.yuroyami.kiteplayer.spi.currentWantedBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** Seek pictures from a BIF file, the Base Index Frames of Roku and Plex (#1712). */
@OptIn(KitePlayerInternalApi::class)
class BifThumbnailsTest {

    private fun ByteArray.put(at: Int, value: Long) = repeat(4) { this[at + it] = (value shr (8 * it)).toByte() }

    /** One picture of [size] bytes for each of [times], which count in [unit] milliseconds. Zero writes no unit. */
    private fun bif(times: List<Long>, unit: Long, size: Int): ByteArray {
        val first = 64 + 8 * (times.size + 1)
        val file = ByteArray(first + size * times.size)
        byteArrayOf(0x89.toByte(), 0x42, 0x49, 0x46, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(file)
        file.put(12, times.size.toLong())
        file.put(16, unit)
        for (index in 0..times.size) {
            file.put(64 + 8 * index, times.getOrNull(index) ?: 0xFFFFFFFFL)
            file.put(68 + 8 * index, first + size.toLong() * index)
        }
        for (index in times.indices) picture(index, size).copyInto(file, first + size * index)
        return file
    }

    private fun picture(index: Int, size: Int) = ByteArray(size) { (index + 1).toByte() }.also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte() }

    /** Counts what is read of [bytes]. */
    private class Counted(private val bytes: ByteArray) {
        var read = 0
        val factory = MediaIoFactory {
            val io = MediaIo.ofBytes(bytes).open()!!
            object : MediaIo by io {
                override suspend fun read(into: ByteArray, offset: Int, length: Int): Int =
                    io.read(into, offset, length).also { if (it > 0) read += it }
            }
        }
    }

    private suspend fun TestScope.opened(file: Counted): CoreHarness {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000))
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", thumbnails = ThumbnailSource("https://cdn.test/film.bif", io = file.factory)))
        harness.run(200.milliseconds)
        return harness
    }

    @Test
    fun theIndexIsReadFirstAndThenOnlyThePicturesThatShow() = runTest {
        val file = Counted(bif(listOf(0L, 1L, 2L, 3L), unit = 10_000, size = 50_000))
        val harness = opened(file)
        assertEquals(ThumbnailSet(interval = 10.seconds), harness.core.snapshots.value.tracks.thumbnails)
        val index = 64 + 8 * 5
        assertEquals(index, file.read)

        val between = assertNotNull(harness.core.thumbnailAt(15.seconds))
        assertContentEquals(picture(1, 50_000), between.image)
        assertEquals("image/jpeg", between.mimeType)
        assertTrue(between.isWholeImage)
        assertEquals(10.seconds to 20.seconds, between.start to between.end)
        assertEquals(index + 50_000, file.read)
        // At its own time, and again from what was kept.
        assertEquals(10.seconds, harness.core.thumbnailAt(10.seconds)?.start)
        assertEquals(index + 50_000, file.read)

        // Nothing follows the last one.
        val past = assertNotNull(harness.core.thumbnailAt(55.seconds))
        assertContentEquals(picture(3, 50_000), past.image)
        assertEquals(30.seconds, past.start)
        assertTrue(past.end > 55.seconds)
        assertEquals(index + 100_000, file.read)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun timesWithNoUnitAreSecondsAndMayBeUneven() = runTest {
        val harness = opened(Counted(bif(listOf(5L, 6L, 20L), unit = 0, size = 100)))
        assertNull(harness.core.thumbnailAt(4.seconds))
        assertEquals(6.seconds to 20.seconds, harness.core.thumbnailAt(19.seconds)?.let { it.start to it.end })
        assertNull(harness.core.snapshots.value.tracks.thumbnails?.interval)
        harness.close()
    }

    @Test
    fun aResolverIsToldTheBytesOfAPicture() = runTest {
        val file = MediaIo.ofBytes(bif(listOf(0L, 1L, 2L), unit = 10_000, size = 1_000))
        val asked = mutableListOf<LongRange?>()
        val resolver = MediaIoResolver { uri ->
            if (!uri.endsWith(".bif")) return@MediaIoResolver null
            asked += currentWantedBytes(uri)
            file.open()
        }
        val harness = CoreHarness(
            this,
            script = MediaScript(durationUs = 60_000_000),
            config = PlayerConfig(network = NetworkConfig(ioResolver = resolver)),
        )
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", thumbnails = ThumbnailSource("https://cdn.test/film.bif")))
        harness.run(200.milliseconds)
        assertContentEquals(picture(1, 1_000), harness.core.thumbnailAt(15.seconds)?.image)
        val first = 64 + 8 * 4 + 1_000L
        assertEquals(listOf(null, first until first + 1_000), asked)
        harness.close()
    }

    @Test
    fun aReaderThatOnlyReadsForwardIsRefusedAndPromisesNothing() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000))
        harness.attachRenderer()
        val file = MediaIoFactory {
            val io = MediaIo.ofBytes(bif(listOf(0L, 1L), unit = 10_000, size = 100)).open()!!
            object : MediaIo by io { override val seekable: Boolean get() = false }
        }
        harness.core.open(MediaItem("scripted://media", thumbnails = ThumbnailSource("https://cdn.test/film.bif", io = file)))
        harness.run(200.milliseconds)
        assertNull(harness.core.snapshots.value.tracks.thumbnails)
        assertTrue(harness.core.warningHistory().any { it.warning is PlaybackWarning.ThumbnailsUnreadable })
        harness.close()
    }

    @Test
    fun aDamagedIndexIsRefusedAndReadsNoMoreThanAnIndexMayHave() = runTest {
        val good = bif(listOf(0L, 1L, 2L), unit = 1_000, size = 100)
        assertNotNull(parseBif(good))
        fun broken(change: (ByteArray) -> Unit) = good.copyOf().also(change)
        val damaged = mapOf(
            "no picture" to broken { it.put(12, 0) },
            "four thousand million pictures" to broken { it.put(12, 0xFFFFFFFFL) },
            "more pictures than the file has" to broken { it.put(12, 5_000) },
            "a picture inside the index" to broken { it.put(68, 10) },
            "a place that goes back" to broken { it.put(76, 90) },
            "a picture of a gigabyte" to broken { it.put(92, 0x40000000L) },
            "a time that stands still" to broken { it.put(72, 0) },
            "times past any film" to broken { it.put(16, 0xFFFFFFFFL); it.put(80, 0xFFFFFFF0L) },
            "a cut index" to good.copyOf(80),
            "a cut header" to good.copyOf(20),
        )
        for ((what, bytes) in damaged) assertNull(parseBif(bytes), what)

        // A film's worth of bytes behind an index that asks for them all.
        val huge = Counted(broken { it.put(12, 0xFFFFFFFFL) }.copyOf(20_000_000))
        val harness = opened(huge)
        harness.run(5.seconds)
        assertTrue(harness.core.warningHistory().any { it.warning is PlaybackWarning.ThumbnailsUnreadable })
        assertNull(harness.core.snapshots.value.tracks.thumbnails)
        assertTrue(huge.read <= 64 + 8 * 200_001, "${huge.read}")
        harness.close()
    }
}
