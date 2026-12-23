package io.github.yuroyami.kiteplayer.audioviz.viz

import androidx.compose.ui.graphics.RenderEffect
import kotlin.math.roundToInt

/** Finishes one rasterized scene. All branches read the same source instead of replaying it. */
internal expect class ScenePostEffect() {
    fun prepare(spec: PostSpec, width: Float, height: Float, strength: Float, split: Float): RenderEffect?
    fun close()
}

/** Steps of the colour split, from none to the widest that a spec's own aberration reaches. */
internal const val SPLIT_STEPS = 64

/** The widest split is twice the aberration: at rest, full treble and the flare of a kick together. */
private const val WIDEST_SPLIT = 2f

/**
 * The step of [split] for a spec with [aberration]. The split is a share of the way to the edge, a
 * few thousandths, so steps of a fixed width left two or three of them for the default (#1251).
 */
internal fun splitStep(split: Float, aberration: Float): Int =
    if (split <= 0f || aberration <= 0f) 0
    else (split / (WIDEST_SPLIT * aberration) * SPLIT_STEPS).roundToInt().coerceAtLeast(1)

/** The split that [step] stands for. */
internal fun splitOf(step: Int, aberration: Float): Float = step.toFloat() / SPLIT_STEPS * WIDEST_SPLIT * aberration

/** The scene is already a texture here, so three samples do not execute the scene shader again. */
internal const val FRINGE_SHADER = """
uniform shader scene;
uniform float2 resolution;
uniform float split;
half4 main(float2 p) {
    float2 centre = resolution * 0.5;
    half4 green = scene.eval(p);
    if (split == 0.0) return green;
    half4 red = scene.eval(centre + (p - centre) / (1.0 + split));
    half4 blue = scene.eval(centre + (p - centre) / (1.0 - split));
    return half4(red.r, green.g, blue.b, min(1.0, red.a + green.a + blue.a));
}
"""
