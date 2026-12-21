package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.FFmpegException
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.BufferPolicy
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.PlaybackProfile
import io.github.yuroyami.kiteplayer.PlayerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.StandardSocketOptions
import kotlin.math.roundToLong
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue

/**
 * The whole player on each live protocol over the loopback, against the `ffmpeg` command line as
 * the sender (#395). The marker clip beeps and flashes together at the start of every second, and
 * each beep's distance from its flash, as heard by [PacedOutput] and shown by [FlashRecorder], must
 * stay inside the window of EBU R37, which is the broadcast tolerance for sound against picture:
 * no more than 40 ms ahead and no more than 60 ms behind. The same clip read from a file is held
 * to the same window, so a stream is in sync exactly when the file is. The window holds from the
 * second second of play: the beeps of the first are printed and not held to it, because that is
 * when the sound and the picture first meet, and the file's first beep sits apart from the rest
 * too.
 *
 * The rest stop the sender part way through, by silence or by hanging up, and check that the
 * playback ends within a stated time instead of waiting for a sender that is gone, or hold its
 * media for two seconds and check that the player comes back near it.
 *
 * Without `ffmpeg` on PATH every test here skips.
 */
class LivePlaybackTest {

    @Test
    fun theMarkerClipReadFromAFileIsInSync() = live { clip ->
        playsInSync("file", MediaItem(clip.absolutePath))
    }

    @Test
    fun anRtmpFeedPlaysInSync() = live { clip ->
        val url = "rtmp://127.0.0.1:${freePort()}/live/kite"
        sender(clip, "rtmp", listOf("-f", "flv", "-listen", "1", "-timeout", "15", url)).use {
            playsInSync("rtmp", MediaItem(url), retryOpen = true)
        }
    }

    @Test
    fun aUdpStreamPlaysInSync() = live { clip ->
        val port = freePort()
        playsInSync("udp", MediaItem("udp://127.0.0.1:$port")) {
            sender(clip, "udp", listOf("-f", "mpegts", "udp://127.0.0.1:$port?pkt_size=1316"))
        }
    }

    /** A multicast group on an interface that loops multicast back to this host, where there is one. */
    @Test
    fun aUdpMulticastStreamPlaysInSync() = live { clip ->
        val local = multicastLoopAddress()
        assumeTrue("no interface here loops multicast back to this host", local != null)
        checkNotNull(local)
        val port = DatagramSocket(0).use { it.localPort }
        playsInSync("udp multicast on $local:$port", MediaItem("udp://$GROUP:$port?localaddr=$local")) {
            MulticastTestSender.start(
                clip, local, GROUP, port,
                File(MarkerClip.dir, "sender-multicast-${System.nanoTime()}.log"),
            )
        }
    }

    @Test
    fun anRtpSessionThatAnSdpFileDescribesPlaysInSync() = live { clip ->
        val video = evenPort()
        val audio = video + 2
        val sdp = File(MarkerClip.dir, "session-$video.sdp")
        // A sender with nobody listening yet prints the description, which the real one repeats.
        // It prints one as each stream starts, and only the last names both; the file that
        // -sdp_file writes holds the first.
        sender(clip, "sdp", rtpOutputs(video, audio), input = listOf("-t", "0.2")).use { describer ->
            check(describer.waitFor(30) == 0) { "no session description: ${describer.logText()}" }
            // Windows ends each line with a carriage return too.
            val description = describer.log.readText().replace("\r\n", "\n").substringAfterLast("SDP:\n", "").substringBefore("\n\n")
            check("m=audio" in description) { "the session description has no sound: ${describer.logText()}" }
            sdp.writeText(description.trim() + "\n")
        }
        playsInSync("sdp", MediaItem(sdp.absolutePath)) { sender(clip, "rtp", rtpOutputs(video, audio)) }
    }

    @Test
    fun anRtspCameraOverTcpPlaysInSync() = rtspPlaysInSync("tcp")

    @Test
    fun anRtspCameraOverUdpPlaysInSync() = rtspPlaysInSync("udp")

    @Test
    fun aRawTcpStreamPlaysInSync() = live { clip ->
        val port = freePort()
        sender(clip, "tcp", listOf("-f", "mpegts", "tcp://127.0.0.1:$port?listen=1&listen_timeout=15000")).use {
            playsInSync("tcp", MediaItem("tcp://127.0.0.1:$port"), retryOpen = true)
        }
    }

