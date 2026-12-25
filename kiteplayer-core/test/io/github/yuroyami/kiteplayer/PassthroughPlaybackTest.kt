package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.AudioSinkEvent
import kotlinx.coroutines.launch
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

    private fun CoreHarness.modeRefusals(): List<String> = core.warningHistory().map { it.warning }
        .filterIsInstance<PlaybackWarning.AudioOutputModeRefused>().map { it.detail }

    /** The receiver says yes and refuses at the open, as when another app holds the direct output (#1148). */
    @Test
    fun aReceiverThatRefusesTheOpenGetsDecodedSoundAndOneWarning() = runTest {
        val harness = harness(this)
        harness.sink.passthroughOpenFails = true
        harness.core.open(MediaItem("scripted://ac3-busy"))
        harness.core.play()
        harness.run(1.seconds)

        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        assertTrue(harness.core.position().inWholeMilliseconds in 700..1_100, "${harness.core.position()}")
        assertEquals(listOf("open"), harness.sink.calls.filter { it.startsWith("open") }, "the same device opened for samples")
        assertTrue(harness.sink.framesPlayed > 30_000)
        val refused = harness.modeRefusals().single()
        assertTrue("another app holds the direct output" in refused, refused)
        harness.core.seek(Pts(2_000_000), SeekMode.KeyframeThenRefine)
        harness.run(500.milliseconds)
        assertTrue(harness.core.position().inWholeMilliseconds > 2_200, "the decoder follows a seek: ${harness.core.position()}")
        harness.close()
    }

    private fun eventHarness(scope: kotlinx.coroutines.test.TestScope, script: MediaScript = script()) =
        CoreHarness(
            scope, script = script, publishesSinkEvents = true,
            config = PlayerConfig(audio = AudioConfig(outputMode = AudioOutputMode.Passthrough)),
        )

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

    /** The receiver is turned off: its output dies, and the phone's speaker plays decoded sound (#1148). */
    @Test
    fun aReceiverThatLeavesHandsTheSoundToADecoder() = runTest {
        val harness = eventHarness(this)
        harness.sink.passthroughEncodings = setOf(AudioEncoding.Ac3)
        harness.core.open(MediaItem("scripted://ac3-leaves"))
        harness.core.play()
        harness.run(500.milliseconds)

        val speaker = ScriptedSink(publishesEvents = true)
        harness.output.laterSinks += speaker
        backgroundScope.launch { speaker.runDevice(harness.clock) }
        harness.sink.publish(AudioSinkEvent.FormatChangeRequested("the receiver took no more sound", replace = true))
        harness.run(1_500.milliseconds)

        assertTrue(harness.sink.closed)
        assertTrue(speaker.isRunning && speaker.framesPlayed > 30_000, "${speaker.framesPlayed} frames")
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        assertTrue(harness.core.position().inWholeMilliseconds in 1_700..2_100, "${harness.core.position()}")
        assertEquals(1, harness.modeRefusals().size, "${harness.modeRefusals()}")

        // And it comes back on, with the same track passing through again.
        val receiver = ScriptedSink(publishesEvents = true).also { it.passthroughEncodings = setOf(AudioEncoding.Ac3) }
        harness.output.laterSinks += receiver
        backgroundScope.launch { receiver.runDevice(harness.clock) }
        speaker.publish(AudioSinkEvent.FormatChangeRequested("the output takes other compressed formats now"))
        harness.run(1.seconds)
        assertTrue(speaker.closed)
        assertEquals(AudioOutputMode.Passthrough, harness.core.snapshots.value.audioOutput?.mode)
        val labels = receiver.unitsPlayed.map(::labelOf)
        assertTrue(labels.size > 15, "$labels")
        assertEquals(labels.indices.map { labels.first() + it * 32L }, labels, "whole units in order")
        harness.close()
    }

    /** A receiver that says yes and dies again and again is given up after its second death (#1148). */
    @Test
    fun aReceiverThatDiesTwiceIsNotOpenedAThirdTime() = runTest {
        val harness = eventHarness(this)
        harness.sink.passthroughEncodings = setOf(AudioEncoding.Ac3)
        harness.core.open(MediaItem("scripted://ac3-dies"))
        harness.core.play()
        harness.run(300.milliseconds)
        var current = harness.sink
        val opened = mutableListOf<ScriptedSink>()
        repeat(2) {
            val next = ScriptedSink(publishesEvents = true).also { it.passthroughEncodings = setOf(AudioEncoding.Ac3) }
            opened += next
            harness.output.laterSinks += next
            backgroundScope.launch { next.runDevice(harness.clock) }
            current.publish(AudioSinkEvent.FormatChangeRequested("the receiver took no more sound", replace = true))
            harness.run(500.milliseconds)
            current = next
        }
        assertEquals("openPassthrough", opened[0].calls.first())
        assertEquals("open", opened[1].calls.first(), "decoded from here on")
        assertTrue(opened[1].framesPlayed > 10_000)
        harness.close()
    }

    /** A track whose units no receiver can read plays decoded, with one warning (#1178). */
    @Test
    fun aTrackInAnUnreadableFormIsDecoded() = runTest {
        val junk = script { ByteArray(16) { 0x55 } }
        val harness = eventHarness(this, junk)
        harness.sink.passthroughEncodings = setOf(AudioEncoding.Ac3)
        val second = ScriptedSink(publishesEvents = true).also { it.passthroughEncodings = setOf(AudioEncoding.Ac3) }
        backgroundScope.launch { second.runDevice(harness.clock) }
        // The units are found unreadable while the item opens, so both outputs are there before it.
        harness.output.laterSinks += harness.sink
        harness.output.laterSinks += second
        harness.core.open(MediaItem("scripted://ac3-junk"))
        harness.core.play()
        harness.run(2.seconds)

        assertEquals(0, harness.sink.unitsPlayed.size + second.unitsPlayed.size)
        assertTrue(second.framesPlayed > 30_000, "decoded sound plays: ${second.framesPlayed}")
        assertTrue(harness.core.position().inWholeMilliseconds > 700, "${harness.core.position()}")
        assertTrue("do not pass through" in harness.modeRefusals().single() || "does not pass through" in harness.modeRefusals().single())
        harness.close()
    }

    /** The compressed track and a plain one take turns, and each change opens the output that the track needs (#1857). */
    @Test
    fun aTrackChangeOpensOrLeavesTheReceiver() = runTest {
        val two = MediaScript(
            hasVideo = false, channels = 6, audioBufferFrames = 1536, audioCodec = "ac3", audioPacketBytes = ::ac3Unit,
            durationUs = 20_000_000,
            additionalAudioTracks = listOf(ScriptedAudioTrack(index = 3, marker = 0.5f, language = "eng", title = "commentary", channels = 2)),
        )
        val harness = eventHarness(this, two)
        harness.sink.passthroughEncodings = setOf(AudioEncoding.Ac3)
        val later = List(2) { ScriptedSink().also { it.passthroughEncodings = setOf(AudioEncoding.Ac3) } }
        harness.core.open(MediaItem("scripted://ac3-and-stereo"))
        harness.core.play()
        harness.run(500.milliseconds)
        harness.output.laterSinks += later
        later.forEach { backgroundScope.launch { it.runDevice(harness.clock) } }

        harness.core.selectTrack(TrackKind.Audio, TrackId(3))
        harness.run(1.seconds)
        assertTrue(harness.sink.closed, "the receiver's output is closed: ${harness.sink.calls}")
        assertEquals("open", later[0].calls.first())
        assertTrue(later[0].framesPlayed > 30_000, "decoded sound plays: ${later[0].framesPlayed}")

        harness.core.selectTrack(TrackKind.Audio, TrackId(0))
        harness.run(1.seconds)
        assertTrue(later[0].closed)
        assertEquals("openPassthrough", later[1].calls.first())
        val labels = later[1].unitsPlayed.map(::labelOf)
        assertTrue(labels.size > 25, "$labels")
        assertEquals(labels.indices.map { labels.first() + it * 32L }, labels, "whole units in order")
        val position = harness.core.position().inWholeMilliseconds
        assertTrue(position in 2_200..2_600, "the clock goes on: $position ms")
        harness.close()
    }
}
