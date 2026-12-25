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
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** An MP4 that stores seconds of picture and then seconds of sound is read with few requests (#1161). */
class LongBlocksTest {

    @Test
    fun blocksOfTwoAndFiveSecondsAreReadStraightThrough() {
        for (length in listOf("2000000", "5000000")) {
            val requests = requestsFor("-chunk_duration", length, "-movflags", "+faststart")
            assertTrue(requests <= 2, "$requests requests for 30 s in blocks of $length us")
        }
    }

    /** Each fragment holds all of its picture before its sound. */
    @Test
    fun fragmentsOfFiveSecondsNeedFewRequests() {
        val requests = requestsFor("-movflags", "empty_moov+default_base_moof", "-frag_duration", "5000000")
        assertTrue(requests < 20, "$requests requests for 30 s in fragments of 5 s")
    }

    /** How many requests the player makes for a film of 30 s at 5 Mbit/s that ffmpeg writes with [shape]. */
    private fun requestsFor(vararg shape: String): Int = runBlocking {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        val file = File.createTempFile("long-blocks", ".mp4")
        val process = ProcessBuilder(
            ffmpeg, "-v", "error", "-y",
            "-f", "lavfi", "-i", "testsrc2=s=1280x720:r=25:d=30,noise=alls=30:allf=t", "-f", "lavfi", "-i", "sine=d=30",
            "-c:v", "libx264", "-preset", "ultrafast", "-b:v", "5M", "-maxrate", "5M", "-bufsize", "5M", "-pix_fmt", "yuv420p",
            "-c:a", "aac", *shape, file.path,
        ).redirectErrorStream(true).start()
        val log = process.inputStream.readBytes().decodeToString()
        assertEquals(0, process.waitFor(), "ffmpeg could not write the film: $log")
        val server = Server(file)
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            player.attachRendererAndAwait(FlashRecorder())
            withTimeout(30.seconds) { player.open(MediaItem("https://cdn.test/film.mp4", io = { server.open() })) }
            player.play()
            withTimeout(60.seconds) { while (server.readUpTo.get() < file.length()) delay(20) }
            server.requests.get()
        } finally {
            player.closeAndAwait()
            file.delete()
        }
    }

    /** Counts what an http reader asks for: one request at the open, and one for each read at another place than the last ended. */
    private class Server(private val file: File) {
        val requests = AtomicInteger()
        val readUpTo = AtomicLong()

        fun open(): MediaIo = object : MediaIo {
            private val bytes = RandomAccessFile(file, "r")
            private var position = 0L
            private var answered = -1L
            override val size: Long get() = file.length()
            override val seekable: Boolean get() = true

            override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
                if (position != answered) requests.incrementAndGet()
                bytes.seek(position)
                val count = bytes.read(into, offset, minOf(length, 8_192))
                if (count > 0) position += count
                answered = position
                readUpTo.accumulateAndGet(position, ::maxOf)
                return count
            }

            override suspend fun seek(position: Long) {
                this.position = position
            }

            override fun close() = bytes.close()
        }
    }
}