    /**
     * A sender that pushes at the pace it plays opens as a real-time source, and a file or a raw
     * TCP stream, whose sender TCP holds back to the reader's pace, does not.
     */
    @Test
    fun onlyAPushedStreamOpensAsRealTime() = live { clip ->
        suspend fun realTime(item: MediaItem, retry: Boolean = false): Boolean {
            val started = TimeSource.Monotonic.markNow()
            while (true) {
                try {
                    return KiteFFmpegMediaBackend().open(item).use { it.source.realTime }
                } catch (refused: FFmpegException) {
                    // The backend's own open, which the engine would wrap.
                    if (!retry || started.elapsedNow() > 10.seconds) throw refused
                    delay(200)
                }
            }
        }
        assertFalse(realTime(MediaItem(clip.absolutePath)), "a file")
        val rtmp = "rtmp://127.0.0.1:${freePort()}/live/kite"
        sender(clip, "rtmp-realtime", listOf("-f", "flv", "-listen", "1", "-timeout", "15", rtmp)).use {
            assertTrue(realTime(MediaItem(rtmp), retry = true), "an rtmp feed")
        }
        val tcp = freePort()
        sender(clip, "tcp-realtime", listOf("-f", "mpegts", "tcp://127.0.0.1:$tcp?listen=1&listen_timeout=15000")).use {
            assertFalse(realTime(MediaItem("tcp://127.0.0.1:$tcp"), retry = true), "a tcp stream")
        }
        val udp = freePort()
        coroutineScope {
            val opening = async(Dispatchers.Default) { realTime(MediaItem("udp://127.0.0.1:$udp")) }
            delay(500)
            sender(clip, "udp-realtime", listOf("-f", "mpegts", "udp://127.0.0.1:$udp?pkt_size=1316")).use {
                assertTrue(opening.await(), "a udp stream")
            }
        }
    }

    /** A silent UDP sender ends the playback as stalled near a short stall timeout. */
    @Test
    fun aUdpSenderThatGoesSilentStallsThePlaybackNearAShortStallTimeout() = udpGoesSilent(2.seconds)

    /** The same with a stall timeout past the fallback's old fixed 10 seconds (#863). */
    @Test
    fun aUdpSenderThatGoesSilentStallsThePlaybackNearALongStallTimeout() = udpGoesSilent(20.seconds)

    @Test
    fun anRtspCameraThatGoesSilentStallsThePlaybackNearAShortStallTimeout() = rtspGoesSilent(2.seconds)

    @Test
    fun anRtspCameraThatGoesSilentStallsThePlaybackNearALongStallTimeout() = rtspGoesSilent(20.seconds)

    /** A sender that stops and keeps its connection, as the RTSP camera above. */
    @Test
    fun anRtmpSenderThatGoesSilentStallsThePlaybackNearAShortStallTimeout() = rtmpGoesSilent(2.seconds)

    @Test
    fun anRtmpSenderThatGoesSilentStallsThePlaybackNearALongStallTimeout() = rtmpGoesSilent(20.seconds)

    @Test
    fun aTcpSenderThatGoesSilentStallsThePlaybackNearAShortStallTimeout() = tcpGoesSilent(2.seconds)

    @Test
    fun aTcpSenderThatGoesSilentStallsThePlaybackNearALongStallTimeout() = tcpGoesSilent(20.seconds)

