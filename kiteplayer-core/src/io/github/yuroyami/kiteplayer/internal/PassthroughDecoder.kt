package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.AudioBuffer
import io.github.yuroyami.kiteplayer.spi.AudioDecoder
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.EncodedAudioFormat
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.SampleFormat

/**
 * Stands where a decoder stands for a track that passes through to a receiver (#180). It decodes
 * nothing: each packet comes back as one [EncodedAudioBuffer] with its bytes, its timestamp and the
 * decoded frames it carries, read from the bitstream. With [coreOnly], each DTS-HD unit is cut to
 * its DTS core first.
 *
 * A packet whose header cannot be read is dropped and counted in [dropped], because a receiver
 * would play it as noise or not at all.
 */
internal class PassthroughDecoder(
    val format: EncodedAudioFormat,
    private val coreOnly: Boolean,
) : AudioDecoder {

    /** The decoded format the receiver plays, which the engine sizes and dates by. */
    override val outputFormat: AudioFormat = AudioFormat(format.sampleRate, format.channels, SampleFormat.S16)

    private var pending: EncodedAudioBuffer? = null
    private var generation = Generation(0)
    private var draining = false
    private var drained = false
    private var lastEndUs: Long? = null

    /** Packets dropped because their header could not be read. */
    var dropped: Int = 0
        private set

    override suspend fun send(packet: PlayerPacket?): Boolean {
        if (pending != null) return false
        if (packet == null) {
            draining = true
            return true
        }
        val raw = packet.copyBytes()
        val bytes = if (coreOnly) dtsCore(raw, 0, raw.size) else raw
        val frames = bytes?.let { encodedFrames(format.encoding, it, 0, it.size, format.sampleRate) }
        if (bytes == null || frames == null || frames <= 0) {
            dropped++
            return true
        }
        // A packet with no timestamp follows the one before it.
        val pts = packet.pts ?: lastEndUs?.let(::Pts) ?: Pts(0)
        lastEndUs = pts.micros + framesToMicros(frames.toLong(), format.sampleRate)
        pending = EncodedAudioBuffer(pts, outputFormat, frames, generation, bytes)
        return true
    }

    override suspend fun receive(): AudioBuffer? {
        val next = pending
        if (next != null) {
            pending = null
            return next
        }
        if (draining) drained = true
        return null
    }

    override val isDrained: Boolean get() = drained

    override suspend fun flush(newGeneration: Generation) {
        pending = null
        generation = newGeneration
        draining = false
        drained = false
        lastEndUs = null
    }

    override fun close() {
        pending = null
    }
}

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
