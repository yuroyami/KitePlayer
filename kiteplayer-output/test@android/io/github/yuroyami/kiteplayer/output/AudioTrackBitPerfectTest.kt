package io.github.yuroyami.kiteplayer.output

import kotlinx.coroutines.yield
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import io.github.yuroyami.kiteplayer.spi.AudioSinkEvent
import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.AudioOutputMode
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Bit-perfect output to a USB device on Android 14 and later (#432): when the player asks for it,
 * when it falls back to the normal path and what it says then, and that the samples reach the
 * device unchanged. `AudioManager`'s mixer attributes are stubs on a host JVM, so the device's list
 * comes through the probe seam.
 */
class AudioTrackBitPerfectTest {

    private class Driver(override val encoding: DriverEncoding) : AudioTrackDriver {
        override val bufferSizeInFrames: Int get() = 2048
        override val sessionId: Int get() = 1
        override fun onWriterThreadStart() = Unit
        override fun play() = Unit
        override fun pause() = Unit
        override fun stop() = Unit
        override fun flush() = Unit
        override fun release() = Unit
        override fun setVolume(gain: Float) = Unit
        override fun write(source: FloatArray, offsetFloats: Int, sizeFloats: Int): Int = sizeFloats
        override fun timestamp(): DriverTimestamp? = null
        override fun playbackHeadPosition(): Int = 0
    }

    private class Factory(private val bitPerfectFails: Boolean = false) : AudioTrackDriverFactory {
        val opens = mutableListOf<String>()
        override fun open(accepted: AudioFormat, content: AudioContent): AudioTrackDriver {
            opens += "pcm ${accepted.sampleRate} ${accepted.channels}"
            return Driver(DriverEncoding.Float)
        }
        override fun openBitPerfect(accepted: AudioFormat, content: AudioContent, mixer: MixerFormat): AudioTrackDriver {
            opens += "bit-perfect ${accepted.sampleRate} ${accepted.channels} ${mixer.encoding}"
            if (bitPerfectFails) throw IllegalStateException("the track did not initialise")
            return Driver(mixer.encoding)
        }
    }

    private class Probe(
        override val sdkInt: Int = 34,
        private val route: UsbRoute? = null,
        private val takesPreference: Boolean = true,
        var routes: List<UsbRoute> = listOfNotNull(route),
    ) : AudioOutputProbe {
        var watcher: (() -> Unit)? = null
        val preferredOn = mutableListOf<String>()
        val preferred = mutableListOf<MixerFormat>()
        var cleared = 0
        override fun routeChannelCount(): Int? = 2
        override fun spatializes(sampleRate: Int, channels: Int, channelMask: Int, content: AudioContent): Boolean = false
        override fun watch(onChange: () -> Unit): () -> Unit {
            watcher = onChange
            return {}
        }
        override fun usbRoutes(): List<UsbRoute> = routes
        override fun preferMixer(route: UsbRoute, format: MixerFormat): Boolean {
            preferred += format
            preferredOn += route.name
            return takesPreference
        }
        override fun clearMixer(route: UsbRoute) {
            cleared++
        }
    }

    private object Clock : MonotonicClock {
        override fun nanos(): Long = 0L
    }

    private fun bitPerfect(rate: Int, channels: Int, encoding: DriverEncoding) =
        MixerFormat(rate, channels, encoding, bitPerfect = true)

    private fun mixed(rate: Int, channels: Int, encoding: DriverEncoding) =
        MixerFormat(rate, channels, encoding, bitPerfect = false)

    private val dac = UsbRoute(
        "USB DAC",
        listOf(
            mixed(48_000, 2, DriverEncoding.Float),
            bitPerfect(44_100, 2, DriverEncoding.Pcm16Exact),
            bitPerfect(96_000, 2, DriverEncoding.Pcm16Exact),
            bitPerfect(96_000, 2, DriverEncoding.Pcm24Packed),
            bitPerfect(96_000, 2, DriverEncoding.Pcm32),
            bitPerfect(96_000, 2, DriverEncoding.Float),
        ),
    )

    private val hiRes = AudioFormat(sampleRate = 96_000, channels = 2, sampleFormat = SampleFormat.F32)

    // The decision.

    @Test
    fun theDeepestIntegerFormatAtTheFilesOwnRateIsChosen() {
        val plan = planBitPerfect(34, dac, 96_000, 2)
        assertEquals(BitPerfectPlan.Open(bitPerfect(96_000, 2, DriverEncoding.Pcm32)), plan)
    }

    @Test
    fun androidThirteenAndOlderFallsBackAndSaysSo() {
        val plan = planBitPerfect(33, dac, 96_000, 2)
        assertTrue(plan is BitPerfectPlan.Refused && "Android 13" in plan.reason, "$plan")
    }

    @Test
    fun noUsbDeviceFallsBackAndSaysSo() {
        val plan = planBitPerfect(34, null, 96_000, 2)
        assertTrue(plan is BitPerfectPlan.Refused && "no USB audio device" in plan.reason, "$plan")
    }

    @Test
    fun aRateTheDeviceDoesNotListFallsBackAndNamesWhatItLists() {
        val plan = planBitPerfect(34, dac, 192_000, 2)
        assertTrue(plan is BitPerfectPlan.Refused, "$plan")
        assertTrue("192000 Hz" in plan.reason && "96000 Hz" in plan.reason, plan.reason)
    }

    @Test
    fun aMixedOrFloatFormatNeverCountsAsBitPerfect() {
        val onlyFloat = UsbRoute("DAC", listOf(mixed(48_000, 2, DriverEncoding.Pcm32), bitPerfect(48_000, 2, DriverEncoding.Float)))
        assertTrue(planBitPerfect(34, onlyFloat, 48_000, 2) is BitPerfectPlan.Refused)
    }

    @Test
    fun aChannelCountTheDeviceDoesNotListFallsBack() {
        assertTrue(planBitPerfect(34, dac, 96_000, 6) is BitPerfectPlan.Refused)
    }

    // The samples.

    @Test
    fun sixteenBitSamplesComeBackExactlyWithNoDither() {
        val values = intArrayOf(-32768, -12345, -1, 0, 1, 2, 12345, 32767)
        val floats = FloatArray(values.size) { values[it] / 32768f }
        val out = ShortArray(values.size)
        floatsToPcm16Exact(floats, 0, floats.size, out)
        assertEquals(values.toList(), out.map { it.toInt() })
    }

    @Test
    fun twentyFourBitSamplesComeBackExactlyAsPackedLittleEndianBytes() {
        val values = intArrayOf(-8388608, -4660, -1, 0, 1, 0x123456, 8388607)
        val floats = FloatArray(values.size) { values[it] / 8388608f }
        val out = ByteArray(values.size * 3)
        floatsToPcm24Packed(floats, 0, floats.size, out, 0)
        for (i in values.indices) {
            val b0 = out[3 * i].toInt() and 0xFF
            val b1 = out[3 * i + 1].toInt() and 0xFF
            val b2 = out[3 * i + 2].toInt()
            assertEquals(values[i], b0 or (b1 shl 8) or (b2 shl 16), "sample $i")
        }
    }

    @Test
    fun thirtyTwoBitOutputCarriesATwentyFourBitSourceUnchanged() {
        val values = intArrayOf(-8388608, -4660, -1, 0, 1, 0x123456, 8388607)
        val floats = FloatArray(values.size) { values[it] / 8388608f }
        val out = IntArray(values.size)
        floatsToPcm32(floats, 0, floats.size, out)
        assertEquals(values.map { it shl 8 }, out.toList())
    }

    @Test
    fun fullScaleAndBeyondClipInsteadOfWrapping() {
        val out = IntArray(2)
        floatsToPcm32(floatArrayOf(1f, -1.5f), 0, 2, out)
        assertEquals(listOf(Int.MAX_VALUE, Int.MIN_VALUE), out.toList())
        val shorts = ShortArray(1)
        floatsToPcm16Exact(floatArrayOf(1f), 0, 1, shorts)
        assertEquals(32767, shorts[0].toInt())
    }

    // The sink.

    @Test
    fun aUsbDacThatListsTheRateOpensBitPerfectAndSaysSo() = runBlocking {
        val factory = Factory()
        val probe = Probe(route = dac)
        val sink = AudioTrackSink(factory, Clock, HashMap(), probe)
        try {
            sink.setOutputMode(AudioOutputMode.BitPerfect)
            val accepted = sink.open(hiRes) { _, _, _ -> 0 }
            assertEquals(96_000, accepted.sampleRate)
            assertEquals(listOf("bit-perfect 96000 2 Pcm32"), factory.opens)
            assertEquals(listOf(bitPerfect(96_000, 2, DriverEncoding.Pcm32)), probe.preferred)
            val state = assertNotNull(sink.outputState)
            assertEquals(AudioOutputMode.BitPerfect, state.mode)
            assertEquals(96_000, state.sampleRate)
            assertEquals(2, state.channels)
            assertNull(sink.outputModeRefusal)
            assertEquals(1f, sink.deviceGainHeadroom, "an integer device takes nothing past full scale")
        } finally {
            sink.close()
        }
        assertEquals(1, probe.cleared, "the close gives the device back to the system's mixer")
    }

    @Test
    fun noUsbDevicePlaysPcmAndSaysWhy() = runBlocking {
        val factory = Factory()
        val probe = Probe(route = null)
        val sink = AudioTrackSink(factory, Clock, HashMap(), probe)
        try {
            sink.setOutputMode(AudioOutputMode.BitPerfect)
            sink.open(hiRes) { _, _, _ -> 0 }
            assertEquals(listOf("pcm 96000 2"), factory.opens)
            assertEquals(AudioOutputMode.Pcm, assertNotNull(sink.outputState).mode)
            assertTrue("no USB audio device" in assertNotNull(sink.outputModeRefusal))
            assertEquals(emptyList(), probe.preferred)
        } finally {
            sink.close()
        }
        assertEquals(0, probe.cleared)
    }

    @Test
    fun androidThirteenPlaysPcmAndSaysWhy() = runBlocking {
        val factory = Factory()
        val sink = AudioTrackSink(factory, Clock, HashMap(), Probe(sdkInt = 33, route = dac))
        try {
            sink.setOutputMode(AudioOutputMode.BitPerfect)
            sink.open(hiRes) { _, _, _ -> 0 }
            assertEquals(listOf("pcm 96000 2"), factory.opens)
            assertTrue("Android 13" in assertNotNull(sink.outputModeRefusal))
        } finally {
            sink.close()
        }
    }

    @Test
    fun aMixerTheSystemWillNotTakePlaysPcmAndSaysWhy() = runBlocking<Unit> {
        val factory = Factory()
        val probe = Probe(route = dac, takesPreference = false)
        val sink = AudioTrackSink(factory, Clock, HashMap(), probe)
        try {
            sink.setOutputMode(AudioOutputMode.BitPerfect)
            sink.open(hiRes) { _, _, _ -> 0 }
            assertEquals(listOf("pcm 96000 2"), factory.opens)
            assertEquals(AudioOutputMode.Pcm, assertNotNull(sink.outputState).mode)
            assertNotNull(sink.outputModeRefusal)
        } finally {
            sink.close()
        }
    }

    @Test
    fun aBitPerfectTrackThatFailsToOpenFallsBackToPcmAndClearsTheMixer() = runBlocking {
        val factory = Factory(bitPerfectFails = true)
        val probe = Probe(route = dac)
        val sink = AudioTrackSink(factory, Clock, HashMap(), probe)
        try {
            sink.setOutputMode(AudioOutputMode.BitPerfect)
            sink.open(hiRes) { _, _, _ -> 0 }
            assertEquals(listOf("bit-perfect 96000 2 Pcm32", "pcm 96000 2"), factory.opens)
            assertEquals(1, probe.cleared)
            assertEquals(AudioOutputMode.Pcm, assertNotNull(sink.outputState).mode)
            assertTrue("did not initialise" in assertNotNull(sink.outputModeRefusal))
        } finally {
            sink.close()
        }
        assertEquals(1, probe.cleared, "cleared once, at the failure")
    }

    @Test
    fun aSinkWithNoContextCannotAskAndSaysSo() = runBlocking {
        val factory = Factory()
        val sink = AudioTrackSink(factory, Clock, HashMap(), null)
        try {
            sink.setOutputMode(AudioOutputMode.BitPerfect)
            sink.open(hiRes) { _, _, _ -> 0 }
            assertEquals(listOf("pcm 96000 2"), factory.opens)
            assertTrue("Context" in assertNotNull(sink.outputModeRefusal))
        } finally {
            sink.close()
        }
    }

    @Test
    fun pcmModeNeverTouchesTheMixer() = runBlocking {
        val factory = Factory()
        val probe = Probe(route = dac)
        val sink = AudioTrackSink(factory, Clock, HashMap(), probe)
        try {
            sink.open(hiRes) { _, _, _ -> 0 }
            assertEquals(listOf("pcm 96000 2"), factory.opens)
            assertEquals(emptyList(), probe.preferred)
            assertNull(sink.outputModeRefusal)
        } finally {
            sink.close()
        }
        assertEquals(0, probe.cleared)
    }

    /** The DAC is plugged in while the album plays through the phone (#1200). */
    @Test
    fun aUsbDeviceThatComesDuringPlaybackAsksForAnotherOutputOnce() = runBlocking {
        val probe = Probe()
        val sink = AudioTrackSink(Factory(), Clock, HashMap(), probe)
        try {
            sink.setOutputMode(AudioOutputMode.BitPerfect)
            sink.open(hiRes) { _, _, _ -> 0 }
            val asked = mutableListOf<AudioSinkEvent>()
            val listener = launch(start = CoroutineStart.UNDISPATCHED) { sink.events.collect { asked += it } }
            probe.watcher!!()
            yield()
            assertEquals(emptyList(), asked, "nothing came")
            probe.routes = listOf(dac)
            repeat(3) {
                probe.watcher!!()
                yield()
            }
            assertEquals(1, asked.filterIsInstance<AudioSinkEvent.FormatChangeRequested>().size, "$asked")
            assertTrue("no USB audio device" in assertNotNull(sink.outputModeRefusal), "the reason of this output stays")
            listener.cancel()
        } finally {
            sink.close()
        }
    }

    /** A dock or a microphone can have a USB output that media never plays on (#1200). */
    @Test
    fun theMixerIsSetOnTheUsbDeviceMediaPlaysOn() = runBlocking {
        fun route(name: String, plays: Boolean?) = UsbRoute(name, dac.formats, playsMedia = plays)
        val probe = Probe(routes = listOf(route("dock", false), route("the DAC", true)))
        val sink = AudioTrackSink(Factory(), Clock, HashMap(), probe)
        sink.setOutputMode(AudioOutputMode.BitPerfect)
        sink.open(hiRes) { _, _, _ -> 0 }
        assertEquals(listOf("the DAC"), probe.preferredOn)
        sink.close()

        assertEquals("a", usbRouteForMedia(listOf(route("a", null), route("b", null)))?.name, "Android 12 does not say")
        val elsewhere = Probe(routes = listOf(route("dock", false)))
        val pcm = AudioTrackSink(Factory(), Clock, HashMap(), elsewhere)
        pcm.setOutputMode(AudioOutputMode.BitPerfect)
        pcm.open(hiRes) { _, _, _ -> 0 }
        assertTrue("does not play on" in assertNotNull(pcm.outputModeRefusal), "${pcm.outputModeRefusal}")
        pcm.close()
    }
}
