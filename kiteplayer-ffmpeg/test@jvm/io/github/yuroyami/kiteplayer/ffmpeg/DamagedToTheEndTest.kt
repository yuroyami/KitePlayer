package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A file that is noise from some point on. */
class DamagedToTheEndTest {

    @Test
    fun theReadsEndWithTheFile() = runBlocking {
        val folder = formatMatrixMediaDir() ?: return@runBlocking
        for (name in listOf("damaged.ogg", "ts-gop10.ts", "baseline.mkv", "flv-flv1.flv")) {
            val source = openSource(MediaItem("https://cdn.test/$name", io = { Noise(File(folder, name), noise = 8L shl 20) }))
            try {
                source.selectStreams(source.streams.map { it.index }.toSet())
                var packets = 0
                withTimeout(30.seconds) { while (true) (source.readPacket() ?: break).close().also { packets++ } }
                assertTrue(packets > 50, "$name gave $packets packets")
            } finally {
                source.close()
            }
        }
    }

    /** FFmpeg looks for the next good byte for ever, so a close must reach it there. */
    @Test
    fun aServerThatSendsNoiseForEverStillLetsThePlayerClose() = runBlocking {
        val folder = formatMatrixMediaDir() ?: return@runBlocking
        val noise = Noise(File(folder, "damaged.ogg"), noise = Long.MAX_VALUE / 2)
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            withTimeout(30.seconds) { player.open(MediaItem("https://cdn.test/damaged.ogg", io = { noise })) }
            player.play()
            withTimeout(30.seconds) { while (noise.given < 8L shl 20) delay(20) }
        } finally {
            withTimeout(10.seconds) { player.closeAndAwait() }
        }
    }

    /** The first 40 percent of [file], then [noise] bytes of noise. */
    private class Noise(file: File, private val noise: Long) : MediaIo {
        private val head = file.readBytes().let { it.copyOf(it.size * 2 / 5) }
        private val block = Random(7).nextBytes(1 shl 20)
        private var position = 0L

        @Volatile
        var given = 0L
            private set
        override val size: Long get() = head.size + noise
        override val seekable: Boolean get() = true

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= size) return -1
            val count: Int
            if (position < head.size) {
                count = minOf(length, head.size - position.toInt())
                head.copyInto(into, offset, position.toInt(), position.toInt() + count)
            } else {
                val from = ((position - head.size) * 31 % (block.size / 2)).toInt()
                count = minOf(length.toLong(), 32_768L, size - position).toInt()
                block.copyInto(into, offset, from, from + count)
                given += count
            }
            position += count
            return count
        }

        override suspend fun seek(position: Long) {
            this.position = position
        }

        override fun close() = Unit
    }
}
