package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * An HLS film with an advertisement inside, each part on a clock of its own, two qualities, the sound and the lines in playlists
 * of their own (#1937). The pitch of the sound and the text of a line name the second of the film they belong to.
 */
class AdInsideAFilmTest {
    private val folder: File = Files.createTempDirectory("ad").toFile()

    @AfterTest
    fun remove() {
        val _ = folder.deleteRecursively()
    }

    private fun ffmpeg(vararg options: String) {
        val process = ProcessBuilder("ffmpeg", "-v", "error", "-y", *options).directory(folder).redirectErrorStream(true).start()
        val said = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), said)
    }

    /** One part of the film: its letter, its first second, its length and what its clock says at its start. */
    private class Part(val letter: Char, val start: Int, val length: Int, val clock: Int)

    private val parts = listOf(Part('a', 0, 6, 1000), Part('b', 6, 4, 10), Part('c', 10, 8, 1006))

    private fun make(fragmented: Boolean) {
        val extension = if (fragmented) "m4s" else "ts"
        for (part in parts) {
            fun cut(name: String, vararg source: String) = ffmpeg(
                "-f", "lavfi", "-i", *source, "-muxdelay", "0", "-muxpreload", "0", "-output_ts_offset", "${part.clock}",
                "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_playlist_type", "vod",
                *(if (fragmented) arrayOf("-hls_segment_type", "fmp4", "-hls_fmp4_init_filename", "${part.letter}-$name-init.mp4") else emptyArray()),
                "-hls_segment_filename", "${part.letter}-$name-%d.$extension", "${part.letter}-$name.m3u8",
            )
            for ((name, size) in listOf("low" to "160x90", "high" to "320x180")) {
                cut(name, "testsrc2=s=$size:r=25:d=${part.length}", "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-g", "50", "-sc_threshold", "0", "-bf", "2")
            }
            cut("sound", "aevalsrc='0.4*sin(2*PI*(300+20*floor(t+${part.start}))*t)':s=48000:d=${part.length}", "-c:a", "aac", "-b:a", "96k", "-ac", "1")
            for (at in 0 until part.length / 2) {
                File(folder, "${part.letter}-lines-$at.vtt").writeText(
                    "WEBVTT\nX-TIMESTAMP-MAP=LOCAL:00:00:00.000,MPEGTS:${part.clock * 90_000L}\n\n" +
                        (2 * at..2 * at + 1).joinToString("") { "00:00:%02d.100 --> 00:00:%02d.900\nline %d\n\n".format(it, it, part.start + it) },
                )
            }
        }
        File(folder, "master.m3u8").writeText(
            """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="English",LANGUAGE="en",DEFAULT=YES,AUTOSELECT=YES,URI="sound.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="s",NAME="English",LANGUAGE="en",DEFAULT=NO,AUTOSELECT=YES,URI="lines.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=160x90,CODECS="avc1.42c00b,mp4a.40.2",AUDIO="a",SUBTITLES="s"
            low.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=320x180,CODECS="avc1.42c00c,mp4a.40.2",AUDIO="a",SUBTITLES="s"
            high.m3u8
            """.trimIndent() + "\n",
        )
    }

    /** The playlist [name], whole, or with [live] the last segments up to one that comes every two seconds. */
    private fun list(name: String, live: Int?): String {
        val all = parts.flatMap { part -> (0 until part.length / 2).map { part to it } }
        val until = live?.coerceAtMost(all.size) ?: all.size
        val fragmented = File(folder, "a-low-init.mp4").exists()
        return buildString {
            append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:3\n#EXT-X-MEDIA-SEQUENCE:0\n")
            if (live == null) append("#EXT-X-PLAYLIST-TYPE:VOD\n")
            for ((part, at) in all.take(until)) {
                if (at == 0 && part.start > 0) append("#EXT-X-DISCONTINUITY\n")
                if (at == 0 && fragmented && name != "lines") append("#EXT-X-MAP:URI=\"${part.letter}-$name-init.mp4\"\n")
                append("#EXTINF:2.0,\n${part.letter}-$name-$at.${if (name == "lines") "vtt" else if (fragmented) "m4s" else "ts"}\n")
            }
            if (live == null) append("#EXT-X-ENDLIST\n")
        }
    }

    /** The film at an address, or with [first] a channel that has shown that many segments of it so far. */
    private fun <T> served(first: Int? = null, use: (String) -> T): T {
        val began = System.nanoTime()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { work -> Thread(work).apply { isDaemon = true } }
        val _ = server.createContext("/") { exchange ->
            val name = exchange.requestURI.path.removePrefix("/")
            val listed = name.removeSuffix(".m3u8").takeIf { it != name && it in setOf("low", "high", "sound", "lines") }
            val bytes = if (listed != null) {
                list(listed, first?.let { it + ((System.nanoTime() - began) / 2_000_000_000L).toInt() }).encodeToByteArray()
            } else {
                File(folder, name).takeIf { it.isFile }?.readBytes()
            }
            if (name.endsWith(".m3u8")) exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
            exchange.use {
                it.sendResponseHeaders(if (bytes == null) 404 else 200, bytes?.size?.toLong() ?: -1L)
                if (bytes != null) it.responseBody.write(bytes)
            }
        }
        server.start()
        try {
            return use("http://127.0.0.1:${server.address.port}/master.m3u8")
        } finally {
            server.stop(0)
        }
    }

    /** What is heard, block by block. */
    private class Ear : AudioTap {
        class Block(val atUs: Long, val samples: FloatArray, val rate: Int)

        val blocks = ConcurrentLinkedQueue<Block>()

        override fun onAudio(pts: Pts, interleaved: FloatArray, frames: Int, format: AudioFormat) {
            blocks += Block(pts.micros, FloatArray(frames) { interleaved[it * format.channels] }, format.sampleRate)
        }

        override fun onDiscontinuity() = Unit

        /** The second of the film that the pitch names, by the second it is heard at. Blocks near the edge of a second are left out. */
        fun seconds(): Map<Int, Int> = blocks.toList().groupBy { floor(it.atUs / 1e6).toInt() }.mapNotNull { (second, all) ->
            val inside = all.filter { it.atUs / 1e6 - second > 0.12 && it.atUs / 1e6 + it.samples.size.toDouble() / it.rate - second < 0.88 }
            val samples = inside.sumOf { it.samples.size }
            if (inside.isEmpty() || samples < inside[0].rate / 4) return@mapNotNull null
            val crossings = inside.sumOf { block -> (1 until block.samples.size).count { (block.samples[it - 1] < 0f) != (block.samples[it] < 0f) } }
            second to ((crossings / 2.0 * inside[0].rate / samples - 300) / 20).roundToInt()
        }.toMap()
    }

    private fun assertTheFilmFits(fragmented: Boolean): Unit = runBlocking(Dispatchers.Default) {
        make(fragmented)
        served { address ->
            runBlocking(Dispatchers.Default) {
                val ear = Ear()
                val screen = CapturingScreen()
                val player = KitePlayer(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()), hardwareDecode = HwdecPolicy.Off))
                try {
                    player.attachRenderer(screen)
                    player.attachAudioTap(ear)
                    player.open(MediaItem(address))
                    val line = player.state.value.tracks.subtitles.first().id
                    val _ = player.selectTrack(TrackKind.Subtitle, line)
                    player.play()
                    val wrong = ArrayList<String>()
                    suspend fun watch(untilSecond: Int) = withTimeout(40.seconds) {
                        while (player.position() < untilSecond.seconds) {
                            delay(40)
                            val at = player.position().inWholeMilliseconds
                            if (at % 1_000 !in 350..700) continue
                            val shown = player.subtitleCues.value.filterIsInstance<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.Text>().joinToString("|") { it.plainText }
                            if (shown != "line ${at / 1_000}") wrong += "'$shown' at $at ms"
                        }
                    }
                    watch(13)
                    player.seek(8.seconds)
                    delay(300.milliseconds)
                    watch(11)
                    assertEquals(emptyList(), wrong, "the lines")
                    val heard = ear.seconds()
                    assertTrue(heard.size >= 9, "heard $heard")
                    assertEquals(heard.keys.associateWith { it }, heard, "the sound")
                    val all = player.readSubtitleLines(line)
                    assertEquals((0 until 18).map { "line $it" }, all.lines.map { it.plainText })
                    val off = all.lines.withIndex().filter { (second, cue) -> abs(cue.startMicros - second * 1_000_000L - 100_000L) > 60_000L }
                    assertEquals(emptyList(), off.map { "${it.value.plainText} at ${it.value.startMicros}" })
                } finally {
                    player.closeAndAwait()
                }
            }
        }
    }

    @Test
    fun theSoundAndTheLinesOfAFragmentedFilmGoOnOverAnAd(): Unit = assertTheFilmFits(fragmented = true)

    @Test
    fun theSoundAndTheLinesOfATransportStreamFilmGoOnOverAnAd(): Unit = assertTheFilmFits(fragmented = false)

    @Test
    fun aChannelJoinedInsideAnAdShowsItsPicture(): Unit = runBlocking(Dispatchers.Default) {
        make(fragmented = true)
        served(first = 6) { address ->
            runBlocking(Dispatchers.Default) {
                val screen = CapturingScreen()
                val player = KitePlayer(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()), hardwareDecode = HwdecPolicy.Off))
                try {
                    player.attachRenderer(screen)
                    player.open(MediaItem(address))
                    player.play()
                    withTimeout(15.seconds) { while (screen.pictures.size < 100) delay(50) }
                    val steps = screen.pictures.toList().zipWithNext { a, b -> (b.ptsMicros - a.ptsMicros) / 1_000 }.filter { it !in 20..80 }
                    assertEquals(emptyList(), steps, "every picture follows the one before")
                } finally {
                    player.closeAndAwait()
                }
            }
        }
    }
}
