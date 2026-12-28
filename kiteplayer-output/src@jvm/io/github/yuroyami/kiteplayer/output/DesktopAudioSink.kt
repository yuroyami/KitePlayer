package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.AudioRoute
import io.github.yuroyami.kiteplayer.LatencyQuality
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioRenderCallback
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkBuffer
import io.github.yuroyami.kiteplayer.spi.AudioSinkEvent
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onSubscription
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * The desktop JVM audio output: one `javax.sound.sampled.SourceDataLine` behind the engine's pull
 * contract.
 *
 * `SourceDataLine` is a PUSH device while the engine exposes a PULL callback that owns the audio
 * clock anchor. The adaptation is the one wrapper the `AudioSink` KDoc names for push platforms:
 * a dedicated writer thread turns "the line has room" into a pull. Each loop iteration computes
 * the deadline of the LAST frame of the block, invokes the engine's [AudioRenderCallback] into a
 * preallocated buffer, silences any tail a short return leaves (nothing above the sink zeroes it,
 * per the callback contract), packs the floats to the wire encoding, and loops `write` until the
 * block is fully submitted or a lifecycle signal lands. This is `AudioTrackSink`'s proven writer
 * machine, because the audit rows it closed apply here word for word.
 *
 * The sink keeps the engine's channel count when the line takes it, and answers a count above two
 * that the line refuses with stereo, which the engine's mixer then produces. It never converts:
 * mixing and resampling stay in the engine.
 * The one thing it does do is the packing the SPI explicitly allows, F32 to 16-bit signed
 * little-endian, because the JDK's own mixers refuse float lines (see [WIRE_BYTES_PER_SAMPLE]).
 *
 * A sink bound to one output mixer checks about once a second that the mixer is still listed,
 * from open to close. When it is gone, the sink sends [AudioSinkEvent.Failed] with
 * [PlaybackError.AudioDeviceUnavailable], because a line on a vanished mixer may block in `write`
 * and report nothing. A sink on the system default checks nothing.
 *
 * The internal constructor takes the driver factory and the clock so the host suite drives every
 * lifecycle and arithmetic arm with a fake; the public constructor hard-wires
 * [DesktopMonotonicClock], so production cannot pair the deadlines with another time base.
 */
