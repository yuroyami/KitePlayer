package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.AudioFormat

/**
 * An app's own change of the sound: a hearing filter, a room, a voice changer. Put one in with
 * [KitePlayer.attachAudioEffect]. To only read the sound, use an [AudioTap].
 *
 * The player calls every member on the thread that feeds the audio device, one call at a time. An effect that takes
 * long starves the device and the sound breaks up, so do no file or network work in it. A setting that another thread
 * changes must be safe to read here, and the listener hears the change once the buffered sound has played, about a
 * fifth of a second later.
 *
 * An effect gives back as many frames as it gets, because the picture follows the sound's length. It may hold some for
 * a while, up to ten seconds, and gives the rest in [finish]. To change the speed use [KitePlayer.setSpeed].
 *
 * An effect that throws, or gives back more than it got, is taken out with [PlaybackWarning.AudioEffectFailed]. The
 * sound it still held plays unchanged, and playback goes on.
 *
 * One effect belongs to one player at a time. Sound that goes to a receiver undecoded passes no effect.
 */
public interface AudioEffect {
    /**
     * How many frames of its own the effect puts in front of the sound after a [start], as a filter that looks ahead
     * does when it answers with silence first. The player reads this after each [start] and leaves that many frames
     * out, so the sound stays with the picture and no gap plays. Zero for an effect that gives back nothing until it
     * has the real first frame.
     */
    public val delayFrames: Int get() = 0

    /**
     * New sound begins, in [format], and nothing the effect remembers belongs to it. Called before the first block,
     * and again after a seek, a change of the track and a change of the format. The samples are always floats,
     * whatever [AudioFormat.sampleFormat] the file has. Two items that join with no gap are one sound, so the second
     * brings no start unless its format differs.
     */
    public fun start(format: AudioFormat)

    /** Changes [block], either by writing into its samples or by [AudioEffectBlock.replace]. */
    public fun process(block: AudioEffectBlock)

    /**
     * The sound ends here, or the effect is being taken out. Give what is still held with [AudioEffectBlock.replace];
     * [block] comes empty. What goes past the length of the sound is cut, and what is missing plays unchanged. A
     * [start] comes before any other block.
     */
    public fun finish(block: AudioEffectBlock) {}
}

/** Where an [AudioEffect] sits. See [KitePlayer.attachAudioEffect]. */
public enum class AudioEffectPlace {
    /** Before every step of the player: the samples have the file's own rate and channels, at the speed of the file. */
    BeforePlayer,

    /**
     * After the player's own steps, the speed, the channel mix, the equalizer and the levels: the samples have the
     * device's rate and channels, and are what is heard but for the volume, which comes last.
     */
    AfterPlayer,
}

/** One block of sound for an [AudioEffect], valid only during the call that gets it. */
public class AudioEffectBlock internal constructor() {
    /**
     * The samples, one for each channel of a frame and then the next frame, from index zero. Only the first
     * [frames] frames count. Write into it to change the sound in place.
     */
    public var samples: FloatArray = FloatArray(0)
        private set

    /** How many frames [samples] holds, each with one sample for every channel. */
    public var frames: Int = 0
        private set

    /** The rate and the channels of [samples]. */
    public lateinit var format: AudioFormat
        private set

    /** When the first frame that came in plays, in microseconds of the item, or null when that is not known. */
    public var timeMicros: Long? = null
        private set

    /**
     * Gives back [frames] frames of [samples] from [offsetFrames] on in place of what came in. Zero frames holds all
     * of it. The player copies them, so the array stays the effect's own. A second call in one block replaces the first.
     */
    @Throws(IllegalArgumentException::class)
    public fun replace(samples: FloatArray, frames: Int, offsetFrames: Int = 0) {
        val channels = format.channels
        require(frames >= 0 && offsetFrames >= 0 && (offsetFrames.toLong() + frames) * channels <= samples.size) {
            "$frames frames of $channels channels from frame $offsetFrames do not fit an array of ${samples.size}"
        }
        if (samples !== this.samples && this.samples.size < frames * channels) this.samples = FloatArray(frames * channels)
        samples.copyInto(this.samples, 0, offsetFrames * channels, (offsetFrames + frames) * channels)
        this.frames = frames
    }

    internal fun fill(source: FloatArray, frames: Int, format: AudioFormat, timeMicros: Long?) {
        this.format = format
        this.timeMicros = timeMicros
        replace(source, frames)
    }
}
