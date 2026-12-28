package io.github.yuroyami.kiteplayer.output

import android.media.AudioRouting
import io.github.yuroyami.kiteplayer.AudioRoute
import android.media.AudioAttributes
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.AudioEncoding
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.spi.EncodedAudioFormat
import io.github.yuroyami.kiteplayer.spi.EncodedRenderCallback
import io.github.yuroyami.kiteplayer.spi.EncodedSinkBuffer
import kotlinx.coroutines.delay
import android.media.AudioFormat as PlatformAudioFormat

/**
 * One compressed `AudioTrack`, as passthrough to a receiver opens it (#180). A seam over the
 * platform so the host suite drives [EncodedTrackOutput] with a fake.
 */
internal interface EncodedTrackDriver {
    fun onWriterThreadStart()
    fun play()

    /** Pauses and unblocks a blocking write. */
    fun pause()

    /** Stops and unblocks a blocking write. */
    fun stop()
    fun flush()
    fun release()
    fun setVolume(gain: Float)

    /** Blocking write of whole units. Returns the bytes written, or a negative platform error. */
    fun write(bytes: ByteArray, offset: Int, length: Int): Int

    /** The decoded frames the receiver has played, as `playbackHeadPosition` counts them. */
    fun playbackHeadPosition(): Int

    /** The platform's timestamp of a played frame, or null when it has none yet. */
    fun timestamp(): DriverTimestamp?

    /** The output the track plays through now, or null when the platform has not said yet (#1753). */
    fun route(): AudioRoute? = null
}

internal fun interface EncodedTrackDriverFactory {
    /** Opens a track for [format]. Throwing is the only refusal. */
    fun open(format: EncodedAudioFormat, content: AudioContent): EncodedTrackDriver
}

/** The platform encoding of [encoding], or null where this Android has none. */
internal fun platformEncodingOf(encoding: AudioEncoding): Int? = when (encoding) {
    AudioEncoding.Ac3 -> PlatformAudioFormat.ENCODING_AC3
    AudioEncoding.EAc3 -> PlatformAudioFormat.ENCODING_E_AC3
    AudioEncoding.EAc3Joc -> if (Build.VERSION.SDK_INT >= 28) PlatformAudioFormat.ENCODING_E_AC3_JOC else null
    AudioEncoding.Dts -> PlatformAudioFormat.ENCODING_DTS
    AudioEncoding.DtsHd -> PlatformAudioFormat.ENCODING_DTS_HD
    AudioEncoding.DolbyTrueHd -> PlatformAudioFormat.ENCODING_DOLBY_TRUEHD
}

/**
 * The bytes of track buffer for [format]: a quarter second at the bit rate of the stream, and half a
 * second for AC-3, as Media3 does (#1156). The highest rate of the format is the limit, and what a
 * stream with no stated rate gets. Sized for that rate, the buffer holds several seconds of an
 * ordinary stream, and Android plays nothing before it is full.
 */
internal fun trackBufferBytes(format: EncodedAudioFormat): Int {
    val peak = peakBytesPerSecond(format.encoding)
    val stated = (format.bitrate / 8).toInt()
    // The frames of a lossless format vary around the average that the stream states.
    val rate = when {
        stated <= 0 -> peak
        format.encoding == AudioEncoding.DtsHd || format.encoding == AudioEncoding.DolbyTrueHd -> minOf(stated * 2, peak)
        else -> minOf(stated, peak)
    }
    return if (format.encoding == AudioEncoding.Ac3) rate / 2 else rate / 4
}

/** The highest bit rate of [encoding] in bytes per second. */
internal fun peakBytesPerSecond(encoding: AudioEncoding): Int = when (encoding) {
    AudioEncoding.Ac3 -> 80_000
    AudioEncoding.EAc3, AudioEncoding.EAc3Joc -> 768_000
    AudioEncoding.Dts -> 192_000
    AudioEncoding.DtsHd, AudioEncoding.DolbyTrueHd -> 2_250_000
}

