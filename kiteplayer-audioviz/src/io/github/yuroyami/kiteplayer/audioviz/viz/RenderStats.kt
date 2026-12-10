package io.github.yuroyami.kiteplayer.audioviz.viz

import kotlin.math.floor
import kotlin.math.sqrt
import kotlin.time.TimeSource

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

    internal fun addFrame(millis: Float) {
        frame += (millis - frame) * SMOOTHING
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

    /** Where the time of a frame is read, in nanoseconds. A test hands in a clock of its own. */
    internal var clock: () -> Long = origin.let { mark -> { mark.elapsedNow().inWholeNanoseconds } }

    /** The steps given up, as [STEP_GLOW], [STEP_POOL] and [STEP_RATE] bits. The echo is [current]. */
    private var given = 0
    private var published = -1

    /** Which of the last ten frames ran over the budget, newest in the lowest bit. */
    private var overruns = 0

    /** The last ten frames' costs, for the cost just before a step is given up. */
    private val recent = FloatArray(WINDOW)
    private var recentCount = 0
    private var recentNext = 0

    /** The frame cost smoothed over about ten frames. */
    private var average = 0f

    /** For each step: the cost before it was given up, what giving it up saved, and when it may come back. */
    private val costBefore = FloatArray(STEPS)
    private val saved = FloatArray(STEPS) { Float.NaN }
    private val wait = FloatArray(STEPS) { RESTORE_SECONDS }
    private val restoredAt = FloatArray(STEPS) { Float.NEGATIVE_INFINITY }

    /** The step whose saving is being measured, the frames measured so far and their sum. */
    private var measuring = -1
    private var measuredFrames = 0
    private var measuredSum = 0f

    private var quickSeconds = 0f
    private var elapsed = 0f

    /** The open frame: the time charged to it, what it can give up and the step it shows. */
    private var charged = 0L
    private var offered = 0
    private var openDelta = 0f
    private var open = false

    /** The last closed frame's cost and budget, in milliseconds. */
    internal var lastMillis: Float = 0f
        private set
    internal var budgetMillis: Float = 0f
        private set

    /** Now, on [clock]. */
    internal fun now(): Long = clock()

    /**
     * Adds [nanos] to the frame being drawn. [offers] are the bits of what that part of the frame
     * can give up, and [deltaSeconds] the step it draws, when the part knows it.
     */
    internal fun charge(nanos: Long, offers: Int, deltaSeconds: Float = 0f) {
        charged += nanos.coerceAtLeast(0L)
        offered = offered or offers
        if (deltaSeconds > 0f) openDelta = deltaSeconds
        open = true
    }

    /**
     * Ends the frame charged so far and decides on it, at the start of the next step. The frame is
     * charged in parts, the drawing and then the finishing pass around it, so it is decided on only
     * when every part has run.
     */
    internal fun closeFrame(stats: RenderStats?) {
        if (!open) return
        afterFrame(charged / 1_000_000f, openDelta, offered)
        charged = 0L
        offered = 0
        openDelta = 0f
        open = false
        stats?.let {
            it.addFrame(lastMillis)
            it.budget = budgetMillis
            it.givenUp = givenUp
            it.scale = stepped
        }
    }

    /** False while the glow is given up. */
    internal val glows: Boolean get() = given and STEP_GLOW == 0

    /** The share of each spawned pool's cap in use. */
    internal val poolShare: Float get() = if (given and STEP_POOL != 0) POOL_SHARE else 1f

    /** True while the outgoing drawing of a change is drawn on every other frame. */
    internal val halvesOutgoing: Boolean get() = given and STEP_RATE != 0

    /**
     * Takes note of what the last whole frame cost, [millis], and decides what to give up or take
     * back. [offered] holds the bits of what that frame could give up; a frame that offers nothing
     * has a fixed cost and changes nothing.
     */
    internal fun afterFrame(millis: Float, deltaSeconds: Float, offered: Int = STEP_ECHO) {
        // The limits were set for a 60 Hz frame, and they scale with the frame the display really
        // has: on a 120 Hz screen 11 ms is more than a whole frame, and the 60 Hz limits held it
        // there for good (#658). Never above the 60 Hz frame, so a stall, whose step is long, does
        // not raise them, and a 60 Hz display meets exactly the limits it always had.
        val share = (deltaSeconds * 60f).takeIf { it.isFinite() && it > 0f }?.coerceIn(SMALLEST_SHARE, 1f) ?: 1f
        val budget = SLOW_MILLIS * share
        val step = deltaSeconds.takeIf { it.isFinite() && it > 0f } ?: 0f
        lastMillis = millis
        budgetMillis = budget
        average = if (recentCount == 0) millis else average + (millis - average) * 0.1f
        recent[recentNext] = millis
        recentNext = (recentNext + 1) % WINDOW
        if (recentCount < WINDOW) recentCount++
        elapsed += step
        if (!dynamic) {
            current = scale
            given = 0
            overruns = 0
            publish()
            return
        }
        measure(millis)
        // Nothing to give back of what this frame cannot give up: the change ended, or the drawing
        // on screen has no glow or no pools.
        given = given and offered
        val echo = offered and STEP_ECHO != 0
        if (millis > budget * 2f) {
            // A severe stall gives up the glow and shrinks the echo at once, by its measured cost:
            // raster cost grows with area, and several more slow frames of tiny reductions would
            // each cost as much again.
            if (offered and STEP_GLOW != 0 && given and STEP_GLOW == 0) giveUp(STEP_GLOW)
            if (echo) current = (current * sqrt(TARGET_MILLIS * share / millis)).coerceAtLeast(DYNAMIC_SMALLEST)
            overruns = 0
            quickSeconds = 0f
        } else if (millis > budget) {
            quickSeconds = 0f
            overruns = ((overruns shl 1) or 1) and WINDOW_MASK
            // Five of the last ten, so one slow frame does not trip it, and a frame that alternates
            // between over and under, as a drawing at half rate does, still does.
            if (overruns.countOneBits() >= SLOW_RUN) {
                giveUpNext(offered)
                overruns = 0
            }
        } else {
            overruns = (overruns shl 1) and WINDOW_MASK
            if (millis < QUICK_MILLIS * share) {
                quickSeconds += step
                takeBack(budget, step, echo)
            } else {
                quickSeconds = 0f
            }
        }
        current = current.coerceIn(DYNAMIC_SMALLEST, scale)
        publish()
    }

    /** Gives up the next step in order that this frame offers. */
    private fun giveUpNext(offered: Int) {
        val echo = offered and STEP_ECHO != 0
        when {
            offered and STEP_GLOW != 0 && given and STEP_GLOW == 0 -> giveUp(STEP_GLOW)
            echo && current > ECHO_STEP_FLOOR -> current = (current * 0.9f).coerceAtLeast(DYNAMIC_SMALLEST)
            offered and STEP_POOL != 0 && given and STEP_POOL == 0 -> giveUp(STEP_POOL)
            offered and STEP_RATE != 0 && given and STEP_RATE == 0 -> giveUp(STEP_RATE)
            // Every step is given up and the frame is still over: the echo goes on shrinking, to a
            // floor where it is soft but still there.
            echo -> current = (current * 0.9f).coerceAtLeast(DYNAMIC_SMALLEST)
        }
    }

    private fun giveUp(bit: Int) {
        val index = indexOf(bit)
        finishMeasuring()
        given = given or bit
        var sum = 0f
        for (i in 0 until recentCount) sum += recent[i]
        costBefore[index] = if (recentCount > 0) sum / recentCount else lastMillis
        measuring = index
        measuredFrames = 0
        measuredSum = 0f
        // Given up again soon after it came back: it does not fit, so it waits longer next time.
        wait[index] = if (elapsed - restoredAt[index] < RELAPSE_SECONDS) {
            (wait[index] * 2f).coerceAtMost(LONGEST_WAIT)
        } else {
            RESTORE_SECONDS
        }
    }

    /** The frames after a step is given up measure what it saved. */
    private fun measure(millis: Float) {
        if (measuring < 0) return
        measuredFrames++
        measuredSum += millis
        if (measuredFrames >= WINDOW) finishMeasuring()
    }

    private fun finishMeasuring() {
        val index = measuring
        if (index < 0) return
        if (measuredFrames > 0) saved[index] = (costBefore[index] - measuredSum / measuredFrames).coerceAtLeast(0f)
        measuring = -1
    }

    /**
     * Takes back the last step given up, in the reverse order: the rate, the pools, the echo and
     * last the glow. A step comes back once frames have been quick for its wait and the frame with
     * it back, by what it saved, still fits.
     */
    private fun takeBack(budget: Float, step: Float, echo: Boolean) {
        when {
            given and STEP_RATE != 0 -> restore(STEP_RATE, budget)
            given and STEP_POOL != 0 -> restore(STEP_POOL, budget)
            echo && current < scale -> current += 0.02f * step
            given and STEP_GLOW != 0 -> restore(STEP_GLOW, budget)
        }
    }

    private fun restore(bit: Int, budget: Float) {
        val index = indexOf(bit)
        if (quickSeconds < wait[index]) return
        val cost = saved[index]
        if (cost.isNaN() || average + cost >= budget * RESTORE_MARGIN) return
        given = given and bit.inv()
        restoredAt[index] = elapsed
        quickSeconds = 0f
        overruns = 0
    }

    private fun publish() {
        val bits = given or (if (current < scale - 0.001f) STEP_ECHO else 0)
        if (bits == published) return
        published = bits
        givenUp = buildSet {
            if (bits and STEP_GLOW != 0) add(VizQualityStep.Glow)
            if (bits and STEP_ECHO != 0) add(VizQualityStep.EchoResolution)
            if (bits and STEP_POOL != 0) add(VizQualityStep.BoundedPool)
            if (bits and STEP_RATE != 0) add(VizQualityStep.OutgoingSceneRate)
        }
    }

    /** [current] in steps of five percent, so the buffers are not rebuilt on every tiny change. */
    internal val stepped: Float get() = (floor(current * 20f) / 20f).coerceAtLeast(DYNAMIC_SMALLEST)

    internal companion object {
        private val origin = TimeSource.Monotonic.markNow()

        /** What a part of a frame can give up, as bits. */
        const val STEP_GLOW = 1
        const val STEP_ECHO = 2
        const val STEP_POOL = 4
        const val STEP_RATE = 8

        private const val STEPS = 4
        private const val SMALLEST = 0.25f
        private const val DYNAMIC_SMALLEST = 0.05f

        /** The echo gives way to the next step below this scale, and goes on shrinking after the last. */
        private const val ECHO_STEP_FLOOR = 0.5f

        /** A capped pool keeps this share of its slots. */
        private const val POOL_SHARE = 0.5f
        private const val TARGET_MILLIS = 8f

        /**
         * The budget of a 60 Hz frame. The rest of its 16.7 ms is left to the interface around the
         * surface and to the platform's own composition.
         */
        private const val SLOW_MILLIS = 14f
        private const val QUICK_MILLIS = 10f
        private const val SLOW_RUN = 5
        private const val WINDOW = 10
        private const val WINDOW_MASK = (1 shl WINDOW) - 1

        /** Quick frames a step waits for before it comes back, doubling each time it is given up again soon. */
        private const val RESTORE_SECONDS = 1f
        private const val RELAPSE_SECONDS = 5f
        private const val LONGEST_WAIT = 16f

        /** A step comes back only when the frame with it would use at most this share of the budget. */
        private const val RESTORE_MARGIN = 0.9f

        /** The shortest frame the limits scale to, a 240 Hz one, as a share of a 60 Hz frame. */
        private const val SMALLEST_SHARE = 0.25f

        private fun indexOf(bit: Int): Int = when (bit) {
            STEP_GLOW -> 0
            STEP_ECHO -> 1
            STEP_POOL -> 2
            else -> 3
        }
    }
}
