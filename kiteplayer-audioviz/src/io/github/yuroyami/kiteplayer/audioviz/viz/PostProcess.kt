package io.github.yuroyami.kiteplayer.audioviz.viz

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.yuroyami.kiteplayer.audioviz.AudioVizAuthoringApi
import io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Slew
import kotlin.time.TimeSource

/**
 * The finishing pass laid over a drawing: light spilling out of the bright parts, colour fringes
 * towards the edges, darker corners, a little grain, and for a few drawings the lines of an old screen.
 *
 * Bloom is the one that matters. A real camera, and a real eye, sees a bright light bleed into what
 * is around it, and a picture without that looks like a diagram of light rather than light. It is
 * why the same drawing looks cheap on one screen and expensive on another.
 *
 * The amounts are fractions: 0 is off. [bloomRadius] is a share of the shorter side of the screen,
 * and [threshold] is how bright a part has to be before it spills at all. [glitch] only ever does
 * anything in the second after a drop.
 */
@AudioVizAuthoringApi
public class PostSpec(
    public val bloom: Float = 0.8f,
    public val bloomRadius: Float = 0.04f,
    public val threshold: Float = 0.4f,
    public val vignette: Float = 0.28f,
    public val grain: Float = 0.012f,
    /** Whether the picture tears for a moment when a drop lands. Nothing happens at any other time. */
    public val glitch: Boolean = true,
    /**
     * How far red and blue separate at the edges of the picture, as a share of the way out from the
     * middle, the way a cheap lens splits colour. The treble and the kick widen it.
     */
    public val aberration: Float = 0.0025f,
    /** How dark the lines of an old screen are, 0 for none. Only drawings made to look like one use it. */
    public val scanlines: Float = 0f,
) {
    internal val isOff: Boolean
        get() = bloom <= 0f && vignette <= 0f && grain <= 0f && !glitch && aberration <= 0f && scanlines <= 0f

    /** The same pass with the parts that throw the picture about left out. */
    internal fun calmed(reduced: Boolean): PostSpec =
        if (!reduced) this else copy(glitch = false, aberration = 0f)

    public companion object {
        /** What a drawing gets that names no pass of its own. Every built-in drawing names one. */
        public val Default: PostSpec = PostSpec()

        /** For drawings that already glow through the feedback loop, so the two do not stack up. */
        public val Soft: PostSpec = PostSpec(bloom = 0.4f, bloomRadius = 0.045f, threshold = 0.5f)

        /** An old screen: the usual pass with faint lines across it. */
        public val Retro: PostSpec = PostSpec(scanlines = 0.3f)

        /** Nothing at all. */
        public val Off: PostSpec = PostSpec(bloom = 0f, vignette = 0f, grain = 0f, glitch = false, aberration = 0f)

        // The calm drawings never tear. A glitch under a piano would be a fault, not a moment.
        internal val DefaultCalm: PostSpec = Default.copy(glitch = false)
        internal val SoftCalm: PostSpec = Soft.copy(glitch = false)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PostSpec) return false
        return bloom.compareTo(other.bloom) == 0 &&
            bloomRadius.compareTo(other.bloomRadius) == 0 &&
            threshold.compareTo(other.threshold) == 0 &&
            vignette.compareTo(other.vignette) == 0 &&
            grain.compareTo(other.grain) == 0 &&
            glitch == other.glitch &&
            aberration.compareTo(other.aberration) == 0 &&
            scanlines.compareTo(other.scanlines) == 0
    }

    override fun hashCode(): Int {
        var result = bloom.hashCode()
        result = 31 * result + bloomRadius.hashCode()
        result = 31 * result + threshold.hashCode()
        result = 31 * result + vignette.hashCode()
        result = 31 * result + grain.hashCode()
        result = 31 * result + glitch.hashCode()
        result = 31 * result + aberration.hashCode()
        result = 31 * result + scanlines.hashCode()
        return result
    }

    override fun toString(): String =
        "PostSpec(bloom=$bloom, bloomRadius=$bloomRadius, threshold=$threshold, " +
            "vignette=$vignette, grain=$grain, glitch=$glitch, aberration=$aberration, " +
            "scanlines=$scanlines)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        bloom: Float = this.bloom,
        bloomRadius: Float = this.bloomRadius,
        threshold: Float = this.threshold,
        vignette: Float = this.vignette,
        grain: Float = this.grain,
        glitch: Boolean = this.glitch,
        aberration: Float = this.aberration,
        scanlines: Float = this.scanlines,
    ): PostSpec = PostSpec(
        bloom = bloom,
        bloomRadius = bloomRadius,
        threshold = threshold,
        vignette = vignette,
        grain = grain,
        glitch = glitch,
        aberration = aberration,
        scanlines = scanlines,
    )
}