public class DesktopAudioSink internal constructor(
    private val driverFactory: SourceDataLineDriverFactory,
    private val clock: MonotonicClock,
    private val watchPollMillis: Long = DEVICE_WATCH_MILLIS,
) : AudioSink {

    public constructor() : this(
        PlatformSourceDataLineDriverFactory,
        DesktopMonotonicClock,
    )

    /* Lock discipline, inherited from the Android sink's own shipped deadlock: the writer takes
     * [positionLock] for the played-position law and NOTHING else; lifecycle methods take
     * [lifecycle] for state transitions but ALWAYS release it before joining the writer, because
     * a join under any lock the writer can want is a deadlock. */
    private val lifecycle = Any()
    private val positionLock = Any()

    private var driver: SourceDataLineDriver? = null

    /** The mixer that the line was opened on (#1753). Java Sound does not say when the system moves the sound of an open line. */
    @Volatile
    override var route: AudioRoute? = null
        private set
    private var accepted: AudioFormat? = null
    private var render: AudioRenderCallback? = null
    private var blockFrames = 0
    private var frameBytes = 0
    private var blockBuffer = FloatArray(0)
    private var wireBuffer = ByteArray(0)

    /** Which channel of the engine goes out at each place of a frame, or null for the same place. */
    private var wireOrder: IntArray? = null
    private var blockAdapter: BlockBuffer? = null

    private var writer: Thread? = null

    /* The interrupted block held across a pause. Writer-confined: the pause path's
     * join and the resume path's thread start are the only handovers. Cleared by stop's flush and
     * by open, because a flush discards exactly what this holds. */
    private var heldBlockBytes = 0
    private var heldBlockOffset = 0
    private var heldBlockShort = false

    /* The dry spell so far, and whether it was told. Kept across a pause as the held block is, because the
     * engine pauses the sink to buffer long before a spell is told on its own. */
    private var dryFrames = 0
    private var dryReported = false
    @Volatile private var writerRun = false
    @Volatile private var draining = false
    private var closed = false

    /** Frames handed to the line since the last stop, written only by the writer thread. */
    @Volatile private var submittedFrames = 0L

    /** Set by the writer on device failure, cleared by the recovery arm of start. */
    private var writerFailed = false

    /**
     * The desktop half. `getLongFramePosition()` is ALREADY 64 bit: at 48 kHz it needs
     * about six million years to overflow, so the 32-bit wrap extension the Android sink carries
     * has nothing to extend here and copying it would be strictly harmful (it would fold a real
     * position past 2^32 back to a small one and invent a queue that is not there).
     *
     * What DOES need a law is the origin. The JDK counts the position from `open()`, and a run
     * that stops and starts again resets [submittedFrames] while the line's counter keeps going,
     * so the two must be re-zeroed together. This is that one base, held for the line's life and
     * re-taken wherever the submitted count is. Guarded by [positionLock] because the writer
     * reads it per block and public [latencyNanos] may read it from any thread.
     */
    private var positionBase = 0L

    private val eventFlow = MutableSharedFlow<AudioSinkEvent>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Why this sink cannot play again, or null. Kept as well as sent, so a late collector cannot miss it. */
    private val failedWith = AtomicReference<PlaybackError?>(null)

    // Subscribed before the kept failure is read, so every collector sees a failure at least once.
    override val events: Flow<AudioSinkEvent> = eventFlow.onSubscription {
        failedWith.get()?.let { emit(AudioSinkEvent.Failed(it)) }
    }

    /* The bound mixer's watch, from open to close. Null for a sink on the system default. */
    private var watch: Thread? = null
    @Volatile private var watching = false

    override val deviceBufferFrames: Int
        get() {
            val d = driver ?: return 0
            return if (frameBytes <= 0) 0 else d.bufferSizeBytes / frameBytes
        }

    /**
     * Honestly [LatencyQuality.Estimated], and it can never be better.
     *
     * `javax.sound.sampled` has no presentation-timestamp API at all: there is no pairing of a
     * frame with the instant it was heard, the way `AudioTimestamp` gives on Android and
     * `AudioTimeStamp` gives on CoreAudio. All this sink has is a frame counter, and that counter
     * measures what the JAVA MIXER has consumed, not what the DAC has played, so everything below
     * the mixer (CoreAudio's buffers, an ALSA period chain, the WASAPI endpoint buffer) is
     * invisible to it and is missing from every figure here. It is not [LatencyQuality.Unreliable]
     * either: the counter does advance at the true playback rate, so the figure tracks reality and
     * is usable once filtered. Estimated is exactly what it is.
     */
    override val latencyQuality: LatencyQuality get() = LatencyQuality.Estimated

    override suspend fun open(request: AudioFormat, render: AudioRenderCallback): AudioFormat {
        synchronized(lifecycle) {
            check(!closed) { "DesktopAudioSink is closed" }
            check(driver == null) { "DesktopAudioSink is already open" }
            /* Fail before the line exists: the sink never converts, so a request it cannot
             * satisfy honestly must be refused here rather than negotiated dishonestly. */
            require(request.sampleRate > 0) { "invalid sample rate ${request.sampleRate}" }
            require(request.channels >= 1) { "a request with no channels cannot be opened" }
            /* ASKED, not assumed. This used to fold everything above stereo unconditionally, on
             * a measurement of the mixers present on ONE machine, so a 5.1 track was downmixed
             * even on hardware that would have taken all six channels. The fold is still the
             * answer when the mixer says no, which is most of them. */
            val wanted = request.channels
            val channels = if (wanted <= 2 || driverFactory.supports(request.copy(sampleFormat = SampleFormat.F32))) {
                wanted
            } else {
                2
            }
            val asked = AudioFormat(
                sampleRate = request.sampleRate,
                channels = channels,
                /* F32 is what the ENGINE writes through AudioSinkBuffer. The 16-bit wire below
                 * is this sink's own packing and is not the engine's concern. */
                sampleFormat = SampleFormat.F32,
            )
            val (format, opened) = openAtBestRate(asked)
            driver = opened
            accepted = format
            this.render = render
            frameBytes = format.channels * WIRE_BYTES_PER_SAMPLE
            /* The callback block is exactly min(deviceBufferFrames, 512) frames, and the float
             * array, the wire array and the AudioSinkBuffer adapter are allocated HERE, never in
             * the loop. */
            blockFrames = minOf(opened.bufferSizeBytes / frameBytes, 512)
            blockBuffer = FloatArray(512 * format.channels)
            wireBuffer = ByteArray(512 * frameBytes)
            blockAdapter = BlockBuffer(format, blockBuffer)
            wireOrder = if (isLinux()) alsaChannelOrder(format.channels) else null
            forgetBefore()
            submittedFrames = 0L
            rebasePosition(opened)
            startWatchLocked()
            route = driverFactory.outputName()?.let { AudioRoute(it, it) }
            return format
        }
    }

    /**
     * A line for [asked], at its rate or at the nearest one the mixer opens (#1117). The first
     * refusal is the one thrown when no rate opens. A device that is gone refuses every rate, so
     * that one is thrown at once.
     */
    private fun openAtBestRate(asked: AudioFormat): Pair<AudioFormat, SourceDataLineDriver> {
        var refusal: Exception? = null
        for (rate in outputRatesFor(asked.sampleRate)) {
            val format = asked.copy(sampleRate = rate)
            try {
                return format to openLine(format)
            } catch (gone: PlaybackException) {
                throw gone
            } catch (failure: Exception) {
                if (refusal == null) refusal = failure
            }
        }
        throw checkNotNull(refusal)
    }

    private fun openLine(format: AudioFormat): SourceDataLineDriver {
        val opened = driverFactory.create(format)
        /* Two failure shapes, one law: whatever went wrong, nothing half-built survives.
         * `SourceDataLine.open` throws when another application owns the device. */
        try {
            opened.open()
        } catch (failure: Throwable) {
            opened.close()
            throw failure
        }
        /* A refused open closes the partially created line and leaves no writer. */
        if (opened.bufferSizeBytes <= 0) {
            opened.close()
            throw IllegalStateException(
                "SourceDataLine reported a ${opened.bufferSizeBytes}-byte buffer; the open failed",
            )
        }
        return opened
    }

    override suspend fun start() {
        recoverIfFailed()
        synchronized(lifecycle) {
            val d = driver ?: error("start before open")
            if (writerRun) return
            d.start()
            startWriterLocked()
        }
    }

    /**
     * The recovery arm: after a write failure the line is dead, so the next start closes it
     * and opens a fresh one for the accepted format. The submitted count and the position base
     * restart with the new line; the DeviceLost event already told the application WHY. Outside
     * [lifecycle] for the join, like every writer join here.
     */
    private fun recoverIfFailed() {
        val dead = synchronized(lifecycle) {
            if (!writerFailed) return
            driver
        }
        joinWriterOutsideLock()
        synchronized(lifecycle) {
            if (!writerFailed) return
            val format = accepted ?: return
            dead?.close()
            driver = null
            val fresh = driverFactory.create(format)
            // The same law open() applies: whatever went wrong, nothing half-built survives. This
            // arm called open() bare, so a refused reopen leaked the fresh line AND left `driver`
            // pointing at the dead one closed just above, which the next start would have used.
            // Null and still-failed is the honest state: the next start retries recovery cleanly.
            try {
                fresh.open()
            } catch (failure: Throwable) {
                fresh.close()
                throw failure
            }
            driver = fresh
            forgetBefore()
            submittedFrames = 0L
            rebasePosition(fresh)
            writerFailed = false
        }
    }

    override suspend fun stop() {
        /* Signal, unblock the blocking write, join, THEN flush: flushing while the writer still
         * writes would interleave discarded and live frames. The join runs outside [lifecycle]
         * per the lock discipline above. */
        val d = synchronized(lifecycle) {
            val d = driver ?: return
            writerRun = false
            d.stop()
            d
        }
        joinWriterOutsideLock()
        synchronized(lifecycle) {
            d.flush()
            submittedFrames = 0L
            rebasePosition(d)
        }
        /* The flush discarded exactly what the held block was; after the join the writer
         * is gone, so this clear races nothing. */
        forgetBefore()
    }

    override suspend fun drain() {
        val d = synchronized(lifecycle) { driver ?: return }
        draining = true
        /* The writer keeps pulling until the callback's first short return, submits that final
         * tail and exits; then the LINE's own drain plays the queue out, which is the whole
         * reason javax.sound.sampled has one. */
        try {
            awaitWriterExit()
        } catch (cancellation: CancellationException) {
            /* The caller's deadline passed, which a device that stopped pulling causes. A join
             * here blocked the engine for ever (#222); the writer is released as stop() releases
             * it, and the next stop or close does the rest. */
            synchronized(lifecycle) {
                writerRun = false
                d.stop()
                draining = false
            }
            joinWriterOutsideLock()
            throw cancellation
        }
        d.drain()
        synchronized(lifecycle) {
            draining = false
            writerRun = false
            d.stop() /* without flush: this is the end-of-media path */
            /* Everything submitted has been heard, so the counters reset with it.
             * A stale count read minutes of pending audio out of a later latencyNanos. */
            submittedFrames = 0L
            rebasePosition(d)
        }
        forgetBefore()
    }

    /** Stopping a line cuts the sound where it is, so the engine fades it first (#486). */
    override val cutsSoundOnStop: Boolean get() = true

    override suspend fun setPaused(paused: Boolean): Boolean {
        if (paused) {
            /* Signal, stop the line to unblock a blocking write, join WITHOUT flushing: a pause
             * discards nothing. Join outside the lock, as always. */
            synchronized(lifecycle) {
                val d = driver ?: return true
                writerRun = false
                d.stop()
            }
            joinWriterOutsideLock()
        } else {
            recoverIfFailed()
            synchronized(lifecycle) {
                val d = driver ?: return true
                d.start()
                startWriterLocked()
            }
        }
        return true
    }

    override fun latencyNanos(): Long {
        val d = driver ?: return 0
        val format = accepted ?: return 0
        val queued = submittedFrames - playedFrames(d)
        return if (queued <= 0) 0 else framesToNanos(queued, format.sampleRate)
    }

    override fun close() {
        stopWatch()
        val d = synchronized(lifecycle) {
            if (closed) return
            closed = true
            val d = driver ?: return
            writerRun = false
            d.stop()
            d
        }
        joinWriterOutsideLock()
        synchronized(lifecycle) {
            d.flush()
            /* Close only after the join: no close can race a write, and no lifecycle call enters
             * the line afterwards. The fake driver records a violation of either as a hard
             * failure, and the host suite's negative control proves it can. */
            d.close()
            driver = null
            route = null
        }
    }

    /* ── The writer ─────────────────────────────────────────────────────────────────────────── */

    private fun startWriterLocked() {
        /* One writer, ever. A duplicate resume used to start a second thread over the
         * same driver and the same block buffer. */
        if (writer?.isAlive == true && writerRun) return
        writerRun = true
        val thread = Thread({ writerLoop() }, "kiteplayer-sourcedataline-writer")
        writer = thread
        thread.start()
    }

    private fun joinWriterOutsideLock() {
        val t = synchronized(lifecycle) { writer }
        t?.join()
        synchronized(lifecycle) { if (writer === t) writer = null }
    }

    /** [joinWriterOutsideLock] that suspends between checks, so a caller's timeout can end it. */
    private suspend fun awaitWriterExit() {
        val t = synchronized(lifecycle) { writer }
        while (t?.isAlive == true) delay(WRITER_EXIT_POLL_MILLIS)
        synchronized(lifecycle) { if (writer === t) writer = null }
    }

    /**
     * [writeBlocks], and a failure of its own reported as a lost device rather than a thread that
     * dies with the sink still marked running and nothing told (#716).
     */
    private fun writerLoop() {
        try {
            writeBlocks()
        } catch (failure: Throwable) {
            synchronized(lifecycle) {
                writerFailed = true
                writerRun = false
            }
            eventFlow.tryEmit(AudioSinkEvent.DeviceLost("the line's writer failed: $failure"))
        }
    }

    private fun writeBlocks() {
        val d = driver ?: return
        d.onWriterThreadStart()
        val format = accepted ?: return
        val callback = render ?: return
        val adapter = blockAdapter ?: return
        val channels = format.channels
        while (writerRun) {
            /* An interrupted block's unwritten tail was already pulled from the
             * ring, so a resumed writer submits the REMAINDER first instead of dropping up to a
             * block of decoded audio at every pause. The held state is writer-confined: the join
             * in pause and the thread start in resume are its happens-before edges. */
            val resuming = heldBlockBytes > 0
            val short: Boolean
            val startBytes: Int
            val totalBytes: Int
            if (resuming) {
                short = heldBlockShort
                startBytes = heldBlockOffset
                totalBytes = heldBlockBytes
            } else {
                val written = callback.onRender(adapter, blockFrames, deadlineForBlock(d, format))
                short = written < blockFrames
                if (short) {
                    /* The tail is the sink's own obligation: nothing above this line zeroes it. */
                    adapter.writeSilence(written.coerceAtLeast(0), blockFrames - written.coerceAtLeast(0))
                }
                packBlock(blockFrames * channels)
                startBytes = 0
                totalBytes = blockFrames * frameBytes
            }
            var offsetBytes = startBytes
            var failed = false
            while (offsetBytes < totalBytes) {
                val n = d.write(wireBuffer, offsetBytes, totalBytes - offsetBytes)
                if (n > 0) {
                    offsetBytes += n
                    /* A short POSITIVE count is also how a line hands a write back
                     * at an interrupt. Re-entering the blocking write here on a stopped, full
                     * line was a writer nothing could join. */
                    if (!writerRun) break
                    continue
                }
                if (!writerRun) break /* stop, pause or close interrupted the blocking write */
                /* Zero or negative with the writer still live is a device failure, never a busy
                 * loop. A dead line marks the machine FAILED and drops writerRun, so the
                 * sink is startable again (start recovers) instead of wedged behind a true
                 * writerRun with no writer. State BEFORE the event: the event is what wakes a
                 * listener that immediately calls start, and start must see the failure. */
                synchronized(lifecycle) {
                    writerFailed = true
                    writerRun = false
                }
                eventFlow.tryEmit(
                    AudioSinkEvent.DeviceLost("SourceDataLine.write returned $n mid-block"),
                )
                failed = true
                break
            }
            /* Count what the line actually took. A stop or pause that interrupts the
             * blocking write mid-block, and a device failure partway, both leave a partial count;
             * claiming the whole block made latency and every deadline lie by up to one block.
             * Full blocks land on exactly the old arithmetic; a resumed remainder counts only its
             * own newly written part. */
            submittedFrames += ((offsetBytes - startBytes) / frameBytes).toLong()
            if (offsetBytes < totalBytes && !failed) {
                heldBlockBytes = totalBytes
                heldBlockOffset = offsetBytes
                heldBlockShort = short
            } else {
                clearHeldBlock()
            }
            if (failed) break
            /* The honest underrun: the engine had no samples and we fed the line silence. The
             * line's own emptiness is NOT the signal, because a blocking writer keeps the line
             * full by construction; `available()` only reports how close the line came, which is
             * what an application reading this event wants to know. One dry spell is one event
             * instead of ninety a second. The last block of a film is short too, and drain() comes only a
             * little later, so a short block counts once sound follows it or none came for a while (#1864). */
            if (short && !draining) dryFrames += blockFrames
            val dropped = dryFrames > 0 && (!short || dryFrames >= format.sampleRate / DRY_PART_OF_SECOND)
            if (dropped && !dryReported && !draining) {
                dryReported = true
                eventFlow.tryEmit(
                    AudioSinkEvent.Underrun(
                        "render ran dry; ${d.available()} of ${d.bufferSizeBytes} bytes free in the line",
                    ),
                )
            }
            if (!short) {
                dryFrames = 0
                dryReported = false
            }
            if (draining && short) {
                /* The drain contract: keep pulling until the callback's first short return,
                 * silence and submit that final tail, then exit. */
                break
            }
        }
    }

    /** Nothing of before is heard after this, so a block held from it and a dry spell in it are over. */
    private fun forgetBefore() {
        clearHeldBlock()
        dryFrames = 0
        dryReported = false
    }

    private fun clearHeldBlock() {
        heldBlockBytes = 0
        heldBlockOffset = 0
        heldBlockShort = false
    }

    /**
     * F32 to 16-bit signed little-endian, the one conversion the `AudioSink` contract allows.
     *
     * The 32768 scale and the rounding are FFmpeg's own, the inverse of how the decode side reads
     * S16, so a 16-bit source at unity gain reaches the line bit for bit (#260).
     *
     * On Linux a surround frame is put in ALSA's channel order on the way (#1083).
     */
    private fun packBlock(samples: Int) {
        var b = 0
        val order = wireOrder
        for (i in 0 until samples) {
            // roundToInt throws on NaN, and a NaN from a sink's source killed the writer (#716).
            val sample = if (order == null) {
                blockBuffer[i]
            } else {
                val channel = i % order.size
                blockBuffer[i - channel + order[channel]]
            }
            val v = if (sample.isNaN()) {
                0
            } else {
                val scaled = sample * 32768f
                val onGrid = scaled == kotlin.math.round(scaled)
                // A sample already on the 16-bit grid, a 16-bit source at unity gain, goes out bit
                // for bit (#260). Anything finer, after the volume, a fade, the equaliser or a
                // resample, gets triangular dither of one step, as Android's 16-bit path does, so
                // its quantisation is an even hiss and not distortion that follows the music (#815).
                (if (onGrid) scaled else scaled + dither.next()).roundToInt().coerceIn(-32768, 32767)
            }
            wireBuffer[b++] = (v and 0xFF).toByte()
            wireBuffer[b++] = ((v shr 8) and 0xFF).toByte()
        }
    }

    /** The packer's noise, used by the writer thread alone (#815). */
    private val dither = Pcm16Dither()

    /* ── The bound mixer's watch ────────────────────────────────────────────────────────────── */

    private fun startWatchLocked() {
        val device = driverFactory.boundDevice ?: return
        watching = true
        watch = Thread({ watchLoop(device) }, "kiteplayer-output-device-watch").apply {
            isDaemon = true
            start()
        }
    }

    /** Fails the sink once when [device] is no longer listed, then ends. Only [close] ends it sooner. */
    private fun watchLoop(device: String) {
        while (watching) {
            try {
                Thread.sleep(watchPollMillis)
            } catch (_: InterruptedException) {
                return
            }
            if (!watching) return
            if (!driverFactory.isBoundDevicePresent()) {
                val error = PlaybackError.AudioDeviceUnavailable(device, "the output mixer is no longer listed")
                failedWith.set(error)
                eventFlow.tryEmit(AudioSinkEvent.Failed(error))
                return
            }
        }
    }

    /** Ends the watch and joins it, outside [lifecycle] like every join here. */
    private fun stopWatch() {
        val thread = synchronized(lifecycle) {
            watching = false
            watch.also { watch = null }
        }
        thread?.interrupt()
        thread?.join()
    }

    /* ── Deadline and position arithmetic ───────────────────────────────────────────────────── */

    /**
     * When the LAST frame of the block we are about to render becomes audible, on
     * `System.nanoTime`.
     *
     * The derivation, and it is the only one this API allows. `getLongFramePosition()` says how
     * many frames the line has PLAYED; [submittedFrames] says how many we have HANDED OVER. The
     * difference is what is still queued ahead of this block, so this block's own last frame is
     * heard after that queue plus this block has played:
     *
     *     deadline = now + duration(queued + blockFrames), queued = submitted - played
     *
     * There is no timestamp to prefer over it, unlike Android and CoreAudio, which is why this
     * sink declares [latencyQuality] Estimated and never claims better.
     */
    private fun deadlineForBlock(d: SourceDataLineDriver, format: AudioFormat): Long {
        val queued = (submittedFrames - playedFrames(d)).coerceAtLeast(0)
        return clock.nanos() + framesToNanos(queued + blockFrames, format.sampleRate)
    }

    /** Frames played in THIS run: the line's own 64-bit counter minus the run's base. */
    private fun playedFrames(d: SourceDataLineDriver): Long {
        val raw = d.longFramePosition()
        return synchronized(positionLock) { (raw - positionBase).coerceAtLeast(0) }
    }

    private fun rebasePosition(d: SourceDataLineDriver) {
        val raw = d.longFramePosition()
        synchronized(positionLock) { positionBase = raw }
    }

    internal companion object {
        internal fun framesToNanos(frames: Long, sampleRate: Int): Long =
            if (sampleRate <= 0) 0 else frames * 1_000_000_000L / sampleRate

        /** How long a line runs dry before that is an underrun with no sound after it, as a part of a second. */
        private const val DRY_PART_OF_SECOND = 4

        /** How often a drain checks that the writer ended. */
        private const val WRITER_EXIT_POLL_MILLIS = 5L

        /** How often a bound sink checks that its mixer is still listed. */
        private const val DEVICE_WATCH_MILLIS = 1_000L
    }

    /** The preallocated [AudioSinkBuffer] over the block array. */
    private class BlockBuffer(
        override val format: AudioFormat,
        private val data: FloatArray,
    ) : AudioSinkBuffer {

        private val channels = format.channels

        override fun writeInterleaved(
            source: FloatArray,
            sourceOffset: Int,
            destinationFrameOffset: Int,
            frames: Int,
        ) {
            source.copyInto(
                destination = data,
                destinationOffset = destinationFrameOffset * channels,
                startIndex = sourceOffset,
                endIndex = sourceOffset + frames * channels,
            )
        }

        override fun writeSilence(frameOffset: Int, frames: Int) {
            data.fill(0f, frameOffset * channels, (frameOffset + frames) * channels)
        }
    }
}

