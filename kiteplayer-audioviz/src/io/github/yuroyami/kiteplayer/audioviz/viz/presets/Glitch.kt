package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.Camera2D
import io.github.yuroyami.kiteplayer.audioviz.viz.FormReadout
import io.github.yuroyami.kiteplayer.audioviz.viz.HasArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.Kit
import io.github.yuroyami.kiteplayer.audioviz.viz.Layered
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCurve
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDrive
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizEnergy
import io.github.yuroyami.kiteplayer.audioviz.viz.VizMapping
import io.github.yuroyami.kiteplayer.audioviz.viz.VizNeed
import io.github.yuroyami.kiteplayer.audioviz.viz.VizParam
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.GlitchFields.Companion.GROUPS
import kotlin.math.abs

/**
 * The music's own signal as a clean broadcast that breaks for a moment on a hit.
 *
 * A white trace of the newest waveform runs across a band of dirty black in the middle. The trace is
 * smoothed into a few points and eases from one shape to the next, so the eye can follow it. Above and
 * below it, two scan fields of tightly spaced horizontal tracks hold the spectrum's recent past:
 * across is frequency, and the distance out from the centre is age, about 1.8 heard seconds at the
 * outer edge. The field above leans toward the high bands and the field below toward the low ones.
 * Quiet music leaves thin olive traces on black; loud music fills the fields toward a plate of acid
 * yellow, with the dark lines between the tracks kept.
 *
 * A body hit tears a run of narrow groups of tracks through both fields sideways past a slanted
 * cut, with a thin red edge in the gap, and the tracks snap back within 0.09 s. A drop rolls the
 * outer rows through one full height. A low hit thickens and swells the trace and swells the newest
 * tracks. The trace and the centre band never move with a fault. A morph changes the mark lengths
 * and the carrier, and a birth sends a family of thin lines of the signal out through the fields.
 *
 * The forms are Broadcast, Fine (short marks, a dense carrier) and Long (long marks, a sparse
 * carrier). The controls are Persistence (the history span), Tracking (how far the thresholds
 * drift) and Fault depth (how far a tear shifts, 0 for none).
 */
internal class Glitch : Layered(
    "Glitch", VizEnergy.Mid,
    Kit(7_315L, camera = Camera2D(wander = 0f, punch = 0f, roll = 0f, shake = 0f,
        cuts = false, minZoom = 1f, maxZoom = 1f)),
), HasArtistLook {

    override val artistLook: ArtistLook = LOOK

    override val paintsWholeScreen: Boolean get() = true
    override val cameraOnEcho: Boolean get() = false
    override val frontParallax: Float get() = 0f

    override val mapping: VizMapping by mappingOf(
        // The newest tracks are the bands now; older ones carry them outward.
        VizDrive(VizDriver.Bands, VizProperty.Texture),
        VizDrive(VizDriver.Waveform, VizProperty.Shape),
        VizDrive(VizDriver.BodyHit, VizProperty.Shape),
        VizDrive(VizDriver.LowHit, VizProperty.Size),
        VizDrive(VizDriver.Drop, VizProperty.Shape, VizCurve.Discrete),
        silence = VizSilence.Still,
        reads = setOf(VizNeed.MonoScope),
    )

    /** The light is in the drawing itself, so no finishing pass runs. */
    override val post: PostSpec get() = PostSpec.Off

    private val persistence = VizParam("Persistence", 0.6f, 1.3f, 1f)
    private val tracking = VizParam("Tracking", 0f, 1f, 0.5f)
    private val faultDepth = VizParam("Fault depth", 0f, 1.5f, 1f)
    override val params: List<VizParam> = listOf(persistence, tracking, faultDepth)

    /** The signal as numbers. Tests read it to know which fault a frame shows. */
    internal val scene = GlitchScene()
    internal val geometry = GlitchGeometry()

    // The view as last drawn, for the anchors of the next step.
    private var viewWidth = 0f
    private var viewHeight = 0f

    override val forms: FormReadout
        get() = FormReadout(GlitchScene.FORMS[scene.form], evolution.morphs, evolution.births)

    override fun advance(state: VizRenderState) {
        scene.advance(state, gestures, evolution, random, faultDepth.value)
        placeAnchors()
    }

    /**
     * Anchor 0 is the trace's crest, the point of the newest window farthest from the axis. Anchor 1
     * is a birth's newest line while one travels, else the strongest group of the newest upper track.
     */
    private fun placeAnchors() {
        if (viewWidth <= 0f || viewHeight <= 0f) {
            kit.place(0, 0.5f, 0.5f, parallax = 0f)
            kit.place(1, 0.5f, 0.3f, parallax = 0f)
            return
        }
        val count = scene.points
        var crest = 0
        for (point in 1 until count) if (abs(scene.trace[point]) > abs(scene.trace[crest])) crest = point
        kit.place(0, crest / (count - 1f), geometry.traceY(scene.trace[crest]) / viewHeight, parallax = 0f)
        var strongest = 0
        val live = scene.fields.live
        for (group in 1 until GROUPS) if (live[GROUPS + group] > live[GROUPS + strongest]) strongest = group
        val y = if (scene.familyHeard.isNaN()) {
            geometry.centreTop - geometry.spacing * 0.5f
        } else {
            val at = ((scene.fields.heard - scene.familyHeard) / geometry.span).toFloat().coerceIn(0f, 1f)
            geometry.centreTop * (1f - at)
        }
        kit.place(1, (strongest + 0.5f) / GROUPS, y / viewHeight, parallax = 0f)
    }

    // Everything is drawn sharp in the front.
    override fun DrawScope.drawEcho(state: VizRenderState) {}

    override fun DrawScope.drawTop(state: VizRenderState) {
        viewWidth = size.width
        viewHeight = size.height
        geometry.layout(size.width, size.height, persistence.value)
        geometry.prepare(state.palette, state.lightScale.coerceIn(0f, 1f))
        // A tile at lower quality drops the faint carrier first.
        geometry.build(scene, tracking.value, faultDepth.value, state.motionScale.coerceIn(0f, 1f), carrierOn = state.poolShare >= 1f)
        with(geometry) { drawPicture(scene, scene.lowHit) }
    }

    override fun onReset() {
        scene.reset()
    }

    internal companion object {
        val LOOK = ArtistLook(
            background = GlitchGeometry.DIRTY_BLACK,
            low = GlitchGeometry.OLIVE,
            mid = GlitchGeometry.ACID,
            high = GlitchGeometry.PAPER_WHITE,
            cap = GlitchGeometry.PAPER_WHITE,
            materials = mapOf(
                "ground" to GlitchGeometry.DIRTY_BLACK,
                "carrier" to GlitchGeometry.OLIVE,
                "signal" to GlitchGeometry.ACID,
                "trace" to GlitchGeometry.PAPER_WHITE,
                "tear" to GlitchGeometry.TEAR_RED,
                "registration" to GlitchGeometry.REGISTRATION,
            ),
        )
    }
}