/**
 * Parts of the finishing pass a person can switch off for every drawing at once, whatever each
 * drawing asks for.
 */
public class PostSwitches(
    public val bloom: Boolean = true,
    public val aberration: Boolean = true,
    public val vignette: Boolean = true,
    public val grain: Boolean = true,
    public val glitch: Boolean = true,
    public val scanlines: Boolean = true,
) {
    public companion object {
        /** Everything as the drawings ask for it. */
        public val All: PostSwitches = PostSwitches()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PostSwitches) return false
        return bloom == other.bloom &&
            aberration == other.aberration &&
            vignette == other.vignette &&
            grain == other.grain &&
            glitch == other.glitch &&
            scanlines == other.scanlines
    }

    override fun hashCode(): Int {
        var result = bloom.hashCode()
        result = 31 * result + aberration.hashCode()
        result = 31 * result + vignette.hashCode()
        result = 31 * result + grain.hashCode()
        result = 31 * result + glitch.hashCode()
        result = 31 * result + scanlines.hashCode()
        return result
    }

    override fun toString(): String =
        "PostSwitches(bloom=$bloom, aberration=$aberration, vignette=$vignette, grain=$grain, " +
            "glitch=$glitch, scanlines=$scanlines)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        bloom: Boolean = this.bloom,
        aberration: Boolean = this.aberration,
        vignette: Boolean = this.vignette,
        grain: Boolean = this.grain,
        glitch: Boolean = this.glitch,
        scanlines: Boolean = this.scanlines,
    ): PostSwitches = PostSwitches(
        bloom = bloom,
        aberration = aberration,
        vignette = vignette,
        grain = grain,
        glitch = glitch,
        scanlines = scanlines,
    )
}

/** This spec with whatever [switches] turns off taken out. */
internal fun PostSpec.masked(switches: PostSwitches): PostSpec =
    if (switches == PostSwitches.All) {
        this
    } else {
        copy(
            bloom = if (switches.bloom) bloom else 0f,
            aberration = if (switches.aberration) aberration else 0f,
            vignette = if (switches.vignette) vignette else 0f,
            grain = if (switches.grain) grain else 0f,
            glitch = glitch && switches.glitch,
            scanlines = if (switches.scanlines) scanlines else 0f,
        )
    }

/**
 * Whether this device can blur a layer.
 *
 * Android only gained layer effects in version 12. Below that a blur request is ignored, and a
 * brightened copy added on top without the blur is just a harsher picture, so bloom is left out.
 */
internal expect val blurAvailable: Boolean

/**
 * What a change of drawing asks of the finishing pass: the arriving drawing's own pass, and its
 * share of each pixel as the alpha of [share].
 */
internal class PostChange(val spec: PostSpec, val share: Brush)

/**
 * Draws [content] and then finishes it according to [spec].
 *
 * The drawing is recorded once. The normal finishing pass rasterizes that recording once and shares
 * the result between its effects. Replaying the recording independently for each glow and colour
 * channel would run full-screen scene shaders again for every pass.
 *
 * The glow keeps only highlights above the threshold and spreads them over four widths. On Skia,
 * successive levels use smaller images with filtering between reductions to preserve tiny sparks.
 * A kick makes the glow flare, except under reduced motion. Older Android devices and the brief tearing effect use
 * separate layers.
 *
 * During a change of drawing [change] names the arriving drawing's pass. Each pass then finishes
 * the same recording, and the arriving one is laid over the outgoing one through its share, so a
 * drawing's glow never lies over the other drawing and never switches off at once when the change ends.
 */