/** Read at each open, so a test can name another system. */
internal fun isLinux(): Boolean = System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)

/**
 * The engine's channel for each place of an ALSA frame of [channels], or null when the two orders are
 * the same (#1083). The engine's order is FFmpeg's, FL FR FC LFE BL BR SL SR, and ALSA's is
 * FL FR RL RR FC LFE SL SR. The JDK sets no channel map on Linux, so the samples have to be in that
 * order. FFmpeg's own ALSA output does the same for these three counts.
 */
internal fun alsaChannelOrder(channels: Int): IntArray? = when (channels) {
    5 -> intArrayOf(0, 1, 3, 4, 2)
    6 -> intArrayOf(0, 1, 4, 5, 2, 3)
    8 -> intArrayOf(0, 1, 4, 5, 2, 3, 6, 7)
    else -> null
}

/** Creates [DesktopAudioSink]s for the engine. One sink per playback session. */
public class DesktopAudioSinkFactory private constructor(
    /** The output mixer every sink plays through, or null for the system default. */
    private val device: String?,
    @Suppress("UNUSED_PARAMETER") marker: Unit,
) : AudioSinkFactory {
    public constructor() : this(null, Unit)

    /** Every sink it creates plays through the output mixer named [device]. */
    internal constructor(device: String) : this(device, Unit)

    override suspend fun create(): AudioSink =
        if (device == null) DesktopAudioSink() else DesktopAudioSink(MixerSourceDataLineDriverFactory(device), DesktopMonotonicClock)

    override val name: String get() = "SourceDataLine"

    /**
     * The most channels the mixer opens a line for, of eight, six and two (#466). Null on Linux when
     * that is more than two: see [widestOutput].
     */
    override fun outputChannelCount(): Int? =
        widestOutput(if (device == null) PlatformSourceDataLineDriverFactory else MixerSourceDataLineDriverFactory(device))
}

/**
 * The widest of 7.1, 5.1 and stereo that [factory] opens a line for, or null when it opens none.
 * The mixer is what Java Sound has of the speaker setup, so this is as far as the JVM can see.
 *
 * On Linux a line of six or eight channels says nothing about the speakers: PulseAudio, PipeWire and
 * ALSA's plug devices open one on a stereo computer and fold it themselves. So an answer above two is
 * no answer there, and null keeps the engine from preferring a surround track on two speakers (#1083).
 */
internal fun widestOutput(factory: SourceDataLineDriverFactory): Int? = listOf(8, 6, 2).firstOrNull { channels ->
    runCatching { factory.supports(AudioFormat(sampleRate = 48_000, channels = channels, sampleFormat = SampleFormat.F32)) }
        .getOrDefault(false)
}?.takeUnless { it > 2 && isLinux() }
