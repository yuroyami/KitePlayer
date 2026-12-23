package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An AC-3 track played through to a receiver (#180): its packets reach the device whole and
 * unchanged, the clock counts the frames they carry, and a seek or a speed change keeps the rules.
 */
class PassthroughPlaybackTest {

    /** One AC-3 unit, 1536 frames at 48 kHz: a sync word, then its start time in milliseconds as a label. */
    private fun ac3Unit(ptsUs: Long): ByteArray =
        byteArrayOf(0x0B, 0x77, 0, 0, 0x14, 0, 0, 0) + longLabel(ptsUs / 1000)

    private fun longLabel(value: Long) = ByteArray(8) { (value shr (8 * it)).toByte() }

    private fun labelOf(unit: ByteArray): Long =
        (0 until 8).fold(0L) { acc, i -> acc or ((unit[8 + i].toLong() and 0xFF) shl (8 * i)) }

    private fun script(unit: (Long) -> ByteArray = ::ac3Unit) = MediaScript(
        hasVideo = false,
        sampleRate = 48_000,
        channels = 6,
        audioBufferFrames = 1536,
        audioCodec = "ac3",
        audioPacketBytes = unit,
    )

    private fun harness(scope: kotlinx.coroutines.test.TestScope, mode: AudioOutputMode = AudioOutputMode.Passthrough) =
        CoreHarness(scope, script = script(), config = PlayerConfig(audio = AudioConfig(outputMode = mode)))
            .also { it.sink.passthroughEncodings = setOf(AudioEncoding.Ac3) }

    @Test
    fun anAc3TrackReachesTheReceiverWholeAndTheClockCountsItsFrames() = runTest {
        val harness = harness(this)
        harness.core.open(MediaItem("scripted://ac3"))
        harness.core.play()
        harness.run(2.seconds)

        val state = harness.core.snapshots.value.audioOutput
        assertEquals(AudioOutputMode.Passthrough, state?.mode, "the snapshot says it passes through")
        assertEquals("ac3", state?.codec)
        assertTrue(harness.sink.unitsPlayed.size > 30, "about 60 units of 32 ms in 2 s: ${harness.sink.unitsPlayed.size}")
        val labels = harness.sink.unitsPlayed.map(::labelOf)
        assertEquals(labels.indices.map { it * 32L }, labels, "every unit whole, in order, none twice")
        assertTrue(harness.sink.unitsPlayed.all { it.size == 16 }, "no byte added or cut")
        val position = harness.core.position().inWholeMilliseconds
        assertTrue(position in 1_700..2_100, "the clock follows the units the receiver played: $position ms")
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
    }

    @Test
    fun aSeekStartsTheReceiverAtAWholeUnit() = runTest {
        val harness = harness(this)
        harness.core.open(MediaItem("scripted://ac3-seek"))
        harness.core.play()
        harness.run(500.milliseconds)
        harness.core.seek(Pts(2_000_000), SeekMode.KeyframeThenRefine)
        harness.run(1.seconds)

        val labels = harness.sink.unitsPlayed.map(::labelOf)
        val after = labels.dropWhile { it < 1_000 }
        assertTrue(after.isNotEmpty(), "the receiver played after the seek: $labels")
        // The unit holding 2000 ms starts at 1984 ms; nothing earlier than that plays after the seek.
        assertTrue(after.first() in 1_984..2_000, "the first unit after the seek holds the target: ${after.first()}")
        assertEquals(after.indices.map { after.first() + it * 32L }, after, "whole units in order from there")
        harness.close()
    }

    @Test
    fun aReceiverThatRefusesTheFormatGetsDecodedSoundAndAWarning() = runTest {
        val harness = harness(this)
        harness.sink.passthroughEncodings = emptySet()
        harness.core.open(MediaItem("scripted://ac3-refused"))
        harness.run(200.milliseconds)

        assertTrue(harness.sink.passthroughAsked.isNotEmpty(), "the output was asked")
        val refused = harness.core.warningHistory().map { it.warning }
            .filterIsInstance<PlaybackWarning.AudioOutputModeRefused>().single()
        assertTrue("does not take" in refused.detail, refused.detail)
        assertEquals(0, harness.sink.unitsPlayed.size)
        harness.close()
    }

    @Test
    fun aSpeedChangeWhilePassingThroughIsRefusedAndTheReceiverKeepsPlaying() = runTest {
        val harness = harness(this)
        harness.core.open(MediaItem("scripted://ac3-speed"))
        harness.core.play()
        harness.run(500.milliseconds)
        harness.core.setSpeed(1.5)
        val before = harness.sink.unitsPlayed.size
        harness.run(1.seconds)

        val refused = harness.core.warningHistory().map { it.warning }
            .filterIsInstance<PlaybackWarning.CommandRefused>().single { it.member == "setSpeed" }
        assertTrue("normal speed" in refused.detail, refused.detail)
        val played = harness.sink.unitsPlayed.size - before
        assertTrue(played in 28..34, "one second still plays about 31 units at normal speed: $played")
        harness.close()
    }

    @Test
    fun pcmModeNeverAsksTheReceiver() = runTest {
        val harness = harness(this, mode = AudioOutputMode.Pcm)
        harness.core.open(MediaItem("scripted://ac3-pcm"))
        harness.run(200.milliseconds)
        assertTrue(harness.sink.passthroughAsked.isEmpty())
        harness.close()
    }

    /** A receiver plays nothing until its buffer is full, and the position waits for the sound (#1156). */
    @Test
    fun thePositionWaitsUntilTheReceiverStartsToPlay() = runTest {
        val harness = harness(this)
        harness.sink.unitsBeforeStart = 20
        harness.core.open(MediaItem("scripted://ac3-fills"))
        harness.core.play()
        while (harness.sink.unitsPlayed.size < 19) {
            harness.run(10.milliseconds)
            assertEquals(0L, harness.core.position().inWholeMilliseconds, "${harness.sink.unitsPlayed.size} units, none heard")
        }
        harness.run(1.seconds)
        val position = harness.core.position().inWholeMilliseconds
        assertTrue(position in 700..1_050, "the clock runs from the first sound: $position ms")
        harness.close()
    }
}
