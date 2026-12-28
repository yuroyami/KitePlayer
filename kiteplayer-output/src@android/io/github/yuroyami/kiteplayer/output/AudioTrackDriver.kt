package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.AudioRoute
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioRouting
import android.media.AudioFormat as PlatformAudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Process
import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.AudioPurpose
import io.github.yuroyami.kiteplayer.spi.AudioFormat

/**
 * The ONE internal boundary holding every `android.media` call the audio path makes.
 * `AudioTrackSink` is written entirely against this seam, which is what lets the host
 * suite drive every lifecycle and arithmetic arm with a fake and no device, exactly the way the
 * decoder-fallback seam works in the FFmpeg backend module. Production is [PlatformAudioTrackDriver];
 * nothing else in this module may name `AudioTrack`.
 */
internal interface AudioTrackDriver {

    /** The device's own buffer size in sample frames, from `getBufferSizeInFrames`. */
    val bufferSizeInFrames: Int

    /** The track's `audioSessionId`, which is what an `AudioEffect` attaches to. */
    val sessionId: Int

    /**
     * What the device was opened with. [write] takes floats either way: a driver opened in 16-bit
     * converts them itself, with dither, on the writer thread (#445).
     */
    val encoding: DriverEncoding get() = DriverEncoding.Float

    /**
     * Called once by the writer thread as its first act. Production raises the thread to
     * THREAD_PRIORITY_AUDIO here; the fake does nothing, which is also why this lives on the
     * seam: android.os.Process is a stub on a host JVM and killed the writer silently when the
     * sink called it directly (caught by the host suite hanging, 2026-08-12).
     */
    fun onWriterThreadStart()

    fun play()

    /** Pauses playback AND unblocks a blocking write in progress; the writer relies on that. */
    fun pause()

    /** Stops playback; also unblocks a blocking write. */
    fun stop()

    /** Discards everything written but not yet played. Only the stop path calls this. */
    fun flush()

    /** Releases the device. After this every other call is a caller bug the fake records. */
    fun release()

    /** The track's volume, from 0 to 1, which the platform's mixer applies after the track's buffer. */
    fun setVolume(gain: Float)

    /**
     * Blocking interleaved float write. Returns the number of FLOATS written, which the platform
     * may make smaller than requested when it is interrupted by pause or stop. Zero or negative
     * is a device failure and never a reason to spin.
     */
    fun write(source: FloatArray, offsetFloats: Int, sizeFloats: Int): Int

    /**
     * The platform's `AudioTimestamp`, or null when it has none yet. The pair is the position of
     * a frame the hardware presented and the [io.github.yuroyami.kiteplayer.MonotonicClock]-based
     * instant it was presented at.
     */
    fun timestamp(): DriverTimestamp?

    /** The RAW 32-bit `playbackHeadPosition`; the sink extends it across wraps (step 6). */
    fun playbackHeadPosition(): Int

    /**
     * How many times the device ran out of written audio since the track was made, from
     * `getUnderrunCount`, or 0 for a device that cannot tell (#825).
     */
    fun underrunCount(): Int = 0

    /**
     * A name for the output device the track plays through now, such as the speaker or a wired
     * headset, or null when the platform has not said yet (#821).
     */
    fun routeKey(): String? = null

    /** Whether that device is headphones or a headset, or null when the platform has not said yet (#1674). */
    fun playsOnHeadphones(): Boolean? = null

    /** That device for the player to show, or null when the platform has not said yet (#1753). */
    fun route(): AudioRoute? = null
}

/**
 * SCRATCH holder by contract: a driver may reuse one instance across polls, so the
 * caller reads the fields before its next driver call and never retains the object. The sink
 * calls the driver and copies the pair out under one lock, because two of its threads read
 * timestamps. Mutable so each reader can keep a holder of its own.
 */
internal class DriverTimestamp(var framePosition: Long = 0L, var nanoTime: Long = 0L)

