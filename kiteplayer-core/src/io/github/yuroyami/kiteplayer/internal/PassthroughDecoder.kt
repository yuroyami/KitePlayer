package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioEncoding
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.AudioBuffer
import io.github.yuroyami.kiteplayer.spi.AudioDecoder
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.EncodedAudioFormat
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlin.concurrent.Volatile

/**
 * Stands where a decoder stands for a track that passes through to a receiver (#180). It decodes
 * nothing: each packet comes back as one [EncodedAudioBuffer] with its bytes, its timestamp and the
 * decoded frames it carries, read from the bitstream. With [coreOnly], each DTS-HD unit is cut to
 * its DTS core first.
 *
 * A packet whose header cannot be read is dropped and counted in [dropped], because a receiver
 * would play it as noise or not at all. After [UNREADABLE_LIMIT] of them in a row [unreadable] says
 * so, and the engine decodes the track (#1178). TrueHD starts at a unit with a major sync, because a
 * receiver plays nothing before one.
 */
internal class PassthroughDecoder(
    val format: EncodedAudioFormat,
    private val coreOnly: Boolean,
    /** Makes the decoder that takes over when the output refuses after all, or null when none can. */
    private val decoding: suspend () -> AudioDecoder? = { null },
) : AudioDecoder {

    private val encodedFormat = AudioFormat(format.sampleRate, format.channels, SampleFormat.S16)

    /** The decoder of a track whose units the output refused at its open (#1148). */
    private var instead: AudioDecoder? = null

    /** False once the track is decoded after all. */
    val passes: Boolean get() = instead == null

    /**
     * Decodes the track from here on, before any packet has come. False when no decoder takes it.
     * Belongs to the audio decode lane, like the rest of a decoder.
     */
    suspend fun decodeInstead(): Boolean {
        val decoder = decoding() ?: return false
        decoder.flush(generation)
        instead = decoder
        return true
    }

    /** The decoded format the receiver plays, which the engine sizes and dates by. */
    override val outputFormat: AudioFormat get() = instead?.outputFormat ?: encodedFormat

    private var pending: EncodedAudioBuffer? = null
    private var generation = Generation(0)
    private var draining = false
    private var drained = false
    private var lastEndUs: Long? = null

    private var unreadableInARow = 0
    private var awaitsSync = format.encoding == AudioEncoding.DolbyTrueHd

    /** True once so many packets in a row could not be read that the track gives no sound this way. */
    @Volatile
    var unreadable: Boolean = false
        private set

    /** Packets dropped because their header could not be read. */
    var dropped: Int = 0
        private set

    override suspend fun send(packet: PlayerPacket?): Boolean {
        instead?.let { return it.send(packet) }
        if (pending != null) return false
        if (packet == null) {
            draining = true
            return true
        }
        val raw = packet.copyBytes()
        val bytes = if (coreOnly) dtsCore(raw, 0, raw.size) else raw
        val frames = bytes?.let { encodedFrames(format.encoding, it, 0, it.size, format.sampleRate) }
        // A unit the writer of the device has no room for would stay at the head of the queue for ever.
        if (bytes == null || frames == null || frames <= 0 || bytes.size > MAX_UNIT_BYTES) {
            dropped++
            if (++unreadableInARow >= UNREADABLE_LIMIT) unreadable = true
            return true
        }
        unreadableInARow = 0
        if (awaitsSync) {
            if (!hasTrueHdMajorSync(bytes, 0, bytes.size)) return true
            awaitsSync = false
        }
        // A packet with no timestamp follows the one before it.
        val pts = packet.pts ?: lastEndUs?.let(::Pts) ?: Pts(0)
        lastEndUs = pts.micros + framesToMicros(frames.toLong(), format.sampleRate)
        pending = EncodedAudioBuffer(pts, outputFormat, frames, generation, bytes)
        return true
    }

    override suspend fun receive(): AudioBuffer? {
        instead?.let { return it.receive() }
        val next = pending
        if (next != null) {
            pending = null
            return next
        }
        if (draining) drained = true
        return null
    }

    override val isDrained: Boolean get() = instead?.isDrained ?: drained

    override suspend fun flush(newGeneration: Generation) {
        instead?.flush(newGeneration)
        pending = null
        generation = newGeneration
        draining = false
        drained = false
        lastEndUs = null
        awaitsSync = format.encoding == AudioEncoding.DolbyTrueHd
    }

    override fun close() {
        instead?.close()
        pending = null
    }

    private companion object {
        /** About a quarter of a second of AC-3. A damaged spot in a file is shorter. */
        const val UNREADABLE_LIMIT = 8

        /** The buffer of the Android writer. No unit that a receiver takes is near it. */
        const val MAX_UNIT_BYTES = 256 * 1024
    }
}

/** The compressed format [this] passes through, or null for a decoder that decodes. */
internal val AudioDecoder?.passing: EncodedAudioFormat?
    get() = (this as? PassthroughDecoder)?.takeIf { it.passes }?.format

/** One encoded unit on its way to a passthrough output (#180). It holds no samples. */
internal class EncodedAudioBuffer(
    override val pts: Pts,
    override val format: AudioFormat,
    override val frameCount: Int,
    override val generation: Generation,
    val bytes: ByteArray,
) : AudioBuffer {
    override fun copyChannel(channel: Int, into: FloatArray, offset: Int) =
        error("an encoded unit has no samples; it passes through to the receiver")

    override fun copyInterleaved(into: FloatArray, offset: Int) =
        error("an encoded unit has no samples; it passes through to the receiver")

    override fun close() = Unit
}
