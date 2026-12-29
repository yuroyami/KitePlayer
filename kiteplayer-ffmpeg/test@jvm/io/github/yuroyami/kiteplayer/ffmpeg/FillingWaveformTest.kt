package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/** A waveform that a bar shows while the file is still read (#1723). */
class FillingWaveformTest {

    @Test
    fun theShapeFillsInAndEndsAsTheWholeOne(): Unit = runBlocking {
        requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        val file = kotlin.io.path.createTempFile("filling", ".flac").toFile()
        try {
            // Long enough that its decode takes several times the pause between two parts.
            val made = ProcessBuilder(
                "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=96000", "-t", "2400", "-ac", "2", file.path,
            ).inheritIO().start().waitFor()
            assertEquals(0, made)
            val item = MediaItem(file.path)
            val parts = Waveforms.filling(item, buckets = 100).toList()
            assertTrue(parts.size > 2, "${parts.size} parts")
            val read = parts.map { part -> part.peaks.count { it > 0f } }
            assertEquals(read.sorted(), read)
            assertTrue(read.first() in 1..90, "$read")
            assertEquals(Waveforms.of(item, buckets = 100), parts.last())
            // Each part stands where it will stay, because the file states its length.
            assertTrue(parts.all { it.bucketDuration == parts.last().bucketDuration })
            // A slow drawing gets the newest part and still the last one.
            assertEquals(parts.last(), Waveforms.filling(item, buckets = 100).onEach { delay(300) }.toList().last())
        } finally {
            file.delete()
        }
    }

    @Test
    fun aMissingFileFailsTheCollector(): Unit = runBlocking {
        assertFailsWith<Exception> { Waveforms.filling(MediaItem("/no/such/file.flac")).toList() }
    }
}