@Composable
internal fun PostProcessedBox(
    spec: () -> PostSpec,
    frame: () -> SpectrumFrame,
    modifier: Modifier = Modifier,
    stats: RenderStats? = null,
    /** True under reduced motion: a kick no longer makes the glow flare. */
    calm: Boolean = false,
    /**
     * The flash guard's allowance for the frame [content] just drew, 0 to 1. The light this pass
     * adds on a kick and in a tear scales by it, so the guard holds this layer too (#957).
     */
    lightScale: () -> Float = { 1f },
    /**
     * The surface's governor. This pass's time is charged to its frame, and the glow is left out
     * while it has given the glow up (#682).
     */
    quality: RenderQuality? = null,
    /** The arriving drawing's pass and share for a canvas of the given size, or null outside a change. */
    change: (Size) -> PostChange? = { null },
    /** The surface's clock in seconds, which times the hold of a drop. */
    seconds: () -> Double = { frame().ptsMicros / 1_000_000.0 },
    content: @Composable () -> Unit,
) {
    val scene = rememberGraphicsLayer()
    val unseen = rememberGraphicsLayer()
    val steady = rememberPassLayers()
    val arriving = rememberPassLayers()
    val grain = remember { lazy { ShaderBrush(ImageShader(grainTile(), TileMode.Repeated, TileMode.Repeated)) } }
    val lines = remember { lazy { ShaderBrush(ImageShader(scanlineTile(), TileMode.Repeated, TileMode.Repeated)) } }
    val random = remember { Rng(4_096L) }
    val filters = remember { HashMap<Float, ColorFilter>() }
    val hold = remember { Hold() }
    val grainOffset = remember { FloatArray(2) }
    // The torn strips as a top, a height and a slide each. New ones are picked only while the music
    // plays, so a picture paused in the middle of a tear holds it still.
    val tears = remember {
        FloatArray(TORN_STRIPS * 3).also {
            // A first tear on a paused picture, after a seek, shows valid strips rather than five at the top.
            for (strip in 0 until TORN_STRIPS) {
                it[strip * 3] = random.next()
                it[strip * 3 + 1] = random.next()
                it[strip * 3 + 2] = random.signed()
            }
        }
    }
    // When the torn strips last moved, in media time, so they move at most every TEAR_STEP_MICROS.
    val tornAt = remember { LongArray(1) { Long.MIN_VALUE } }
    // The kick's share of the glow, moved at most KICK_GLOW_PER_SECOND, and the media time it was
    // last moved at, so a pause or a redraw of one step moves it not at all (#972).
    val kickGlow = remember { Slew(KICK_GLOW_PER_SECOND) }
    val glowAt = remember { LongArray(1) { Long.MIN_VALUE } }
    DisposableEffect(steady, arriving) {
        onDispose {
            if (steady.effect.isInitialized()) steady.effect.value.close()
            if (arriving.effect.isInitialized()) arriving.effect.value.close()
        }
    }

    Box(
        modifier.drawWithContent {
            val post = spec()
            // An arriving drawing with the same pass needs nothing of its own.
            val incoming = change(size)?.takeIf { it.spec != post }
            // The scene inside redraws on its own ticks; the shared analysis alone must not.
            val current = Snapshot.withoutReadObservation { frame() }
            if (post.isOff && incoming == null) {
                drawContent()
                return@drawWithContent
            }
            // The moment a drop lands the picture sticks for a moment, the way a signal catches, and
            // then it tears.
            val glitch = post.glitch || incoming?.spec?.glitch == true
            if (glitch && hold.holding(current.dropPulse, Snapshot.withoutReadObservation { seconds() })) {
                // The drawing still runs, out of sight. It gets the drop itself, and its read of the
                // clock is what brings the next frame: without it nothing drew again (#1461).
                unseen.record { this@drawWithContent.drawContent() }
            } else {
                scene.record { this@drawWithContent.drawContent() }
                hold.recorded = true
            }
            val began = quality?.now() ?: 0L
            val started = if (stats != null) TimeSource.Monotonic.markNow() else null
            val glowWanted = (post.bloom > 0f || (incoming?.spec?.bloom ?: 0f) > 0f) && blurAvailable

            // Read after the scene was recorded, which is when the drawings set it for this frame.
            val light = lightScale().coerceIn(0f, 1f)
            val flare = if (calm) 0f else current.kick * light
            // The glow spreads the brightest light over much of the picture, so a kick that flares it
            // at once swings a red sky by more than the red step on every beat (#972). The flare
            // still lifts the glow, but no faster than KICK_GLOW_PER_SECOND of media time.
            val now = current.ptsMicros
            val glowStep = if (!current.hasTimestamp || glowAt[0] == Long.MIN_VALUE || now < glowAt[0]) 0f
                else ((now - glowAt[0]) / 1_000_000f).coerceAtMost(MAX_GLOW_STEP)
            if (glowAt[0] == Long.MIN_VALUE || now < glowAt[0] || !current.hasTimestamp) kickGlow.reset(flare)
            else kickGlow.advance(flare, glowStep)
            glowAt[0] = now

            fun DrawScope.finish(pass: PostSpec, layers: PassLayers, onScene: Boolean) {
                if (pass.isOff) {
                    drawLayer(scene)
                    return
                }
                // The glow is the first thing the governor gives up: soft light, and the dearest pass.
                val bloom = if (quality?.glows == false) 0f else pass.bloom
                val split = pass.aberration * (0.25f + 0.75f * current.trebleRel + flare)
                val strength = (bloom * (0.6f + 0.6f * current.energy + 0.5f * kickGlow.value)).coerceIn(0f, 1f)
                val tearing = pass.glitch && current.dropPulse > 0.02f
                val combined = if (!tearing && (bloom > 0f || split > MIN_SPLIT)) {
                    layers.effect.value.prepare(pass, size.width, size.height, strength, if (split > MIN_SPLIT) split else 0f)
                } else null
                // Outside a change the effect sits on the scene itself. During one each pass draws the
                // scene through a layer of its own, so neither effect reaches the other's.
                if (onScene) scene.renderEffect = combined
                if (combined != null) {
                    if (onScene) {
                        drawLayer(scene)
                    } else {
                        layers.side.renderEffect = combined
                        layers.side.record { drawLayer(scene) }
                        drawLayer(layers.side)
                    }
                } else {
                    if (split > MIN_SPLIT) drawFringed(scene, layers.fringe, split) else drawLayer(scene)
                }

                // The tear. Only in the second after a drop, and fading with it: the blue part of the
                // picture pulled aside, and a few strips slid sideways the way a signal breaks. There is
                // no red copy: a red-only layer added at a drop is saturated red flashing, which the
                // policy allows none of (#957). The added light scales by the guard's allowance.
                if (tearing) {
                    val amount = current.dropPulse.coerceIn(0f, 1f)
                    val shift = size.width * 0.012f * amount
                    val blueSplit = layers.blueSplit
                    blueSplit.colorFilter = BLUE_ONLY
                    blueSplit.blendMode = BlendMode.Plus
                    blueSplit.alpha = 0.55f * amount * light
                    blueSplit.record { translate(-shift, 0f) { drawLayer(scene) } }
                    drawLayer(blueSplit)
                    // New strips while the music plays, at most every TEAR_STEP_MICROS of it: a new place
                    // on every display frame flickered at the display's own rate (#957).
                    val due = !current.hasTimestamp || tornAt[0] == Long.MIN_VALUE ||
                        now - tornAt[0] >= TEAR_STEP_MICROS || now < tornAt[0]
                    if (current.audible > 0f && due) {
                        tornAt[0] = now
                        for (strip in 0 until TORN_STRIPS) {
                            tears[strip * 3] = random.next()
                            tears[strip * 3 + 1] = random.next()
                            tears[strip * 3 + 2] = random.signed()
                        }
                    }
                    for (strip in 0 until TORN_STRIPS) {
                        val top = tears[strip * 3] * size.height
                        val tall = size.height * (0.015f + 0.05f * tears[strip * 3 + 1])
                        val slide = tears[strip * 3 + 2] * size.width * 0.06f * amount
                        clipRect(0f, top, size.width, top + tall) {
                            translate(slide, 0f) { drawLayer(scene) }
                        }
                    }
                }

                if (combined == null && bloom > 0f && blurAvailable) {
                    val bright = layers.bright
                    bright.colorFilter = filters.getOrPut(pass.threshold) { thresholdFilter(pass.threshold) }
                    bright.record { drawLayer(scene) }
                    // Four widths, each twice the last and half as strong. One blur reads as a soft edge;
                    // a pyramid reads as light, because that is roughly how a lens scatters it.
                    var radius = (size.minDimension * pass.bloomRadius).coerceAtLeast(1f)
                    var weight = FIRST_WEIGHT
                    for (level in layers.levels) {
                        level.renderEffect = BlurEffect(null, radius, radius, TileMode.Decal)
                        level.blendMode = BlendMode.Plus
                        level.alpha = (strength * weight).coerceIn(0f, 1f)
                        level.record { drawLayer(bright) }
                        drawLayer(level)
                        radius *= 2f
                        weight *= 0.5f
                    }
                }

                if (pass.vignette > 0f) {
                    drawRect(
                        Brush.radialGradient(
                            0.5f to Color.Transparent,
                            1f to Color.Black.copy(alpha = pass.vignette.coerceIn(0f, 1f)),
                            center = center,
                            radius = size.maxDimension * 0.72f,
                        ),
                    )
                }

                if (pass.scanlines > 0f) {
                    drawRect(lines.value, alpha = pass.scanlines.coerceIn(0f, 1f), blendMode = BlendMode.Multiply)
                }

                if (pass.grain > 0f) {
                    // Moved to a new place every frame, so the grain crawls the way film does instead of
                    // sitting still like a dirty screen.
                    if (current.audible > 0f) {
                        grainOffset[0] = -random.next() * GRAIN_SIZE
                        grainOffset[1] = -random.next() * GRAIN_SIZE
                    }
                    val shiftX = grainOffset[0]
                    val shiftY = grainOffset[1]
                    translate(shiftX, shiftY) {
                        drawRect(
                            brush = grain.value,
                            size = Size(size.width + GRAIN_SIZE, size.height + GRAIN_SIZE),
                            alpha = (pass.grain * 6f).coerceIn(0f, 1f),
                            blendMode = BlendMode.Overlay,
                        )
                    }
                }
            }

            if (incoming == null) {
                finish(post, steady, onScene = true)
            } else {
                scene.renderEffect = null
                finish(post, steady, onScene = false)
                // The arriving pass in a layer of its own, kept only where the arriving drawing shows.
                val canvas = drawContext.canvas
                canvas.saveLayer(Rect(Offset.Zero, size), Paint())
                try {
                    finish(incoming.spec, arriving, onScene = false)
                    drawRect(incoming.share, blendMode = BlendMode.DstIn)
                } finally {
                    canvas.restore()
                }
            }
            if (started != null) stats?.addPost(started.elapsedNow().inWholeMicroseconds / 1000f)
            // The pass's own time, after the recorded scene's, which the canvas charged itself.
            quality?.let { it.charge(it.now() - began, if (glowWanted) RenderQuality.STEP_GLOW else 0) }
        },
    ) {
        content()
    }
}

