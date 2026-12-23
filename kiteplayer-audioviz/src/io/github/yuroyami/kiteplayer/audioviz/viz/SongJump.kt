package io.github.yuroyami.kiteplayer.audioviz.viz

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame

/**
 * Finds where the sound does not go on from the frame before: a seek, the next song, another audio
 * track, a new analysis. A drawing starts over there, so nothing of the old sound stays in the
 * picture and nothing it did, such as a breakdown that closed it, holds the new sound back (#1119).
 */
internal class SongJump {
    private var generation: Generation? = null
    private var revision = 0L
    private var pts = Long.MIN_VALUE

    /** Notes [frame], after [startOver] when the sound jumped. [startOver] may call [reset]. */
    inline fun follow(frame: SpectrumFrame, startOver: () -> Unit) {
        if (jumpedTo(frame)) startOver()
        note(frame)
    }

    fun jumpedTo(frame: SpectrumFrame): Boolean {
        val before = generation ?: return false
        return frame.generation != before || frame.analysisRevision != revision || frame.ptsMicros < pts - BACKWARD_MICROS
    }

    fun note(frame: SpectrumFrame) {
        generation = frame.generation
        revision = frame.analysisRevision
        pts = frame.ptsMicros
    }

    fun reset() {
        generation = null
    }

    private companion object {
        /** A step back shorter than this is the clock being corrected, not a seek. */
        const val BACKWARD_MICROS = 250_000L
    }
}
