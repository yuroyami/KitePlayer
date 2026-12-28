package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.BufferPolicy
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.PlayerEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The whole player on an RTSP camera that ends a session it does not hear from within four seconds
 * (#441). A pause of seven seconds outlasts that and the player's two seconds of read-ahead, so only
 * the keepalives a paused player sends keep the session, and play then goes on at the live edge,
 * over the same connection. A camera that drops the session anyway is opened again on play rather
 * than failing.
 *
 * A paused player asks for a keepalive about every second, and FFmpeg sends one when half the
 * session timeout has passed. So two keepalives can be up to half the timeout plus a second apart,
 * and a timeout of two seconds left no margin (#997).
 *
 * [RtspCamera] stamps its media with the wall time, as a camera does, so the position jumps by
 * about the length of the pause when play goes on at the live edge, and would not move at all if
 * the player played what it had buffered before the pause.
 */
class RtspPauseTest {

    @Test
    fun aPausePastTheSessionTimeoutIsKeptAliveAndPlaysOnAtTheLiveEdge() = runBlocking {
        RtspCamera(timeoutSeconds = SESSION_TIMEOUT_SECONDS).use { camera ->
            val player = player()
            try {
                withTimeout(30.seconds) { player.open(MediaItem(camera.url, openOptions = mapOf("rtsp_transport" to "tcp"))) }
                // Opening leaves playback paused. Exercise that startup hold before the first play,
                // so this test includes the PAUSE/PLAY pair that otherwise depends on scheduling.
                awaitPauses(camera, 1)
                player.play()
                awaitPlaying(player, camera.transcript)
                delay(2.seconds)
                val pausesBefore = camera.pauses.get()
                val playsBefore = camera.plays.get()
                player.pause()
                awaitPauses(camera, pausesBefore + 1)
                val pausedAt = player.position()
                // The camera has accepted PAUSE, so earlier playing keepalives cannot count here.
                val keepalivesBefore = camera.keepalives.get()
                delay(PAUSE)
                val pausedKeepalives = camera.keepalives.get() - keepalivesBefore
                assertEquals(playsBefore, camera.plays.get(), "the camera played during the pause:\n${camera.transcript}")
                player.play()
                awaitPlaying(player, camera.transcript)
                val statuses = awaitSteadyPlaying(player)
                val moved = player.position() - pausedAt
                val log = "statuses $statuses, error ${player.state.value.error}, moved $moved\n${camera.transcript}"
                assertEquals(0, camera.expired.get(), "the camera ended the session: $log")
                assertEquals(1, camera.connections, "the stream was opened again: $log")
                assertEquals(1, camera.pauses.get() - pausesBefore, "the camera was not told of the pause once: $log")
                assertTrue(pausedKeepalives >= 2, "the paused session was kept alive $pausedKeepalives times: $log")
                assertEquals(1, camera.plays.get() - playsBefore, "the camera was not asked to play on once: $log")
                assertTrue(moved >= PAUSE, "play went on $moved from where the pause left it: $log")
                assertEquals(PlaybackStatus.Playing, player.state.value.status, log)
            } finally {
                player.closeAndAwait()
            }
        }
    }

    /**
     * A PAUSE that goes out while a keepalive reply is still on its way takes that reply, and FFmpeg
     * then gives each later request the reply of the one before. The PLAY after the pause takes a
     * keepalive reply, which has no Range and no RTP-Info, so FFmpeg dates the stream from zero
     * again. The source moves it back onto its own timeline (#996).
     */
    @Test
    fun aPauseThatCrossesAKeepaliveReplyPlaysOnAtTheLiveEdge() = runBlocking {
        RtspCamera(timeoutSeconds = SESSION_TIMEOUT_SECONDS, holdsKeepaliveReplies = true).use { camera ->
            val player = player()
            try {
                withTimeout(30.seconds) { player.open(MediaItem(camera.url, openOptions = mapOf("rtsp_transport" to "tcp"))) }
                awaitPauses(camera, 1)
                player.play()
                awaitPlaying(player, camera.transcript)
                // The camera holds the reply to this keepalive until the PAUSE arrives.
                val keepalivesBefore = camera.keepalives.get()
                withTimeout(10.seconds) { while (camera.keepalives.get() == keepalivesBefore) delay(5) }
                player.pause()
                awaitPauses(camera, 2)
                val pausedAt = player.position()
                delay(PAUSE)
                player.play()
                awaitPlaying(player, camera.transcript)
                val statuses = awaitSteadyPlaying(player)
                val moved = player.position() - pausedAt
                val log = "statuses $statuses, error ${player.state.value.error}, moved $moved\n${camera.transcript}"
                assertTrue(camera.crossedReplies.get() >= 1, "the PAUSE did not meet a held keepalive reply: $log")
                assertEquals(0, camera.expired.get(), "the camera ended the session: $log")
                assertEquals(1, camera.connections, "the stream was opened again: $log")
                assertTrue(moved >= PAUSE, "play went on $moved from where the pause left it: $log")
                assertEquals(PlaybackStatus.Playing, player.state.value.status, log)
            } finally {
                player.closeAndAwait()
            }
        }
    }

    /** The camera's own clock dates the stream, from its first report on, and across a pause (#1305). */
    @Test
    fun theTimeOfDayIsTheOneTheCameraStates() = runBlocking {
        val start = 1_577_880_000_000L
        RtspCamera(timeoutSeconds = 30, reportsAfterMillis = 2_500, clock = { start + it }).use { camera ->
            val player = player()
            try {
                withTimeout(30.seconds) { player.open(MediaItem(camera.url, openOptions = mapOf("rtsp_transport" to "tcp"))) }
                player.play()
                awaitPlaying(player, camera.transcript)
                assertEquals(null, player.timeOfDayAt(player.position()), "the camera has not said its time")
                suspend fun check(moment: String) {
                    val behind = withTimeout(10.seconds) {
                        while (player.timeOfDayAt(player.position()) == null) delay(20)
                        camera.now() - checkNotNull(player.timeOfDayAt(player.position()))
                    }
                    println("time of day $moment: $behind ms behind the camera")
                    assertTrue(behind in 0..2_500, "$moment: the time of day is $behind ms behind the camera's clock")
                    val position = player.position()
                    val back = player.positionAtTimeOfDay(checkNotNull(player.timeOfDayAt(position)))
                    assertTrue((checkNotNull(back) - position).absoluteValue < 5.milliseconds, "$position came back as $back")
                }
                check("after the first report")
                delay(1.seconds)
                assertTrue(player.progress.value.timeOfDayMillis != null)
                player.pause()
                delay(4.seconds)
                player.play()
                awaitPlaying(player, camera.transcript)
                awaitSteadyPlaying(player)
                delay(3.seconds)
                check("after a pause")
            } finally {
                player.closeAndAwait()
            }
        }
    }

    @Test
    fun aSessionTheCameraDroppedIsOpenedAgainOnPlay() = runBlocking {
        RtspCamera(timeoutSeconds = 2, keepsPausedSessions = false).use { camera ->
            val player = player()
            val seen = Collections.synchronizedList(mutableListOf<PlayerEvent>())
            val listener = launch(start = CoroutineStart.UNDISPATCHED) { player.events.collect { seen += it } }
            try {
                withTimeout(30.seconds) { player.open(MediaItem(camera.url, openOptions = mapOf("rtsp_transport" to "tcp"))) }
                player.play()
                awaitPlaying(player, camera.transcript)
                delay(2.seconds)
                player.pause()
                delay(PAUSE)
                player.play()
                awaitPlaying(player, camera.transcript)
                val statuses = awaitSteadyPlaying(player)
                val log = "statuses $statuses, error ${player.state.value.error}\n${camera.transcript}"
                assertEquals(1, camera.expired.get(), "the camera kept the session: $log")
                assertEquals(2, camera.connections, "the stream was not opened again: $log")
                assertTrue(
                    seen.any { it is PlayerEvent.Warning && it.warning is PlaybackWarning.SourceReconnecting },
                    "nothing said the stream was opened again: $log",
                )
                assertEquals(PlaybackStatus.Playing, player.state.value.status, log)
            } finally {
                listener.cancel()
                player.closeAndAwait()
            }
        }
    }

    /**
     * A player that reads two seconds ahead, so a pause of five fills its buffer and its reads stop
     * well before the pause ends, as the default buffer does in a pause of a minute or two.
     */
    private fun player(): KitePlayer = KitePlayer.create(
        PlayerConfig(
            backends = Backends(KiteFFmpegMediaBackend(), PacedOutput()),
            buffer = BufferPolicy(softTarget = 1.seconds, totalDuration = 2.seconds),
            progressInterval = 50.milliseconds,
        ),
    )

    /** Waits for the camera to accept PAUSE; the player's pause reply can precede the demux call. */
    private suspend fun awaitPauses(camera: RtspCamera, expected: Int) {
        try {
            withTimeout(5.seconds) { while (camera.pauses.get() < expected) delay(20) }
        } catch (late: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("expected $expected PAUSE requests, got ${camera.pauses.get()}\n${camera.transcript}", late)
        }
        assertEquals(expected, camera.pauses.get(), "unexpected PAUSE requests:\n${camera.transcript}")
    }

    private suspend fun awaitPlaying(player: KitePlayer, transcript: String) {
        try {
            withTimeout(15.seconds) { while (player.state.value.status != PlaybackStatus.Playing) delay(20) }
        } catch (late: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("not playing: ${player.state.value.status}, error ${player.state.value.error}\n$transcript", late)
        }
    }

    /**
     * Waits until the player has been Playing for one second without a break, and answers every
     * status it went through with its time. A live stream is read at the speed it is sent, so a
     * player that plays on at the live edge has under a second buffered, and a machine that stalls
     * for that long makes it buffer once more. One reading a second after play caught that moment
     * on a busy machine and read Buffering from a player that was working (#571).
     */
    private suspend fun awaitSteadyPlaying(player: KitePlayer): String {
        val started = TimeSource.Monotonic.markNow()
        val seen = mutableListOf<String>()
        var last: PlaybackStatus? = null
        var playingSince = started
        while (started.elapsedNow() < STEADY_DEADLINE) {
            val status = player.state.value.status
            if (status != last) {
                seen += "$status at ${started.elapsedNow().inWholeMilliseconds} ms"
                last = status
                playingSince = TimeSource.Monotonic.markNow()
            }
            if (status == PlaybackStatus.Playing && playingSince.elapsedNow() >= 1.seconds) break
            delay(20)
        }
        return seen.joinToString()
    }

    private companion object {
        /** How long a player may take to settle on Playing after play. */
        val STEADY_DEADLINE: Duration = 10.seconds

        /**
         * The camera's session timeout. Two keepalives of a paused player can be up to half of it
         * plus a second apart, so four seconds leaves a second of margin (#997).
         */
        const val SESSION_TIMEOUT_SECONDS = 4

        /**
         * Longer than the camera's session timeout, so only a keepalive keeps the session, and long
         * enough for two keepalives, which come at most about three seconds apart.
         */
        val PAUSE: Duration = 7.seconds
    }
}
