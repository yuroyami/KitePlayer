package io.github.yuroyami.kiteplayer.output

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import io.github.yuroyami.kiteplayer.spi.AudioSinkEvent
import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.AudioEncoding
import io.github.yuroyami.kiteplayer.AudioOutputMode
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.EncodedAudioFormat
import io.github.yuroyami.kiteplayer.spi.EncodedRenderCallback
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Passthrough on Android (#180): a compressed track opens through its own driver, its writer hands
 * whole units to the track, and every lifecycle call reaches that track instead of a PCM one.
 */
class AudioTrackPassthroughTest {

    private val ac3 = EncodedAudioFormat(AudioEncoding.Ac3, 48_000, 6, "ac3")

    private class Driver : EncodedTrackDriver {
        val calls = ConcurrentLinkedQueue<String>()
        val written = ConcurrentLinkedQueue<ByteArray>()
        override fun onWriterThreadStart() = Unit
        override fun play() { calls += "play" }
        override fun pause() { calls += "pause" }
        override fun stop() { calls += "stop" }
        override fun flush() { calls += "flush" }
        override fun release() { calls += "release" }
        override fun setVolume(gain: Float) { calls += "volume $gain" }
        override fun write(bytes: ByteArray, offset: Int, length: Int): Int {
            written += bytes.copyOfRange(offset, offset + length)
            Thread.sleep(2)
            return length
        }
        override fun playbackHeadPosition(): Int = 0
        override fun timestamp(): DriverTimestamp? = null
    }

    private object Clock : MonotonicClock {
        override fun nanos(): Long = 0L
    }

    private fun sink(driver: Driver, supported: Set<AudioEncoding> = setOf(AudioEncoding.Ac3)) = AudioTrackSink(
        driverFactory = { _: AudioFormat, _: AudioContent -> error("no PCM track in this test") },
        clock = Clock,
        routeGaps = HashMap(),
        probe = null,
        encodedFactory = { _, _ -> driver },
        passthroughCheck = { it.encoding in supported },
    )

    /** Hands out units labelled 0, 1, 2 and so on, 1536 frames each. */
    private class Units : EncodedRenderCallback {
        var next = 0
        override fun onRender(
            destination: io.github.yuroyami.kiteplayer.spi.EncodedSinkBuffer,
            maxUnits: Int,
            startNanos: Long,
        ): Int {
            destination.write(byteArrayOf(0x0B, 0x77, next.toByte()), 0, 3)
            next++
            return 1536
        }
    }

    @Test
    fun theSinkAnswersWhatTheRouteTakes() {
        val sink = sink(Driver())
        assertTrue(sink.supportsPassthrough(ac3))
        assertFalse(sink.supportsPassthrough(ac3.copy(encoding = AudioEncoding.Dts)))
    }

    @Test
    fun wholeUnitsReachTheTrackInOrderAndTheStateSaysPassthrough() = runBlocking {
        val driver = Driver()
        val sink = sink(driver)
        sink.openPassthrough(ac3, Units())
        assertEquals(AudioOutputMode.Passthrough, sink.outputState?.mode)
        assertEquals("ac3", sink.outputState?.codec)
        sink.start()
        while (driver.written.size < 10) Thread.sleep(2)
        sink.setPaused(true)
        val labels = driver.written.map { it[2].toInt() }
        assertEquals(labels.indices.toList(), labels, "whole units, in order")
        assertTrue(driver.written.all { it.size == 3 && it[0] == 0x0B.toByte() })
        sink.close()
        assertEquals("release", driver.calls.last())
    }

    @Test
    fun stopFlushesTheTrackAndCloseReleasesIt() = runBlocking {
        val driver = Driver()
        val sink = sink(driver)
        sink.openPassthrough(ac3, Units())
        sink.start()
        sink.stop()
        assertTrue("flush" in driver.calls, "a stop discards what the receiver holds: ${driver.calls}")
        sink.setDeviceGain(0.5f)
        assertTrue("volume 0.5" in driver.calls)
        sink.close()
        sink.close()
        assertEquals(1, driver.calls.count { it == "release" }, "released once")
        assertEquals(null, sink.outputState)
    }

    @Test
    fun aSecondOpenIsRefused() = runBlocking {
        val sink = sink(Driver())
        sink.openPassthrough(ac3, Units())
        assertFailsWith<IllegalStateException> { sink.openPassthrough(ac3, Units()) }
        sink.close()
    }

    /**
     * A track of [capacity] bytes that plays nothing before it is full, as Android starts one, and
     * then plays at the pace of [now]. Each unit is 100 bytes and 1536 frames.
     */
    private class PacedDriver(private val capacity: Int) : EncodedTrackDriver {
        val taken = java.io.ByteArrayOutputStream()
        val calls = ConcurrentLinkedQueue<String>()
        private var paused = true
        private var playing = false
        @Volatile var playedBytes = 0
        @Volatile var dies = false
        @Volatile var released = false
        private val room = Object()

        override fun onWriterThreadStart() = Unit
        override fun play() = synchronized(room) { paused = false }
        override fun pause() = synchronized(room) { paused = true; calls += "pause"; room.notifyAll() }
        override fun stop() { calls += "stop" }
        override fun flush() = synchronized(room) { calls += "flush"; playedBytes = taken.size() }
        override fun release() { released = true }
        override fun setVolume(gain: Float) = Unit

        /** Plays [bytes] more of what is held, once the track has started. */
        fun hear(bytes: Int) = synchronized(room) {
            if (playing) playedBytes = minOf(playedBytes + bytes, taken.size())
            room.notifyAll()
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int): Int = synchronized(room) {
            var written = 0
            while (written < length && !paused) {
                if (dies) return -6
                val free = capacity - (taken.size() - playedBytes)
                if (free <= 0) {
                    playing = true
                    room.wait(5)
                    continue
                }
                val now = minOf(free, length - written)
                taken.write(bytes, offset + written, now)
                written += now
                if (taken.size() - playedBytes >= capacity) playing = true
            }
            written
        }

        override fun playbackHeadPosition(): Int {
            check(!released) { "the head of a released track was read" }
            return playedBytes / 100 * 1536
        }
        override fun timestamp(): DriverTimestamp? = null
    }

    /** Units of 100 bytes, each filled with its own number, and the start time each was given. */
    private class NumberedUnits(private val last: Int = Int.MAX_VALUE) : EncodedRenderCallback {
        @Volatile var next = 0
        val starts = ConcurrentLinkedQueue<Long>()
        override fun onRender(
            destination: io.github.yuroyami.kiteplayer.spi.EncodedSinkBuffer,
            maxUnits: Int,
            startNanos: Long,
        ): Int {
            if (next >= last) return 0
            starts += startNanos
            destination.write(ByteArray(100) { next.toByte() }, 0, 100)
            next++
            return 1536
        }
    }

    private fun paced(driver: PacedDriver, probe: AudioOutputProbe? = null, takes: (EncodedAudioFormat) -> Boolean = { true }) =
        AudioTrackSink(
            driverFactory = { _: AudioFormat, _: AudioContent -> error("no PCM track in this test") },
            clock = Clock,
            routeGaps = HashMap(),
            probe = probe,
            encodedFactory = { _, _ -> driver },
            passthroughCheck = takes,
        )

    private fun waitFor(what: String, condition: () -> Boolean) {
        val until = System.nanoTime() + 5_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < until) { "waited in vain for $what" }
            Thread.sleep(2)
        }
    }

    /** The pause meets the write of the third unit half way, and the resume finishes that unit (#1163). */
    @Test
    fun aPauseInTheMiddleOfAUnitKeepsTheRestOfIt() = runBlocking {
        val driver = PacedDriver(capacity = 250)
        val sink = paced(driver)
        sink.openPassthrough(ac3, NumberedUnits())
        sink.start()
        waitFor("a full track") { driver.taken.size() == 250 }
        sink.setPaused(true)
        assertEquals(2L * 1536 * 1_000_000_000L / 48_000, sink.latencyNanos(), "only whole units count")
        sink.setPaused(false)
        waitFor("more units") { driver.hear(50); driver.taken.size() >= 600 }
        sink.close()
        val bytes = driver.taken.toByteArray()
        for (i in bytes.indices) assertEquals((i / 100).toByte(), bytes[i], "byte $i is of unit ${i / 100}")
    }

    /** Nothing dates the sound before the track plays, so the engine's clock waits for it (#1156). */
    @Test
    fun unitsWrittenBeforeTheTrackPlaysHaveNoStartTime() = runBlocking {
        val driver = PacedDriver(capacity = 500)
        val sink = paced(driver)
        val units = NumberedUnits()
        sink.openPassthrough(ac3, units)
        sink.start()
        waitFor("a full track") { driver.taken.size() == 500 }
        assertTrue(units.starts.all { it == EncodedRenderCallback.NOT_STARTED }, "${units.starts}")
        waitFor("sound") { driver.hear(100); units.next > 8 }
        assertTrue(units.starts.last() < 1_000_000_000L, "a start time once the sound is heard: ${units.starts}")
        sink.close()
    }

    /** Three seconds queued play to their end (#1156). */
    @Test
    fun aDrainWaitsForEverythingTheTrackHolds() = runBlocking {
        val driver = PacedDriver(capacity = 9_400)
        val sink = paced(driver)
        sink.openPassthrough(ac3, NumberedUnits(last = 94))
        sink.start()
        waitFor("a full track") { driver.taken.size() == 9_400 }
        waitFor("the start") { driver.hear(100); driver.playedBytes > 0 }
        val listener = Thread {
            while (!driver.released && driver.playedBytes < 9_400) {
                Thread.sleep(16)
                driver.hear(50)
            }
        }.also { it.start() }
        sink.drain()
        assertEquals(9_400, driver.playedBytes, "every byte was heard")
        assertFalse("flush" in driver.calls)
        sink.close()
        listener.join()
    }

    /** A track that never plays holds the drain only for what it has queued and half a second (#1156). */
    @Test
    fun aDrainOfATrackThatStandsStillEndsAndACancelEndsItSooner() = runBlocking {
        val driver = PacedDriver(capacity = 10_000)
        val sink = paced(driver)
        sink.openPassthrough(ac3, NumberedUnits(last = 3))
        sink.start()
        waitFor("three units") { driver.taken.size() == 300 }
        val started = System.nanoTime()
        val cancelled = withTimeoutOrNull(50) { sink.drain() }
        val took = (System.nanoTime() - started) / 1_000_000
        assertEquals(null, cancelled)
        assertTrue(took < 400, "the cancel ended the drain after $took ms (#1195)")
        kotlinx.coroutines.withTimeout(10_000) { sink.drain() }
        sink.close()
    }

    /** The buffer holds a quarter of a second at the rate of the stream, and never more than at the peak (#1156). */
    @Test
    fun theTrackBufferFollowsTheBitRateOfTheStream() {
        fun bytes(encoding: AudioEncoding, kbps: Int) = trackBufferBytes(EncodedAudioFormat(encoding, 48_000, 6, "x", kbps * 1000L))
        assertEquals(28_000, bytes(AudioEncoding.Ac3, 448), "half a second of AC-3")
        assertEquals(12_000, bytes(AudioEncoding.EAc3, 384))
        assertEquals(192_000, bytes(AudioEncoding.EAc3, 0), "the peak for a stream that states no rate")
        assertEquals(192_000, bytes(AudioEncoding.EAc3Joc, 100_000))
        assertEquals(187_500, bytes(AudioEncoding.DtsHd, 3_000), "twice the average of a lossless stream")
    }

    private class RouteProbe : AudioOutputProbe {
        var watcher: (() -> Unit)? = null
        override fun routeChannelCount(): Int? = 2
        override fun spatializes(sampleRate: Int, channels: Int, channelMask: Int, content: AudioContent): Boolean = false
        override fun watch(onChange: () -> Unit): () -> Unit {
            watcher = onChange
            return { watcher = null }
        }
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.nextRequest(sink: AudioTrackSink, act: () -> Unit): AudioSinkEvent.FormatChangeRequested? {
        val event = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(2_000) { sink.events.first { it is AudioSinkEvent.FormatChangeRequested } }
        }
        act()
        return event.await() as AudioSinkEvent.FormatChangeRequested?
    }

    /** The receiver was turned off, so the track refuses the next write (#1148). */
    @Test
    fun aTrackThatDiesAsksForAnotherOutput() = runBlocking {
        val driver = PacedDriver(capacity = 300)
        val sink = paced(driver)
        sink.openPassthrough(ac3, NumberedUnits())
        sink.start()
        waitFor("a full track") { driver.taken.size() == 300 }
        val asked = nextRequest(sink) { driver.dies = true }
        assertEquals(true, asked?.replace, "$asked")
        assertTrue("-6" in asked!!.detail)
        sink.close()
    }

    /** A receiver that comes or leaves changes what the route takes (#1148). */
    @Test
    fun aRouteThatTakesOtherFormatsAsksForAnotherOutput() = runBlocking {
        var takes = true
        val probe = RouteProbe()
        val sink = paced(PacedDriver(capacity = 300), probe) { takes }
        assertTrue(sink.supportsPassthrough(ac3))
        sink.openPassthrough(ac3, NumberedUnits())
        assertEquals(null, withTimeoutOrNull(100) { nextRequest(sink) { probe.watcher!!() } }, "nothing changed")
        assertEquals(true, nextRequest(sink) { takes = false; probe.watcher!!() }?.replace)
        sink.close()

        val pcm = AudioTrackSink(
            driverFactory = { _: AudioFormat, _: AudioContent -> SilentDriver() },
            clock = Clock, routeGaps = HashMap(), probe = probe,
            encodedFactory = { _, _ -> error("not opened here") }, passthroughCheck = { takes },
        )
        assertFalse(pcm.supportsPassthrough(ac3))
        pcm.open(AudioFormat(48_000, 2, io.github.yuroyami.kiteplayer.spi.SampleFormat.F32)) { _, _, _ -> 0 }
        val back = nextRequest(pcm) { takes = true; probe.watcher!!() }
        assertEquals(false, back?.replace, "$back")
        pcm.close()
    }

    private class SilentDriver : AudioTrackDriver {
        override val bufferSizeInFrames: Int = 2048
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

    /** The sink closes while the platform opens the track (#1195). */
    @Test
    fun aCloseDuringTheOpenReleasesTheTrack() = runBlocking {
        val driver = PacedDriver(capacity = 300)
        lateinit var sink: AudioTrackSink
        sink = AudioTrackSink(
            driverFactory = { _: AudioFormat, _: AudioContent -> error("no PCM track in this test") },
            clock = Clock, routeGaps = HashMap(), probe = null,
            encodedFactory = { _, _ -> sink.close(); driver }, passthroughCheck = { true },
        )
        assertFailsWith<IllegalStateException> { sink.openPassthrough(ac3, NumberedUnits()) }
        assertTrue(driver.released)
    }

    /** The app shows the delay while the player closes (#1195). */
    @Test
    fun theLatencyOfATrackThatClosesIsNeverReadFromAReleasedOne() = runBlocking {
        repeat(50) {
            val driver = PacedDriver(capacity = 300)
            val sink = paced(driver)
            sink.openPassthrough(ac3, NumberedUnits())
            sink.start()
            var failure: Throwable? = null
            val reader = Thread { runCatching { repeat(2_000) { sink.latencyNanos() } }.onFailure { failure = it } }
            reader.start()
            sink.close()
            reader.join()
            assertEquals(null, failure)
        }
    }
}
