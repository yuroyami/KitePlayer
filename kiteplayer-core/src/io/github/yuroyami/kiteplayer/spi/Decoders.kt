package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.HwdecStatus
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue

/**
 * The send and receive shape below mirrors what libavcodec actually does, including the cases a
 * simpler interface cannot express: one packet producing zero frames, one packet producing several,
 * and a decoder that must be drained before it will accept more input.
 *
 * A decoder with a different natural shape, for example the browser's `VideoDecoder`, adapts to
 * this one easily. The reverse is not true, which is why this shape was chosen.
 *
 * Epochs are the other half of the contract. A decoder holds frames from packets it has already
 * accepted, so the epoch a frame belongs to is decided when the packet was offered and not when the
 * frame comes out. That is why `send` carries no generation: the only legal way to move a decoder to
 * a new epoch is [VideoDecoder.flush], which drops what is buffered and takes the new generation as
 * its argument. Stamping the new epoch on a send would relabel frames decoded before it.
 */
public interface VideoDecoderFactory {
    /** Null when this factory cannot handle the stream. The engine then tries the next candidate. */
    public suspend fun create(stream: PlayerStreamInfo, hwdec: HwdecPolicy): VideoDecoder?

    /**
     * [create] with the player's deinterlacing policy, which is what the engine calls. The default
     * ignores [deinterlace]; a factory that can deinterlace overrides this.
     */
    public suspend fun create(
        stream: PlayerStreamInfo,
        hwdec: HwdecPolicy,
        deinterlace: io.github.yuroyami.kiteplayer.DeinterlacePolicy,
    ): VideoDecoder? = create(stream, hwdec)

    /** For logs and for the warning emitted when a candidate is skipped. */
    public val name: String
}

/** Decodes one video stream: packets in through [send], frames out through [receive]. The engine closes it. */
public interface VideoDecoder : AutoCloseable {
    /** Whether this decoder runs in hardware or in software, which the playback statistics report. */
    public val hardware: HwdecStatus

    /**
     * What this decoder's frames will be, or null when it cannot say before they exist. The engine
     * checks it against the attached renderer, and a null skips the check: the renderer's refusal
     * of the first frame is then the only answer, as before.
     */
    public val output: FrameShape? get() = null

    /**
     * Offers a packet. A null packet starts the drain that flushes the decoder's internal delay.
     *
     * @return false when the decoder did not accept the packet and the caller must [receive] before
     *         offering again. A platform codec may transiently return null from that receive while
     *         its internal worker makes progress. The caller must retry the same packet, never discard it.
     */
    public suspend fun send(packet: PlayerPacket?): Boolean

    /**
     * @return the next decoded frame, or null when more input is needed. The frame carries the
     *         generation the decoder was in when its packets were offered, which is the generation
     *         the last [flush] set.
     */
    public suspend fun receive(): VideoFrame?

    /**
     * True once [receive] has reported the end of the stream, and until the next [flush].
     *
     * Null from [receive] means two different things, "give me more input" and "there is nothing left",
     * and the engine has to tell them apart: one of the six conditions end of stream is made of is that
     * this decoder has nothing left to give. Without the flag the engine would have to infer it from
     * having sent a null packet and then guess how many null receives are enough, which is how a player
     * ends up either cutting the last frames off or never finishing at all.
     *
     * The engine reads this from its actor while a worker drives the decoder, so it is a pure read:
     * it never throws, closes or changes anything, and a decoder that has a failure to report gives
     * it from its next [receive] on the worker (#806).
     */
    public val isDrained: Boolean

    /**
     * How many damaged inputs this decoder met since it was made, skipped or repaired (#1335), for
     * [io.github.yuroyami.kiteplayer.PlaybackStats.damagedVideoInputs]. The engine reads it from its
     * actor, as it does [isDrained], so it is a pure read. The default is for a decoder that cannot tell.
     */
    public val damagedInputs: Long get() = 0

