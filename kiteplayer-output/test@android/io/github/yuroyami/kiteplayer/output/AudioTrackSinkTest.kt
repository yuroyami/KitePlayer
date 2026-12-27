package io.github.yuroyami.kiteplayer.output

import android.media.AudioAttributes
import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.AudioPurpose
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioRenderCallback
import io.github.yuroyami.kiteplayer.spi.AudioSinkBuffer
import io.github.yuroyami.kiteplayer.spi.AudioSinkEvent
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The fake side of the [AudioTrackDriver] seam. Every android.media behaviour the sink relies on
 * is scriptable here, and the two invariants the production ordering must never break are
 * RECORDED rather than asserted, so a test chooses loud failure: any driver entry after
 * [release] lands in [postReleaseCalls], and a blocking write is unblocked only by [pause] or
 * [stop], exactly like the platform.
 */
private class FakeAudioTrackDriver(
    override val bufferSizeInFrames: Int = 2048,
    override val sessionId: Int = 1,
) : AudioTrackDriver {

    val calls = mutableListOf<String>()
    val postReleaseCalls = mutableListOf<String>()
    var released = false
        private set

    /** Floats actually handed over, in write order, for tail-silence assertions. */
    val writtenFloats = mutableListOf<Float>()

    /** Next write results; empty means "write everything you were given". */
    val writeResults = ArrayDeque<Int>()

    /** When set, write blocks until pause/stop; models WRITE_BLOCKING against a full buffer. */
    @Volatile var blockWrites = false

    /** When >= 0, writes from that call index on block like [blockWrites]. */
    @Volatile var blockFromWriteCall = -1

    /** When > 0, an interrupted blocked write returns this short POSITIVE count instead of 0. */
    @Volatile var interruptWriteResult = 0
    private var writeCalls = 0
    private val writeGate = Object()
    @Volatile private var interrupted = false
    val writeEntered = CountDownLatch(1)

    var timestampAnswer: DriverTimestamp? = null
    var headAnswer = 0

    override fun onWriterThreadStart() { record("threadStart") }

    private fun record(name: String) {
        synchronized(calls) {
            if (released) postReleaseCalls += name
            calls += name
        }
    }

    override fun play() = record("play")
    override fun pause() {
        record("pause")
        synchronized(writeGate) { interrupted = true; writeGate.notifyAll() }
    }
    override fun stop() {
        record("stop")
        synchronized(writeGate) { interrupted = true; writeGate.notifyAll() }
    }
    override fun flush() = record("flush")
    override fun release() {
        record("release")
        released = true
    }

    /** Every volume the sink set, in order. Kept out of [calls], whose order the lifecycle cases pin. */
    val volumes = mutableListOf<Float>()

    override fun setVolume(gain: Float) {
        synchronized(calls) {
            if (released) postReleaseCalls += "setVolume"
            volumes += gain
        }
    }

    override fun write(source: FloatArray, offsetFloats: Int, sizeFloats: Int): Int {
        record("write")
        writeEntered.countDown()
        val call = writeCalls++
        if (blockWrites || (blockFromWriteCall in 0..call)) {
            synchronized(writeGate) {
                while (!interrupted) writeGate.wait()
            }
            /* The platform returns what it wrote before the interrupt: zero is legal, and so
             * is a short POSITIVE count. */
            if (interruptWriteResult > 0) {
                val take = interruptWriteResult.coerceAtMost(sizeFloats)
                synchronized(writtenFloats) {
                    for (i in 0 until take) writtenFloats += source[offsetFloats + i]
                }
                return take
            }
            return 0
        }
        val n = synchronized(writeResults) {
            if (writeResults.isEmpty()) sizeFloats else writeResults.removeFirst()
        }
        val take = n.coerceAtMost(sizeFloats)
        if (take > 0) {
            synchronized(writtenFloats) {
                for (i in 0 until take) writtenFloats += source[offsetFloats + i]
            }
        }
        return n
    }

    /** How many threads are inside [timestamp] now, and the most there ever were at once. */
    private val insideTimestamp = AtomicInteger()
    val mostInsideTimestamp = AtomicInteger()

    /** Holds each [timestamp] call this long, so two overlapping callers would meet inside it. */
    @Volatile var timestampHoldMillis = 0L

    override fun timestamp(): DriverTimestamp? {
        mostInsideTimestamp.accumulateAndGet(insideTimestamp.incrementAndGet(), ::maxOf)
        try {
            if (timestampHoldMillis > 0) Thread.sleep(timestampHoldMillis)
            return timestampAnswer
        } finally {
            insideTimestamp.decrementAndGet()
        }
    }
    override fun playbackHeadPosition(): Int = headAnswer
}

