package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.AttachedEffect
import io.github.yuroyami.kiteplayer.internal.AudioPipeline
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** An app's own change of the sound, in its place in the player (#1673). */
class AudioEffectTest {
    private val stereo = AudioFormat(48_000, 2, SampleFormat.F32)

    /** Turns the sign of each sample. */
    private open class Flip : AudioEffect {
        val formats = mutableListOf<AudioFormat>()
        val times = mutableListOf<Long?>()
        val frames = mutableListOf<Int>()
        var ends = 0

        override fun start(format: AudioFormat) {
            formats += format
        }

        override fun process(block: AudioEffectBlock) {
            times += block.timeMicros
            frames += block.frames
            for (i in 0 until block.frames * block.format.channels) block.samples[i] = -block.samples[i]
        }

        override fun finish(block: AudioEffectBlock) {
            ends++
        }
    }

    /**
     * Turns the sign and holds [delay] frames. With [silenceFirst] it answers with that much silence, which it names,
     * and otherwise with nothing until it has more.
     */
    private class Late(private val delay: Int, private val silenceFirst: Boolean) : AudioEffect {
        private var queue = ArrayDeque<Float>()
        private var channels = 2
        override val delayFrames: Int get() = if (silenceFirst) delay else 0

        override fun start(format: AudioFormat) {
            channels = format.channels
            queue.clear()
            if (silenceFirst) repeat(delay * channels) { queue.addLast(0f) }
        }

        override fun process(block: AudioEffectBlock) {
            for (i in 0 until block.frames * channels) queue.addLast(-block.samples[i])
            give(block, (queue.size / channels - delay).coerceAtLeast(0))
        }

        override fun finish(block: AudioEffectBlock): Unit = give(block, queue.size / channels)

        private fun give(block: AudioEffectBlock, frames: Int) =
            block.replace(FloatArray(frames * channels) { queue.removeFirst() }, frames)
    }

    private val sound = FloatArray(48_000 * 2) { sin(it * 0.013f) * 0.4f }

    /** What [sound] is after a pipeline with [effects], and the source frame that each run of the output starts at. */
    private fun played(
        effects: List<AttachedEffect>,
        speed: Double = 1.0,
        failures: MutableList<String> = mutableListOf(),
        between: (Int, AudioPipeline) -> Unit = { _, _ -> },
    ): Pair<List<Float>, List<Pair<Int, Double>>> {
        val out = mutableListOf<Float>()
        val runs = mutableListOf<Pair<Int, Double>>()
        AudioPipeline(stereo, stereo, onEffectFailed = { _, failure -> failures += failure.message.orEmpty() }).use { pipeline ->
            pipeline.setEffects(effects)
            pipeline.speed = speed
            fun take(made: Int) {
                for (index in 0 until pipeline.pieceCount) runs += (out.size / 2 + pipeline.pieceStart(index)) to pipeline.pieceSource(index)
                repeat(made * 2) { out += pipeline.output[it] }
            }
            var at = 0
            var block = 0
            while (at < 48_000) {
                val frames = minOf(700 + block % 5 * 100, 48_000 - at)
                take(pipeline.process(sound.copyOfRange(at * 2, (at + frames) * 2), frames))
                at += frames
                between(block++, pipeline)
            }
            take(pipeline.finish())
        }
        return out to runs
    }

    private fun at(place: AudioEffectPlace, effect: AudioEffect) = AttachedEffect(effect, place)

    @Test
    fun aHeldSoundComesOutWholeAndInItsPlace() {
        val flipped = sound.map { -it }
        for (place in AudioEffectPlace.entries) {
            for (silenceFirst in listOf(true, false)) {
                for (delay in listOf(0, 1, 2_400)) {
                    val (out, runs) = played(listOf(at(place, Late(delay, silenceFirst))))
                    assertEquals(flipped, out, "$place, $delay frames, silence first: $silenceFirst")
                    assertTrue(runs.all { (frame, source) -> abs(frame - source) < 1e-6 }, "$place $delay: $runs")
                }
            }
        }
    }

    @Test
    fun effectsRunInTheirOrderAndTwoFlipsAreNone() {
        val (out, _) = played(
            listOf(
                at(AudioEffectPlace.BeforePlayer, Late(300, true)), at(AudioEffectPlace.BeforePlayer, Late(500, false)),
                at(AudioEffectPlace.AfterPlayer, Late(700, true)), at(AudioEffectPlace.AfterPlayer, Flip()),
            ),
        )
        assertEquals(sound.toList(), out)
    }

    @Test
    fun theClockFollowsAnEffectAfterTheSpeed() {
        val plain = played(emptyList(), speed = 1.5)
        for (place in AudioEffectPlace.entries) {
            val late = played(listOf(at(place, Late(2_400, true))), speed = 1.5)
            assertEquals(plain.first.size, late.first.size, "$place")
            // Each run of the held output starts where the same frame of the plain output comes from.
            for ((frame, source) in late.second) {
                val run = plain.second.last { it.first <= frame }
                assertEquals(run.second + (frame - run.first) * 1.5, source, 1e-3, "$place, frame $frame")
            }
        }
    }

