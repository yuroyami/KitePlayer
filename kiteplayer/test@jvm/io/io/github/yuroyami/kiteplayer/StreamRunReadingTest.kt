package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.network.HttpReaderPolicy
import io.github.yuroyami.kiteplayer.network.KtorMediaIoResolver
import io.ktor.client.HttpClient
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The features that read an item outside playback read every stream run of it (#1019), each at
 * its run's start on the item's timeline. The item is a finished DASH presentation of three
 * twenty second Periods in two codecs: H.264 with a 440 Hz tone, HEVC with 440 Hz, and H.264 with
 * 660 Hz, so each Period is a stream run of its own.
 */
class StreamRunReadingTest {

    /** A scan of the sound decodes all three runs, each block dated on the item's timeline. */
    @Test
    fun scanAudioReadsEveryRunOnTheItemsTimeline() = withThreeRuns { server, player, warnings ->
        val blocks = CopyOnWriteArrayList<Pair<Long, Double>>()
        val result = withTimeout(120.seconds) {
            player.scanAudio(MediaItem("${server.root}/three-codec-periods.mpd")) { pts, samples, frames, format ->
                blocks += pts.micros to toneOf(samples, frames, format.channels, format.sampleRate)
            }
        }
        assertTrue(result.reachedEnd, "the scan did not reach the end of the last run")
        assertEquals(60.0, result.framesDecoded / 48_000.0, 0.5, "the scan decoded every run")
        assertEquals(60.0, (result.endPts?.micros ?: 0L) / 1e6, 0.5, "the last block ends where the item ends")
        val starts = blocks.map { it.first }
        assertEquals(starts.sorted(), starts, "the blocks run on across each join")
        assertTrue(server.asked.any { it.startsWith("period-h-1-") }, "the HEVC run's sound was not read: ${server.asked}")
        assertTrue(server.asked.any { it.startsWith("period-c-1-") }, "the last run's sound was not read: ${server.asked}")
        // Each run's tone where the run sits on the item's timeline.
        fun toneNear(seconds: Int) = blocks.filter { abs(it.first - seconds * 1_000_000L) < 500_000L }.map { it.second }.average()
        assertEquals(440.0, toneNear(10), 20.0, "the first run")
        assertEquals(440.0, toneNear(30), 20.0, "the second run")
        assertEquals(660.0, toneNear(50), 20.0, "the third run")
        assertEquals(emptyList(), warnings.filterIsInstance<PlaybackWarning.StreamRunSkipped>())
    }

    /** A range of the scan is a stretch of the item's timeline, here from inside the second run into the third. */
    @Test
    fun aScanRangeIsAStretchOfTheItemsTimeline() = withThreeRuns { server, player, _ ->
        val blocks = CopyOnWriteArrayList<Pair<Long, Double>>()
        val result = withTimeout(120.seconds) {
            player.scanAudio(
                MediaItem("${server.root}/three-codec-periods.mpd"),
                range = AudioScanRange(Pts(30_000_000L), Pts(45_000_000L)),
            ) { pts, samples, frames, format ->
                blocks += pts.micros to toneOf(samples, frames, format.channels, format.sampleRate)
            }
        }
        assertTrue(!result.reachedEnd, "a range that stops before the end does not reach it")
        assertEquals(30.0, (result.firstPts?.micros ?: 0L) / 1e6, 2.1, "the scan starts at the range, in the second run")
        assertEquals(45.0, (result.endPts?.micros ?: 0L) / 1e6, 0.5, "the scan stops at the range's end, in the third run")
        // The open that finds the runs reads the first run's first segment, and no more of it.
        val firstRun = server.asked.filter { it.startsWith("period-a-1-") && it != "period-a-1-init.m4s" }
        assertEquals(listOf("period-a-1-1.m4s"), firstRun, "the first run was read past its open: ${server.asked}")
        assertEquals(660.0, blocks.filter { it.first > 41_000_000L }.map { it.second }.average(), 20.0, "the third run")
    }

    /**
     * An external subtitle file is timed on the item's timeline in every run: a cue each second,
     * named by its second, shows the second the position is at after a join into the second run and
     * after a seek into the third.
     */
    @Test
    fun anExternalSubtitleFilePlaysOnTheItemsTimelineInEveryRun() = withThreeRuns(answer = { path -> if (path == "seconds.srt") secondsSrt() else null }) { server, player, warnings ->
        val item = MediaItem(
            "${server.root}/three-codec-periods.mpd",
            externalSubtitles = listOf(SubtitleSource("${server.root}/seconds.srt", selectImmediately = true)),
        )
        withTimeout(30.seconds) { player.open(item) }
        assertEquals(TrackId(-1), player.state.value.tracks.selectedSubtitle, "the file was not selected: $warnings")
        for (target in listOf(18, 45)) {
            withTimeout(30.seconds) { player.seek(target.seconds, SeekMode.Precise) }
            player.play()
            var shown: Pair<String, kotlin.time.Duration>? = null
            withTimeoutOrNull(30.seconds) {
                while (shown == null) {
                    check(player.state.value.error == null) { "player failed: ${player.state.value.error}" }
                    val at = player.position()
                    val text = player.subtitleCues.value.filterIsInstance<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue.Text>()
                        .firstOrNull()?.plainText
                    if (text != null && at > (target + 3).seconds) shown = text to at else delay(10)
                }
            }
            val (text, at) = assertNotNull(shown, "no cue showed after $target s: ${player.state.value.tracks}, ${player.progress.value}, $warnings")
            val second = text.removePrefix("Second ").trim().toInt()
            assertEquals(at.inWholeMilliseconds / 1000.0, second.toDouble(), 1.5, "the cue at ${at} is $text")
            player.pause()
        }
        assertEquals(emptyList(), warnings.filterIsInstance<PlaybackWarning.StreamRunSkipped>())
    }

    /** A cue for each second of the minute, shown for 900 ms and named by its second. */
    private fun secondsSrt(): ByteArray = buildString {
        for (second in 0 until 60) {
            append("${second + 1}\n")
            append("00:00:%02d,000 --> 00:00:%02d,900\n".format(second, second))
            append("Second $second\n\n")
        }
    }.encodeToByteArray()

    /**
     * A player over the fixture server, with the item's warnings collected, for [body]. The player
     * is closed after it, and its server too.
     */
    private fun withThreeRuns(
        answer: (String) -> ByteArray? = { null },
        body: suspend (FixtureServer, KitePlayer, List<PlaybackWarning>) -> Unit,
    ) = runBlocking {
        val media = requireTestMedia(
            sequenceOf(
                System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "dash") },
                File("testmedia/dash"),
                File("../testmedia/dash"),
            ).filterNotNull().firstOrNull { File(it, "three-codec-periods.mpd").isFile },
            "testmedia/dash/three-codec-periods.mpd is missing; run scripts/testmedia.sh",
        )
        FixtureServer(media, answer).use { server ->
            val client = HttpClient()
            val resolver = KtorMediaIoResolver(
                client, policy = HttpReaderPolicy(connectTimeout = 5.seconds, readTimeout = 5.seconds, maxReconnects = 0),
            )
            val output = CapturingOutput()
            val screen = CapturingScreen()
            val player = KitePlayer.create(
                PlayerConfig(
                    backends = Backends(io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend(), output),
                    network = NetworkConfig(ioResolver = resolver),
                    hardwareDecode = HwdecPolicy.Off,
                    buffer = BufferPolicy(totalDuration = 4.seconds, stallTimeout = 10.seconds),
                    progressInterval = 20.milliseconds,
                ),
            )
            val warnings = CopyOnWriteArrayList<PlaybackWarning>()
            val watching = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            try {
                val _ = watching.launchCollecting(player) { warnings += it }
                withTimeout(15.seconds) { player.attachRendererAndAwait(screen) }
                body(server, player, warnings)
            } finally {
                watching.coroutineContext[kotlinx.coroutines.Job]?.cancel()
                try {
                    withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } }
                } finally {
                    try {
                        output.close()
                    } finally {
                        try {
                            screen.close()
                        } finally {
                            try {
                                resolver.close()
                            } finally {
                                client.close()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun kotlinx.coroutines.CoroutineScope.launchCollecting(player: KitePlayer, into: (PlaybackWarning) -> Unit) =
        launch { player.events.collect { event -> if (event is PlayerEvent.Warning) into(event.warning) } }

    /** The frequency of a pure tone in the first channel of [samples], from how often it crosses zero. */
    private fun toneOf(samples: FloatArray, frames: Int, channels: Int, rate: Int): Double {
        if (frames < 2) return Double.NaN
        var crossings = 0
        for (frame in 1 until frames) {
            val before = samples[(frame - 1) * channels]
            val now = samples[frame * channels]
            if ((before < 0f) != (now < 0f)) crossings++
        }
        return crossings / 2.0 * rate / frames
    }
}
