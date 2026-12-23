package io.github.yuroyami.kiteplayer.audioviz.viz

import io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame
import kotlin.math.round

/**
 * The palette actually drawn with: the one asked for, reached gradually, and leaning slightly
 * towards the key of the music.
 *
 * A change of palette fades over eight accepted pulses instead of cutting, by blending the old colours into the
 * new ones; with no tempo it takes three seconds. When the key is clear, every hue turns up to twenty
 * degrees towards the key's own colour, so two songs in the same palette still look a little different.
 * The lean comes in over two seconds, its hue moves at most a quarter turn a second, and the turn of
 * the palette moves at most [TURN_PER_SECOND] degrees a second, also where the key passes the hue opposite
 * the palette's and the short way round changes sides (#1474). This is the one place that leans, for every
 * drawing: a drawing reads the turn from [VizPalette.keyTurn] when its colours do not come from the palette. When the key
 * becomes unknown the lean keeps its hue and fades out over eight seconds instead of snapping back.
 *
 * A drawing's own colours under the Artist palette are locked: `lean = false` eases the lean to
 * zero over two seconds and keeps it there.
 */
internal class PaletteFade {
    private var target: VizPalette? = null
    private var from: VizPalette? = null
    private var mixed: VizPalette? = null
    private var progress = 1f
    private var leanedFrom: VizPalette? = null
    private var leanedBy = 0f
    private var leaned: VizPalette? = null
    private var leanHue = 0f
    private var leanAmount = 0f
    private var turn = 0f
    private var hasLeanHue = false

    fun advance(wanted: VizPalette, frame: SpectrumFrame, deltaSeconds: Float, lean: Boolean = true): VizPalette =
        leanTowardsKey(blend(wanted, frame, deltaSeconds), frame, deltaSeconds, lean)

    /** Shows [palette] at once, with no fade from what was shown. The lean is kept. */
    fun snapTo(palette: VizPalette) {
        target = palette
        mixed = palette
        from = null
        progress = 1f
    }

    /** Forgets everything, as a new fade would. */
    fun reset() {
        target = null
        from = null
        mixed = null
        progress = 1f
        leanedFrom = null
        leanedBy = 0f
        leaned = null
        leanHue = 0f
        leanAmount = 0f
        turn = 0f
        hasLeanHue = false
    }

    private fun blend(wanted: VizPalette, frame: SpectrumFrame, deltaSeconds: Float): VizPalette {
        val shown = mixed
        if (shown == null) {
            target = wanted
            mixed = wanted
            return wanted
        }
        if (wanted !== target) {
            from = shown
            target = wanted
            progress = 0f
        }
        if (progress >= 1f) return shown
        val seconds = if (frame.rhythm?.usable == true) 8f * 60f / frame.bpm else 3f
        progress = (progress + deltaSeconds / seconds).coerceAtMost(1f)
        val eased = progress * progress * (3f - 2f * progress)
        val next = if (progress >= 1f) wanted else (from ?: wanted).mixedWith(wanted, eased)
        mixed = next
        return next
    }

    private fun leanTowardsKey(base: VizPalette, frame: SpectrumFrame, deltaSeconds: Float, lean: Boolean): VizPalette {
        // A plain test rather than takeIf, which boxes the Float on every step.
        val dt = if (deltaSeconds.isFinite() && deltaSeconds > 0f) deltaSeconds else 0f
        val sure = if (lean) ((frame.keyConfidence - 0.6f) / 0.4f).coerceIn(0f, 1f) else 0f
        if (sure > 0f) {
            if (!hasLeanHue) {
                leanHue = frame.keyHue
                hasLeanHue = true
            } else {
                var step = frame.keyHue - leanHue
                if (step > 0.5f) step -= 1f
                if (step < -0.5f) step += 1f
                leanHue += step.coerceIn(-HUE_TURNS_PER_SECOND * dt, HUE_TURNS_PER_SECOND * dt)
                leanHue -= kotlin.math.floor(leanHue)
            }
        }
        // Rise over two seconds; fall over eight, keeping the last hue while it fades.
        // Locked colours ease out at the rise rate rather than the slow fade.
        leanAmount = if (sure >= leanAmount) minOf(sure, leanAmount + dt / RISE_SECONDS)
            else maxOf(sure, leanAmount - dt / if (lean) FADE_SECONDS else RISE_SECONDS)
        if (!hasLeanHue) return base
        var towards = leanHue * 360f - base.baseHue
        while (towards > 180f) towards -= 360f
        while (towards < -180f) towards += 360f
        // Whole degrees only, so the palette is rebuilt when the lean moves rather than every frame.
        val wanted = towards.coerceIn(-MOST_TURN, MOST_TURN) * leanAmount
        turn += (wanted - turn).coerceIn(-TURN_PER_SECOND * dt, TURN_PER_SECOND * dt)
        val degrees = round(turn)
        if (degrees == 0f) return base
        if (base !== leanedFrom || degrees != leanedBy) {
            leaned = base.turned(degrees)
            leanedFrom = base
            leanedBy = degrees
        }
        return leaned ?: base
    }

    private companion object {
        const val HUE_TURNS_PER_SECOND = 0.25f
        const val RISE_SECONDS = 2f

        /** The most a palette turns towards the key, in degrees, and the most the turn moves in a second. */
        const val MOST_TURN = 20f
        const val TURN_PER_SECOND = 20f
        const val FADE_SECONDS = 8f
    }
}
