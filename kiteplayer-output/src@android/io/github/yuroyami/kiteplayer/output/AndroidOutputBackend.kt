package io.github.yuroyami.kiteplayer.output

import android.content.Context
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import io.github.yuroyami.kiteplayer.spi.SubtitleRasterizer

/**
 * The Android output half: [AndroidMonotonicClock] paired with [AudioTrackSinkFactory], and null
 * for video.
 *
 * The pairing is the contract, not a convenience: `AudioTimestamp.nanoTime` reports on the
 * `System.nanoTime` (CLOCK_MONOTONIC) base, the sink anchors the master clock to deadlines computed from it,
 * and this object is what stops a caller assembling that sink with a clock on any other base.
 *
 * Video is null for the reason the SPI KDoc gives for windowing systems: a renderer needs a
 * Surface and only the application knows which one. The application builds an
 * [AndroidSurfaceVideoRenderer] over its own Surface and attaches it through the player facade,
 * exactly like the Apple samples attach theirs.
 */
public object AndroidOutputBackend : OutputBackend {
    override val clock: MonotonicClock get() = AndroidMonotonicClock
    override val audioSink: AudioSinkFactory = AudioTrackSinkFactory()

    /** StaticLayout does the line breaking, bidi and shaping; see the rasteriser's own KDoc. */
    override val subtitleRasterizer: SubtitleRasterizer = AndroidSubtitleRasterizer()

    /** Whether the viewer turned animations off in the system's settings. */
    override val reducesMotion: Boolean get() = !android.animation.ValueAnimator.areAnimatorsEnabled()

    /**
     * This backend with a [context] its audio can ask about the route, so it can say how many
     * channels the output carries, which [io.github.yuroyami.kiteplayer.AudioConfig.matchOutputChannels]
     * needs (#466), and whether Android's spatialiser places a surround track around the listener
     * (#699). Everything else is this backend's own.
     */
    public fun withContext(context: Context): OutputBackend = object : OutputBackend by AndroidOutputBackend {
        override val audioSink: AudioSinkFactory = AudioTrackSinkFactory(context)
    }
}
