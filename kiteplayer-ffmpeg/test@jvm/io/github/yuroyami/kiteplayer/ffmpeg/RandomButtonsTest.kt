package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.AudioSource
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.LoopMode
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.StepDirection
import io.github.yuroyami.kiteplayer.SubtitleSource
import io.github.yuroyami.kiteplayer.TrackKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Presses random buttons of a player that plays real files, in any order, and in half of the rounds
 * without waiting for an answer (#1839).
 *
 * A round fails when no call answers for [CALL_LIMIT], when a call throws a type that its page does not
 * name, or when a plain open and play at the end does not move. The failure names the seed and the shortest
 * list of steps found that still fails. Each step takes its numbers from the seed and its own place, so a
 * step can be left out and the others stay the same.
 *
 * `KITEPLAYER_BUTTON_SEEDS=7` or `=1-500` picks other seeds and `KITEPLAYER_BUTTON_STEPS=100` longer rounds;
 * `scripts/random-buttons.sh` sets them.
 */
class RandomButtonsTest {

    private class Button(val name: String, vararg val refusals: KClass<out Throwable>, val press: suspend Rig.(Random) -> Unit)

    private class Step(val place: Int, val button: Button, val gap: Duration) {
        override fun toString() = "$place:${button.name}"
    }

    /** One round: the player that the buttons press, which a close replaces. */
    private class Rig(val media: List<File>, val subtitles: File, val directory: File) {
        var player = newPlayer()
        private var recordings = 0

        fun newPlayer(): KitePlayer = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput()))).also {
            it.attachRenderer(FlashRecorder())
        }

        fun item(random: Random) = MediaItem(media.random(random).absolutePath)
        fun place(random: Random) = (random.nextInt(13_000)).milliseconds
        fun recording() = File(directory, "recording${recordings++}.mkv").absolutePath
    }

    private companion object {
        /** A working call answers in far less. #1836 and #1838 took ten seconds and more. */
        val CALL_LIMIT = 5.seconds
        val SHRINK_LIMIT = 90.seconds

        /** With the fix of #1838 taken out, 16 finds it. */
        val DEFAULT_SEEDS = listOf(1L, 2L, 3L, 4L, 5L, 6L, 16L, 19L)
        const val DEFAULT_STEPS = 30

        val state = IllegalStateException::class
        val argument = IllegalArgumentException::class
        val unsupported = UnsupportedOperationException::class
        val playback = PlaybackException::class

        val buttons = listOf(
            Button("play", state) { player.play() },
            Button("pause", state) { player.pause() },
            Button("seekPrecise", state, unsupported) { player.seek(place(it), SeekMode.Precise) },
            Button("seekKeyframe", state, unsupported) { player.seek(place(it), SeekMode.Keyframe) },
            Button("seekRefined", state, unsupported) { player.seek(place(it), SeekMode.KeyframeThenRefine) },
            Button("drag", state) { random -> repeat(5) { player.requestSeek(place(random)); delay(16.milliseconds) } },
            Button("seekLine", state, unsupported) { player.seekToSubtitleLine(it.nextInt(-1, 2)) },
            Button("stepOn", state, unsupported) { player.stepFrame(StepDirection.Forward) },
            Button("stepBack", state, unsupported) { player.stepFrame(StepDirection.Backward) },
            Button("screenshot", state, unsupported) { player.captureFrame(it.nextBoolean()).close() },
            Button("sound", state, argument, unsupported, playback) { choose(TrackKind.Audio, it) },
            Button("picture", state, argument, unsupported, playback) { choose(TrackKind.Video, it) },
            Button("subtitle", state, argument, unsupported, playback) { choose(TrackKind.Subtitle, it) },
            Button("secondSubtitle", state, argument, unsupported, playback) { random ->
                val _ = player.selectSecondarySubtitle(player.state.value.tracks.subtitles.map { it.id }.plus(null).random(random))
            },
            Button("speed", state) { player.setSpeed(listOf(0.5, 1.0, 1.0, 1.5, 2.0, 3.0).random(it)) },
            Button("volume", state) { player.setVolume(it.nextFloat()) },
            Button("mute", state) { player.setMuted(it.nextBoolean()) },
            Button("loop", state) { player.setLoop(LoopMode.entries.random(it)) },
            Button("shuffle", state) { player.setShuffle(it.nextBoolean(), it.nextLong()) },
            Button("abLoop", state) { player.setAbLoop(500.milliseconds, 1500.milliseconds) },
            Button("abLoopOff", state) { player.setAbLoop(null) },
            Button("pictureOff", state) { player.setVideoEnabled(false) },
            Button("pictureOn", state) { player.setVideoEnabled(true) },
            Button("subtitleDelay", state) { player.setSubtitleDelay(it.nextInt(-900, 900).milliseconds) },
            Button("soundDelay", state) { player.setAudioDelay(it.nextInt(-300, 300).milliseconds) },
            Button("next", state, playback) { player.next() },
            Button("previous", state, playback) { player.previous() },
            Button("add", state, argument) { player.addToQueue(item(it)) },
            Button("remove", state, argument, playback) { player.removeFromQueue(it.nextInt(3)) },
            Button("move", state, argument) { player.moveInQueue(it.nextInt(3), it.nextInt(3)) },
            Button("clearQueue", state) { player.clearQueue() },
            Button("chapter", state, argument, unsupported) { player.seekToChapter(it.nextInt(3)) },
            Button("externalSubtitle", state, argument) { val _ = player.addExternalSubtitle(SubtitleSource(subtitles.absolutePath), it.nextBoolean()) },
            Button("externalSound", state, argument, unsupported) { val _ = player.addExternalAudio(AudioSource(media.first { file -> file.name == "tone-32k.mp3" }.absolutePath)) },
            Button("record", state, argument, unsupported) { player.startRecording(recording()) },
            Button("stopRecord", state) { player.stopRecording() },
            Button("screenAway", state) { player.detachRenderer() },
            Button("screenBack", state) { player.attachRendererAndAwait(FlashRecorder()) },
            Button("stop", state) { player.stop() },
            Button("open", state, playback) { player.open(item(it)) },
            Button("openAndPlay", state, playback) { player.stop(); player.open(item(it)); player.play() },
            Button("openQueue", state, playback) { random -> player.stop(); player.openQueue(List(3) { item(random) }, random.nextInt(3)); player.play() },
            Button("close", state) {
                val old = player
                player = newPlayer()
                old.closeAndAwait()
                player.open(item(it))
                player.play()
            },
        )

        /** A press on a player with nothing open says little, so an open comes more often than the rest. */
        val drawn = buttons + buttons.filter { it.name in setOf("openAndPlay", "openQueue", "play") }.let { it + it }

        suspend fun Rig.choose(kind: TrackKind, random: Random) {
            val offered = player.state.value.tracks.all.filter { it.kind == kind }.map { it.id }
            val _ = player.selectTrack(kind, (offered + null).random(random))
        }
    }

    private val media = listOf(
        "multitrack.mkv", "asssubbed.mkv", "movtext.mp4", "slides.mp4", "strobe-5hz.mp4", "sparse-keyframes.mp4", "timecode.mov",
        "avi-mpeg4.avi", "ps-gop2.mpg", "audio-cover.mp3", "audio-chained.ogg", "audio-flac.flac", "tone-32k.mp3", "chapters.mkv",
    ).map { File(formatMatrixMediaDir(), it) }

    @Test
    fun randomButtonsNeverStopThePlayer() {
        for (file in media) requireTestMedia(file.exists(), "$file is missing; run scripts/testmedia.sh")
        val seeds = System.getenv("KITEPLAYER_BUTTON_SEEDS")?.let { given ->
            (given.substringBefore('-').toLong()..given.substringAfter('-').toLong()).toList()
        } ?: DEFAULT_SEEDS
        val steps = System.getenv("KITEPLAYER_BUTTON_STEPS")?.toInt() ?: DEFAULT_STEPS
        for (seed in seeds) {
            val began = TimeSource.Monotonic.markNow()
            val round = roundOf(seed, steps)
            val failure = play(seed, round)
            println("buttons seed $seed: ${failure ?: "well"} in ${began.elapsedNow().inWholeMilliseconds} ms")
            if (failure == null) continue
            val (shortest, last) = shorten(seed, round, failure)
            fail(
                "seed $seed: $last\n${if (waits(seed)) "waiting for each answer" else "not waiting for answers"}, the shortest list that fails: " +
                    "$shortest\nthe whole list: $round\nrun it again with KITEPLAYER_BUTTON_SEEDS=$seed KITEPLAYER_BUTTON_STEPS=$steps",
            )
        }
    }

    /** The test itself: a call that hangs is found, and the list is cut down to it. */
    @Test
    fun aCallThatHangsIsFoundAndTheListGetsShort() {
        for (file in media) requireTestMedia(file.exists(), "$file is missing; run scripts/testmedia.sh")
        val hangs = Button("hangs") { delay(1_000.seconds) }
        val round = roundOf(3, 6).toMutableList()
        round.add(4, Step(99, hangs, Duration.ZERO))
        val failure = play(3, round, limit = 1_500.milliseconds)
        assertTrue(failure != null && "hangs" in failure, "$failure")
        val (shortest, _) = shorten(3, round, failure, limit = 1_500.milliseconds)
        assertTrue(shortest.single().button === hangs, "$shortest")
    }

    private fun waits(seed: Long) = seed % 2 == 0L

    private fun random(seed: Long, place: Int, use: Int) = Random(seed * 1_000_003 + place * 7L + use)

    private fun roundOf(seed: Long, steps: Int): List<Step> = List(steps) { place ->
        val random = random(seed, place, 0)
        Step(place, if (place == 0) drawn.first { it.name == "openQueue" } else drawn.random(random), random.nextInt(150).milliseconds)
    }

    /** Leaves out parts of [round], larger ones first, as long as what is left still fails and [SHRINK_LIMIT] holds. */
    private fun shorten(seed: Long, round: List<Step>, failure: String, limit: Duration = CALL_LIMIT): Pair<List<Step>, String> {
        val began = TimeSource.Monotonic.markNow()
        var best = round
        var said = failure
        var part = (round.size + 1) / 2
        while (true) {
            var at = 0
            while (at < best.size && began.elapsedNow() < SHRINK_LIMIT) {
                val fewer = best.subList(0, at) + best.drop(at + part)
                val still = if (fewer.isEmpty()) null else play(seed, fewer, limit)
                if (still != null) {
                    best = fewer
                    said = still
                } else {
                    at += part
                }
            }
            if (part == 1 || began.elapsedNow() >= SHRINK_LIMIT) return best to said
            part = (part + 1) / 2
        }
    }

    /** Presses [steps] on a new player. Answers what went wrong, or null. */
    private fun play(seed: Long, steps: List<Step>, limit: Duration = CALL_LIMIT): String? = runBlocking(Dispatchers.Default) {
        val directory = Files.createTempDirectory("buttons").toFile()
        val subtitles = File(directory, "lines.srt").also { it.writeText("1\n00:00:00,500 --> 00:00:03,000\nHello\n\n2\n00:00:04,000 --> 00:00:05,000\nyou\n") }
        val rig = Rig(media, subtitles, directory)
        val wrong = AtomicReference<String?>(null)
        val pending = ConcurrentHashMap<Step, Job>()
        val answered = AtomicReference(TimeSource.Monotonic.markNow())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        // The calls wait in one line, so the limit is for the time with no answer at all.
        fun stuck() = pending.isNotEmpty() && answered.get().elapsedNow() > limit

        suspend fun awaitAll(done: () -> Boolean) {
            while (!done() && wrong.get() == null) {
                if (stuck()) wrong.compareAndSet(null, "no answer for $limit from ${pending.keys.sortedBy { it.place }}; ${rig.player.state.value.status}")
                delay(2.milliseconds)
            }
        }
        try {
            for (step in steps) {
                if (pending.isEmpty()) answered.set(TimeSource.Monotonic.markNow())
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        step.button.press(rig, random(seed, step.place, 1))
                    } catch (refused: Throwable) {
                        // A cancellation is an IllegalStateException on the JVM, and no page names one.
                        val named = step.button.refusals.any { it.isInstance(refused) } && refused !is kotlinx.coroutines.CancellationException
                        if (!named) wrong.compareAndSet(null, "$step threw ${refused.stackTraceToString().lines().take(12).joinToString("\n")}")
                    } finally {
                        pending.remove(step)
                        answered.set(TimeSource.Monotonic.markNow())
                    }
                }
                pending[step] = job
                job.start()
                if (waits(seed)) awaitAll { job.isCompleted }
                delay(step.gap)
                if (wrong.get() != null) break
            }
            awaitAll { pending.isEmpty() }
            wrong.get() ?: try {
                endsWell(rig.player)
            } catch (refused: Exception) {
                "a plain open and play at the end threw ${refused.stackTraceToString().lines().take(12).joinToString("\n")}"
            }
        } finally {
            scope.cancel()
            // A player that hangs can hang here too, and the report matters more.
            val closed = withTimeoutOrNull(limit * 2) { rig.player.closeAndAwait() }
            if (closed == null && wrong.get() == null) println("buttons seed $seed: the close did not end")
            directory.deleteRecursively()
        }
    }

    /** A plain open and play after all that: the film must move. */
    private suspend fun endsWell(player: KitePlayer): String? {
        player.setVideoEnabled(true)
        player.setSpeed(1.0)
        player.setAbLoop(null)
        player.setLoop(LoopMode.Off)
        val film = media.first { it.name == "multitrack.mkv" }
        val moved = withTimeoutOrNull(CALL_LIMIT * 2) {
            player.stop()
            player.open(MediaItem(film.absolutePath))
            player.play()
            while (player.position() < 500.milliseconds) delay(10.milliseconds)
        }
        return if (moved != null) null else "a plain open and play at the end stands at ${player.position()}, ${player.state.value.status}"
    }
}
