package io.github.yuroyami.kiteplayer.audioviz.viz.ground

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.audioviz.AudioVizAuthoringApi
import io.github.yuroyami.kiteplayer.audioviz.viz.Camera2D
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderInputs
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderLibrary
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderProgram
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.canDrawRuntimeShaders

/** The full-screen fields a drawing can sit on. */
@AudioVizAuthoringApi
public enum class GroundKind { Plasma, Cloud, Stars, Grid, Rings, Spectrogram, Water, Voronoi, Rays, Hatch, Rain, Fog }

/**
 * A live field that fills the canvas under a drawing.
 *
 * One shader drawn straight on the canvas, so in a window it runs on the graphics card. It
 * stands still in a pause or a silence, follows [camera] at [parallax], and fades over [fadeSeconds] when [kind] changes.
 */
@AudioVizAuthoringApi
public class Ground(
    kind: GroundKind,
    public var dim: Float = 1f,
    public val parallax: Float = 0.4f,
    private val camera: Camera2D? = null,
    seed: Float = 1f,
) {
    public var kind: GroundKind = kind
        set(value) {
            if (value == field) return
            // What the picture shows now, each ground at its share, is what fades out, so a change
            // inside a running one goes on from there (#1251).
            val shares = GroundKind.entries.associateWith { shareOf(it) }.filterValues { it > 0.001f }
            leaving.clear()
            leaving.putAll(shares)
            fade = 0f
            field = value
        }

    /** Seconds a change of [kind] takes. */
    public var fadeSeconds: Float = 2f

    /** An extra turn of the palette, for a colour that walks over the song. */
    public var walk: Float = 0f

    private val startKind = kind

    /** The grounds of the running change and the share each one started it with. */
    private val leaving = LinkedHashMap<GroundKind, Float>()
    private var fade = 1f
    private val programs = HashMap<GroundKind, ShaderProgram>()
    private val inputs = ShaderInputs(seed)
    private var phase = 0f
    private var travel = 0f
    private var advancedAt = Double.NaN

    /** Moves the ground's own clocks on by one frame. Safe to call twice in a frame. */
    internal fun advance(state: VizRenderState) {
        if (state.instant == advancedAt) return
        advancedAt = state.instant
        val dt = state.deltaSeconds
        val frame = state.frame
        // A small floor keeps a ground alive in a quiet passage; a pause or a silence holds it,
        // because it moves by audible seconds.
        phase += state.stepSeconds * (0.06f + state.paced(1f))
        val locked = frame.rhythm?.usable == true
        travel += state.stepSeconds * if (locked) frame.bpm / 60f else state.paced(2f)
        if (fade < 1f) fade = (fade + dt / fadeSeconds.coerceAtLeast(0.05f)).coerceAtMost(1f)
        if (fade >= 1f) leaving.clear()
    }

    /** How much of the picture is [kind]'s now, 0 to 1. */
    internal fun shareOf(kind: GroundKind): Float =
        (if (kind == this.kind) fade else 0f) + (1f - fade) * (leaving[kind] ?: 0f)

    internal fun DrawScope.draw(state: VizRenderState, alpha: Float = 1f) {
        advance(state)
        val arriving = program(kind)
        if (!arriving.available) {
            drawFallback(state)
            return
        }
        inputs.update(state)
        // One over the other, each as strong as its share of what is under it and itself.
        var sum = 0f
        for ((gone, share) in leaving) {
            sum += share
            paint(program(gone), state, alpha * share / sum)
        }
        paint(arriving, state, if (leaving.isEmpty()) alpha else fade * alpha)
    }

    private fun DrawScope.paint(program: ShaderProgram, state: VizRenderState, alpha: Float) {
        if (!program.available || !canDrawRuntimeShaders()) return
        inputs.publish(program, state, size.width, size.height)
        val cam = camera
        if (cam != null) {
            program.uniform("uCam", cam.panX * parallax, cam.panY * parallax, 1f + (cam.zoom - 1f) * parallax, cam.angle * parallax)
        } else {
            program.uniform("uCam", 0f, 0f, 1f, 0f)
        }
        program.uniform("uPhase", phase)
        program.uniform("uTravel", travel)
        // The bed follows the music too: a quiet passage that lights the room as brightly as a
        // loud one hides how loud the music is.
        program.uniform("uDim", dim * (0.3f + 0.7f * state.frame.level.coerceIn(0f, 1f)))
        program.uniform("uWalk", walk)
        val brush = program.brush() ?: return
        // The flash guard lowers lightScale when the light has to be held back, and the bed is light too.
        drawRect(brush, alpha = alpha * state.lightScale.coerceIn(0f, 1f))
    }

    /** Where shaders cannot run: two colours of the palette sliding past each other. Dull, and still moving. */
    private fun DrawScope.drawFallback(state: VizRenderState) {
        val shift = phase * 0.05f
        val a = state.palette.cycled(shift, value = 0f, alpha = 0.35f)
        val b = state.palette.cycled(shift + 0.35f, value = 0.05f, alpha = 0.35f)
        val sway = kotlin.math.sin(phase * 0.3f) * size.width * 0.3f
        drawRect(
            Brush.linearGradient(
                listOf(a, b, a),
                start = androidx.compose.ui.geometry.Offset(sway, 0f),
                end = androidx.compose.ui.geometry.Offset(size.width + sway, size.height),
            ),
            alpha = state.lightScale.coerceIn(0f, 1f),
        )
    }

    private fun program(of: GroundKind): ShaderProgram = programs.getOrPut(of) {
        ShaderProgram(ShaderLibrary.HEADER + GroundShaders.HEADER + GroundShaders.source(of)).also {
            if (it.available) it.child("uNoiseTex", noiseTexture, tiled = true)
        }
    }

    /** Whether the program for [of] compiled, and the compiler's words when it did not. */
    internal fun compileError(of: GroundKind): String? {
        val program = program(of)
        return if (program.available) null else program.error ?: "did not compile"
    }

    public fun reset() {
        phase = 0f
        travel = 0f
        walk = 0f
        kind = startKind
        leaving.clear()
        fade = 1f
        inputs.reset()
        advancedAt = Double.NaN
    }
}

/** Draws [ground] across the whole canvas, [alpha] of the way over what is there. */
internal fun DrawScope.drawGround(ground: Ground, state: VizRenderState, alpha: Float = 1f) {
    with(ground) { draw(state, alpha) }
}