    @Test
    fun aBrokenEffectLeavesTheSoundWhole() {
        for (place in AudioEffectPlace.entries) {
            val failures = mutableListOf<String>()
            val inner = Late(2_400, true)
            var blocks = 0
            val broken = object : AudioEffect by inner {
                override val delayFrames: Int get() = inner.delayFrames
                override fun process(block: AudioEffectBlock) = if (++blocks == 20) error("broken") else inner.process(block)
                override fun finish(block: AudioEffectBlock): Unit = inner.finish(block)
            }
            val (out, _) = played(listOf(at(place, broken)), failures = failures)
            assertEquals(listOf("broken"), failures)
            assertEquals(20, blocks)
            assertEquals(sound.map { abs(it) }, out.map { abs(it) }, "$place")
            assertEquals(sound.takeLast(1_000), out.takeLast(1_000))
        }
    }

    @Test
    fun anEffectThatMakesSoundLongerIsTakenOut() {
        val failures = mutableListOf<String>()
        val longer = object : AudioEffect {
            override fun start(format: AudioFormat) = Unit
            override fun process(block: AudioEffectBlock) = block.replace(FloatArray(block.frames * 4), block.frames * 2)
        }
        assertEquals(sound.toList(), played(listOf(at(AudioEffectPlace.BeforePlayer, longer)), failures = failures).first)
        assertEquals(1, failures.size)
    }

    @Test
    fun anEffectCanLeaveWhileItHoldsSound() {
        for (place in AudioEffectPlace.entries) {
            val (out, _) = played(listOf(at(place, Late(2_400, true)))) { block, pipeline -> if (block == 20) pipeline.setEffects(emptyList()) }
            assertEquals(sound.map { abs(it) }, out.map { abs(it) }, "$place")
            assertEquals(-sound[100], out[100])
            assertEquals(sound.last(), out.last())
        }
    }

    @Test
    fun aResetStartsTheEffectAgain() {
        val effect = Flip()
        AudioPipeline(stereo, stereo).use { pipeline ->
            pipeline.setEffects(listOf(at(AudioEffectPlace.BeforePlayer, effect)))
            pipeline.process(sound, 1_000)
            pipeline.process(sound, 1_000)
            assertEquals(1, effect.formats.size)
            pipeline.reset()
            pipeline.process(sound, 1_000)
            assertEquals(2, effect.formats.size)
            assertEquals(0, effect.ends)
            assertEquals(0, pipeline.finish())
            assertEquals(1, effect.ends)
            pipeline.finish()
            assertEquals(1, effect.ends)
        }
    }

    @Test
    fun aBlockTakesNoMoreThanItsArrayHolds() {
        val block = AudioEffectBlock().apply { fill(FloatArray(8), 4, stereo, 0) }
        assertFailsWith<IllegalArgumentException> { block.replace(FloatArray(6), 4) }
        assertFailsWith<IllegalArgumentException> { block.replace(FloatArray(6), 2, 2) }
        block.replace(floatArrayOf(1f, 2f, 3f, 4f), 1, 1)
        assertContentEquals(floatArrayOf(3f, 4f), block.samples.copyOf(2))
        assertEquals(1, block.frames)
    }

    @Test
    fun theDeviceHearsTheEffectAndASeekStartsItAgain() = runTest {
        for (place in AudioEffectPlace.entries) {
            val harness = CoreHarness(this, script = MediaScript(durationUs = 4_000_000, sampleRate = 44_100, channels = 2))
            harness.sink.recordsSamples = true
            val plain = CoreHarness(this, script = MediaScript(durationUs = 4_000_000, sampleRate = 44_100, channels = 2))
            plain.sink.recordsSamples = true
            val effect = Flip()
            val player = KitePlayer(harness.core)
            player.attachAudioEffect(effect, place)
            harness.openWithRenderer()
            plain.openWithRenderer()
            player.play()
            plain.core.play()
            harness.run(500.milliseconds)
            plain.run(500.milliseconds)
            val heard = harness.sink.recorded.toFloatArray().first { it != 0f }
            assertEquals(-plain.sink.recorded.toFloatArray().first { it != 0f }.sign, heard.sign, "$place")
            assertEquals(1, effect.formats.size)
            assertEquals(0L, effect.times.first())
            assertTrue(effect.times.zipWithNext().all { (a, b) -> b!! > a!! }, "${effect.times}")

            player.seek(2.seconds)
            harness.run(300.milliseconds)
            assertEquals(2, effect.formats.size)
            assertTrue(effect.times.last()!! > 2_000_000, "${effect.times}")
            assertEquals(emptyList(), harness.core.warningHistory().map { it.warning })
            harness.close()
            plain.close()
        }
    }

