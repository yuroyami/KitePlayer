package io.github.yuroyami.kiteplayer.audioviz.viz

/**
 * How long the processor spent preparing each part of a frame, in milliseconds, smoothed.
 *
 * Hand one to a surface and read it whenever you like, for example once a frame in a readout. It
 * counts time spent on this side only: on a graphics card the drawing itself happens later,
 * elsewhere, and is not seen here.
 */
public class RenderStats {
    /** Drawing the picture itself. */
    public var scene: Float = 0f
        internal set

    /** Bending and fading the previous frame, for drawings with a trail. */
    public var warp: Float = 0f
        internal set

    /** The finishing pass: glow, fringes, corners and grain. */
    public var post: Float = 0f
        internal set

    /** The full-screen ground under the drawing. */
    public var ground: Float = 0f
        internal set

    /** The sharp layer drawn over the echoes. */
    public var front: Float = 0f
        internal set

    /** How much of the canvas the feedback buffers cover at the moment, 0 to 1. */
    public var scale: Float = 1f
        internal set

    /**
     * The whole composed frame, smoothed: one or two drawings, their echoes, their fronts and the
     * finishing pass. This is the cost the surface's [RenderQuality] holds to [budget].
     */
    public var frame: Float = 0f
        internal set

    /** What [frame] may cost on the display in use, in milliseconds. 0 before the first frame. */
    public var budget: Float = 0f
        internal set

    /**
     * What the surface gave up to keep [frame] inside [budget] when these numbers were taken. Read
     * it beside them: a cheaper frame with something given up is a trade, not a faster drawing.
     */
    public var givenUp: Set<VizQualityStep> = emptySet()
        internal set

    internal fun addScene(millis: Float) {
        scene += (millis - scene) * SMOOTHING
    }

    internal fun addWarp(millis: Float) {
        warp += (millis - warp) * SMOOTHING
    }

    internal fun addPost(millis: Float) {
        post += (millis - post) * SMOOTHING
    }

    internal fun addGround(millis: Float) {
        ground += (millis - ground) * SMOOTHING
    }

    internal fun addFront(millis: Float) {
        front += (millis - front) * SMOOTHING
    }

    private companion object {
        const val SMOOTHING = 0.1f
    }
}

/**
 * One thing a surface gives up when a composed frame costs more than its budget, listed in the
 * order it gives them up.
 *
 * Soft detail goes first and the frame's timing, the sharp foreground and the flash bound are
 * never given up. Every step leaves a picture that is still the drawing named on screen.
 */
public enum class VizQualityStep {
    /** The finishing pass's glow. */
    Glow,

    /**
     * The echo buffer runs smaller, for a drawing that declares [VizQualityControl.EchoResolution]
     * or declares no mapping. The front stays at the output's resolution.
     */
    EchoResolution,

    /** Half the cap of each spawned pool, for a drawing that declares [VizQualityControl.BoundedPool]. */
    BoundedPool,

    /** During a change of drawing, the outgoing drawing's echo layer is drawn on every other frame. */
    OutgoingSceneRate,
}

/**
 * The governor of a surface: it holds the cost of each whole composed frame inside a budget.
 *
 * It measures what each frame costs, one or two drawings, their echoes, their fronts and the
 * finishing pass, and compares that with the display's refresh period, leaving the rest of the
 * period to the interface around the surface. Over budget it gives up [VizQualityStep]s in their
 * order, soft detail first, and takes them back in the reverse order while frames are quick again.
 * [givenUp] says what is given up at the moment. With [dynamic] off it gives up nothing and the
 * buffers stay at [scale].
 *
 * Only drawings with a trail render into a buffer; the rest draw straight onto the canvas and are
 * not affected by [scale] and [current].
 */
public class RenderQuality(scale: Float = 1f, public var dynamic: Boolean = true) {

    /** What the governor has given up at the moment, empty while every frame fits. */
    public var givenUp: Set<VizQualityStep> = emptySet()
        private set

    /** The most of the canvas the buffers may cover, from a quarter to all of it. */
    public var scale: Float = scale.coerceIn(SMALLEST, 1f)
        set(value) {
            field = value.coerceIn(SMALLEST, 1f)
        }

    /** What is in use at this moment: [scale], or less while frames are running slow. */
    public var current: Float = this.scale
        private set

    private var slowFrames = 0

    /** Takes note of how long the last frame took and adjusts [current]. */
    internal fun afterFrame(millis: Float, deltaSeconds: Float) {
        if (!dynamic) {
            current = scale
            return
        }
        // The limits were set for a 60 Hz frame, and they scale with the frame the display really
        // has: on a 120 Hz screen 11 ms of trail work is more than a whole frame, and the 60 Hz
        // limits held it there for good (#658). Never above the 60 Hz frame, so a stall, whose step
        // is long, does not raise them, and a 60 Hz display meets exactly the limits it always had.
        val share = (deltaSeconds * 60f).takeIf { it.isFinite() && it > 0f }?.coerceIn(SMALLEST_SHARE, 1f) ?: 1f
        val slowMillis = SLOW_MILLIS * share
        if (millis > slowMillis * 2f) {
            // Raster cost grows with area. Avoid spending several more half-second frames making
            // tiny reductions, and leave the foreground and finishing pass part of the frame budget.
            current = (current * kotlin.math.sqrt(TARGET_MILLIS * share / millis)).coerceAtLeast(DYNAMIC_SMALLEST)
            slowFrames = 0
        } else if (millis > slowMillis) {
            slowFrames++
            if (slowFrames >= SLOW_RUN) {
                current = (current * 0.9f).coerceAtLeast(DYNAMIC_SMALLEST)
                slowFrames = 0
            }
        } else {
            slowFrames = 0
            if (millis < QUICK_MILLIS * share) current += 0.02f * deltaSeconds
        }
        current = current.coerceIn(DYNAMIC_SMALLEST, scale)
    }

    /** [current] in steps of five percent, so the buffers are not rebuilt on every tiny change. */
    internal val stepped: Float get() = (kotlin.math.floor(current * 20f) / 20f).coerceAtLeast(DYNAMIC_SMALLEST)

    private companion object {
        const val SMALLEST = 0.25f
        const val DYNAMIC_SMALLEST = 0.05f
        const val TARGET_MILLIS = 8f
        const val SLOW_MILLIS = 14f
        const val QUICK_MILLIS = 10f
        const val SLOW_RUN = 5

        /** The shortest frame the limits scale to, a 240 Hz one, as a share of a 60 Hz frame. */
        const val SMALLEST_SHARE = 0.25f
    }
}