private class FixedClock(var now: Long = 0L) : MonotonicClock {
    override fun nanos(): Long = now
}

private fun sink(driver: FakeAudioTrackDriver, clock: MonotonicClock = FixedClock()) =
    AudioTrackSink({ _, _ -> driver }, clock)

private val stereo48k = AudioFormat(48_000, 2, SampleFormat.F32)

/** A callback returning full blocks of a marker value, counting invocations. */
private class FullBlockCallback(private val marker: Float = 0.5f) : AudioRenderCallback {
    val invocations = AtomicInteger()
    val deadlines = mutableListOf<Long>()
    val buffers = mutableListOf<AudioSinkBuffer>()
    @Volatile var framesSeen = 0
    override fun onRender(destination: AudioSinkBuffer, frames: Int, deadlineNanos: Long): Int {
        invocations.incrementAndGet()
        synchronized(deadlines) { deadlines += deadlineNanos }
        synchronized(buffers) { buffers += destination }
        framesSeen = frames
        val block = FloatArray(frames * destination.format.channels) { marker }
        destination.writeInterleaved(block, 0, 0, frames)
        return frames
    }
}

class AudioTrackSinkTest {

    @Test
    fun `open negotiates mono or stereo and fails invalid requests before device creation`() = runBlocking {
        var factoryCalls = 0
        val s = AudioTrackSink({ _, _ -> factoryCalls++; FakeAudioTrackDriver() }, FixedClock())
        assertFailsWith<IllegalArgumentException> {
            s.open(AudioFormat(0, 2, SampleFormat.F32)) { _, _, _ -> 0 }
        }
        assertFailsWith<IllegalArgumentException> {
            s.open(AudioFormat(48_000, 0, SampleFormat.F32)) { _, _, _ -> 0 }
        }
        assertEquals(0, factoryCalls, "an invalid request must fail BEFORE device creation")
        val mono = s.open(AudioFormat(48_000, 1, SampleFormat.F32)) { _, _, _ -> 0 }
        assertEquals(1, mono.channels)
        assertEquals(48_000, mono.sampleRate)
        assertEquals(SampleFormat.F32, mono.sampleFormat)
        s.close()
        val s2 = sink(FakeAudioTrackDriver())
        val surround = s2.open(AudioFormat(44_100, 6, SampleFormat.F32)) { _, _, _ -> 0 }
        assertEquals(6, surround.channels, "5.1 passes through; only unmapped counts fall to stereo")
        s2.close()
    }

    @Test
    fun `failed open releases the partially created driver and leaves no writer`() = runBlocking {
        val driver = FakeAudioTrackDriver(bufferSizeInFrames = 0)
        val s = sink(driver)
        assertFailsWith<IllegalStateException> { s.open(stereo48k) { _, _, _ -> 0 } }
        assertTrue(driver.released, "the partial driver must be released")
        s.close()
    }