/** The layers and the effect of one finishing pass, so the two passes of a change share none. */
private class PassLayers(
    /** The scene drawn through this pass's effect, during a change only. */
    val side: GraphicsLayer,
    val bright: GraphicsLayer,
    val levels: List<GraphicsLayer>,
    val fringe: List<GraphicsLayer>,
    val blueSplit: GraphicsLayer,
    val effect: Lazy<ScenePostEffect>,
)

@Composable
private fun rememberPassLayers(): PassLayers {
    val side = rememberGraphicsLayer()
    val bright = rememberGraphicsLayer()
    val levels = List(BLOOM_LEVELS) { rememberGraphicsLayer() }
    val fringe = List(3) { rememberGraphicsLayer() }
    val blueSplit = rememberGraphicsLayer()
    return remember { PassLayers(side, bright, levels, fringe, blueSplit, lazy { ScenePostEffect() }) }
}

/**
 * The picture with its red pushed outward from the middle and its blue pulled in.
 *
 * Green goes down first, then red and blue are added on top, each scaled slightly around the middle.
 * At the centre nothing moves; towards the edges the colours part, which is what a lens does.
 */
private fun DrawScope.drawFringed(scene: GraphicsLayer, passes: List<GraphicsLayer>, amount: Float) {
    val green = passes[0]
    green.colorFilter = GREEN_ONLY
    green.record { drawLayer(scene) }
    drawLayer(green)
    val red = passes[1]
    red.colorFilter = RED_ONLY
    red.blendMode = BlendMode.Plus
    red.record { scale(1f + amount, center) { drawLayer(scene) } }
    drawLayer(red)
    val blue = passes[2]
    blue.colorFilter = BLUE_ONLY
    blue.blendMode = BlendMode.Plus
    blue.record { scale(1f - amount, center) { drawLayer(scene) } }
    drawLayer(blue)
}