    @Test
    fun aDelayedEffectKeepsThePositionAndTheEnd() = runTest {
        for (place in AudioEffectPlace.entries) {
            val harness = CoreHarness(this, script = MediaScript(durationUs = 2_000_000))
            val player = KitePlayer(harness.core)
            player.attachAudioEffect(Late(2_400, true), place)
            harness.openWithRenderer()
            val plain = CoreHarness(this, script = MediaScript(durationUs = 2_000_000))
            plain.openWithRenderer()
            player.play()
            plain.core.play()
            repeat(6) {
                harness.run(200.milliseconds)
                plain.run(200.milliseconds)
                val apart = (harness.core.position() - plain.core.position()).absoluteValue
                assertTrue(apart < 5.milliseconds, "$place: $apart apart after ${(it + 1) * 200} ms")
            }
            harness.run(2.seconds)
            assertEquals(PlaybackStatus.Ended, player.state.value.status)
            harness.close()
            plain.close()
        }
    }

    @Test
    fun aCancellationThatAnEffectOrATapThrowsIsItsOwnFailure() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 3_000_000))
        val player = KitePlayer(harness.core)
        player.attachAudioEffect(object : AudioEffect {
            override fun start(format: AudioFormat) = Unit
            override fun process(block: AudioEffectBlock) = throw kotlinx.coroutines.CancellationException("of a task of the app")
        })
        player.attachAudioTap(object : AudioTap {
            override fun onAudio(pts: Pts, interleaved: FloatArray, frames: Int, format: AudioFormat) =
                throw kotlinx.coroutines.CancellationException("of another task")
        })
        harness.openWithRenderer()
        player.play()
        harness.run(500.milliseconds)
        val warnings = harness.core.warningHistory().map { it.warning }
        assertEquals(1, warnings.count { it is PlaybackWarning.AudioEffectFailed })
        assertEquals(1, warnings.count { it is PlaybackWarning.AudioTapFailed })
        assertEquals(PlaybackStatus.Playing, player.state.value.status)
        harness.close()
    }

    @Test
    fun aFailedEffectWarnsOnceAndTheSoundGoesOn() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 3_000_000))
        val player = KitePlayer(harness.core)
        var calls = 0
        player.attachAudioEffect(object : AudioEffect {
            override fun start(format: AudioFormat) = Unit
            override fun process(block: AudioEffectBlock) {
                calls++
                error("this effect is broken")
            }
        })
        harness.openWithRenderer()
        player.play()
        harness.run(500.milliseconds)
        player.seek(1.seconds)
        harness.run(300.milliseconds)
        assertEquals(1, calls)
        val warning = harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.AudioEffectFailed>().single()
        assertTrue("this effect is broken" in warning.detail)
        assertEquals(PlaybackStatus.Playing, player.state.value.status)
        harness.close()
    }

    @Test
    fun aGaplessAlbumIsOneSoundForTheEffect() = runTest {
        for (place in AudioEffectPlace.entries) {
            val harness = CoreHarness(this, script = MediaScript(durationUs = 1_000_000, hasVideo = false))
            val player = KitePlayer(harness.core)
            val effect = Flip()
            player.attachAudioEffect(effect, place)
            player.attachAudioEffect(Late(2_400, true), place)
            harness.core.openQueue(listOf(MediaItem("one"), MediaItem("two")), 0)
            harness.core.play()
            harness.run(1_700.milliseconds)
            assertEquals(1, player.state.value.queueIndex, "$place")
            assertEquals(1, effect.formats.size, "$place: the join started the effect again")
            assertEquals(0, player.stats.value.audioUnderruns, "$place")
            assertTrue(player.position() in 600.milliseconds..750.milliseconds, "$place: ${player.position()}")
            harness.close()
        }
    }

    /** An effect ends at its old place before it starts at the new one (review of #1673). */
    @Test
    fun anEffectThatMovesEndsBeforeItStartsAgain() {
        val order = mutableListOf<String>()
        val effect = object : AudioEffect {
            override fun start(format: AudioFormat) { order += "start" }
            override fun process(block: AudioEffectBlock) { order += "process" }
            override fun finish(block: AudioEffectBlock) { order += "finish" }
        }
        val places = listOf(AudioEffectPlace.AfterPlayer, AudioEffectPlace.BeforePlayer)
        for (way in listOf(places, places.reversed())) {
            order.clear()
            AudioPipeline(stereo, stereo).use { pipeline ->
                for (place in way) {
                    pipeline.setEffects(listOf(AttachedEffect(effect, place)))
                    repeat(3) { val _ = pipeline.process(sound, 1_024) }
                }
            }
            assertEquals(listOf("start", "finish", "start"), order.filter { it != "process" }, "$way")
            assertEquals("process", order.last())
        }
    }
}