internal fun interface AudioTrackDriverFactory {
    /**
     * Opens a device for [accepted] whose sound is [sound]. Throwing here is the only failure
     * shape open handles.
     */
    fun open(accepted: AudioFormat, sound: TrackSound): AudioTrackDriver

    /**
     * Opens a device for [accepted] in the integer encoding of [mixer], after the system took that
     * bit-perfect mixer for the USB output (#432). The samples reach the device unchanged. Throwing
     * here sends the sink back to [open].
     */
    fun openBitPerfect(accepted: AudioFormat, sound: TrackSound, mixer: MixerFormat): AudioTrackDriver =
        throw UnsupportedOperationException("this driver factory cannot open bit-perfect output")
}

/**
 * The sample encoding a device was opened with. [Pcm16] is the dithered fallback of a device that
 * refuses float (#445). The other three are the bit-perfect encodings of #432, written with no
 * dither, so a sample the decoder gave comes back to the device as it was.
 */
internal enum class DriverEncoding { Float, Pcm16, Pcm16Exact, Pcm24Packed, Pcm32 }

/**
 * A device opened in 32-bit float, or in 16-bit PCM when the device refuses float (#445).
 *
 * Android has taken float since API 21, but some devices and emulator images still refuse it at
 * `getMinBufferSize` or fail to build the track, and the same device plays 16-bit. A refusal of
 * 16-bit too throws the 16-bit failure, with the float one attached.
 */
internal fun openWithFloatFallback(open: (DriverEncoding) -> AudioTrackDriver): AudioTrackDriver =
    try {
        open(DriverEncoding.Float)
    } catch (floatRefused: Exception) {
        try {
            open(DriverEncoding.Pcm16)
        } catch (pcmRefused: Exception) {
            pcmRefused.addSuppressed(floatRefused)
            throw pcmRefused
        }
    }

/**
 * Converts [count] floats of [source] from [offset] to 16-bit PCM in [destination], with triangular
 * dither of one step, so quantisation leaves an even hiss and not distortion that follows the music.
 * [dither] carries the noise generator's state from one call to the next and is the caller's.
 */
internal fun floatsToPcm16(source: FloatArray, offset: Int, count: Int, destination: ShortArray, dither: Pcm16Dither) {
    for (i in 0 until count) {
        val scaled = source[offset + i] * 32767f + dither.next()
        val rounded = if (scaled >= 0f) (scaled + 0.5f).toInt() else (scaled - 0.5f).toInt()
        destination[i] = rounded.coerceIn(-32768, 32767).toShort()
    }
}

/**
 * The `AudioAttributes` content type of [content] (#446). Some devices pick their equaliser, their
 * virtual surround or their dialogue processing from it. [AudioContent.Automatic] never reaches a
 * device, because the engine answers it first; it reads as a film, which every open declared
 * before the item could say.
 */
internal fun contentType(content: AudioContent): Int = when (content) {
    AudioContent.Music -> AudioAttributes.CONTENT_TYPE_MUSIC
    AudioContent.Speech -> AudioAttributes.CONTENT_TYPE_SPEECH
    AudioContent.Movie, AudioContent.Automatic -> AudioAttributes.CONTENT_TYPE_MOVIE
}

/** What a track plays, and what it is for (#446, #1808). */
internal data class TrackSound(val content: AudioContent = AudioContent.Movie, val purpose: AudioPurpose = AudioPurpose.Media) {

    /** The `AudioAttributes` usage, which decides the volume the track follows and the route it takes. */
    val usage: Int
        get() = when (purpose) {
            AudioPurpose.Media, AudioPurpose.VoiceMessage -> AudioAttributes.USAGE_MEDIA
            AudioPurpose.Alarm -> AudioAttributes.USAGE_ALARM
            AudioPurpose.Notification -> AudioAttributes.USAGE_NOTIFICATION
            // Android plays this usage from the earpiece, or in the headphones when there are some.
            AudioPurpose.VoiceMessageAtEar -> AudioAttributes.USAGE_VOICE_COMMUNICATION
            AudioPurpose.Game -> AudioAttributes.USAGE_GAME
            AudioPurpose.Navigation -> AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
        }