private fun encodedChannelMask(channels: Int): Int = when {
    channels >= 8 -> PlatformAudioFormat.CHANNEL_OUT_7POINT1_SURROUND
    channels >= 6 -> PlatformAudioFormat.CHANNEL_OUT_5POINT1
    else -> PlatformAudioFormat.CHANNEL_OUT_STEREO
}

private fun platformFormatOf(format: EncodedAudioFormat): PlatformAudioFormat? {
    val encoding = platformEncodingOf(format.encoding) ?: return null
    return PlatformAudioFormat.Builder()
        .setEncoding(encoding)
        .setSampleRate(format.sampleRate)
        .setChannelMask(encodedChannelMask(format.channels))
        .build()
}

private fun mediaAttributes(content: AudioContent): AudioAttributes =
    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(contentType(content)).build()

/**
 * Whether the current route takes [format] unchanged, as `AudioTrack.isDirectPlaybackSupported`
 * answers. Android 9 and older have no such question, so they answer false and the engine decodes.
 */
internal fun platformSupportsPassthrough(format: EncodedAudioFormat): Boolean {
    if (Build.VERSION.SDK_INT < 29) return false
    val platform = platformFormatOf(format) ?: return false
    return try {
        AudioTrack.isDirectPlaybackSupported(platform, mediaAttributes(AudioContent.Movie))
    } catch (_: Throwable) {
        false
    }
}

/** The platform [EncodedTrackDriver]. */
internal class PlatformEncodedTrackDriver(format: EncodedAudioFormat, content: AudioContent) : EncodedTrackDriver {

    private val track: AudioTrack
    private val stamp = AudioTimestamp()
    private val out = DriverTimestamp()
    private var buffer: java.nio.ByteBuffer = java.nio.ByteBuffer.allocateDirect(0)
    @Volatile private var output: AudioRoute? = null
    private val routing = AudioRouting.OnRoutingChangedListener { output = it.routedDevice?.let(::audioRouteOf) }

    init {
        val platform = requireNotNull(platformFormatOf(format)) { "this Android has no encoding for ${format.encoding}" }
        track = AudioTrack.Builder()
            .setAudioAttributes(mediaAttributes(content))
            .setAudioFormat(platform)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(trackBufferBytes(format))
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            throw IllegalStateException("AudioTrack did not initialise ${format.encoding} at ${format.sampleRate} Hz")
        }
        track.addOnRoutingChangedListener(routing, null)
    }

    override fun onWriterThreadStart() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
    }

    override fun play() = track.play()
    override fun pause() = track.pause()
    override fun stop() = track.stop()
    override fun flush() = track.flush()
    override fun release() {
        track.removeOnRoutingChangedListener(routing)
        track.release()
    }

    override fun route(): AudioRoute? = output
    override fun setVolume(gain: Float) {
        track.setVolume(gain)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int): Int {
        if (buffer.capacity() < length) buffer = java.nio.ByteBuffer.allocateDirect(length)
        buffer.clear()
        buffer.put(bytes, offset, length)
        buffer.flip()
        return track.write(buffer, length, AudioTrack.WRITE_BLOCKING)
    }

    override fun playbackHeadPosition(): Int = track.playbackHeadPosition

    override fun timestamp(): DriverTimestamp? =
        if (track.getTimestamp(stamp)) {
            out.framePosition = stamp.framePosition
            out.nanoTime = stamp.nanoTime
            out
        } else {
            null
        }
}

/**
 * The writer of one passthrough track (#180). Its thread asks the engine for one whole unit at a
 * time and writes it with a blocking write, so the track's own buffer paces it. The start time it
 * hands the engine is when the first frame of that unit plays: the newest platform timestamp moved
 * on by the frames written since, or the clock plus what is queued while there is no timestamp.
 * Until the receiver has played anything there is no such time, and the engine's clock waits (#1156).
 */
