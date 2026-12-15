package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.BandProjector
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
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizParam
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizResponse
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.lightFor
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.drawMesh
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Fracture: one pane of nearly black glass with one zigzag crack, which opens on the beat and
 * closes again.
 *
 * Fracture began as a port of the Fracture visualiser of Vissonance by Tariq Soliman, and later
 * carried his Silk as its dust. The corridor, the strips and the dust are gone; the name and the
 * idea of a shattered surface lit by the music stay.
 *
 * - Title: Fracture, one of the seven visualisers of Vissonance
 * - Author: Tariq Soliman (GitHub `tariqksoliman`)
 * - URL: https://tariqksoliman.github.io/Vissonance/
 * - Repository: https://github.com/tariqksoliman/Vissonance (`scripts/visualizers/Fracture.js`)
 * - Licence as found: MIT. `LICENSE` reads "Copyright (c) 2020 Tariq Soliman".
 * - Year: 2017.
 *
 * The crack runs from just below the left edge to the upper right, more steeply on a tall view.
 * Its geometry is [ObsidianTopology]: broad dark facets on both sides, and narrow bevels at the
 * cut. [FaultMotion] holds what the music does. The bass keeps the crack breathing and carries its
 * light deeper into the glass, and a low hit opens it from the middle outwards. The bands along
 * the cut light the bevels, low bands at the lower left. A body hit turns one group of facets so
 * that they catch the studio light. The treble glints a bevel and brightens the spectral fringes
 * and the sheen on the glass. A drop opens the whole crack and closes it over a second, a
 * breakdown fuses it into a dim hairline, a morph turns the studio light, and a birth reveals a
 * latent branch facet. Reduced motion holds the crack still and keeps the light.
 */
