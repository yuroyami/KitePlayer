package io.github.yuroyami.kiteplayer.sample.shared

import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toArgb
import io.github.yuroyami.kiteplayer.audioviz.AudioVizAuthoringApi
import io.github.yuroyami.kiteplayer.audioviz.viz.EchoFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.MoodSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizEnergy
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.ground.Detail
import io.github.yuroyami.kiteplayer.audioviz.viz.ground.DetailKind
import io.github.yuroyami.kiteplayer.audioviz.viz.ground.Ground
import io.github.yuroyami.kiteplayer.audioviz.viz.ground.GroundKind
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.drawMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.streak
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Gestures
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.WarpSpec
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * A drawing of the sample's own: a wreath of the spectrum whose echoes are carried outwards and
 * twisted. docs/audioviz-custom-drawings.md explains it line by line.
 */
@OptIn(AudioVizAuthoringApi::class)
class Wreath : Visualization {
    override val name: String = "Wreath"
    override val bucket: VizEnergy = VizEnergy.Mid

    // What lies under it and over it.
    override val ground: Ground = Ground(GroundKind.Fog, dim = 0.5f)
    override val detail: Detail = Detail(DetailKind.Specks, strength = 0.4f)

    // How its last frame comes back: bent per pixel, and kept for longer in calm music.
    override val warp: WarpSpec = WarpSpec("float2 warpField(float2 uv) { return float2(-uv.y, uv.x) * (0.3 + uBass); }", 0.01f, 0.03f)
    override val moodSpec: MoodSpec = MoodSpec(calmTrail = 0.93f, livelyTrail = 0.86f)

    private val gestures = Gestures()
    private val mesh = TriangleMesh(maxVertices = 2048)
    private var turn = 0f
    private var swell = 0f

    override fun reset() {
        gestures.reset()
        turn = 0f
        swell = 0f
    }

    /** The echoes grow by the loudness, and stand still in a pause or a silence. */
    override fun echo(state: VizRenderState): EchoFrame = EchoFrame(zoomX = 1f + 0.012f * state.frame.level * state.motionScale * state.frame.audible)

    override fun DrawScope.draw(state: VizRenderState) {
        gestures.update(state)
        // Everything that moves by itself counts heard seconds, so a pause holds it.
        turn += state.stepSeconds * state.paced(0.5f) * state.motionScale
        swell = (swell - state.stepSeconds * 3f).coerceAtLeast(gestures.kick * state.motionScale)
        val bands = state.frame.bands
        if (bands.isEmpty()) return
        val reach = size.minDimension * (0.26f + 0.03f * swell)
        mesh.clear()
        for (index in 0 until PETALS) {
            // Mirrored, so the two ends of the spectrum meet.
            val at = abs(index * 2 - PETALS) * (bands.size - 1) / PETALS
            val angle = turn + index * 2f * PI.toFloat() / PETALS
            val out = reach * (1f + 0.7f * bands[at])
            // The flash guard speaks through lightScale: every light goes through it.
            val light = (0.25f + 0.75f * bands[at]) * state.lightScale
            val colour = state.palette.cycled(index / PETALS.toFloat(), alpha = light).toArgb()
            mesh.streak(
                center.x + cos(angle) * reach, center.y + sin(angle) * reach,
                center.x + cos(angle) * out, center.y + sin(angle) * out, size.minDimension * 0.008f, colour,
            )
        }
        drawMesh(mesh, BlendMode.Plus)
    }

    private companion object {
        const val PETALS = 72
    }
}
