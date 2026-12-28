package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.dsl.DecoderOptions

/**
 * The gains that a Dolby Digital stream carries (#1820), and what a decoder is to do with them.
 *
 * FFmpeg reads its options when a decoder opens, so a change opens another decoder. That one first gets
 * the packet before, whose second half overlaps with the next one, and the sound goes on without a click.
 */
internal class DolbyGain(private val codec: String) {
    private var strength = 1f
    private var night = false

    /** Whether the open decoder has other options than the ones wanted now. */
    var isStale: Boolean = false
        private set

    /** Whether the stream has a gain for late hours. A word of 0 dB in every frame is what an encoder writes for none. */
    private var hasLateGain = false

    val applies: Boolean get() = codec == "ac3" || codec == "eac3"

    /** Whether a sound decoded now is narrowed for the night already. */
    val narrowsForNight: Boolean get() = night && hasLateGain

    fun want(strength: Float, night: Boolean) {
        if (!applies || strength == this.strength && night == this.night) return
        this.strength = strength
        this.night = night
        isStale = true
    }

    /** The options of the decoder that opens now. The late gain takes the place of the other one. */
    fun takeOptions(): DecoderOptions {
        isStale = false
        val options = if (night) mapOf("heavy_compr" to "1", "drc_scale" to "0") else mapOf("drc_scale" to strength.toString())
        return DecoderOptions(options = options)
    }

    /** Looks for the late gain in the first [HEADER_BYTES] of a frame. */
    fun read(header: ByteArray) {
        if (!hasLateGain) hasLateGain = lateGainWord(header).let { it != null && it != 0 }
    }

    /**
     * FFmpeg 9.1 applies the late gain to AC-3 only (yuroyami/KiteFFmpeg#601). E-AC-3 takes the player's own
     * night mode until that is fixed, and then this is [applies].
     */
    private val hasLateOption: Boolean get() = codec == "ac3"

    /** Whether the frames have to be [read] still. */
    val reads: Boolean get() = hasLateOption && !hasLateGain

    companion object {
        const val HEADER_BYTES = 9
    }
}

/**
 * The `compr` word of an AC-3 or E-AC-3 frame, the gain for late hours, or null when it has none. The
 * two headers hold `bsid`, which tells them apart, at the same place (ETSI TS 102 366, 4.3 and E.1.2).
 */
internal fun lateGainWord(header: ByteArray): Int? {
    if (header.size < DolbyGain.HEADER_BYTES) return null
    fun bits(at: Int, count: Int): Int =
        (at until at + count).fold(0) { value, bit -> value * 2 + (header[bit / 8].toInt() shr (7 - bit % 8) and 1) }
    if (bits(0, 16) != 0x0B77) return null
    val bsid = bits(40, 5)
    var at = if (bsid in 11..16) {
        45
    } else if (bsid <= 10) {
        val mode = bits(48, 3)
        // The levels of the centre and the surrounds, the Dolby Surround mark and the bit of the bass channel.
        51 + (if (mode and 1 != 0 && mode != 1) 2 else 0) + (if (mode and 4 != 0) 2 else 0) + (if (mode == 2) 2 else 0) + 1
    } else {
        return null
    }
    at += 5
    return if (bits(at, 1) == 1) bits(at + 1, 8) else null
}