    @Test
    fun `callback buffer and block size are preallocated and identical across ten thousand loops`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        val s = sink(driver)
        val callback = FullBlockCallback()
        s.open(stereo48k, callback)
        s.start()
        while (callback.invocations.get() < 10_000) Thread.sleep(1)
        s.stop()
        assertEquals(minOf(2048, 512), callback.framesSeen, "block is exactly min(deviceBufferFrames, 512)")
        val distinct = synchronized(callback.buffers) { callback.buffers.toSet() }
        assertEquals(1, distinct.size, "one preallocated buffer adapter, never a per-loop allocation")
        s.close()
    }

    @Test
    fun `a short callback return gets its tail silenced by the sink`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        val s = sink(driver)
        val stopAfterFirst = CountDownLatch(1)
        s.open(stereo48k) { destination, frames, _ ->
            val half = frames / 2
            val block = FloatArray(half * 2) { 1f }
            destination.writeInterleaved(block, 0, 0, half)
            stopAfterFirst.countDown()
            half
        }
        s.start()
        assertTrue(stopAfterFirst.await(5, TimeUnit.SECONDS))
        s.stop()
        val floats = synchronized(driver.writtenFloats) { driver.writtenFloats.toList() }
        assertTrue(floats.size >= 512 * 2, "the FULL block reaches the device, tail included")
        val firstBlock = floats.take(512 * 2)
        assertTrue(firstBlock.take(256 * 2).all { it == 1f }, "the written half is the callback's")
        assertTrue(firstBlock.drop(256 * 2).all { it == 0f }, "the tail is silence, written by the sink")
        s.close()
    }

    @Test
    fun `partial writes loop until the block is fully submitted and count it once`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        val totalFloats = 512 * 2
        driver.writeResults.addAll(listOf(100, 300, totalFloats - 400))
        val s = sink(driver)
        val callback = FullBlockCallback()
        s.open(stereo48k, callback)
        s.start()
        while (callback.invocations.get() < 2) Thread.sleep(1)
        s.stop()
        val floats = synchronized(driver.writtenFloats) { driver.writtenFloats.size }
        assertTrue(floats >= totalFloats, "three partial writes must still deliver the whole block")
        s.close()
    }


    @Test
    fun `a pause interrupting a blocking write counts only the frames actually written`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        /* First write hands over 100 floats, the second blocks until pause interrupts it. */
        driver.writeResults.add(100)
        driver.blockFromWriteCall = 1
        val s = sink(driver)
        s.open(stereo48k, FullBlockCallback())
        s.start()
        driver.writeEntered.await()
        while (synchronized(driver.calls) { driver.calls.count { it == "write" } } < 2) Thread.sleep(1)
        s.setPaused(true)
        /* 100 floats stereo is 50 frames; the old arithmetic claimed the whole 512-frame block.
         * Latency against a zero head position exposes the count directly. */
        driver.timestampAnswer = null
        driver.headAnswer = 0
        val latency = s.latencyNanos()
        val fiftyFrames = AudioTrackSink.framesToNanos(50, 48_000)
        val wholeBlock = AudioTrackSink.framesToNanos(512, 48_000)
        assertEquals(fiftyFrames, latency, "an interrupted block must count its written part, not $wholeBlock")
        s.close()
    }

    @Test
    fun `a duplicate resume never starts a second writer thread`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        val s = sink(driver)
        s.open(stereo48k, FullBlockCallback())
        s.start()
        driver.writeEntered.await()
        s.setPaused(false) /* resume while already running: the duplicate */
        s.setPaused(false)
        Thread.sleep(20)
        val starts = synchronized(driver.calls) { driver.calls.count { it == "threadStart" } }
        assertEquals(1, starts, "a duplicate resume must not create a second writer over the same buffer")
        s.close()
    }

    @Test
    fun `after a device failure the next start reopens the device and plays again`() = runBlocking {
        var opens = 0
        val drivers = mutableListOf<FakeAudioTrackDriver>()
        val factory = AudioTrackDriverFactory { _, _ ->
            opens++
            FakeAudioTrackDriver().also { drivers += it }
        }
        val s = AudioTrackSink(factory, FixedClock())
        s.open(stereo48k, FullBlockCallback())
        drivers.single().writeResults.add(0) /* first block dies */
        /* Subscribe BEFORE starting: no replay on the event flow, and the failure fires on the
         * writer's first block (the standing rule of this suite). */
        val lost = async { s.events.first { it is AudioSinkEvent.DeviceLost } }
        yield()
        s.start()
        withTimeout(5_000) { lost.await() }

        s.start() /* the recovery arm */
        withTimeout(5_000) {
            while (drivers.size < 2 || synchronized(drivers[1].calls) { drivers[1].calls.none { it == "write" } }) {
                Thread.sleep(1)
            }
        }
        assertEquals(2, opens, "recovery must open a fresh device, the dead one is released")
        assertTrue(
            synchronized(drivers[0].calls) { drivers[0].calls.contains("release") },
            "the dead device must be released",
        )
        s.close()
    }

    /**
     * A reopen that throws after a device failure leaves the sink with no device, not the one it
     * released a moment before (#665). Pause, stop and close then called the released track, which
     * the platform answers with IllegalStateException.
     */
    @Test
    fun `a refused reopen after a device failure leaves nothing that pause stop or close calls`() = runBlocking {
        val drivers = mutableListOf<FakeAudioTrackDriver>()
        val factory = AudioTrackDriverFactory { _, _ ->
            if (drivers.isNotEmpty()) throw IllegalStateException("the audio service is still coming back")
            FakeAudioTrackDriver().also { drivers += it }
        }
        val s = AudioTrackSink(factory, FixedClock())
        s.open(stereo48k, FullBlockCallback())
        drivers.single().writeResults.add(0) /* first block dies */
        val lost = async { s.events.first { it is AudioSinkEvent.DeviceLost } }
        yield()
        s.start()
        withTimeout(5_000) { lost.await() }

        assertFailsWith<IllegalStateException> { s.start() }
        s.setPaused(true)
        s.stop()
        s.close()
        assertEquals(emptyList(), drivers.single().postReleaseCalls, "the released track was called again")
    }

    @Test
    fun `each open and a recovery declare the content the engine set before it`() = runBlocking {
        val declared = mutableListOf<AudioContent>()
        val drivers = mutableListOf<FakeAudioTrackDriver>()
        val s = AudioTrackSink({ _, sound -> declared += sound.content; FakeAudioTrackDriver().also { drivers += it } }, FixedClock())
        s.setContent(AudioContent.Speech)
        s.open(stereo48k, FullBlockCallback())
        drivers.single().writeResults.add(0) /* first block dies, so the next start reopens */
        val lost = async { s.events.first { it is AudioSinkEvent.DeviceLost } }
        yield()
        s.start()
        withTimeout(5_000) { lost.await() }
        s.start()
        s.close()

        val next = AudioTrackSink({ _, sound -> declared += sound.content; FakeAudioTrackDriver() }, FixedClock())
        next.setContent(AudioContent.Music)
        next.open(stereo48k, FullBlockCallback())
        next.close()
        assertEquals(listOf(AudioContent.Speech, AudioContent.Speech, AudioContent.Music), declared)
    }

    @Test
    fun `the device gain reaches the open track and every track opened after it`() = runBlocking {
        val drivers = mutableListOf<FakeAudioTrackDriver>()
        val s = AudioTrackSink({ _, _ -> FakeAudioTrackDriver().also { drivers += it } }, FixedClock())
        assertTrue(s.setDeviceGain(0.25f), "this sink applies the gain after the track's buffer")
        s.open(stereo48k, FullBlockCallback())
        s.setDeviceGain(0.5f)
        drivers.single().writeResults.add(0) /* first block dies, so the next start reopens */
        val lost = async { s.events.first { it is AudioSinkEvent.DeviceLost } }
        yield()
        s.start()
        withTimeout(5_000) { lost.await() }
        s.start()
        assertFailsWith<IllegalArgumentException> { s.setDeviceGain(1.5f) }
        s.close()

        assertEquals(listOf(0.25f, 0.5f), drivers[0].volumes, "a gain set before open applies at open, a later one at once")
        assertEquals(listOf(0.5f), drivers[1].volumes, "a recovered track starts at the last gain")
        assertTrue(drivers.all { it.postReleaseCalls.isEmpty() }, "no gain reaches a released track")
    }

    @Test
    fun `music speech and film map to the platform content types`() {
        assertEquals(AudioAttributes.CONTENT_TYPE_MUSIC, contentType(AudioContent.Music))
        assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, contentType(AudioContent.Speech))
        assertEquals(AudioAttributes.CONTENT_TYPE_MOVIE, contentType(AudioContent.Movie))
    }

    // The usage decides the volume that the keys change, and the earpiece (#1808).
    @Test
    fun eachPurposeOpensATrackWithItsUsage() = runBlocking {
        val usages = mapOf(
            AudioPurpose.Media to AudioAttributes.USAGE_MEDIA,
            AudioPurpose.Alarm to AudioAttributes.USAGE_ALARM,
            AudioPurpose.Notification to AudioAttributes.USAGE_NOTIFICATION,
            AudioPurpose.VoiceMessage to AudioAttributes.USAGE_MEDIA,
            AudioPurpose.VoiceMessageAtEar to AudioAttributes.USAGE_VOICE_COMMUNICATION,
            AudioPurpose.Game to AudioAttributes.USAGE_GAME,
            AudioPurpose.Navigation to AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
        )
        assertEquals(AudioPurpose.entries.toSet(), usages.keys)
        for ((purpose, usage) in usages) {
            val opened = mutableListOf<TrackSound>()
            val s = AudioTrackSink({ _, sound -> opened += sound; FakeAudioTrackDriver() }, FixedClock())
            s.setContent(AudioContent.Music)
            s.setPurpose(purpose)
            s.open(stereo48k, FullBlockCallback())
            s.close()
            assertEquals(usage, opened.single().usage, "$purpose")
        }
        assertEquals(AudioAttributes.CONTENT_TYPE_MUSIC, TrackSound(AudioContent.Music, AudioPurpose.Game).contentType)
        assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, TrackSound(AudioContent.Music, AudioPurpose.VoiceMessageAtEar).contentType)
        assertEquals(AudioAttributes.CONTENT_TYPE_SONIFICATION, TrackSound(AudioContent.Music, AudioPurpose.Alarm).contentType)
    }

    @Test
    fun `the timestamp frame position wrap-extends exactly like the head`() {
        val state = AudioTrackSink.WrapState()
        assertEquals(0xFFFF_FF00L, AudioTrackSink.extendTimestampFrames(0xFFFF_FF00L, state))
        /* The counter wraps: a small raw after a huge one is the next epoch. */
        assertEquals(0x1_0000_0100L, AudioTrackSink.extendTimestampFrames(0x100L, state))
        assertEquals(0x1_0000_0200L, AudioTrackSink.extendTimestampFrames(0x200L, state))
        /* A genuinely 64-bit position passes through untouched. */
        val big = AudioTrackSink.WrapState()
        assertEquals(0x2_0000_0000L, AudioTrackSink.extendTimestampFrames(0x2_0000_0000L, big))
    }

    @Test
    fun `multichannel counts the platform has masks for pass through and others fall to stereo`() = runBlocking {
        for ((requested, expected) in listOf(1 to 1, 2 to 2, 6 to 6, 8 to 8, 3 to 2, 5 to 2, 7 to 2, 12 to 2)) {
            val s = sink(FakeAudioTrackDriver())
            val accepted = s.open(AudioFormat(48_000, requested, SampleFormat.F32), FullBlockCallback())
            assertEquals(expected, accepted.channels, "requested $requested channels")
            s.close()
        }
    }

    @Test
    fun `a zero write with the writer live is a device failure, not a busy loop`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        driver.writeResults.add(0)
        val s = sink(driver)
        val callback = FullBlockCallback()
        s.open(stereo48k, callback)
        val event = AtomicReference<AudioSinkEvent?>()
        /* Subscribe BEFORE starting: the flow has no replay, and the failure fires on the
         * writer's first block. */
        val collector = async { s.events.first() }
        yield() /* single-threaded runBlocking: let the collector actually subscribe first */
        s.start()
        withTimeout(5_000) {
            event.set(collector.await())
        }
        assertTrue(event.get() is AudioSinkEvent.DeviceLost, "zero write must surface as DeviceLost")
        val writesAfterFailure = synchronized(driver.calls) { driver.calls.count { it == "write" } }
        assertTrue(writesAfterFailure <= 2, "the writer must exit, never spin on a dead device")
        s.close()
    }

    @Test
    fun `the accepted format names the channel layout the device was opened with`() = runBlocking {
        // The accepted format carried no channelLayoutMask, so the
        // ChannelMixer's targetLayout was always null on Android and neither the equal-count
        // reorder nor the surround fold could ever engage on the one platform with real 5.1 and
        // 7.1 devices. The driver mapping for these counts existed all along.
        suspend fun acceptedMask(channels: Int): Long? {
            val s = sink(FakeAudioTrackDriver())
            val format = s.open(AudioFormat(48_000, channels, SampleFormat.F32), FullBlockCallback())
            val mask = format.channelLayoutMask
            s.close()
            return mask
        }
        assertEquals(0x4L, acceptedMask(1), "mono must name the front-centre layout")
        assertEquals(0x3L, acceptedMask(2), "stereo must name FL FR")
        assertEquals(0x3FL, acceptedMask(6), "six channels must name 5.1 with back surrounds")
        assertEquals(0x63FL, acceptedMask(8), "eight channels must name 7.1")
    }

    @Test
    fun `a pre-pause device timestamp cannot anchor the clock after resume`() = runBlocking {
        // Legacy HALs answer the first post-resume getTimestamp with the CACHED
        // pre-pause reading. Every admission check passes it (the monotone comparisons accept an
        // unchanged reading), so a pause of N seconds mis-anchored the master clock by up to N.
        val driver = FakeAudioTrackDriver()
        val clock = FixedClock(1_000_000L)
        val s = sink(driver, clock)
        val callback = FullBlockCallback()
        s.open(stereo48k, callback)
        driver.timestampAnswer = DriverTimestamp(framePosition = 0, nanoTime = 500_000L)
        s.start()
        while (callback.invocations.get() < 1) Thread.sleep(1)
        s.setPaused(true)

        // The pause lasts until 2ms on the injected clock; the driver still parrots the old reading.
        clock.now = 2_000_000L
        s.setPaused(false)
        val before = callback.invocations.get()
        while (callback.invocations.get() < before + 2) Thread.sleep(1)
        assertEquals(
            "head",
            s.observedDeadlineSource,
            "a pre-pause timestamp anchored the resumed clock",
        )

        // A reading taken after the resume instant is trusted again.
        driver.timestampAnswer = DriverTimestamp(framePosition = 0, nanoTime = 2_500_000L)
        var tries = 0
        while (s.observedDeadlineSource != "timestamp" && tries++ < 5_000) Thread.sleep(1)
        assertEquals(
            "timestamp",
            s.observedDeadlineSource,
            "a fresh post-resume timestamp must be accepted, or the clock never re-anchors",
        )
        s.stop()
        s.close()
    }

    @Test
    fun `the deadline prefers a valid timestamp and uses the exact formula`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        driver.timestampAnswer = DriverTimestamp(framePosition = 0, nanoTime = 1_000_000L)
        val s = sink(driver)
        val callback = FullBlockCallback()
        s.open(stereo48k, callback)
        s.start()
        while (callback.invocations.get() < 1) Thread.sleep(1)
        s.stop()
        val first = synchronized(callback.deadlines) { callback.deadlines.first() }
        val expected = AudioTrackSink.timestampDeadline(
            timestampNanos = 1_000_000L,
            timestampFrames = 0,
            submittedFrames = 0,
            requestedFrames = 512,
            sampleRate = 48_000,
        )
        assertEquals(expected, first)
        assertEquals("timestamp", s.observedDeadlineSource)
        s.close()
    }

    @Test
    fun `a timestamp ahead of submitted data is rejected and the head fallback answers`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        driver.timestampAnswer = DriverTimestamp(framePosition = 999_999, nanoTime = 5L)
        driver.headAnswer = 0
        val clock = FixedClock(7_000_000L)
        val s = sink(driver, clock)
        val callback = FullBlockCallback()
        s.open(stereo48k, callback)
        s.start()
        while (callback.invocations.get() < 1) Thread.sleep(1)
        s.stop()
        val first = synchronized(callback.deadlines) { callback.deadlines.first() }
        val expected = 7_000_000L + AudioTrackSink.framesToNanos(512, 48_000)
        assertEquals(expected, first, "the fallback is queued frames on the injected clock")
        assertEquals("head", s.observedDeadlineSource)
        s.close()
    }

    @Test
    fun `latency clamps at zero when the reported position passes submitted data`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        val s = sink(driver)
        s.open(stereo48k, FullBlockCallback())
        driver.headAnswer = 10_000 /* nothing submitted yet, played is ahead: clamp */
        assertEquals(0, s.latencyNanos())
        s.close()
    }

    @Test
    fun `pause joins without flushing and resume starts one new writer`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        val s = sink(driver)
        val callback = FullBlockCallback()
        s.open(stereo48k, callback)
        s.start()
        while (callback.invocations.get() < 1) Thread.sleep(1)
        assertTrue(s.setPaused(true))
        val flushesAtPause = synchronized(driver.calls) { driver.calls.count { it == "flush" } }
        assertEquals(0, flushesAtPause, "pause discards nothing")
        val before = callback.invocations.get()
        assertTrue(s.setPaused(false))
        while (callback.invocations.get() <= before) Thread.sleep(1)
        s.stop()
        s.close()
    }

    // The writer reads a timestamp for every block while the actor reads one for the stats, through
    // the driver's one scratch holder (#261).
    @Test
    fun `the writer and a latency reader never read the driver timestamp at once`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        driver.timestampAnswer = DriverTimestamp(framePosition = 0L, nanoTime = 1L)
        driver.timestampHoldMillis = 1
        val s = sink(driver)
        s.open(stereo48k, FullBlockCallback())
        s.start()
        assertTrue(driver.writeEntered.await(5, TimeUnit.SECONDS), "the writer must be writing")
        repeat(200) { s.latencyNanos() }
        s.stop()
        s.close()
        assertEquals(1, driver.mostInsideTimestamp.get(), "two threads read the driver's timestamp at once")
    }

    // A track that stops pulling at the end leaves the writer blocked in write. The engine bounds
    // the drain with a coroutine timeout, which a blocking join could never let fire (#222).
    @Test
    fun `a drain whose writer is blocked ends at the caller's timeout and releases the writer`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        driver.blockWrites = true
        val s = sink(driver)
        s.open(stereo48k, FullBlockCallback())
        s.start()
        assertTrue(driver.writeEntered.await(5, TimeUnit.SECONDS), "the writer must be inside a blocking write")
        val started = System.nanoTime()
        val drained = withTimeoutOrNull(300) { s.drain() }
        val tookMillis = (System.nanoTime() - started) / 1_000_000
        assertEquals(null, drained, "the drain cannot finish while the track pulls nothing")
        assertTrue(tookMillis < 2_000, "the drain must end at the timeout, took $tookMillis ms")
        assertTrue(synchronized(driver.calls) { "pause" in driver.calls }, "the blocked write is released")
        s.close()
        assertEquals(emptyList(), synchronized(driver.calls) { driver.postReleaseCalls.toList() })
    }

    @Test
    fun `stop signals, unblocks, joins, then flushes and resets the submitted count`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        driver.blockWrites = true
        val s = sink(driver)
        s.open(stereo48k, FullBlockCallback())
        s.start()
        assertTrue(driver.writeEntered.await(5, TimeUnit.SECONDS), "the writer must be inside a blocking write")
        s.stop()
        synchronized(driver.calls) {
            val pause = driver.calls.indexOf("pause")
            val flush = driver.calls.indexOf("flush")
            assertTrue(pause in 0 until flush, "flush must come after the unblock+join, never before")
        }
        assertEquals(0, s.latencyNanos(), "stop resets the submitted count")
        s.close()
    }

    @Test
    fun `drain exits on the first short return and never flushes`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        val s = sink(driver)
        val served = AtomicLong()
        s.open(stereo48k) { destination, frames, _ ->
            val n = served.getAndIncrement()
            if (n < 2) {
                destination.writeSilence(0, frames); frames
            } else {
                destination.writeSilence(0, frames); 0 /* dry: end of media */
            }
        }
        s.start()
        while (served.get() < 3) Thread.sleep(1)
        driver.headAnswer = Int.MAX_VALUE /* everything submitted has played, whatever the count */
        s.drain()
        val flushes = synchronized(driver.calls) { driver.calls.count { it == "flush" } }
        assertEquals(0, flushes, "drain plays out; it never discards")
        assertTrue(synchronized(driver.calls) { driver.calls.count { it == "stop" } } >= 1)
        s.close()
    }

    @Test
    fun `close performs the stop ordering, releases after the join, and is idempotent`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        driver.blockWrites = true
        val s = sink(driver)
        s.open(stereo48k, FullBlockCallback())
        s.start()
        assertTrue(driver.writeEntered.await(5, TimeUnit.SECONDS))
        s.close()
        s.close() /* idempotent */
        assertTrue(driver.released)
        assertEquals(
            emptyList(),
            synchronized(driver.calls) { driver.postReleaseCalls.toList() },
            "no driver call may land after release; the join precedes it",
        )
        assertEquals(1, synchronized(driver.calls) { driver.calls.count { it == "release" } })
    }

    // a short POSITIVE return is also how the platform hands a write back at an
    // interrupt, and the loop used to re-enter the blocking write without re-reading the signal.
    @Test
    fun `a short positive return at the pause signal stops the loop instead of re-entering write`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        driver.blockWrites = true
        driver.interruptWriteResult = 100
        val s = sink(driver)
        s.open(stereo48k, FullBlockCallback())
        s.start()
        driver.writeEntered.await()
        s.setPaused(true)
        val writes = synchronized(driver.calls) { driver.calls.count { it == "write" } }
        assertTrue(
            writes <= 2,
            "the signalled writer must stop at the interrupted write, not keep the device busy: $writes writes",
        )
        /* And the partial count is honest, exactly like the zero-return interrupt. */
        driver.timestampAnswer = null
        driver.headAnswer = 0
        assertEquals(AudioTrackSink.framesToNanos(50, 48_000), s.latencyNanos())
        s.close()
    }

    // The interrupted block's unwritten tail was already pulled from the ring, so
    // dropping it on resume lost up to a block of decoded audio at every pause.
    @Test
    fun `resume submits the interrupted block's remainder before pulling a new one`() = runBlocking {
        val driver = FakeAudioTrackDriver()
        driver.writeResults.add(100)
        driver.blockFromWriteCall = 1
        val s = sink(driver)
        /* Block n is stamped with the value n, so the written stream itself names its block. */
        val stamped = object : AudioRenderCallback {
            var block = 0f
            override fun onRender(destination: AudioSinkBuffer, frames: Int, deadlineNanos: Long): Int {
                val value = block++
                val samples = FloatArray(frames * 2) { value }
                destination.writeInterleaved(samples, 0, 0, frames)
                return frames
            }
        }
        s.open(stereo48k, stamped)
        s.start()
        driver.writeEntered.await()
        while (synchronized(driver.calls) { driver.calls.count { it == "write" } } < 2) Thread.sleep(1)
        s.setPaused(true)

        driver.blockFromWriteCall = -1
        s.setPaused(false)
        while (synchronized(driver.writtenFloats) { driver.writtenFloats.size } < 1224) Thread.sleep(1)
        s.setPaused(true)
        val written = synchronized(driver.writtenFloats) { driver.writtenFloats.toList() }
        assertEquals(0f, written[100], "float 100 continues block zero's remainder, not a fresh pull")
        assertEquals(0f, written[1023], "the whole first block lands before any of the second")
        assertEquals(1f, written[1024], "the second block follows the completed first")
        s.close()
    }

    @Test
    fun `negative control - releasing before the join is caught by the fake as a post-release write`() {
        val driver = FakeAudioTrackDriver()
        val writing = CountDownLatch(1)
        val t = Thread {
            writing.countDown()
            driver.write(FloatArray(64), 0, 64)
        }
        driver.blockWrites = false
        driver.writeResults.add(64)
        /* Deliberately violate the ordering the sink guarantees: release first, write after. */
        driver.release()
        t.start()
        assertTrue(writing.await(5, TimeUnit.SECONDS))
        t.join(5_000)
        if (driver.postReleaseCalls.isEmpty()) {
            fail("the fake failed to record a post-release write; the ordering tests prove nothing")
        }
    }
}