internal class Fracture : Layered(
    name = "Fracture",
    bucket = VizEnergy.High,
    kit = Kit(seed = ObsidianTopology.SEED, camera = Camera2D(wander = 0f, punch = 0f, roll = 0f,
        shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f)),
), HasArtistLook {

    override val artistLook: ArtistLook = LOOK

    override val cameraOnEcho: Boolean get() = false
    override val frontParallax: Float get() = 0f
    override val post: PostSpec get() = PostSpec.Off
    override val paintsWholeScreen: Boolean get() = true
    override val mapping: VizMapping by mappingOf(
        // The bass keeps the crack breathing, and the bands along the cut light the bevels.
        VizDrive(VizDriver.Bass, VizProperty.Shape),
        VizDrive(VizDriver.Bands, VizProperty.Texture),
        VizDrive(VizDriver.Treble, VizProperty.Texture),
        VizDrive(VizDriver.Level, VizProperty.Brightness),
        // A low hit opens the crack from the middle, and a body hit turns a group of facets.
        VizDrive(VizDriver.LowHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.envelope(FaultMotion.LOW_SECONDS * 3f)),
        VizDrive(VizDriver.BodyHit, VizProperty.Brightness, VizCurve.Scaled, VizResponse.envelope(0.12f)),
        VizDrive(VizDriver.Drop, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(FaultMotion.DROP_END)),
        VizDrive(VizDriver.Breakdown, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(2f)),
        // A section boundary morphs the pane: the studio light turns to a new side.
        VizDrive(VizDriver.Section, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(FaultMotion.STRIP_SECONDS * 3f)),
        silence = VizSilence.Still,
    )

    private val gapParam = VizParam("Gap", 0f, 2f, 1f)
    private val bevelParam = VizParam("Bevel", 0.5f, 2f, 1f)
    private val dispersionParam = VizParam("Dispersion", 0f, 2f, 1f)
    override val params: List<VizParam> = listOf(gapParam, bevelParam, dispersionParam)

    internal val topology = ObsidianTopology()
    internal val motion = FaultMotion()
    private val projector = BandProjector()
    private val columns = FloatArray(ObsidianTopology.STATIONS)

    /** The pane's vertices this frame, after the crack opened. */
    internal val px = FloatArray(ObsidianTopology.VERTICES)
    internal val py = FloatArray(ObsidianTopology.VERTICES)

    /** Half the gap at each crack point this frame, in pixels, after the controls and reduced motion. */
    internal val halfGap = FloatArray(ObsidianTopology.STATIONS)
    private val light = FloatArray(ObsidianTopology.STATIONS)

    private val mesh = TriangleMesh(maxVertices = MESH_VERTICES, maxIndices = MESH_VERTICES * 2)
    private val shades = Shades()
    private val rgb = FloatArray(3)

    // What the music has set, kept between the advance and the draw.
    private var openScale = 1f
    private var level = 0f
    private var lift = 1f
    private var ambient = 1f

    // What the last frame was, to see a seek.
    private var lastGeneration: Generation? = null
    private var lastRevision = 0L
    private var lastPts = Long.MIN_VALUE

    override val forms: FormReadout
        get() = FormReadout(FORMS[formIndex], evolution.morphs, evolution.births)

    private val formIndex: Int
        get() = when {
            motion.isFusing || motion.fuse > 0.5f -> FUSED
            motion.drop > 0.3f || motion.low > 0.5f -> OPEN
            else -> SEALED
        }

    /** The bright share of the frame the last draw asked for, for tests: the core and the bevels' light. */
    internal val strongestLight: Float get() = light.max()

    /** The mean light along the crack the last draw asked for, for tests. */
    internal val meanLight: Float get() = light.average().toFloat()

    override fun advance(state: VizRenderState) {
        val frame = state.frame
        val step = state.stepSeconds
        val jumped = lastPts != Long.MIN_VALUE && frame.ptsMicros < lastPts - SEEK_MICROS
        if ((lastGeneration != null && frame.generation != lastGeneration) || frame.analysisRevision != lastRevision || jumped) {
            motion.clearPast()
        }
        lastGeneration = frame.generation
        lastRevision = frame.analysisRevision
        lastPts = frame.ptsMicros

        projector.project(frame.bands, columns)
        motion.advance(step, frame.bass, frame.treble, columns)
        if (gestures.kick > 0f) motion.lowHit(gestures.kick)
        if (gestures.snare > 0f) motion.bodyHit(gestures.snare)
        if (gestures.hat > 0f) motion.highHit(gestures.hat, (random.next() * ObsidianTopology.STATIONS).toInt())
        // One frame can carry several structure events, so they are read in one chain.
        when {
            evolution.bloom -> motion.drop()
            evolution.collapse -> motion.breakdown()
            motion.isFusing && (gestures.turn || gestures.surge) -> motion.release()
            evolution.morph -> motion.morph(random.next())
        }
        if (evolution.birth) motion.birth()

        level += (frame.level - level) * (1f - exp(-state.deltaSeconds / LEVEL_SECONDS))
        // The studio light creeps round while music plays, so the sheen travels across the still glass.
        motion.drift(step * STRIP_DRIFT * FaultMotion.F(level, LEVEL_FULL))
        // Reduced motion holds the crack still; the light it lets through still moves.
        openScale = FaultMotion.S(0.3f, 1f, state.motionScale)
        ambient = state.lightScale.coerceIn(0f, 1f)
        lift = lightFor(state.energy) * ambient * (LEVEL_FLOOR + (1f - LEVEL_FLOOR) * FaultMotion.F(level, LEVEL_FULL))
    }

    override fun DrawScope.drawEcho(state: VizRenderState) {
        val w = size.width
        val h = size.height
        shades.prepare(state.palette)
        for (c in 0..2) rgb[c] = shades.dark[c] * ambient
        drawRect(Color((0xFF shl 24) or packed(rgb)))
        if (w <= 0f || h <= 0f) return
        topology.build(w, h)
        val tiny = topology.shortest < TINY
        shape(tiny)

        drawUnderlay()
        drawFacets()
        drawHalo()
        drawBevels(tiny)
        if (!tiny) drawRims()
    }

    /** Moves the crack points apart, tapers the opening into the middle row, and keeps every triangle the right way round. */
    internal fun shape(tiny: Boolean = false) {
        val t = topology
        val d = t.shortest
        for (k in 0 until ObsidianTopology.STATIONS) {
            val s = t.arc[k]
            halfGap[k] = motion.gapAt(s) * gapParam.value * openScale * d / 2f
            light[k] = motion.lightAt(k, s)
        }
        var scale = 1f
        repeat(FLIP_TRIES) {
            place(scale, tiny)
            if (allFacing()) return
            scale *= 0.5f
        }
        place(0f, tiny)
    }

    private fun place(scale: Float, tiny: Boolean) {
        val t = topology
        val d = t.shortest
        for (v in 0 until ObsidianTopology.VERTICES) {
            val side = t.sideOf(v)
            val sign = if (side == 0) 1f else -1f
            val k = t.station[v]
            val push = when (t.rowOf(v)) {
                ObsidianTopology.SEAM -> halfGap[k] * scale
                ObsidianTopology.BEVEL -> {
                    // A bevel widens with the band at its place on the cut.
                    val band = if (tiny) 0f else FaultMotion.F(motion.bands[k], FaultMotion.BAND_FULL)
                    halfGap[k] * scale + t.bevelRest[k] * d * (bevelParam.value * (1f + BEVEL_BAND * band) - 1f)
                }
                ObsidianTopology.MIDDLE -> MIDDLE_TAPER * motion.gapAt(t.along[v]) * gapParam.value * openScale * d / 2f * scale
                else -> 0f
            }
            px[v] = t.x[v] + sign * t.ox * push
            py[v] = t.y[v] + sign * t.oy * push
        }
    }

    private fun allFacing(): Boolean {
        val t = topology
        for (i in 0 until t.triangleCount) {
            if (t.signedArea(px, py, t.triangleA[i], t.triangleB[i], t.triangleC[i]) <= 0f) return false
        }
        return true
    }

    /** The light behind the crack: a strip under the seam that shows only where it has opened. */
    private fun DrawScope.drawUnderlay() {
        val t = topology
        mesh.clear()
        val pad = UNDER_PAD * t.shortest / REFERENCE
        var before = -1
        for (k in 0 until ObsidianTopology.STATIONS) {
            val a = t.index(0, ObsidianTopology.SEAM, k)
            val b = t.index(1, ObsidianTopology.SEAM, k)
            val cx = (px[a] + px[b]) / 2f
            val cy = (py[a] + py[b]) / 2f
            val reach = halfGap[k] + pad
            val edge = argb(shades.glow, light[k] * UNDER_EDGE)
            val core = argb(shades.core, light[k] * UNDER_CORE)
            val v0 = mesh.vertex(cx + t.ox * reach, cy + t.oy * reach, edge)
            mesh.vertex(cx, cy, core)
            mesh.vertex(cx - t.ox * reach, cy - t.oy * reach, edge)
            if (before >= 0 && v0 >= 0) {
                mesh.quad(before, v0, v0 + 1, before + 1)
                mesh.quad(before + 1, v0 + 1, v0 + 2, before + 2)
            }
            before = v0
        }
        drawMesh(mesh)
    }

    /** The two opaque halves: every broad triangle with its facet's own tone, lit from the crack. */
    private fun DrawScope.drawFacets() {
        val t = topology
        mesh.clear()
        val cosStrip = cos(motion.stripAngle)
        val sinStrip = sin(motion.stripAngle)
        val turn = motion.tilt * MAX_TILT
        val sheen = SHEEN_REST + (1f - SHEEN_REST) * FaultMotion.F(motion.treble, FaultMotion.TREBLE_FULL) * SHEEN_TREBLE
        // The bass carries the crack's light deeper into the glass.
        val reach = GLOW_REACH * (1f + GLOW_BASS * FaultMotion.F(motion.bass, FaultMotion.BASS_FULL))
        val cosTurn = cos(turn)
        val sinTurn = sin(turn)
        for (i in 0 until t.triangleCount) {
            val kind = t.kind[i]
            if (kind == ObsidianTopology.KIND_BEVEL) continue
            val f = t.facet[i]
            var nx = t.normalX[f]
            var ny = t.normalY[f]
            if (motion.tilt > 0f && t.group[f] == motion.tiltGroup) {
                val rx = nx * cosTurn - ny * sinTurn
                ny = nx * sinTurn + ny * cosTurn
                nx = rx
            }
            // The treble brightens the sheen, so the highs show on the glass as well as on the bevels.
            val reflection = FaultMotion.G(nx * cosStrip + ny * sinStrip - STRIP_AT, STRIP_WIDTH) * sheen
            // Squared shade keeps most facets near black and lets a few stand out, as cut glass does.
            val shade = t.shade[f] * t.shade[f]
            val tone = if (kind == ObsidianTopology.KIND_INNER) INNER_TONE + INNER_SPREAD * shade else OUTER_TONE + OUTER_SPREAD * shade
            val branch = branchLight(f)
            for (corner in 0..2) {
                val v = when (corner) { 0 -> t.triangleA[i]; 1 -> t.triangleB[i]; else -> t.triangleC[i] }
                val glow = light[t.station[v]] * exp(-t.seamDistance[v] / reach) + branch
                facetColour(tone, reflection * SHEEN[corner], glow)
                mesh.vertex(px[v], py[v], (0xFF shl 24) or packed(rgb))
            }
            val first = mesh.vertexCount - 3
            if (first >= 0) mesh.triangle(first, first + 1, first + 2)
        }
        drawMesh(mesh)
    }

    /** The light the crack spills onto the glass beside it, fading out within a short reach. */
    private fun DrawScope.drawHalo() {
        val t = topology
        mesh.clear()
        val reach = HALO_REACH * t.shortest
        for (side in 0..1) {
            val sign = if (side == 0) 1f else -1f
            var before = -1
            for (k in 0 until ObsidianTopology.STATIONS) {
                val v = t.index(side, ObsidianTopology.BEVEL, k)
                val inner = argbAlpha(shades.glow, HALO_LIGHT * light[k])
                val v0 = mesh.vertex(px[v], py[v], inner)
                mesh.vertex(px[v] + sign * t.ox * reach, py[v] + sign * t.oy * reach, inner and 0x00FFFFFF)
                if (before >= 0 && v0 >= 0) mesh.quad(before, v0, v0 + 1, before + 1)
                before = v0
            }
        }
        drawMesh(mesh)
    }

    /** [colour] at full strength with [amount] times the lift as its alpha. */
    private fun argbAlpha(colour: FloatArray, amount: Float): Int {
        for (c in 0..2) rgb[c] = colour[c]
        return (alpha(amount * lift) shl 24) or packed(rgb)
    }

    /** How much interior light a revealed branch facet catches, 0 for any other facet. */
    private fun branchLight(f: Int): Float {
        val shown = motion.revealed
        for (b in 0 until shown) {
            if (topology.branches[b] != f) continue
            return BRANCH_LIGHT * (if (b == shown - 1) motion.reveal else 1f)
        }
        return 0f
    }

    /** The narrow bevels at the cut, lit from inside: the crack side brightest. */
    private fun DrawScope.drawBevels(tiny: Boolean) {
        val t = topology
        mesh.clear()
        for (i in 0 until t.triangleCount) {
            if (t.kind[i] != ObsidianTopology.KIND_BEVEL) continue
            for (corner in 0..2) {
                val v = when (corner) { 0 -> t.triangleA[i]; 1 -> t.triangleB[i]; else -> t.triangleC[i] }
                val k = t.station[v]
                val onCut = t.rowOf(v) == ObsidianTopology.SEAM
                val band = if (tiny) 0f else FaultMotion.F(motion.bands[k], FaultMotion.BAND_FULL)
                val lit = light[k] * (if (onCut) BEVEL_CUT else BEVEL_FAR + BEVEL_GLINT * band)
                bevelColour(lit, if (onCut) CUT_CORE else 0f)
                mesh.vertex(px[v], py[v], (0xFF shl 24) or packed(rgb))
            }
            val first = mesh.vertexCount - 3
            if (first >= 0) mesh.triangle(first, first + 1, first + 2)
        }
        drawMesh(mesh)
    }

    /** The rim highlights: a spectral fringe on the secondary bevels, and the treble's glint on one bevel. */
    private fun DrawScope.drawRims() {
        val t = topology
        mesh.clear()
        val unit = t.shortest / REFERENCE
        val strength = dispersionParam.value * FRINGE_ALPHA * (FRINGE_REST + (1f - FRINGE_REST) * motion.glint) * lift
        if (strength > 0f) {
            for (n in 0 until ObsidianTopology.FRINGES) {
                val a = t.fringeFrom[n]
                val b = t.fringeTo[n]
                val dx = px[b] - px[a]
                val dy = py[b] - py[a]
                val length = sqrt(dx * dx + dy * dy)
                if (length < 1f) continue
                val nx = -dy / length * FRINGE_PITCH * unit
                val ny = dx / length * FRINGE_PITCH * unit
                val first = mesh.vertexCount
                for (stop in 0..2) {
                    val along = stop / 2f
                    val taper = if (stop == 1) 1f else 0f
                    val x = px[a] + dx * (FRINGE_FROM + (FRINGE_TO - FRINGE_FROM) * along)
                    val y = py[a] + dy * (FRINGE_FROM + (FRINGE_TO - FRINGE_FROM) * along)
                    for (line in 0 until SPECTRUM.size) {
                        val offset = line - (SPECTRUM.size - 1) / 2f
                        mesh.vertex(x + nx * offset, y + ny * offset, (alpha(strength * taper) shl 24) or SPECTRUM[line])
                    }
                }
                val lines = SPECTRUM.size
                for (stop in 0 until 2) for (line in 0 until lines - 1) {
                    val p = first + stop * lines + line
                    mesh.quad(p, p + 1, p + 1 + lines, p + lines)
                }
            }
        }
        // The treble's glint runs a short way along one bevel of the upper side.
        val glint = motion.glint * lift
        if (glint > 0f) {
            val centre = motion.glintStation
            val half = GLINT_HALF * unit
            var before = -1
            for (k in centre - GLINT_REACH..centre + GLINT_REACH) {
                val v = t.index(0, ObsidianTopology.BEVEL, k)
                val taper = 1f - kotlin.math.abs(k - centre) / (GLINT_REACH + 1f)
                val colour = argb(shades.core, glint * taper * GLINT_LIGHT)
                val v0 = mesh.vertex(px[v] + t.ox * half, py[v] + t.oy * half, colour)
                mesh.vertex(px[v] - t.ox * half, py[v] - t.oy * half, colour)
                if (before >= 0 && v0 >= 0) mesh.quad(before, v0, v0 + 1, before + 1)
                before = v0
            }
        }
        drawMesh(mesh)
    }

    /** The glass at [tone], with the studio strip's [reflection] and the crack's [glow], into [rgb]. */
    private fun facetColour(tone: Float, reflection: Float, glow: Float) {
        for (c in 0..2) {
            val glass = shades.dark[c] + (shades.facet[c] - shades.dark[c]) * tone
            rgb[c] = shades.dark[c] * ambient + (glass - shades.dark[c]).coerceAtLeast(0f) * lift +
                shades.strip[c] * reflection * STRIP_LIGHT * lift + shades.glow[c] * glow * GLOW_LIGHT * lift
        }
    }

    /** A bevel lit to [lit], with [core] of the pale core mixed in at the cut, into [rgb]. */
    private fun bevelColour(lit: Float, core: Float) {
        for (c in 0..2) {
            rgb[c] = shades.dark[c] * ambient + shades.facet[c] * BEVEL_GLASS * lift +
                (shades.glow[c] * (1f - core) + shades.core[c] * core) * lit * lift
        }
    }

    /** [colour] in linear light times [amount] and the lift, as opaque ARGB. */
    private fun argb(colour: FloatArray, amount: Float): Int {
        for (c in 0..2) rgb[c] = colour[c] * amount * lift
        return (0xFF shl 24) or packed(rgb)
    }

    override fun onReset() {
        motion.reset()
        level = 0f
        lift = 1f
        ambient = 1f
        openScale = 1f
        lastGeneration = null
        lastRevision = 0L
        lastPts = Long.MIN_VALUE
    }

    /** The glass and the light of one palette, in linear light, worked out once per palette. */
    private class Shades {
        val dark = FloatArray(3)
        val facet = FloatArray(3)
        val strip = FloatArray(3)
        val glow = FloatArray(3)
        val core = FloatArray(3)
        private var preparedFor: VizPalette? = null

        fun prepare(palette: VizPalette) {
            if (palette === preparedFor) return
            preparedFor = palette
            if (palette === LOOK.palette) {
                linear(BLACK_GLASS, dark)
                linear(SMOKE, facet)
                linear(STRIP, strip)
                linear(VIOLET, glow)
                linear(PALE_VIOLET, core)
                return
            }
            // Another palette keeps the dark glass and remaps the light inside it.
            linear(mixed(BLACK_GLASS, palette.background, 0.3f), dark)
            linear(mixed(SMOKE, palette.low, 0.55f), facet)
            linear(mixed(STRIP, palette.high, 0.25f), strip)
            linear(SilkWeave.redSafe(palette.mid), glow)
            linear(SilkWeave.redSafe(mixed(palette.high, Color.White, 0.45f)), core)
        }

        private fun mixed(a: Color, b: Color, t: Float): Color =
            Color(a.red + (b.red - a.red) * t, a.green + (b.green - a.green) * t, a.blue + (b.blue - a.blue) * t)

        private fun linear(colour: Color, into: FloatArray) {
            into[0] = toLinear(colour.red)
            into[1] = toLinear(colour.green)
            into[2] = toLinear(colour.blue)
        }
    }

    internal companion object {
        val FORMS = listOf("Sealed", "Open", "Fused")
        const val SEALED = 0
        const val OPEN = 1
        const val FUSED = 2

        // The look: near-black glass, a smoky lit facet, violet light and its pale core.
        val BLACK_GLASS = Color(0xFF060609)
        val SMOKE = Color(0xFF242238)
        val VIOLET = Color(0xFF8255F5)
        val PALE_VIOLET = Color(0xFFE5D9FF)
        val STRIP = Color(0xFFB4AECB)
        val LOOK = ArtistLook(background = BLACK_GLASS, low = SMOKE, mid = VIOLET, high = PALE_VIOLET, cap = PALE_VIOLET,
            materials = mapOf("glass" to BLACK_GLASS, "facet" to SMOKE, "light" to VIOLET, "core" to PALE_VIOLET, "strip" to STRIP))

        /** The spectral fringe, from warm to cool, with the red end held at orange. */
        val SPECTRUM = intArrayOf(0xE07A3A, 0xC8D85A, 0x4FC4E6, 0x7A5CF0)

        // How the light reaches the glass. *Judgement*, tuned against the target still.
        const val GLOW_REACH = 0.06f
        const val GLOW_LIGHT = 0.14f
        const val GLOW_BASS = 2f

        /** Radians a second that the studio light turns at full level. */
        const val STRIP_DRIFT = 0.07f
        const val HALO_REACH = 0.07f
        const val HALO_LIGHT = 0.35f

        /** The strip's sheen falls across a facet from one corner, so a lit facet reads as glass, not paint. */
        val SHEEN = floatArrayOf(1f, 0.35f, 0.05f)
        const val SHEEN_REST = 0.2f
        const val SHEEN_TREBLE = 3f
        const val STRIP_AT = 0.62f
        const val STRIP_WIDTH = 0.05f
        const val STRIP_LIGHT = 0.5f
        const val INNER_TONE = 0.05f
        const val INNER_SPREAD = 0.45f
        const val OUTER_TONE = 0.0f
        const val OUTER_SPREAD = 0.3f
        const val BRANCH_LIGHT = 0.35f
        const val BEVEL_CUT = 1.0f
        const val BEVEL_FAR = 0.45f
        const val BEVEL_GLINT = 0.5f
        const val BEVEL_GLASS = 0.6f
        const val BEVEL_BAND = 1.2f
        const val CUT_CORE = 0.8f
        const val UNDER_EDGE = 0.9f
        const val UNDER_CORE = 1.6f
        const val MIDDLE_TAPER = 0.35f

        /** A body hit turns a group of facet normals by up to 9 degrees. */
        val MAX_TILT: Float = (9.0 * kotlin.math.PI / 180.0).toFloat()

        const val FRINGE_ALPHA = 0.8f
        const val FRINGE_REST = 0.6f
        const val FRINGE_PITCH = 1.2f
        const val FRINGE_FROM = 0.08f
        const val FRINGE_TO = 0.92f
        const val GLINT_LIGHT = 1.4f
        const val GLINT_HALF = 0.6f
        const val GLINT_REACH = 2

        /** The level's share of the light: a quiet passage keeps this much of it. */
        const val LEVEL_FLOOR = 0.15f
        const val LEVEL_FULL = 0.5f
        const val LEVEL_SECONDS = 0.25f

        /** Pixel sizes are given for a short side of this many pixels. */
        const val REFERENCE = 234f
        const val UNDER_PAD = 1.2f

        /** Below this short side the tile drops the fringes, the glints and the band widths. */
        const val TINY = 140f

        private const val FLIP_TRIES = 4
        private const val SEEK_MICROS = 250_000L
        private const val MESH_VERTICES = 1024

        private val ENCODE = IntArray(4096) {
            val v = it / 4095f
            val e = if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f
            (e * 255f + 0.5f).toInt().coerceIn(0, 255)
        }

        private fun channel(value: Float): Int = ENCODE[(value.coerceIn(0f, 1f) * 4095f + 0.5f).toInt()]

        fun packed(rgb: FloatArray): Int = (channel(rgb[0]) shl 16) or (channel(rgb[1]) shl 8) or channel(rgb[2])

        fun alpha(value: Float): Int = (value.coerceIn(0f, 1f) * 255f + 0.5f).toInt()

        fun toLinear(channel: Float): Float =
            if (channel <= 0.04045f) channel / 12.92f else ((channel + 0.055f) / 1.055f).pow(2.4f)
    }
}