    /**
     * Discards all internal state and enters [newGeneration].
     *
     * This is the only epoch boundary a decoder has. Every frame received after it carries
     * [newGeneration], and every frame decoded before it is gone rather than relabelled.
     *
     * Called after the queues have been cleared and before any packet of the new generation is
     * offered. The order matters: flushing before the queues are cleared lets a stale packet reach
     * a freshly flushed decoder.
     */
    public suspend fun flush(newGeneration: Generation)

    /**
     * Whether to skip the frames no other frame is predicted from, from the next packet [send]
     * offers until the next call (#468).
     *
     * The engine turns it on while a precise seek decodes its way up to the target, for the packets
     * whose pictures nothing will show, and off again before the pictures it keeps, so the landed
     * picture and every one after it are the same as with no skipping at all. A frame others predict
     * from is always decoded, which is what lets a decoder turn it off at any packet with no flush
     * and carry on undamaged. A [flush] leaves it as it was.
     *
     * The default skips nothing, so a decoder that cannot skip, such as a platform codec, decodes
     * every frame exactly as before. A skipped frame gives no output.
     */
    public fun skipNonReferenceFrames(skip: Boolean) {}

    /**
     * The speed the player plays at, 1 for normal (#1413). A decoder that plans for a frame rate, such
     * as a platform codec, plans for the frame rate times [speed].
     *
     * The engine calls it on the decoder's own worker, before the first packet that goes in at another
     * speed than the last one it told, and a new decoder starts at 1. A [flush] leaves it as it was.
     * It only helps to plan, so a decoder that cannot use it ignores it, as the default does, and it
     * never throws.
     */
    public fun setSpeed(speed: Double) {}

    /**
     * Whether this decoder composes a Dolby Vision frame whose base layer is not a picture of its
     * own before handing it over (#459). The engine passes false when the renderer composes such
     * frames in its shader; the decoder then fills [VideoFrame.dolbyVision] instead. The default
     * ignores it, so a decoder that cannot leave a frame uncomposed composes every frame as before.
     */
    public fun composeDolbyVision(compose: Boolean) {}
}

/** Creates audio decoders. The engine tries the factories in order and uses the first one that answers. */
public interface AudioDecoderFactory {
    /** Null when this factory cannot handle the stream. The engine then tries the next candidate. */
    public suspend fun create(stream: PlayerStreamInfo): AudioDecoder?
    /** For logs and for the warning emitted when a candidate is skipped. */
    public val name: String
}

/** Decodes one audio stream: packets in through [send], PCM out through [receive]. The engine closes it. */
public interface AudioDecoder : AutoCloseable {
    /** What this decoder produces. May change mid-stream, which the engine handles. */
    public val outputFormat: AudioFormat

    /**
     * Offers a packet, or null to start the drain.
     *
     * @return false when the decoder did not accept the packet and the caller must [receive] before
     *         offering it again, as for [VideoDecoder.send]. The player offers the packet again after
     *         a short wait when that [receive] gives null, so a decoder with a worker of its own may
     *         refuse a packet at any time. One that takes no packet and gives no buffer for
     *         [io.github.yuroyami.kiteplayer.BufferPolicy.decoderTimeout] counts as failed.
     */
    public suspend fun send(packet: PlayerPacket?): Boolean
    /** The next decoded buffer, or null when more input is needed. The caller closes it. */
    public suspend fun receive(): AudioBuffer?

    /** True once [receive] has reported the end of the stream. See [VideoDecoder.isDrained]. */
    public val isDrained: Boolean

    /**
     * How many damaged inputs this decoder met since it was made, skipped or repaired (#1335), for
     * [io.github.yuroyami.kiteplayer.PlaybackStats.damagedAudioInputs]. The engine reads it from its
     * actor, as it does [isDrained], so it is a pure read. The default is for a decoder that cannot tell.
     */
    public val damagedInputs: Long get() = 0

    /**
     * How much of the stream's own dynamic range compression to apply (#1820): [strength] from 0 for none
     * to 1 for all of it, and [night] while the night mode is on, when a decoder applies the gain that
     * the stream carries for late hours, or none. The engine calls it on the decoder's own lane before the
     * first packet and after each change, and it counts from the next packet. The default is for a
     * format without such gains.
     */
    public fun setDynamicRange(strength: Float, night: Boolean) {}

