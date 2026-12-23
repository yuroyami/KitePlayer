package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.AudioEncoding

/**
 * A compressed sound stream as it goes to a receiver that decodes it (#180).
 *
 * [sampleRate] and [channels] are those of the decoded sound, which the receiver plays and which
 * the clock counts in. [codec] is FFmpeg's name of the codec, which the player reports in
 * [io.github.yuroyami.kiteplayer.AudioOutputState.codec].
 *
 * A plain class, not a data class, so that a field can be added later without breaking callers.
 */
public class EncodedAudioFormat(
    public val encoding: AudioEncoding,
    public val sampleRate: Int,
    public val channels: Int,
    public val codec: String,
    /** The bit rate the stream states, in bits per second, or 0 when it states none. A sink sizes its buffer by it (#1156). */
    public val bitrate: Long = 0L,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncodedAudioFormat) return false
        return encoding == other.encoding && sampleRate == other.sampleRate &&
            channels == other.channels && codec == other.codec &&
            bitrate == other.bitrate
    }

    override fun hashCode(): Int {
        var result = encoding.hashCode()
        result = 31 * result + sampleRate
        result = 31 * result + channels
        result = 31 * result + codec.hashCode()
        result = 31 * result + bitrate.hashCode()
        return result
    }

    override fun toString(): String =
        "EncodedAudioFormat(encoding=$encoding, sampleRate=$sampleRate, channels=$channels, codec=$codec, " +
            "bitrate=$bitrate)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        encoding: AudioEncoding = this.encoding,
        sampleRate: Int = this.sampleRate,
        channels: Int = this.channels,
        codec: String = this.codec,
        bitrate: Long = this.bitrate,
    ): EncodedAudioFormat = EncodedAudioFormat(encoding, sampleRate, channels, codec, bitrate)
}

/**
 * An audio sink that can also send a compressed stream unchanged to a receiver (#180).
 *
 * The engine asks [supportsPassthrough] before it makes any decoder for a track. When the answer is
 * yes it opens the sink with [openPassthrough] in place of [AudioSink.open], and the sink then pulls
 * whole encoded units through an [EncodedRenderCallback] for the rest of its life. Every other
 * member of [AudioSink] keeps its meaning, with frames counted in decoded frames.
 *
 * Only Android has a public interface for this. A sink that is not a `PassthroughAudioSink` is
 * never asked, and the track is decoded.
 */
public interface PassthroughAudioSink : AudioSink {
    /**
     * Whether the output the next open would play through takes [format] as it is. Asked on the
     * engine's lane before an open, so it must answer quickly and never throw.
     */
    public fun supportsPassthrough(format: EncodedAudioFormat): Boolean

    /**
     * Opens the device for [format], which [supportsPassthrough] accepted, with [render] as the
     * source of encoded units. Throws when the device refuses after all, and the engine then
     * decodes the track and warns once.
     *
     * @return the format the device opened, which is [format] or, for a fallback the sink chose,
     *         another one: DTS for DTS-HD, or E-AC-3 for E-AC-3 with Atmos.
     */
    public suspend fun openPassthrough(format: EncodedAudioFormat, render: EncodedRenderCallback): EncodedAudioFormat
}

/**
 * Called by a passthrough sink's writer for the next encoded units (#180). The same rules as
 * [AudioRenderCallback] hold: it does not suspend, allocate, lock, log or throw, and it never waits
 * for the feeder.
 */
public fun interface EncodedRenderCallback {
    /**
     * Writes up to [maxUnits] whole encoded units into [destination], never part of one, and
     * answers how many decoded frames they carry, or 0 when none is ready, in which case the sink
     * writes nothing and asks again later.
     *
     * @param startNanos when the units written now start to be heard: the end of what the device
     *        already holds, on the engine's monotonic clock. The clock anchors the end of the last
     *        unit written here at [startNanos] plus the frames it returns. [NOT_STARTED] while the
     *        device only fills its buffer and plays nothing: the clock then waits for the sound.
     */
    public fun onRender(destination: EncodedSinkBuffer, maxUnits: Int, startNanos: Long): Int

    public companion object {
        /** The start time of units written before the device has started to play (#1156). */
        public const val NOT_STARTED: Long = Long.MAX_VALUE
    }
}

/** The bytes a passthrough sink hands to its device, written whole unit by whole unit (#180). */
public interface EncodedSinkBuffer {
    /** How many bytes the buffer still takes. A unit that does not fit is not written. */
    public val remainingBytes: Int

    /** Appends [length] bytes of [source] from [offset]. Throws when they do not fit. */
    public fun write(source: ByteArray, offset: Int, length: Int)
}