    /**
     * A UDP sender cannot pause, so a pause only stops the reading lane, and the play after it
     * loses no picture the decoder already had (#800).
     *
     * The schedule may still drop a picture that it wakes too late for. A CI virtual machine wakes
     * late often, so each picture missing must be one of those late drops. The lost picture of #800
     * is not a late drop, so the check still catches it.
     */
    @Test
    fun aUdpStreamPausedAndPlayedAgainLosesNoPicture() = live { clip ->
        val port = freePort()
        val renderer = FlashRecorder()
        val player = KitePlayer.create(
            PlayerConfig(
                backends = Backends(KiteFFmpegMediaBackend(), PacedOutput()),
                progressInterval = 50.milliseconds,
                statsInterval = 50.milliseconds,
            ),
        )
        var sender: AutoCloseable? = null
        try {
            player.attachRendererAndAwait(renderer)
            withTimeout(30.seconds) {
                coroutineOpen(player, MediaItem("udp://127.0.0.1:$port"), retry = false) {
                    delay(500)
                    sender = sender(clip, "udp-pause", listOf("-f", "mpegts", "udp://127.0.0.1:$port?pkt_size=1316"))
                }
            }
            player.play()
            withTimeout(15.seconds) { while (player.state.value.status != PlaybackStatus.Playing) delay(20) }
            delay(1.seconds)
            val lateBefore = player.stats.value.droppedFramesLate
            val before = renderer.shownPts.size
            repeat(3) {
                player.pause()
                delay(1.seconds)
                player.play()
                delay(1.seconds)
            }
            val shown = renderer.shownPts.drop(before)
            // After the list, so that a stats sample covers every drop the list shows.
            delay(200)
            val late = player.stats.value.droppedFramesLate - lateBefore
            val step = 1_000_000.0 / 30
            assertTrue(shown.size > 60, "only ${shown.size} pictures were shown across the pauses")
            val repeated = shown.zipWithNext().filter { (a, b) -> b <= a }
            assertTrue(repeated.isEmpty(), "pictures were repeated across the pauses: $repeated")
            val gaps = shown.zipWithNext().filter { (a, b) -> b - a > step * 1.5 }
            val missing = gaps.sumOf { (a, b) -> ((b - a) / step).roundToLong() - 1 }
            assertTrue(missing <= late, "$missing pictures were lost across the pauses, $late of them dropped late: $gaps")
        } finally {
            player.closeAndAwait()
            sender?.close()
        }
    }

    /**
     * [PlaybackProfile.LowLatency] holds 200 ms behind a live sender, so its picture trails a UDP
     * sender by much less than the default player's (#809).
     */
    @Test
    fun theLowLatencyProfileTrailsAUdpSenderByLessThanTheDefault() = live { clip ->
        val default = lagBehindUdpSender(clip, "udp-lag-default") { it }
        val low = lagBehindUdpSender(clip, "udp-lag-low", PlaybackProfile.LowLatency::applyTo)
        println("LivePlaybackTest: the picture trails a UDP sender by ${default.toInt()} ms by default and ${low.toInt()} ms with LowLatency")
        assertTrue(low < default - 400, "LowLatency trails by $low ms, the default by $default ms")
        assertTrue(low < 1_000, "LowLatency trails a UDP sender by $low ms")
    }

