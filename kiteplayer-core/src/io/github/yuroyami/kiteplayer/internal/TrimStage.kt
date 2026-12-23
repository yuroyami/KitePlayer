package io.github.yuroyami.kiteplayer.internal

/**
 * A per-channel pre-gain on the way into the ring.
 *
 * Two knobs need this and neither of them is the volume. ReplayGain is a property of the MATERIAL,
 * measured by whoever encoded it, so it is applied once when a track opens and never touched again;
 * putting it here costs one multiply per sample on the feeder's thread and nothing on the device's.
 * The user's volume is the opposite kind of thing and lives in the ring, because a gain applied on
 * the way in cannot reach audio already buffered and would stay inaudible for the ring's whole
 * depth. Do not move either one to the other's side.
 *
 * Per channel rather than one scalar because balance is the next thing to use it, and a single
 * scalar cannot express a balance at all.
 *
 * [isIdentity] is what keeps this free: every gain at unity means the stage is skipped entirely
 * rather than multiplying a buffer by ones, so an ordinary file with no tags pays nothing.
 *
 * A change while sound flows moves from the gain the stage stands at to the new one over [rampFrames],
 * because a step in the gain is a click (#1122). A stage that has played nothing since it was made or
 * reset takes its gains at once. The feeder writes the gains before every buffer, so a value that is
 * already the target moves nothing.
 *
 * Not thread safe, and it does not need to be: the feeder owns it, and a change is applied by that
 * same worker between buffers.
 */
internal class TrimStage(val channels: Int, private val rampFrames: Int = 0) {

    init {
        require(channels >= 1) { "a trim stage needs at least one channel, was $channels" }
    }

    /** The gains the stage goes to, and where a ramp to them began. */
    private val gains = FloatArray(channels) { 1f }
    private val from = FloatArray(channels) { 1f }

    /** Frames of the ramp still to play, counting down from [rampFrames]. */
    private var rampLeft = 0

    /** True once sound has passed, after which a change ramps. */
    private var started = false

    /** True while every channel is at unity, in which case [apply] does nothing at all. */
    val isIdentity: Boolean get() = rampLeft == 0 && atUnity

    private var atUnity = true

    /** Sets every channel to [gain]. */
    fun setAll(gain: Float) {
        require(gain.isFinite() && gain >= 0f) { "a trim gain must be finite and not negative, was $gain" }
        if (gains.all { it == gain }) return
        startRamp()
        gains.fill(gain)
        atUnity = gain == 1f
    }

    /** Sets one gain per channel, in the interleave's own order. */
    fun set(perChannel: FloatArray) {
        require(perChannel.size == channels) {
            "a trim needs one gain per channel: $channels wanted, ${perChannel.size} given"
        }
        require(perChannel.all { it.isFinite() && it >= 0f }) {
            "every trim gain must be finite and not negative, got ${perChannel.toList()}"
        }
        if (perChannel.contentEquals(gains)) return
        startRamp()
        perChannel.copyInto(gains)
        atUnity = gains.all { it == 1f }
    }

    /** Begins a ramp from the gain each channel stands at, or none when no sound has passed. */
    private fun startRamp() {
        if (!started || rampFrames <= 0) return
        val weight = 1f - rampLeft.toFloat() / rampFrames
        for (channel in 0 until channels) from[channel] += (gains[channel] - from[channel]) * weight
        rampLeft = rampFrames
    }

    /** Ends a ramp where it was going, for a seek: the next sound follows nothing. */
    fun reset() {
        rampLeft = 0
        started = false
    }

    /**
     * Scales the first [frames] sample frames of interleaved [samples] in place.
     *
     * Only those frames: the pipeline reuses one buffer across calls, so its tail holds audio from
     * an earlier and longer conversion that has already been handed on.
     */
    fun apply(samples: FloatArray, frames: Int) {
        if (frames <= 0) return
        started = true
        if (isIdentity) return
        var base = 0
        for (frame in 0 until frames) {
            if (rampLeft > 0) {
                rampLeft--
                val weight = 1f - rampLeft.toFloat() / rampFrames
                for (channel in 0 until channels) {
                    samples[base + channel] *= from[channel] + (gains[channel] - from[channel]) * weight
                }
            } else {
                for (channel in 0 until channels) samples[base + channel] *= gains[channel]
            }
            base += channels
        }
    }
}
