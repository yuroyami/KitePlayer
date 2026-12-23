package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackWarning
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A file with a hole in it plays both halves, and says once where it is damaged (#1137). */
class DamagedFileTest {

    @Test
    fun theReadsGoOnPastAHole() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val source = KiteFFmpegSourceFactory().open(MediaItem("$mediaDir/damaged.ogg")) as KiteFFmpegSource
        val warnings = mutableListOf<PlaybackWarning>()
        source.onWarning = { warnings += it }
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            var last = 0L
            while (true) {
                val packet = source.readPacket() ?: break
                packet.use { read -> read.pts?.let { last = maxOf(last, it.micros) } }
            }
            assertTrue(last > 58_000_000, "the reads ended at $last")
        } finally {
            source.close()
        }
        val damaged = warnings.filterIsInstance<PlaybackWarning.SourceDamaged>().single()
        assertTrue(damaged.at in 25.seconds..31.seconds, "it says the damage is at ${damaged.at}")
    }
}