    /** The `AudioAttributes` content type: the item's own, or what the purpose always is. */
    val contentType: Int
        get() = when (purpose) {
            AudioPurpose.Media, AudioPurpose.Game -> contentType(content)
            AudioPurpose.Alarm, AudioPurpose.Notification -> AudioAttributes.CONTENT_TYPE_SONIFICATION
            AudioPurpose.VoiceMessage, AudioPurpose.VoiceMessageAtEar, AudioPurpose.Navigation -> AudioAttributes.CONTENT_TYPE_SPEECH
        }

    fun attributes(): AudioAttributes = AudioAttributes.Builder().setUsage(usage).setContentType(contentType).build()
}

/**
 * The production driver: MODE_STREAM, PCM float or, on a device that refuses float, 16-bit PCM,
 * the usage and content type of [TrackSound], buffer at least `getMinBufferSize`. `AudioTimestamp` nanoTime is on the
 * `System.nanoTime` (CLOCK_MONOTONIC) base, which is why [AndroidMonotonicClock] reads that exact clock and
 * why the internal sink constructor exists: production cannot accidentally pair the timestamp
 * with another time base.
 */
internal class PlatformAudioTrackDriver(
    accepted: AudioFormat,
    override val encoding: DriverEncoding = DriverEncoding.Float,
    sound: TrackSound = TrackSound(),
) : AudioTrackDriver {

    private val track: AudioTrack
    private val timestamp = AudioTimestamp()

    /* The 16-bit path's scratch and noise, used by the writer thread alone. Grown only when a
     * write is larger than any before it, which the sink's fixed block makes once. */
    private var shorts = ShortArray(0)
    private val dither = Pcm16Dither()

    init {
        val channelMask = channelMaskFor(accepted.channels, accepted.channelLayoutMask)
        val platformEncoding = platformEncodingOf(encoding)
        val minBytes = AudioTrack.getMinBufferSize(accepted.sampleRate, channelMask, platformEncoding)
        require(minBytes > 0) {
            "AudioTrack.getMinBufferSize refused ${accepted.sampleRate} Hz ${accepted.channels}ch $encoding: $minBytes"
        }
        track = AudioTrack.Builder()
            .setAudioAttributes(sound.attributes())
            .setAudioFormat(
                PlatformAudioFormat.Builder()
                    .setEncoding(platformEncoding)
                    .setSampleRate(accepted.sampleRate)
                    .setChannelMask(channelMask)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBytes)
            .build()
        // A device that cannot run the format can hand back a track it never initialised rather
        // than throw, and that is a refusal too.
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            throw IllegalStateException("AudioTrack did not initialise ${accepted.sampleRate} Hz ${accepted.channels}ch $encoding")
        }
    }

    /* The route, kept by a listener: asking the track on every block would cost a device list query. */
    @Volatile private var route: String? = null
    private val routing = AudioRouting.OnRoutingChangedListener { keepRoute(it.routedDevice) }
    @Volatile private var headphones: Boolean? = null
    @Volatile private var output: AudioRoute? = null

    private fun keepRoute(device: AudioDeviceInfo?) {
        route = routeKeyOf(device)
        headphones = device?.let { isHeadphones(it.type) }
        output = device?.let(::audioRouteOf)
    }

    init {
        track.addOnRoutingChangedListener(routing, null)
    }

    override fun routeKey(): String? = route ?: run {
        keepRoute(track.routedDevice)
        route
    }

    override fun playsOnHeadphones(): Boolean? = headphones

    override fun route(): AudioRoute? = output

    override val bufferSizeInFrames: Int get() = track.bufferSizeInFrames

    override val sessionId: Int get() = track.audioSessionId

    override fun underrunCount(): Int = track.underrunCount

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

    override fun setVolume(gain: Float) {
        track.setVolume(gain)
    }

    override fun write(source: FloatArray, offsetFloats: Int, sizeFloats: Int): Int = when (encoding) {
        DriverEncoding.Float -> track.write(source, offsetFloats, sizeFloats, AudioTrack.WRITE_BLOCKING)
        DriverEncoding.Pcm16, DriverEncoding.Pcm16Exact -> {
            if (shorts.size < sizeFloats) shorts = ShortArray(sizeFloats)
            if (encoding == DriverEncoding.Pcm16) {
                floatsToPcm16(source, offsetFloats, sizeFloats, shorts, dither)
            } else {
                floatsToPcm16Exact(source, offsetFloats, sizeFloats, shorts)
            }
            // One short per float, so the count the platform answers is already in floats.
            track.write(shorts, 0, sizeFloats, AudioTrack.WRITE_BLOCKING)
        }
        DriverEncoding.Pcm24Packed -> writeBytes(sizeFloats, 3) { bytes ->
            floatsToPcm24Packed(source, offsetFloats, sizeFloats, bytes, 0)
        }
        DriverEncoding.Pcm32 -> writeBytes(sizeFloats, 4) { bytes ->
            if (ints.size < sizeFloats) ints = IntArray(sizeFloats)
            floatsToPcm32(source, offsetFloats, sizeFloats, ints)
            for (i in 0 until sizeFloats) {
                val v = ints[i]
                bytes[4 * i] = v.toByte()
                bytes[4 * i + 1] = (v shr 8).toByte()
                bytes[4 * i + 2] = (v shr 16).toByte()
                bytes[4 * i + 3] = (v shr 24).toByte()
            }
        }
    }

    /* The bit-perfect paths' scratch (#432): little-endian bytes through a direct buffer, which
     * `AudioTrack.write` takes for every integer encoding. Grown once, by the sink's fixed block. */
    private var ints = IntArray(0)
    private var bytes = ByteArray(0)
    private var byteBuffer: java.nio.ByteBuffer = java.nio.ByteBuffer.allocateDirect(0)

    private inline fun writeBytes(sizeFloats: Int, bytesPerSample: Int, fill: (ByteArray) -> Unit): Int {
        val size = sizeFloats * bytesPerSample
        if (bytes.size < size) {
            bytes = ByteArray(size)
            byteBuffer = java.nio.ByteBuffer.allocateDirect(size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        }
        fill(bytes)
        byteBuffer.clear()
        byteBuffer.put(bytes, 0, size)
        byteBuffer.flip()
        val written = track.write(byteBuffer, size, AudioTrack.WRITE_BLOCKING)
        // In bytes; the sink counts floats. A partial sample is never reported by a blocking write.
        return if (written > 0) written / bytesPerSample else written
    }

    /* One holder for the life of the driver; the ~94-per-second poll allocated two
     * objects per call before (the AudioTimestamp was already reused, this one was not). */
    private val out = DriverTimestamp()

    override fun timestamp(): DriverTimestamp? =
        if (track.getTimestamp(timestamp)) {
            out.framePosition = timestamp.framePosition
            out.nanoTime = timestamp.nanoTime
            out
        } else {
            null
        }

    override fun playbackHeadPosition(): Int = track.playbackHeadPosition
}

/** The platform encoding of [encoding]. */
internal fun platformEncodingOf(encoding: DriverEncoding): Int = when (encoding) {
    DriverEncoding.Float -> PlatformAudioFormat.ENCODING_PCM_FLOAT
    DriverEncoding.Pcm16, DriverEncoding.Pcm16Exact -> PlatformAudioFormat.ENCODING_PCM_16BIT
    DriverEncoding.Pcm24Packed -> PlatformAudioFormat.ENCODING_PCM_24BIT_PACKED
    DriverEncoding.Pcm32 -> PlatformAudioFormat.ENCODING_PCM_32BIT
}

/** The device type and product name, which stay the same when a headset is plugged in again. */
private fun routeKeyOf(device: AudioDeviceInfo?): String? = device?.let { "${it.type}:${it.productName}" }