/** Times how long the picture sticks for when a drop lands. */
internal class Hold {
    var recorded = false
    private var startedAt = Double.NaN
    private var armed = true

    /** Whether the picture sticks at [seconds]: the same time at every frame rate (#1230). */
    fun holding(dropPulse: Float, seconds: Double): Boolean {
        if (dropPulse > 0.95f && armed && recorded) {
            armed = false
            startedAt = seconds
        }
        if (dropPulse < 0.5f) armed = true
        // A clock that started again is not in the middle of a hold.
        return seconds >= startedAt && seconds - startedAt < HOLD_SECONDS
    }
}

/**
 * Keeps only the part of the picture brighter than [threshold], stretched back to full range.
 *
 * A straight line through the colour values: everything below the threshold lands below zero and
 * is clamped away, and the threshold itself maps to black while full white stays full white.
 */
internal fun thresholdFilter(threshold: Float): ColorFilter {
    val cut = threshold.coerceIn(0f, 0.95f)
    val gain = 1f / (1f - cut)
    // The last column is an offset measured on the 0 to 255 scale, which is the convention here.
    val shift = -cut * gain * 255f
    return ColorFilter.colorMatrix(
        ColorMatrix(
            floatArrayOf(
                gain, 0f, 0f, 0f, shift,
                0f, gain, 0f, 0f, shift,
                0f, 0f, gain, 0f, shift,
                0f, 0f, 0f, 1f, 0f,
            ),
        ),
    )
}