internal class EncodedTrackOutput(
    private val driver: EncodedTrackDriver,
    private val format: EncodedAudioFormat,
    private val render: EncodedRenderCallback,
    private val clock: MonotonicClock,
    /** Told once, on the writer's thread, when the track takes no more: the receiver went away (#1148). */
    private val onFailed: (String) -> Unit = {},
) {
    /* The writer never takes [lock], because a lifecycle call may hold it, so the play head has its own. */
    private val lock = Any()
    private val headLock = Any()

    fun route(): AudioRoute? = driver.route()

    private var released = false
    private var writer: Thread? = null
    @Volatile private var running = false
    @Volatile private var failed = false
    @Volatile var writtenFrames: Long = 0L
        private set
    private var headWrap = AudioTrackSink.WrapState()

    /** True once the receiver has played a frame of what was written since the last stop. Writer only. */
    private var heard = false

    /** When the writer first ran with something written and nothing played, or the lowest Long. */
    private var silentSinceNanos = Long.MIN_VALUE

    /** True while [drain] lets the writer hand over the rest and end by itself. */
    @Volatile private var draining = false

    /** A timestamp older than the last start dates the time before a pause, so it is not used. */
    @Volatile private var timestampFloorNanos = Long.MIN_VALUE

    /** TrueHD goes to the track 16 access units at a time, as receivers expect it; the rest one at a time. */
    private val unitsPerWrite = if (format.encoding == AudioEncoding.DolbyTrueHd) 16 else 1

    /** Room for 16 TrueHD access units or one unit of any other format. */
    private val unit = UnitBuffer(256 * 1024)

    /*
     * The write a pause cut short: the bytes of [unit] the track has, and the frames of the whole of
     * it. The next writer finishes it first, so a receiver never gets a part of a unit (#1163). The
     * writer owns both, and its join and its start hand them over.
     */
    private var unitAt = 0
    private var unitFrames = 0

    val isFailed: Boolean get() = failed

    fun start() {
        synchronized(lock) {
            // A dead track never plays again; the engine opens another output.
            if (running || failed) return
            timestampFloorNanos = clock.nanos()
            driver.play()
            running = true
            writer = Thread({ loop() }, "kiteplayer-passthrough-writer").also { it.start() }
        }
    }

    /** Pauses without discarding what the receiver holds. */
    fun pause() {
        synchronized(lock) {
            running = false
            driver.pause()
        }
        join()
    }

    /** Stops and discards everything written, for a seek or a stop. */
    fun stop() {
        pause()
        synchronized(lock) {
            driver.stop()
            driver.flush()
            forgetWritten()
        }
    }

    /**
     * Writes what the engine still has, waits until the receiver has played it all, and stops. The
     * wait is as long as the sound that is queued and [DRAIN_SLACK_MILLIS] more, so a receiver that
     * stopped taking sound cannot hold it (#1156).
     */
    suspend fun drain() {
        draining = true
        try {
            finishAndWait()
        } finally {
            // A cancelled drain leaves the writer for the stop or the close that follows.
            draining = false
            running = false
        }
        synchronized(lock) {
            driver.stop()
            forgetWritten()
        }
    }

    private suspend fun finishAndWait() {
        var polls = queuedMillis() / DRAIN_POLL_MILLIS
        while (writerLives() && polls-- > 0) delay(DRAIN_POLL_MILLIS)
        synchronized(lock) {
            running = false
            // A writer still inside a write of a full track that plays nothing.
            if (writerLives()) driver.pause()
        }
        join()
        polls = queuedMillis() / DRAIN_POLL_MILLIS
        while (playedFrames() < writtenFrames && polls-- > 0) delay(DRAIN_POLL_MILLIS)
    }

    fun setVolume(gain: Float) = driver.setVolume(gain)

    fun close() {
        synchronized(lock) {
            running = false
            driver.pause()
            driver.stop()
        }
        join()
        synchronized(lock) {
            driver.flush()
            released = true
            driver.release()
        }
    }

    /** What is written and not yet played, in nanoseconds. Any thread may ask, a close beside it included (#1195). */
    fun latencyNanos(): Long = synchronized(lock) {
        val queued = if (released) 0 else writtenFrames - playedFrames()
        if (queued <= 0) 0 else AudioTrackSink.framesToNanos(queued, format.sampleRate)
    }

    private fun writerLives(): Boolean = synchronized(lock) { writer }?.isAlive == true

    /** How long what the track holds takes to play, and [DRAIN_SLACK_MILLIS] more. */
    private fun queuedMillis(): Long = latencyNanos() / 1_000_000L + DRAIN_SLACK_MILLIS

    /** Nothing written stands any more, the part of a unit in hand included. Under [lock], with no writer. */
    private fun forgetWritten() {
        writtenFrames = 0L
        synchronized(headLock) { headWrap = AudioTrackSink.WrapState() }
        unitAt = 0
        unitFrames = 0
        heard = false
        silentSinceNanos = Long.MIN_VALUE
    }

    private fun join() {
        val t = synchronized(lock) { writer }
        if (t != null && t !== Thread.currentThread()) t.join()
        synchronized(lock) { if (writer === t) writer = null }
    }

    /** Read and extended under one lock, so two threads never count one wrap of the head twice (#816). */
    private fun playedFrames(): Long = synchronized(headLock) {
        AudioTrackSink.extendTimestampFrames(driver.playbackHeadPosition().toLong() and 0xFFFF_FFFFL, headWrap)
    }

    /**
     * When the next frame written plays, on [clock], or [EncodedRenderCallback.NOT_STARTED] while the
     * receiver has played nothing yet: Android starts a track when its buffer is full. A track that
     * reports nothing at all is taken as playing after [SILENT_LIMIT_NANOS].
     */
    private fun nextStartNanos(): Long {
        val now = clock.nanos()
        val stamp = driver.timestamp()
        if (!heard) {
            heard = playedFrames() > 0 || (stamp != null && stamp.framePosition > 0)
            if (!heard) {
                if (silentSinceNanos == Long.MIN_VALUE) silentSinceNanos = now
                if (now - silentSinceNanos < SILENT_LIMIT_NANOS) return EncodedRenderCallback.NOT_STARTED
                heard = true
            }
        }
        if (stamp != null && stamp.nanoTime > 0 && stamp.nanoTime >= timestampFloorNanos) {
            return stamp.nanoTime + AudioTrackSink.framesToNanos(writtenFrames - stamp.framePosition, format.sampleRate)
        }
        val queued = (writtenFrames - playedFrames()).coerceAtLeast(0)
        return now + AudioTrackSink.framesToNanos(queued, format.sampleRate)
    }

    private fun loop() {
        driver.onWriterThreadStart()
        while (running) {
            if (unitFrames == 0) {
                unit.reset()
                unitAt = 0
                unitFrames = render.onRender(unit, unitsPerWrite, nextStartNanos()).coerceAtLeast(0)
            }
            if (unitFrames == 0) {
                if (draining) return
                // Nothing ready: the receiver keeps playing what it holds.
                Thread.sleep(5)
                continue
            }
            while (unitAt < unit.used && running) {
                val written = driver.write(unit.bytes, unitAt, unit.used - unitAt)
                if (written < 0) {
                    failed = true
                    running = false
                    onFailed("AudioTrack.write returned $written")
                    return
                }
                unitAt += written
            }
            // Counted once the track has all of it, so the clock never runs ahead of the sound.
            if (unitAt >= unit.used) {
                writtenFrames += unitFrames
                unitFrames = 0
            }
        }
    }

    private companion object {
        const val DRAIN_POLL_MILLIS = 10L
        const val DRAIN_SLACK_MILLIS = 500L

        /** Longer than any buffer [trackBufferBytes] gives takes to fill. */
        const val SILENT_LIMIT_NANOS = 3_000_000_000L
    }

    private class UnitBuffer(capacity: Int) : EncodedSinkBuffer {
        val bytes = ByteArray(capacity)
        var used = 0

        fun reset() {
            used = 0
        }

        override val remainingBytes: Int get() = bytes.size - used

        override fun write(source: ByteArray, offset: Int, length: Int) {
            require(length <= remainingBytes) { "the unit is larger than the writer's buffer" }
            source.copyInto(bytes, used, offset, offset + length)
            used += length
        }
    }
}
