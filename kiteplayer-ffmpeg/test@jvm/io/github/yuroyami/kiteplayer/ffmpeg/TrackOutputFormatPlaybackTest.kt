package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioRenderCallback
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A Matroska film with a mono, a stereo and a 5.1 track opens the output in the format of the track
 * that plays (#1857). The test skips where there is no `ffmpeg`.
 */
class TrackOutputFormatPlaybackTest {

    /** [PacedOutput] that remembers the format of each output the player opened. */
    private class CountedOutput(private val paced: PacedOutput = PacedOutput()) : OutputBackend by paced {
        val opened: MutableList<Pair<Int, Int>> = CopyOnWriteArrayList()
        override val audioSink: AudioSinkFactory = object : AudioSinkFactory by paced.audioSink {
            override suspend fun create(): AudioSink {
                val sink = paced.audioSink.create()
                return object : AudioSink by sink {
                    override suspend fun open(request: AudioFormat, render: AudioRenderCallback): AudioFormat {
                        opened += request.channels to request.sampleRate
                        return sink.open(request, render)
                    }
                }
            }
        }
    }

    @Test
    fun theOutputFollowsTheChosenTrackOfARealFile() = runBlocking {
        val file = film()
        val output = CountedOutput()
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), output)))
        val news = CopyOnWriteArrayList<PlaybackWarning>()
        try {
            withTimeout(30.seconds) { player.open(MediaItem(file.absolutePath)) }
            player.play()
            delay(700.milliseconds)
            val tracks = player.state.value.tracks.audio
            assertEquals(3, tracks.size)
            for (track in listOf(tracks[1], tracks[2], tracks[0])) {
                val before = player.position()
                withTimeout(10.seconds) { player.selectTrack(TrackKind.Audio, track.id) }
                val after = player.position()
                assertTrue(after - before in (-20).milliseconds..1.seconds, "$before to $after")
                delay(700.milliseconds)
                assertTrue(player.position() - after in 300.milliseconds..1.seconds, "it plays on: $after to ${player.position()}")
            }
            assertEquals(listOf(1 to 48_000, 2 to 48_000, 6 to 44_100, 1 to 48_000), output.opened.toList())
            assertEquals(PlaybackStatus.Playing, player.state.value.status)
            news += player.warningHistory().map { it.warning }
            assertEquals(emptyList(), news.filterIsInstance<PlaybackWarning.AudioSourceFormatChanged>())
        } finally {
            player.closeAndAwait()
            file.delete()
        }
    }

    private fun film(): File {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        val file = File.createTempFile("tracks", ".mkv")
        val process = ProcessBuilder(
            ffmpeg, "-v", "error", "-y",
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=20",
            "-filter_complex",
            "[0]asplit=3[a][b][c];[a]aformat=channel_layouts=mono[mono];[b]aformat=channel_layouts=stereo[stereo];" +
                "[c]aresample=44100,pan=5.1|c0=c0|c1=c0|c2=c0|c3=c0|c4=c0|c5=c0[six]",
            "-map", "[mono]", "-map", "[stereo]", "-map", "[six]", "-c:a", "aac", file.absolutePath,
        ).redirectErrorStream(true).start()
        val log = process.inputStream.readBytes().decodeToString()
        assertEquals(0, process.waitFor(), "ffmpeg could not write the film: $log")
        return file
    }
}
