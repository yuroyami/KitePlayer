package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Pts
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking

/** The MPEG-TS clock of a recorded channel starts again after 26.5 hours, which can be inside a film (#1936). */
class TsClockRoundTest {
    private val folder: File = Files.createTempDirectory("kite-round").toFile()

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
    }

    @Test
    fun theTimesGoOnAfterASeekWhenTheClockStartsAgain(): Unit = runBlocking {
        val made = try {
            ProcessBuilder(
                "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=s=160x90:r=25:d=40", "-f", "lavfi", "-i", "sine=d=40:r=48000",
                "-c:v", "libx264", "-g", "50", "-sc_threshold", "0", "-c:a", "aac", "-output_ts_offset", "95430",
                "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_playlist_type", "vod", "${folder.path}/film.m3u8",
            ).redirectErrorStream(true).start().waitFor() == 0
        } catch (_: java.io.IOException) {
            false
        }
        requireTestMedia(made, "ffmpeg made no film")
        KiteFFmpegMediaBackend().open(MediaItem("${folder.path}/film.m3u8")).use { session ->
            val source = session.source
            source.selectStreams(source.streams.mapTo(HashSet()) { it.index })
            for (target in listOf(null, 5_000_000L, 11_000_000L, 12_500_000L, 13_000_000L, 14_000_000L, 15_900_000L, 30_000_000L, 2_000_000L)) {
                if (target != null) source.seekToKeyframe(Pts(target))
                val times = HashMap<Int, ArrayList<Long>>()
                while (true) {
                    val packet = source.readPacket() ?: break
                    packet.use { packet.dts?.let { at -> times.getOrPut(packet.streamIndex) { ArrayList() } += at.micros } }
                }
                assertTrue(times.size == 2, "after $target: ${times.keys}")
                for ((stream, all) in times) {
                    val steps = all.zipWithNext { a, b -> b - a }
                    assertTrue(all.first() <= (target ?: 0L) + 100_000, "stream $stream starts at ${all.first()} after a seek to $target")
                    assertTrue(all.last() in 39_500_000..40_100_000, "stream $stream ends at ${all.last()} after a seek to $target")
                    assertTrue(steps.min() >= 0 && steps.max() < 200_000, "stream $stream steps by ${steps.min()} to ${steps.max()} after a seek to $target")
                }
            }
        }
        val pictures = listOf(5, 9, 12, 13, 14, 17, 30, 38)
        val got = Thumbnails.at(MediaItem("${folder.path}/film.m3u8"), pictures.map { it.seconds }, exact = false).map { it.position.inWholeMilliseconds }
        for ((wanted, at) in pictures.zip(got)) assertTrue(at in wanted * 1_000L - 2_100..wanted * 1_000L + 50, "$wanted s shows $at ms")
    }
}
