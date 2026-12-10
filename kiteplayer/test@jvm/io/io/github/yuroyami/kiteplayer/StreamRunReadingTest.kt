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

    /**
     * A finished stream whose last run states no length still plays every run (#1019): the
     * manifest gives no length for the presentation or for its last Period, whose segments a
     * timeline lists. A seek reaches the last run, the item takes its length from that run's open
     * once it plays there, and it ends once, with no run left out.
     */
    @Test
    fun aLastRunOfNoStatedLengthPlaysAfterTheOthers() = withThreeRuns(answer = { path -> if (path == "open-ended.mpd") openEndedManifest() else null }) { server, player, warnings ->
        val events = CopyOnWriteArrayList<PlayerEvent>()
        val watching = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        try {
            watching.launch { player.events.collect { events += it } }
            withTimeout(30.seconds) { player.open(MediaItem("${server.root}/open-ended.mpd")) }
            withTimeout(30.seconds) { player.seek(45.seconds, SeekMode.Precise) }
            player.play()
            val ended = withTimeoutOrNull(60.seconds) {
                while (player.state.value.status != PlaybackStatus.Ended) {
                    check(player.state.value.error == null) { "player failed: ${player.state.value.error}" }
                    delay(20)
                }
                true
            }
            assertTrue(ended == true, "the item did not end: ${player.state.value.status}, ${player.progress.value}, $warnings")
            assertTrue(server.asked.any { it.startsWith("period-c-0-") }, "the last run was not read: ${server.asked}")
            assertEquals(60.0, assertNotNull(player.state.value.duration, "no length").inWholeMilliseconds / 1000.0, 0.5, "the item is as long as its runs")
            assertTrue(player.position() > 55.seconds, "the position did not run on into the last run: ${player.position()}")
            assertEquals(1, events.count { it is PlayerEvent.Ended }, "one Ended")
            assertEquals(emptyList(), warnings.filterIsInstance<PlaybackWarning.StreamRunSkipped>())
        } finally {
            watching.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    /**
     * The three Periods with no length for the presentation and none for the last Period, whose
     * segments a timeline lists, ten of two seconds each.
     */
    private fun openEndedManifest(): ByteArray = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?>""").append('\n')
        append("""<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" minBufferTime="PT2S">""").append('\n')
        for ((index, spec) in listOf("a" to "avc1.42c01e", "h" to "hvc1.1.6.L60.90", "c" to "avc1.42c01e").withIndex()) {
            val (name, codecs) = spec
            val last = index == 2
            fun template(representation: String) = if (last) {
                """<SegmentTemplate timescale="1000000" startNumber="1" media="period-$name-$representation-${'$'}Number${'$'}.m4s" """ +
                    """initialization="period-$name-$representation-init.m4s"><SegmentTimeline><S t="0" d="2000000" r="9"/></SegmentTimeline></SegmentTemplate>"""
            } else {
                """<SegmentTemplate timescale="1000000" duration="2000000" startNumber="1" media="period-$name-$representation-${'$'}Number${'$'}.m4s" initialization="period-$name-$representation-init.m4s"/>"""
            }
            append("""<Period id="$name" start="PT${index * 20}S"""").append(if (last) ">" else """ duration="PT20S">""").append('\n')
            append("""<AdaptationSet id="0" contentType="video" mimeType="video/mp4">""")
            append("""<Representation id="0" codecs="$codecs" bandwidth="300000" width="320" height="180">${template("0")}</Representation></AdaptationSet>""").append('\n')
            append("""<AdaptationSet id="1" contentType="audio" mimeType="audio/mp4" lang="en">""")
            append("""<Representation id="1" codecs="mp4a.40.2" bandwidth="96000" audioSamplingRate="48000">${template("1")}</Representation></AdaptationSet>""").append('\n')
            append("</Period>\n")
        }
        append("</MPD>\n")
    }.encodeToByteArray()

    /**
     * A clip over a stream in runs is a stretch of the item's timeline (#1019): from 30 s, inside
     * the second run, to 50 s, inside the third. The item is twenty seconds long, starts inside the
     * second run, plays on into the third and ends at the clip's end, once, with no run left out.
     */
    @Test
    fun aClipPlaysAcrossTheRunsItSpans() = withThreeRuns { server, player, warnings ->
        val events = CopyOnWriteArrayList<PlayerEvent>()
        val watching = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        try {
            watching.launch { player.events.collect { events += it } }
            val item = MediaItem("${server.root}/three-codec-periods.mpd", clip = MediaClip(30.seconds, 50.seconds))
            withTimeout(30.seconds) { player.open(item) }
            assertEquals(20.0, assertNotNull(player.state.value.duration, "no length").inWholeMilliseconds / 1000.0, 0.1, "the item is as long as its clip")
            assertTrue(player.position() < 1.seconds, "the item does not start at its clip's start: ${player.position()}")
            player.play()
            var furthest = kotlin.time.Duration.ZERO
            val ended = withTimeoutOrNull(60.seconds) {
                while (player.state.value.status != PlaybackStatus.Ended) {
                    check(player.state.value.error == null) { "player failed: ${player.state.value.error}, $warnings" }
                    furthest = maxOf(furthest, player.position())
                    delay(20)
                }
                true
            }
            assertTrue(ended == true, "the clip did not end: ${player.state.value.status}, ${player.progress.value}, $warnings")
            assertTrue(furthest > 15.seconds, "the position did not run on into the third run: $furthest")
            // The second run is read from its tenth second, past the first segment its open probes
            // and the segment before the seek's that HLS lands in, and the third up to its tenth.
            assertTrue(server.asked.any { it.startsWith("period-h-0-") }, "the second run was not read: ${server.asked}")
            assertTrue(server.asked.none { it == "period-h-0-2.m4s" || it == "period-h-0-3.m4s" }, "the second run was read from its start: ${server.asked}")
            assertTrue(server.asked.any { it.startsWith("period-c-0-") }, "the third run was not read: ${server.asked}")
            assertTrue(server.asked.none { it == "period-c-0-9.m4s" || it == "period-c-0-10.m4s" }, "the third run was read past the clip: ${server.asked}")
            assertEquals(1, events.count { it is PlayerEvent.Ended }, "one Ended")
            assertEquals(emptyList(), warnings.filterIsInstance<PlaybackWarning.StreamRunSkipped>())
        } finally {
            watching.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    /**
     * An external audio file is timed on the item's timeline in every run (#1019). The file holds
     * 300 Hz for its first twenty seconds, 500 Hz for the next and 700 Hz for the last, so the
     * sound heard after a seek into the second run and then into the third is the file's own at
     * that time, not its start, and it plays in place of the runs' own sound.
     */
    @Test
    fun externalAudioPlaysOnTheItemsTimelineInEveryRun() {
        // The last half second the device played, at the rate it plays.
        val ear = ArrayDeque<Float>()
        var earRate = 48_000
        fun listen(samples: FloatArray, frames: Int, channels: Int, rate: Int) = synchronized(ear) {
            if (rate != earRate) ear.clear()
            earRate = rate
            for (frame in 0 until frames) ear.addLast(samples[frame * channels])
            while (ear.size > rate / 2) ear.removeFirst()
        }
        fun lastTone(): Double = synchronized(ear) {
            val samples = ear.toFloatArray()
            toneOf(samples, samples.size, 1, earRate)
        }
        withThreeRuns(answer = { path -> if (path == "tones.wav") threeTonesWav() else null }, heard = ::listen) { server, player, warnings ->
            val item = MediaItem(
                "${server.root}/three-codec-periods.mpd",
                externalAudio = listOf(AudioSource("${server.root}/tones.wav", title = "Tones", language = "fr")),
            )
            withTimeout(30.seconds) { player.open(item) }
            val external = assertNotNull(
                player.state.value.tracks.audio.firstOrNull { it.title == "Tones" },
                "the file is not listed: ${player.state.value.tracks}, $warnings",
            )
            withTimeout(30.seconds) { player.selectTrack(TrackKind.Audio, external.id) }
            for ((target, tone) in listOf(25 to 500.0, 45 to 700.0)) {
                withTimeout(30.seconds) { player.seek(target.seconds, SeekMode.Precise) }
                player.play()
                val reached = withTimeoutOrNull(30.seconds) {
                    while (player.position() < (target + 3).seconds) {
                        check(player.state.value.error == null) { "player failed: ${player.state.value.error}" }
                        delay(10)
                    }
                    true
                }
                assertTrue(reached == true, "the position did not reach ${target + 3} s: ${player.position()}, ${player.progress.value}, $warnings")
                assertEquals(tone, lastTone(), 30.0, "the sound at ${player.position()}: $warnings")
                player.pause()
            }
            assertEquals(emptyList(), warnings.filterIsInstance<PlaybackWarning.StreamRunSkipped>())
            assertEquals(emptyList(), warnings.filterIsInstance<PlaybackWarning.AudioSourceUnreadable>())
        }
    }

    /** A minute of mono sound at 16 kHz: 300 Hz, then 500 Hz, then 700 Hz, twenty seconds each. */
    private fun threeTonesWav(): ByteArray {
        val rate = 16_000
        val frames = rate * 60
        val bytes = java.nio.ByteBuffer.allocate(44 + frames * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".encodeToByteArray()).putInt(36 + frames * 2).put("WAVE".encodeToByteArray())
        bytes.put("fmt ".encodeToByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        bytes.put("data".encodeToByteArray()).putInt(frames * 2)
        var phase = 0.0
        for (frame in 0 until frames) {
            val tone = when (frame / (rate * 20)) { 0 -> 300.0; 1 -> 500.0; else -> 700.0 }
            phase += 2 * Math.PI * tone / rate
            bytes.putShort((kotlin.math.sin(phase) * 12_000).toInt().toShort())
        }
        return bytes.array()
    }

    /**
     * The seek bar pictures of a thumbnail set in each Period are on the item's timeline (#1019):
     * every Period has a grid of two tiles of five seconds in each image of ten, and a picture is
     * asked for in each run, while the first plays and again while the third plays. Each answer is
     * the tile of the run that holds the position, dated on the item's timeline.
     */
    @Test
    fun imageTrackThumbnailsStandForEveryRun() = withThreeRuns(answer = ::thumbnailFixture) { server, player, warnings ->
        withTimeout(30.seconds) { player.open(MediaItem("${server.root}/thumbs.mpd")) }
        assertNotNull(player.state.value.tracks.thumbnails, "no thumbnail set is listed: $warnings ${server.asked}")
        suspend fun check(at: Int, image: String, startSeconds: Int) {
            val picture = assertNotNull(withTimeout(30.seconds) { player.thumbnailAt(at.seconds) }, "no picture at $at s while ${player.position()} plays")
            assertEquals(image, picture.image.copyOfRange(2, picture.image.size).decodeToString(), "the image at $at s")
            assertEquals(160, picture.x, "the tile at $at s")
            assertEquals(startSeconds.seconds, picture.start, "the picture at $at s starts")
            assertEquals((startSeconds + 5).seconds, picture.end, "the picture at $at s ends")
        }
        for (pass in 0 until 2) {
            check(7, "thumb-a-0", 5)
            check(27, "thumb-h-0", 25)
            check(47, "thumb-c-0", 45)
            if (pass == 0) withTimeout(30.seconds) { player.seek(45.seconds, SeekMode.Precise) }
        }
        assertEquals(emptyList(), warnings.filterIsInstance<PlaybackWarning.StreamRunSkipped>())
    }

    /**
     * The three Periods with a thumbnail set in each, and its images: a JPEG mark and the image's
     * name, which is all a picture's bytes need to be for the seek bar to hand them on.
     */
    private fun thumbnailFixture(path: String): ByteArray? {
        if (path.startsWith("thumb-") && path.endsWith(".jpg")) {
            return byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + path.removeSuffix(".jpg").encodeToByteArray()
        }
        if (path != "thumbs.mpd") return null
        val manifest = File(checkNotNull(fixtures()), "three-codec-periods.mpd").readText()
        return Regex("""<Period id="(\w)"([^>]*)>""").replace(manifest) { match ->
            val name = match.groupValues[1]
            match.value + """<AdaptationSet id="9" contentType="image" mimeType="image/jpeg">""" +
                """<SegmentTemplate media="thumb-$name-${'$'}Number${'$'}.jpg" duration="10" startNumber="0" timescale="1"/>""" +
                """<Representation id="thumbs" bandwidth="16000" width="320" height="90">""" +
                """<EssentialProperty schemeIdUri="http://dashif.org/thumbnail_tile" value="2x1"/></Representation></AdaptationSet>"""
        }.encodeToByteArray()
    }

    /**
     * An inspection lists every run (#1019): its place on the item's timeline, its length and its
     * own tracks, whose picture is H.264, HEVC and H.264 again. The tracks the inspection gave
     * before stay the first run's. With a clip from 30 s to 50 s, the runs it spans, cut to it.
     */
    @Test
    fun anInspectionListsEveryRun() = withThreeRuns { server, player, warnings ->
        fun seconds(duration: kotlin.time.Duration?) = duration?.inWholeMilliseconds?.div(1000.0)
        fun pictures(inspection: MediaInspection) = inspection.runs.map { run -> run.tracks.video.single().codec }
        val whole = withTimeout(60.seconds) { player.inspect(MediaItem("${server.root}/three-codec-periods.mpd")) }
        assertEquals(60.0, assertNotNull(seconds(whole.duration)), 0.5, "the item is as long as its runs")
        assertEquals(listOf(0.0, 20.0, 40.0), whole.runs.map { seconds(it.start) }, "where the runs start: ${whole.runs}")
        whole.runs.forEach { assertEquals(20.0, assertNotNull(seconds(it.duration)), 0.5, "a run's length") }
        assertEquals(listOf("h264", "hevc", "h264"), pictures(whole))
        assertEquals(whole.runs.first().tracks, whole.tracks, "the tracks are the first run's")
        val clipped = withTimeout(60.seconds) {
            player.inspect(MediaItem("${server.root}/three-codec-periods.mpd", clip = MediaClip(30.seconds, 50.seconds)))
        }
        assertEquals(20.0, assertNotNull(seconds(clipped.duration)), 0.5, "the item is as long as its clip")
        assertEquals(listOf(0.0, 10.0), clipped.runs.map { seconds(it.start) }, "where the clip's runs start: ${clipped.runs}")
        assertEquals(listOf(10.0, 10.0), clipped.runs.map { seconds(it.duration) }, "the clip's runs")
        assertEquals(listOf("hevc", "h264"), pictures(clipped))
        assertEquals(clipped.runs.first().tracks, clipped.tracks, "the tracks are the clip's first run's")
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
        heard: ((FloatArray, Int, Int, Int) -> Unit)? = null,
        body: suspend (FixtureServer, KitePlayer, List<PlaybackWarning>) -> Unit,
    ) = runBlocking {
        val media = requireTestMedia(fixtures(), "testmedia/dash/three-codec-periods.mpd is missing; run scripts/testmedia.sh")
        FixtureServer(media, answer).use { server ->
            val client = HttpClient()
            val resolver = KtorMediaIoResolver(
                client, policy = HttpReaderPolicy(connectTimeout = 5.seconds, readTimeout = 5.seconds, maxReconnects = 0),
            )
            val output = CapturingOutput(heard = heard)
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

    /** The folder of the DASH fixtures, or null when they were not made. */
    private fun fixtures(): File? = sequenceOf(
        System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "dash") },
        File("testmedia/dash"),
        File("../testmedia/dash"),
    ).filterNotNull().firstOrNull { File(it, "three-codec-periods.mpd").isFile }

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