    /** The only epoch boundary. See [VideoDecoder.flush]. */
    public suspend fun flush(newGeneration: Generation)
}

/**
 * Creates subtitle decoders.
 *
 * The FFmpeg backend supplies one for SubRip, WebVTT, MP4 timed text and the ASS dialogue tier, and
 * one for the image formats: Blu-ray, DVB, DVD and XSUB.
 * An ASS track's packets are read twice when a [SubtitleTypesetter] is installed: the decoder
 * fills the cue table and the cue flow, and the engine hands the same bytes to the typesetter,
 * which draws them.
 */
public interface SubtitleDecoderFactory {
    /** Null when this factory cannot handle the stream. The engine then tries the next candidate. */
    public suspend fun create(stream: PlayerStreamInfo): SubtitleDecoder?
    /** For logs and for the warning emitted when a candidate is skipped. */
    public val name: String
}

/**
 * Turns subtitle packets into cues. The engine drains it on the actor between packets and flushes
 * it on every seek; see [SubtitleDecoderFactory].
 *
 * Once a track's packets have run out at the end of its stream, the engine sends null, once, and
 * receives what that gives: a decoder that holds its last cue until the next packet, as a closed
 * caption decoder holds the caption on screen, gives it then. A decoder that refuses the null
 * packet is offered it again after its output is received, a few times at most. The next packet
 * after a drain comes only after a [flush].
 */
public interface SubtitleDecoder : AutoCloseable {
    /** Offers a packet, or null to start the drain. False means receive before offering again, as for [VideoDecoder.send]. */
    public suspend fun send(packet: PlayerPacket?): Boolean

    /**
     * @return cues decoded from the packets sent so far. A single packet can produce several cues,
     *         and some formats produce none until the following packet arrives.
     */
    public suspend fun receive(): List<SubtitleCue>

    /** The only epoch boundary. See [VideoDecoder.flush]. */
    public suspend fun flush(newGeneration: Generation)
}

/**
 * Decoded PCM, ready for the engine's filter chain.
 *
 * Unlike a video frame, audio does cross into Kotlin memory. It has to: resampling, channel
 * remixing, tempo change and the drift correction all happen in the engine, and audio is small.
 * One second of 48 kHz stereo float is 384 KB, against 187 MB for a second of 1080p60 video.
 */
public interface AudioBuffer : AutoCloseable {
    /** The media time of the first sample frame. */
    public val pts: Pts
    /** The rate, the channels and the sample format of this buffer. */
    public val format: AudioFormat

    /** Sample frames in this buffer. One frame is one sample for every channel. */
    public val frameCount: Int

    /** The epoch the packets were offered in. See [VideoDecoder.flush]. */
    public val generation: Generation

    /**
     * Whether the decoder already narrowed this sound for the night mode, with the gain that the stream
     * carries for late hours (#1820). The player's own night mode then leaves it alone.
     */
    public val isNightCompressed: Boolean get() = false

    /**
     * Copies channel [channel] into [into] as floats in the range -1 to 1.
     *
     * Float is the engine's internal format because every filter wants it and because it removes
     * clipping between stages. Conversion to the device's format happens once, at the sink boundary.
     */
    public fun copyChannel(channel: Int, into: FloatArray, offset: Int = 0)

    /**
     * Copies every channel into [into] interleaved, frame by frame, starting at [offset]: the
     * [frameCount] times `format.channels` values the engine hands to its ring. The engine reads
     * each buffer through this. The default builds it from [copyChannel] and allocates one channel
     * of scratch per call; a backend whose samples decode straight into this layout overrides it.
     */
    public fun copyInterleaved(into: FloatArray, offset: Int = 0) {
        val channels = format.channels
        val frames = frameCount
        val scratch = FloatArray(frames)
        for (channel in 0 until channels) {
            copyChannel(channel, scratch)
            for (frame in 0 until frames) into[offset + frame * channels + channel] = scratch[frame]
        }
    }
}

