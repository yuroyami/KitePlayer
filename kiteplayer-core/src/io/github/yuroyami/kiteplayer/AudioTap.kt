package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.AudioFormat

/**
 * Sees every block of decoded audio on its way to the speaker.
 *
 * For a level meter, a spectrum or a visualiser: anything that wants the sound the player is
 * actually playing, with the time each block plays at. Attach one with [KitePlayer.attachAudioTap].
 *
 * The engine calls it on the audio feed worker, once per decoded block, after a seek has trimmed
 * the block that straddles its target and before any conversion. So the samples are in the
 * decoder's own rate and layout, and the time is on the media's own axis at any playback speed.
 *
 * That worker also feeds the audio device. A tap that takes long starves the device and the sound
 * breaks up, so copy what you need and return. A tap that throws is detached and reported as
 * [PlaybackWarning.AudioTapFailed], and playback carries on.
 */
public interface AudioTap {

    /**
     * One block of decoded audio that plays at [pts].
     *
     * [interleaved] holds [frames] sample frames of [AudioFormat.channels] floats each, from index
     * zero. It is the engine's own array and it is reused for the next block, so copy what you keep.
     */
    public fun onAudio(pts: Pts, interleaved: FloatArray, frames: Int, format: AudioFormat)

    /**
     * A block with its continuous audio timeline identity, matching [KitePlayer.audioClock].
     *
     * The engine calls this overload. The default forwards to the original callback so existing
     * taps keep working. Asynchronous consumers retain [generation] with their copied PCM and
     * reject old work after a discontinuity, even when its timestamp equals the new position.
     */
    public fun onAudio(generation: Generation, pts: Pts, interleaved: FloatArray, frames: Int, format: AudioFormat) {
        onAudio(pts, interleaved, frames, format)
    }

    /**
     * Whatever the tap holds is stale: the player sought, changed the audio track or opened a new
     * audio path, and the next [onAudio] continues from somewhere else. It may arrive on another
     * thread than [onAudio].
     */
    public fun onDiscontinuity() {}

    /**
     * Retires all deliveries before [generation]. May race with a callback still completing from
     * a retired session; that callback retains its old generation. The default notifies legacy taps.
     */
    public fun onDiscontinuity(generation: Generation) {
        onDiscontinuity()
    }

    /**
     * The next [onAudio] belongs to [generation] and continues from somewhere else, as after a
     * discontinuity, but the blocks before it are still to be heard: they are in the output's buffer,
     * and the new ones play right after them. A gapless join, a repeat, an A-B loop and a crossfade do this.
     *
     * [KitePlayer.audioClock] stays on the old generation until the new sound is heard. A tap that
     * draws what is heard keeps what it holds until then. The default treats it as any other
     * discontinuity.
     *
     * With [sameItem] the new blocks are of the item that plays, as at a repeat. Without it they are
     * of the next one, so what a tap learned about the item, such as its loudness, ends with it.
     */
    public fun onContinuation(generation: Generation, sameItem: Boolean) {
        onDiscontinuity(generation)
    }
}