/** A small square of random grey, tiled across the screen for the grain. Built once. */
private fun grainTile(): ImageBitmap {
    val tile = ImageBitmap(GRAIN_SIZE, GRAIN_SIZE)
    val random = Rng(1_234L)
    CanvasDrawScope().draw(
        Density(1f),
        LayoutDirection.Ltr,
        Canvas(tile),
        Size(GRAIN_SIZE.toFloat(), GRAIN_SIZE.toFloat()),
    ) {
        for (y in 0 until GRAIN_SIZE) {
            for (x in 0 until GRAIN_SIZE) {
                val grey = random.next()
                drawRect(Color(grey, grey, grey), Offset(x.toFloat(), y.toFloat()), Size(1f, 1f))
            }
        }
    }
    return tile
}

/** Three rows, the last one dark, tiled down the screen for the lines of an old tube. */
private fun scanlineTile(): ImageBitmap {
    val tile = ImageBitmap(1, 3)
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(tile), Size(1f, 3f)) {
        drawRect(Color.White, Offset.Zero, Size(1f, 2f))
        drawRect(Color(0.45f, 0.45f, 0.45f), Offset(0f, 2f), Size(1f, 1f))
    }
    return tile
}

private const val GRAIN_SIZE = 128

/** How many strips of the picture slide sideways when it tears. */
private const val TORN_STRIPS = 5

/** The shortest time the torn strips stay in one place, in microseconds of media (#957). */
private const val TEAR_STEP_MICROS = 120_000L

/**
 * How fast the kick may move the glow, in its share of a full kick per second of media time.
 *
 * The flash counter compares each pixel with the picture of 0.3 seconds before (#972). At this
 * rate the kick term moves the glow's strength by at most 0.5 * 0.3 * KICK_GLOW_PER_SECOND of a
 * full bloom in that time, which keeps the light it adds to a saturated red under the red step.
 */
internal const val KICK_GLOW_PER_SECOND = 0.4f

/** The longest step the kick's glow takes at once, so a stall does not jump it. */
private const val MAX_GLOW_STEP = 0.1f

/** How long the picture sticks for when a drop lands: two frames at 60 a second. */
private const val HOLD_SECONDS = 0.03

/** How many widths of glow are added, and how strong the tightest is. Each next is half as strong. */
private const val BLOOM_LEVELS = 4
private const val FIRST_WEIGHT = 0.8f

/** Below this the colour fringe moves nothing by a visible amount, so the plain picture is drawn. */
private const val MIN_SPLIT = 0.0004f

/** Only the red of the picture. */
private val RED_ONLY: ColorFilter = ColorFilter.colorMatrix(
    ColorMatrix(floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)),
)

/** Only the green of the picture. */
private val GREEN_ONLY: ColorFilter = ColorFilter.colorMatrix(
    ColorMatrix(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)),
)

/** Only the blue of the picture. */
private val BLUE_ONLY: ColorFilter = ColorFilter.colorMatrix(
    ColorMatrix(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)),
)