/** The shape of PCM: [sampleRate] sample frames a second, each holding [channels] samples of [sampleFormat]. */
public class AudioFormat(
    public val sampleRate: Int,
    public val channels: Int,
    public val sampleFormat: SampleFormat,
    public val channelLayout: ChannelLayout = ChannelLayout.forChannelCount(channels),
    /**
     * Which speaker each channel drives, as the native order mask: one bit per speaker, channels in
     * the order of those bits from the lowest upward.
     *
     * This is what the engine's downmix keys on, and [channels] cannot replace it. Six channels are
     * 5.1 with side surrounds or 5.1 with back surrounds, and a downmix that guesses wrong sends the
     * surround content to speakers the mix never intended. Null when the source declared no layout,
     * or declared one no mask can describe, which is a custom channel order or ambisonics. The engine
     * then falls back to the channel count and says so through a warning.
     */
    public val channelLayoutMask: Long? = null,
) {
    /** Bytes in one sample frame, one sample for every channel. */
    public val bytesPerFrame: Int get() = channels * sampleFormat.bytes

    /** Duration of [frames] sample frames at this rate. */
    public fun durationOf(frames: Int): Pts =
        Pts(if (sampleRate == 0) 0 else frames.toLong() * 1_000_000L / sampleRate)

    /** Sample frames in [duration] at this rate, rounded down. */
    public fun framesIn(duration: Pts): Int =
        (duration.micros * sampleRate / 1_000_000L).toInt()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioFormat) return false
        return sampleRate == other.sampleRate &&
            channels == other.channels &&
            sampleFormat == other.sampleFormat &&
            channelLayout == other.channelLayout &&
            channelLayoutMask == other.channelLayoutMask
    }

    override fun hashCode(): Int {
        var result = sampleRate.hashCode()
        result = 31 * result + channels.hashCode()
        result = 31 * result + sampleFormat.hashCode()
        result = 31 * result + channelLayout.hashCode()
        result = 31 * result + channelLayoutMask.hashCode()
        return result
    }

    override fun toString(): String =
        "AudioFormat(sampleRate=$sampleRate, channels=$channels, sampleFormat=$sampleFormat, " +
            "channelLayout=$channelLayout, channelLayoutMask=$channelLayoutMask)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        sampleRate: Int = this.sampleRate,
        channels: Int = this.channels,
        sampleFormat: SampleFormat = this.sampleFormat,
        channelLayout: ChannelLayout = this.channelLayout,
        channelLayoutMask: Long? = this.channelLayoutMask,
    ): AudioFormat = AudioFormat(
        sampleRate = sampleRate,
        channels = channels,
        sampleFormat = sampleFormat,
        channelLayout = channelLayout,
        channelLayoutMask = channelLayoutMask,
    )
}

/** How one sample is stored: [bytes] wide, as a float when [isFloat] and as a signed integer otherwise. */
public enum class SampleFormat(public val bytes: Int, public val isFloat: Boolean) {
    S16(2, false),
    S24(3, false),
    S32(4, false),
    F32(4, true),
    ;
}

/**
 * Which speaker each channel drives.
 *
 * Modelled explicitly because a wrong mapping is worse than a wrong sample rate: it puts dialogue
 * in a surround speaker, which sounds like a broken file rather than a broken player.
 */
public enum class ChannelLayout {
    Mono,
    Stereo,
    Quad,
    Surround51,
    Surround71,
    /** Something the engine does not model. Channels pass through in source order. */
    Unknown,
    ;

    /** Layouts from channel counts. */
    public companion object {
        /** The usual layout for [channels]: 1 is mono, 2 stereo, 4 quad, 6 is 5.1 and 8 is 7.1. Any other count is [Unknown]. */
        public fun forChannelCount(channels: Int): ChannelLayout = when (channels) {
            1 -> Mono
            2 -> Stereo
            4 -> Quad
            6 -> Surround51
            8 -> Surround71
            else -> Unknown
        }
    }
}