    /**
     * How far the shown picture trails the sender, in milliseconds: the time since the sender
     * started less the time of the newest picture shown, as the median of ten readings. The sender
     * writes the clip's own timestamps, which start at 0.
     */
    private suspend fun lagBehindUdpSender(clip: File, name: String, profile: (PlayerConfig) -> PlayerConfig): Double {
        val port = freePort()
        val renderer = FlashRecorder()
        val player = KitePlayer.create(
            profile(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput()), progressInterval = 50.milliseconds)),
        )
        var sender: AutoCloseable? = null
        var startedNanos = 0L
        try {
            player.attachRendererAndAwait(renderer)
            withTimeout(30.seconds) {
                coroutineOpen(player, MediaItem("udp://127.0.0.1:$port"), retry = false) {
                    delay(500)
                    startedNanos = System.nanoTime()
                    sender = sender(clip, name, listOf("-muxdelay", "0", "-muxpreload", "0", "-f", "mpegts", "udp://127.0.0.1:$port?pkt_size=1316"))
                }
            }
            player.play()
            withTimeout(15.seconds) { while (player.state.value.status != PlaybackStatus.Playing) delay(20) }
            delay(4.seconds)
            val readings = List(10) {
                delay(200)
                (System.nanoTime() - startedNanos) / 1e6 - renderer.shownPts.last() / 1e3
            }
            return readings.sorted()[readings.size / 2]
        } finally {
            player.closeAndAwait()
            sender?.close()
        }
    }

    private fun udpGoesSilent(stall: Duration) = live { clip ->
        val port = freePort()
        endsAfterSilence("udp", MediaItem("udp://127.0.0.1:$port"), PlaybackStatus.Failed, stall + 3.seconds, stall = stall, startSender = {
            sender(clip, "udp-silent", listOf("-f", "mpegts", "udp://127.0.0.1:$port?pkt_size=1316"))
        })
    }

    private fun rtspGoesSilent(stall: Duration) = live { clip ->
        RtspRelay().use { relay ->
            sender(clip, "rtsp-silent", listOf("-f", "rtsp", "-rtsp_transport", "tcp", relay.url)).use { publisher ->
                check(relay.awaitAnnounced(15)) { "nothing was published: ${publisher.logText()}" }
                val item = MediaItem(relay.url, openOptions = mapOf("rtsp_transport" to "tcp"))
                endsAfterSilence("rtsp", item, PlaybackStatus.Failed, stall + 3.seconds, stall = stall, silence = relay::hold)
            }
        }
    }

    private fun rtmpGoesSilent(stall: Duration) = live { clip ->
        assumeFreezable()
        val url = "rtmp://127.0.0.1:${freePort()}/live/kite"
        sender(clip, "rtmp-silent", listOf("-f", "flv", "-listen", "1", "-timeout", "15", url)).use { publisher ->
            endsAfterSilence("rtmp", MediaItem(url), PlaybackStatus.Failed, stall + 3.seconds, stall = stall, retryOpen = true, silence = publisher::freeze)
        }
    }

    private fun tcpGoesSilent(stall: Duration) = live { clip ->
        assumeFreezable()
        val port = freePort()
        sender(clip, "tcp-silent", listOf("-f", "mpegts", "tcp://127.0.0.1:$port?listen=1&listen_timeout=15000")).use { publisher ->
            endsAfterSilence("tcp", MediaItem("tcp://127.0.0.1:$port"), PlaybackStatus.Failed, stall + 3.seconds, stall = stall, retryOpen = true, silence = publisher::freeze)
        }
    }

    /** A sender that hangs up ends the playback at once, after the second of media the player holds. */
    @Test
    fun anRtmpSenderThatHangsUpEndsThePlayback() = live { clip ->
        val url = "rtmp://127.0.0.1:${freePort()}/live/kite"
        sender(clip, "rtmp-hangup", listOf("-f", "flv", "-listen", "1", "-timeout", "15", url)).use { publisher ->
            endsAfterSilence("rtmp hanging up", MediaItem(url), null, 5.seconds, retryOpen = true, silence = publisher::close)
        }
    }

    @Test
    fun aTcpSenderThatHangsUpEndsThePlayback() = live { clip ->
        val port = freePort()
        sender(clip, "tcp-hangup", listOf("-f", "mpegts", "tcp://127.0.0.1:$port?listen=1&listen_timeout=15000")).use { publisher ->
            endsAfterSilence("tcp hanging up", MediaItem("tcp://127.0.0.1:$port"), null, 5.seconds, retryOpen = true, silence = publisher::close)
        }
    }

    /** [FFmpegProcess.freeze] stops the sender with SIGSTOP, which Windows does not have. */
    private fun assumeFreezable() =
        assumeFalse("Windows has no SIGSTOP to freeze the sender with", System.getProperty("os.name").orEmpty().startsWith("Windows"))

    /**
     * Plays [item] for three seconds, then stops the sender, by closing the one [startSender]
     * started or through [silence], and checks that the playback stops being active within
     * [within], ending as [expected] when that is not null. With [stall] set, the player has that
     * stall timeout, and the playback must end as stalled no sooner than it.
     */
    private suspend fun endsAfterSilence(
        name: String,
        item: MediaItem,
        expected: PlaybackStatus?,
        within: Duration,
        stall: Duration? = null,
        retryOpen: Boolean = false,
        startSender: (() -> FFmpegProcess)? = null,
        silence: () -> Unit = {},
    ) {
        val player = KitePlayer.create(
            PlayerConfig(
                backends = Backends(KiteFFmpegMediaBackend(), PacedOutput()),
                progressInterval = 50.milliseconds,
                buffer = stall?.let { BufferPolicy(stallTimeout = it) } ?: BufferPolicy(),
            ),
        )
        var sender: FFmpegProcess? = null
        try {
            player.attachRendererAndAwait(FlashRecorder())
            withTimeout(30.seconds) {
                coroutineOpen(player, item, retryOpen) {
                    if (startSender != null) {
                        delay(500)
                        sender = startSender()
                    }
                }
            }
            player.play()
            withTimeout(15.seconds) { while (player.state.value.status != PlaybackStatus.Playing) delay(20) }
            delay(3.seconds)
            val silent = TimeSource.Monotonic.markNow()
            sender?.close()
            silence()
            val took = withTimeoutOrNull(within + 10.seconds) {
                while (player.state.value.status.isActive) delay(50)
                silent.elapsedNow()
            }
            val state = player.state.value
            println("LivePlaybackTest: $name went silent and the player was ${state.status} after $took, error ${state.error}")
            assertTrue(took != null && took <= within, "$name: the player was still ${state.status} after ${took ?: (within + 10.seconds)}")
            if (expected != null) assertEquals(expected, state.status, "$name: error ${state.error}")
            if (stall != null) {
                assertTrue(state.error is PlaybackError.SourceStalled, "$name: error ${state.error}")
                assertTrue(checkNotNull(took) >= stall - 0.5.seconds, "$name: the player ended after $took, before the stall timeout of $stall")
            }
        } finally {
            player.closeAndAwait()
            sender?.close()
        }
    }

    /**
     * A camera whose network holds two seconds of its media and then delivers them at once comes
     * back near the sender (#395). The delay is how long after the sender sent each beep it was
     * heard. When the sender sent it is read off the relay, as the earliest that any packet arrived
     * for its media time.
     *
     * The bound is the engine's own, the ready duration of 1 s and the half second it lets build,
     * plus how late any picture arrived behind that line while it played before the stall, because
     * the engine measures its delay to the newest picture that has arrived, plus the output's 10 ms
     * buffer. The open starts the player
     * behind by as long as FFmpeg's stream discovery took, and the stall leaves it behind by the
     * stall and the time to resume. From the worst delay heard after each, the excess over the bound
     * clears at a tenth of a second each second, and a second and a half more covers the 250 ms the
     * engine waits between looks, as long again for the tempo stage to bring the new speed to the
     * output, and the second between beeps. From then on the delay stays under the bound. Without
     * the catching up the player stays about 2.1 s behind from the open, and further after the
     * stall.
     */
    @Test
    fun anRtspCameraThatStallsComesBackNearTheSender() = live(seconds = 44) { clip ->
        RtspRelay().use { relay ->
            sender(clip, "rtsp-stall", listOf("-f", "rtsp", "-rtsp_transport", "tcp", relay.url)).use { publisher ->
                check(relay.awaitAnnounced(15)) { "nothing was published: ${publisher.logText()}" }
                val output = PacedOutput()
                val player = KitePlayer.create(
                    PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), output), progressInterval = 50.milliseconds),
                )
                try {
                    player.attachRendererAndAwait(FlashRecorder())
                    withTimeout(30.seconds) { player.open(MediaItem(relay.url, openOptions = mapOf("rtsp_transport" to "tcp"))) }
                    player.play()
                    withTimeout(15.seconds) { while (player.state.value.status != PlaybackStatus.Playing) delay(20) }
                    val playing = output.clock.nanos()
                    delay(14.seconds)
                    val stalled = output.clock.nanos()
                    relay.hold()
                    delay(2.seconds)
                    relay.release()
                    val released = output.clock.nanos()
                    delay(14.seconds)
                    // The sender's line: when each moment of its sound left it, which is the
                    // earliest any packet arrived for its media time.
                    val line = relay.arrivals.filter { it.first < stalled }.minOf { (at, media) -> at - (media * 1e9).toLong() }
                    // How late any picture arrived behind that line while the player played.
                    val latest = relay.videoArrivals.filter { it.first in playing until stalled }
                        .maxOf { (at, media) -> at - (media * 1e9).toLong() }
                    val lateMillis = (latest - line) / 1e6
                    val boundMillis = 1_000.0 + 500.0 + lateMillis + 10.0
                    // Each beep, by when it was heard, with how far it was behind the sender.
                    val heard = output.beeps.mapNotNull { beep ->
                        val modulo = MarkerClip.secondOf(beep.hertz)
                        // The latest second of that pitch that the sender had sent when the beep was heard.
                        val latest = ((beep.atNanos - line) / 1_000_000_000L).toInt()
                        val second = latest - ((latest - modulo) % 8 + 8) % 8
                        if (second < 0) null else beep.atNanos to (beep.atNanos - line - second * 1_000_000_000L) / 1e6
                    }
                    fun since(mark: Long, beeps: List<Pair<Long, Double>>) =
                        beeps.joinToString { (at, delay) -> "%.1f=%d".format((at - mark) / 1e9, delay.toInt()) }
                    val opened = heard.filter { it.first in playing until stalled }
                    val resumed = heard.filter { it.first >= released }
                    val summary = "bound ${boundMillis.toInt()} ms with pictures up to ${lateMillis.toInt()} ms late; " +
                        "delay in ms by seconds since playing ${since(playing, opened)}; since the release ${since(released, resumed)}; " +
                        "warnings ${player.warningHistory().map { it.warning }}"
                    println("LivePlaybackTest: rtsp stall, $summary")
                    assertCaughtUp("the open", opened, boundMillis, summary)
                    assertTrue(resumed.maxOf { it.second } > boundMillis, "the stall never took the player past the bound: $summary")
                    assertCaughtUp("the stall", resumed, boundMillis, summary)
                } finally {
                    player.closeAndAwait()
                }
            }
        }
    }

    /**
     * Asserts that the delay of [beeps], each heard at its time with its delay in milliseconds, is
     * under [boundMillis] within the time its worst excess over that takes to clear at a tenth of a
     * second each second, plus a second and a half, and stays there.
     */
    private fun assertCaughtUp(after: String, beeps: List<Pair<Long, Double>>, boundMillis: Double, summary: String) {
        assertTrue(beeps.size >= 4, "after $after only ${beeps.size} beeps were heard: $summary")
        val (worstAt, worst) = beeps.maxBy { it.second }
        val allowed = worstAt + ((worst - boundMillis).coerceAtLeast(0.0) * 10 * 1e6).toLong() + 1_500_000_000L
        val backAt = beeps.firstOrNull { it.first >= worstAt && it.second <= boundMillis }?.first ?: Long.MAX_VALUE
        assertTrue(backAt <= allowed, "after $after the delay was not back under ${boundMillis.toInt()} ms in time: $summary")
        assertTrue(
            beeps.filter { it.first >= backAt }.all { it.second <= boundMillis },
            "after $after the delay did not stay under the bound: $summary",
        )
    }

    /** The player dials [RtspRelay] as it would a camera, over [transport], which the item chooses. */
    private fun rtspPlaysInSync(transport: String) = live { clip ->
        RtspRelay().use { relay ->
            sender(clip, "rtsp-$transport", listOf("-f", "rtsp", "-rtsp_transport", "tcp", relay.url)).use { publisher ->
                check(relay.awaitAnnounced(15)) { "nothing was published: ${publisher.logText()}" }
                playsInSync("rtsp over $transport", MediaItem(relay.url, openOptions = mapOf("rtsp_transport" to transport)))
            }
        }
    }

    /**
     * Opens [item], plays six seconds of it and checks each beep against its flash. [startSender]
     * starts a sender that must not begin before the player listens; [retryOpen] dials a sender that
     * listens, again and again until it does.
     */
    private suspend fun playsInSync(
        name: String,
        item: MediaItem,
        retryOpen: Boolean = false,
        startSender: (() -> AutoCloseable)? = null,
    ) {
        val output = PacedOutput()
        val renderer = FlashRecorder()
        val player = KitePlayer.create(
            PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), output), progressInterval = 50.milliseconds),
        )
        var sender: AutoCloseable? = null
        var failure: Throwable? = null
        try {
            player.attachRendererAndAwait(renderer)
            withTimeout(30.seconds) {
                coroutineOpen(player, item, retryOpen) {
                    if (startSender != null) {
                        delay(500)
                        sender = startSender()
                    }
                }
            }
            player.play()
            withTimeout(15.seconds) { while (player.state.value.status != PlaybackStatus.Playing) delay(20) }
            val settled = output.clock.nanos() + 1_000_000_000L
            delay(7.seconds)
            val first = syncOffsetsMillis(output.beeps.filter { it.atNanos < settled }, renderer.flashes)
            val offsets = syncOffsetsMillis(output.beeps.filter { it.atNanos >= settled }, renderer.flashes)
            val warnings = player.warningHistory().map { it.warning }
            val seen = "tracks ${player.state.value.tracks.all}, warnings $warnings"
            println("LivePlaybackTest: $name, sound behind the picture by ${offsets.map { it.toInt() }} ms, first second ${first.map { it.toInt() }}")
            assertTrue(offsets.size >= 4, "$name: only ${offsets.size} beeps with a flash: ${output.beeps.size} beeps, ${renderer.flashes.size} flashes; $seen")
            assertTrue(offsets.all { it in -40.0..60.0 }, "$name: sound behind the picture by $offsets ms, outside -40 to 60")
            val unused = warnings.filterIsInstance<PlaybackWarning.OptionsUnused>()
            assertTrue(unused.isEmpty(), "$name: options went unused: $unused")
        } catch (caught: Throwable) {
            failure = caught
            throw caught
        } finally {
            var cleanupFailure: Throwable? = null
            try {
                player.closeAndAwait()
            } catch (caught: Throwable) {
                cleanupFailure = caught
            }
            try {
                sender?.close()
            } catch (caught: Throwable) {
                val previous = cleanupFailure
                if (previous == null) cleanupFailure = caught
                else if (previous !== caught) previous.addSuppressed(caught)
            }
            cleanupFailure?.let { caught ->
                val original = failure
                if (original == null) throw caught
                if (original !== caught) original.addSuppressed(caught)
            }
        }
    }

    /** Opens [item] while [alongside] runs, dialling again for ten seconds when [retry] says so. */
    private suspend fun coroutineOpen(player: KitePlayer, item: MediaItem, retry: Boolean, alongside: suspend () -> Unit) {
        coroutineScope {
            val opening = async(Dispatchers.Default) {
                val started = TimeSource.Monotonic.markNow()
                while (true) {
                    try {
                        player.open(item)
                        break
                    } catch (refused: PlaybackException) {
                        if (!retry || started.elapsedNow() > 10.seconds) throw refused
                        delay(200)
                    }
                }
            }
            alongside()
            opening.await()
        }
    }

    /** Runs [test] with a marker clip of [seconds], or skips it when there is no `ffmpeg`. */
    private fun live(seconds: Int = 14, test: suspend CoroutineScope.(File) -> Unit) = runBlocking {
        requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        withTimeout((seconds + 76).seconds) { test(MarkerClip.make(seconds)) }
    }

    /** The command line sending [clip] in real time, unchanged, to [outputs]. */
    private fun sender(clip: File, name: String, outputs: List<String>, input: List<String> = emptyList()): FFmpegProcess =
        FFmpegProcess(
            listOf("-v", "warning", "-re") + input + listOf("-i", clip.absolutePath, "-c", "copy") + outputs,
            File(MarkerClip.dir, "sender-$name-${System.nanoTime()}.log"),
        )

    /**
     * The picture to [video] and the sound to [audio] as two RTP streams. A codec option belongs to
     * the output after it, so the second output copies too.
     */
    private fun rtpOutputs(video: Int, audio: Int): List<String> =
        listOf("-map", "0:v", "-f", "rtp", "rtp://127.0.0.1:$video") +
            listOf("-map", "0:a", "-c", "copy", "-f", "rtp", "rtp://127.0.0.1:$audio")

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    /**
     * The IPv4 address of an interface on which a datagram sent to [GROUP] comes back to this host,
     * or null when none does, as in a container whose loopback has no multicast.
     */
    private fun multicastLoopAddress(): String? {
        val group = InetAddress.getByName(GROUP)
        for (candidate in NetworkInterface.networkInterfaces().toList()) {
            if (!candidate.isUp || !candidate.supportsMulticast()) continue
            val address = candidate.inetAddresses.toList().firstOrNull { it is Inet4Address } ?: continue
            val loops = runCatching {
                MulticastSocket(0).use { socket ->
                    socket.networkInterface = candidate
                    socket.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true)
                    socket.joinGroup(InetSocketAddress(group, socket.localPort), candidate)
                    socket.soTimeout = 500
                    socket.send(DatagramPacket(byteArrayOf(1), 1, group, socket.localPort))
                    socket.receive(DatagramPacket(ByteArray(16), 16))
                    true
                }
            }.getOrDefault(false)
            if (loops) return address.hostAddress
        }
        return null
    }

    /** An even port with the three above it free too, because RTP sends its control packets one port up. */
    private fun evenPort(): Int = Random.nextInt(10_000, 30_000) * 2

    private companion object {
        /** A group in the organisation-local scope, which no router passes on. */
        const val GROUP = "239.255.42.42"
    }
}
