package io.github.yuroyami.kiteplayer.audioviz.viz.presets

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.DisplayStep
import io.github.yuroyami.kiteplayer.audioviz.viz.FormReadout
import io.github.yuroyami.kiteplayer.audioviz.viz.HasArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.Rng
import io.github.yuroyami.kiteplayer.audioviz.viz.SongJump
import io.github.yuroyami.kiteplayer.audioviz.viz.TAU
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCurve
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDrive
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizEnergy
import io.github.yuroyami.kiteplayer.audioviz.viz.VizMapping
import io.github.yuroyami.kiteplayer.audioviz.viz.VizNeed
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizResponse
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.WebAudioAnalyser
import io.github.yuroyami.kiteplayer.audioviz.viz.lightFor
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.drawMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.CalmLight
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Envelope
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Evolution
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Genes
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Gestures
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.SwingHold
import io.github.yuroyami.kiteplayer.audioviz.viz.ownOr
import io.github.yuroyami.kiteplayer.audioviz.viz.redSafe
import io.github.yuroyami.kiteplayer.audioviz.viz.sampleAt
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Fracture, a port of the Fracture visualiser of Vissonance by Tariq Soliman, with credit.
 *
 * - Title: Fracture, one of the seven visualisers of Vissonance
 * - Author: Tariq Soliman (GitHub `tariqksoliman`)
 * - URL: https://tariqksoliman.github.io/Vissonance/
 * - Repository: https://github.com/tariqksoliman/Vissonance (`scripts/visualizers/Fracture.js` and `scripts/Spectrum.js`)
 * - Licence as found: MIT. `LICENSE` reads "Copyright (c) 2020 Tariq Soliman" (the file was added on 2020-04-17).
 * - Year: 2017. The code was written from 2017-03-11 to 2017-03-17, on three.js r84.
 *
 * The dust is Tariq Soliman's Silk of Vissonance (`scripts/visualizers/Silk.js`), which this drawing absorbed:
 * one hexagon per band of 512, scaled by its byte through a log law, climbing thirty units and snapping back,
 * mirrored four ways. Its differences from the original: the hexagons fly over the corridor instead of over a
 * black page, at Fracture's light, and with no trail.
 *
 * Deviations from the original:
 * - The strips hear the engine's bands, read at the page's byte scale, 0 to 255, so the page's laws keep their
 *   units. [WebAudioAnalyser] still rebuilds the page's analyser from the player's spectrum, with the page's
 *   settings: an FFT of 4096 on a 44.1 kHz layout, smoothing 0.8, -100 to -30 dB.
 * - The page's frame (the read and the loudness average) runs 60 times per second of heard music, not once per
 *   browser frame, and the roll and the flight advance by heard time. So the corridor stands still while the
 *   music is paused or silent.
 * - Every strip shows the bands as they were when it was heard: the nearest strip shows now, and each strip
 *   further away shows further back, four heard seconds across the corridor. Each strip is a shard that tilts
 *   by its own level, alternate strips the other way.
 * - The page's camera rolled one way at a rate from the loudness. Here the roll turns one way in the first half
 *   of each cycle and back in the second, faster when louder, and a morph flips it.
 * - The camera roll and the flight speed are multiplied by the reduced-motion setting.
 * - Each strip keeps its 128 lifted columns, and its 128 flat columns become one flat band under the strip, for
 *   phones at 1080p. The surface is the same, with about half the corners.
 * - The strips are painted far to near with a colour at each corner, where the page used a depth buffer and a
 *   colour per pixel. A ridge is cut where it passes the opposite surface, which is where the depth buffer hid it.
 * - The flat ground under the strips keeps 18 percent of its colour near the camera, where the page's was black,
 *   so the floor reads as faintly lit glass. The ridges keep the page's shading.
 * - The page cleared to white. Here the clear is a dim space, the palette's background lifted toward its low
 *   colour, and every colour follows the level, with a quarter of the light kept in a silence.
 * - A drop bursts the shards outward for one cycle, and a breakdown fuses them: the tilt and the roll stop and
 *   the cracks heal into one plane until the music turns. The flight runs at half speed with no drive and at
 *   the page's speed at full drive.
 * - Each strip keeps the hue of the moment it was heard, so the colours fly toward the viewer with the strips.
 *   Each facet takes the light by the way it leans, its lifted edge burns paler, and a soft light stands at the
 *   far end.
 * - On Prism the strips keep the page's hue law from the loudness. On any other palette each column takes its hue
 *   from the palette, by band and by the slow colour walk. Under Artist, Fracture's own look holds Prism's colours
 *   and the page's hue law, so the drawing looks the same as on Prism.
 * - The floor and the ceiling carry twelve cracks of light. A kick runs four cracks again from their start, a
 *   snare flips a pane of four shards, a hat glints the dust, and a birth grows a new crack network. The main
 *   crack runs down the middle of the floor and carries the live waveform. A morph turns every shard's tilt the
 *   other way along with the roll. The strip hue turns up to 30 degrees toward the
 *   music's key.
 *
 * A flight down an endless corridor through a dim space. The floor and the ceiling are 64 thin strips each, and
 * the spectrum lifts the far edge of every strip into a jagged ridge, with the bass at the outer edge. Strips
 * near the camera are dark, and far strips glow in a hue that follows the loudness of their moment: violet when quiet, green
 * in the middle, orange when loud. Loud music pushes the floor and the ceiling toward eye level and speeds the
 * flight. The forms are Corridor, Spiral when the roll runs fast, Shatter after a drop and Fuse in a breakdown.
 */
internal class Fracture : Visualization, HasArtistLook {

    override val name: String = "Fracture"
    override val bucket: VizEnergy = VizEnergy.High
    override val post: PostSpec = PostSpec.Off
    override val artistLook: ArtistLook = LOOK

    override val mapping: VizMapping = VizMapping(
        drives = listOf(
            // Ridge heights, a tenth of a unit per step of a bar. The gate leaves under 3 percent of a ridge
            // below half of the byte range.
            VizDrive(VizDriver.Bands, VizProperty.Shape, VizCurve.Range(0.5f, 1f), VizResponse.envelope(ANALYSER_SECONDS)),
            // The loudness is the mean of the page's 2048 bytes. It sets the flight and the roll as rates...
            VizDrive(VizDriver.Level, VizProperty.Speed, VizCurve.Linear, VizResponse.Rate),
            // ...the one hue of every strip...
            VizDrive(VizDriver.Level, VizProperty.Colour, VizCurve.Linear, VizResponse.envelope(ANALYSER_SECONDS)),
            // ...and how far the floor and the ceiling close in, all the way at a mean byte of 125.
            VizDrive(
                VizDriver.Level, VizProperty.Size, VizCurve.Range(0f, SQUEEZE_MAX / SQUEEZE_SCALE),
                VizResponse.envelope(ANALYSER_SECONDS),
            ),
            // A section is a morph: the roll turns the other way.
            VizDrive(VizDriver.Section, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(1f)),
            // A kick runs cracks again and a snare flips a pane of shards. A hat glints the dust, which the
            // fixture cannot hear, so it is not declared.
            VizDrive(VizDriver.LowHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.envelope(CRACK_SECONDS)),
            VizDrive(VizDriver.BodyHit, VizProperty.Shape, VizCurve.Scaled, VizResponse.envelope(FLIP_SECONDS)),
            // The main crack carries the waveform, and the strip hue turns toward the key.
            VizDrive(VizDriver.Waveform, VizProperty.Shape),
            // The drive sets the flight speed, which moves every strip along the corridor.
            VizDrive(VizDriver.Mood, VizProperty.Shape, response = VizResponse.Rate),
            // A drop bursts the shards outward, and a breakdown fuses them into one plane.
            VizDrive(VizDriver.Drop, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(1f)),
            VizDrive(VizDriver.Breakdown, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(2f)),
        ),
        needs = setOf(VizNeed.SpectrumBins, VizNeed.MonoScope),
        silence = VizSilence.Still,
    )

    private val jump = SongJump()

    /** The page's analyser: `fftSize = 4096`, the Web Audio defaults for the rest, bins laid out for 44.1 kHz. */
    internal val analyser = WebAudioAnalyser(
        fftSize = FFT_SIZE, smoothing = 0.8f, minDecibels = -100f, maxDecibels = -30f, sampleRate = PAGE_SAMPLE_RATE,
    )

    /**
     * The engine's bands at the last read, on the page's byte scale, 0 to 255. The newest strip shows
     * it, and each strip further away shows it as it was further back. Before the first read the strips
     * are flat.
     */
    internal val visual = FloatArray(NUM_BARS)

    /** Keeps a column from falling more than twice a second. Its neighbours and the light add flashes of their own (#1456). */
    private val swings = SwingHold(SWING * 255f, most = 2)

    // The pacer, and the strips' past: four heard seconds of reads, one row for each strip's age.
    private val gestures = Gestures()
    private val evolution = Evolution()
    private val recipe = Genes(SEED)
    private val history = History(rows = HISTORY_ROWS)
    private val sliceRow = IntArray(NUM_BANDS) { -1 }
    private var heardTime = 0.0
    private var morphSign = 1f
    private var rollRate = 0f
    private var formName = FORMS[CORRIDOR_FORM]

    override val forms: FormReadout get() = FormReadout(formName, evolution.morphs, evolution.births)

    /** The level of strip [slot], counted from the camera, at [position] 0 to 1 across its columns, 0 to 255. */
    internal fun sliceLevel(slot: Int, position: Float): Float = history.sample(sliceRow[slot], position)

    /** The roll now, in radians, and the sign a morph flips, for tests. */
    internal val rollValue: Float get() = roll.toFloat()
    internal val rollSignValue: Float get() = morphSign

    /** The light every colour is multiplied by, for tests. */
    internal val lightValue: Float get() = light

    /** A morph: the roll turns the other way. */
    internal fun morph() {
        morphSign = -morphSign
    }

    /** Silk's glass dust, read from the same analyser as the page's frame. */
    internal val dust = FractureDust()
    private var fed: IntArray? = null

    /** Feeds the dust these analyser bytes instead of the analyser's own, from now until a reset. */
    internal fun dustFeed(bytes: IntArray) {
        fed = bytes
        dust.listen(bytes)
    }

    // The cracks: CRACKS polylines of CRACK_POINTS corners on the floor, x and depth in world units.
    private val random = Rng(SEED)
    private val crackX = FloatArray(CRACKS * CRACK_POINTS)
    private val crackDepth = FloatArray(CRACKS * CRACK_POINTS)
    private val crackLength = FloatArray(CRACKS)
    private var nextCrack = 0
    private var waveMax = 0f

    /** How many crack networks have grown since the drawing was made, for tests. */
    internal var crackSeed = 0
        private set

    /** How far crack [index] has grown along its corners, 0 to 1. */
    internal fun crackReach(index: Int): Float = crackLength[index]

    /** The largest waveform sample the main crack drew in the last frame. */
    internal fun crackWave(): Float = waveMax

    // A snare flips a pane of strips for a moment, and a hat glints the dust.
    private val flip = FloatArray(NUM_BANDS)
    private var glint = 0f

    /** How far strip [strip] is flipped, 0 to 1; its tilt is reversed above a half. */
    internal fun flipValue(strip: Int): Float = flip[strip]

    internal val glintValue: Float get() = glint

    // The key the strip hue turns toward, as a hue from 0 to 1, and how sure the analysis is of it.

    // A drop's burst, 1 to 0 over a cycle, and a breakdown's fuse, 0 to 1 while it lasts.
    private var burst = 0f
    private var inCollapse = false
    private val fuse = Envelope(FUSE_RISE, FUSE_FALL)

    internal val burstValue: Float get() = burst
    internal val fuseValue: Float get() = fuse.value

    /** How much of a shard's tilt and of the roll is left, 0 when the shards are fused. */
    internal val tiltShare: Float get() = 1f - fuse.value

    /** How far the corridor has flown, for tests. */
    internal val travelValue: Double get() = travel

    /** The strips' mean distance from the corridor's axis, in world units. */
    internal fun shardSpread(): Float {
        var sum = 0f
        for (strip in 0 until NUM_BANDS) sum += spreadOf(strip)
        return sum / NUM_BANDS * (GROUP_Y - PLANE_Y - squeeze)
    }

    /** How far a burst pushes strip [strip] from the axis, as a factor; each strip goes its own way. */
    private fun spreadOf(strip: Int): Float {
        val noise = sin(strip * 12.9898f) * 43_758.547f
        val hash = noise - floor(noise)
        return 1f + BURST * burst * (0.5f + 0.5f * hash)
    }

    /** A birth: a new crack network grows from nothing. */
    internal fun birth() {
        seedCracks()
    }

    /** Lays the main crack down the middle of the floor, and the others as branches that leave it by turns to each side. */
    private fun seedCracks() {
        for (i in 0 until CRACKS) {
            val base = i * CRACK_POINTS
            if (i == MAIN_CRACK) {
                for (k in 0 until CRACK_POINTS) {
                    crackX[base + k] = random.signed() * MAIN_JITTER
                    crackDepth[base + k] = MAIN_NEAR + (MAIN_FAR - MAIN_NEAR) * k / (CRACK_POINTS - 1f)
                }
            } else {
                // The branches leave the main crack at even steps on the screen, so none piles up on another.
                val side = if (i % 2 == 0) 1f else -1f
                val along = (i - 1 + 0.6f * random.next()) / (CRACKS - 1f)
                val from = CRACK_NEAR * (CRACK_FAR / CRACK_NEAR).pow(along)
                val wide = from * (0.7f + 0.9f * random.next())
                val deep = from * (0.15f + 0.7f * random.next())
                for (k in 0 until CRACK_POINTS) {
                    val t = k / (CRACK_POINTS - 1f)
                    val jitter = if (k == 0) 0f else from * CRACK_JITTER
                    crackX[base + k] = side * wide * t + jitter * random.signed()
                    crackDepth[base + k] = from + deep * t * t + jitter * random.signed()
                }
            }
            crackLength[i] = 0f
        }
        nextCrack = 0
        crackSeed++
    }

    init {
        seedCracks()
    }

    /** The smoothed loudness of the last read. */
    internal var loudness = 0f
        private set
    private var lastLoudness = 0f

    /** How far the floor and the ceiling have closed in toward eye level, in world units. */
    internal var squeeze = 0f
        private set

    /** How far the corridor has flown, 0 to 640 units. Every strip sits at a fixed step from this. */
    internal var travel = 0.0
        private set

    /** `camera.rotation.z`, in radians, kept within one turn. */
    internal var roll = 0.0
        private set

    // The strip colour, `hsl(h, 100%, 50%)`. The page makes the strips with hue 240.
    private var red = 0f
    private var green = 0f
    private var blue = 1f

    private val step = DisplayStep()
    private var owed = 0f
    private var started = false

    private val mesh = TriangleMesh(maxVertices = MESH_VERTICES, maxIndices = MESH_INDICES)

    /** The x of the page's columns 0 to 128: `ix * 300 / 255 - 150`. */
    private val columnX = FloatArray(NUM_BARS + 1) { (it * (BAR_LEN * 2.0) / (COLUMNS - 1) - BAR_LEN).toFloat() }

    // One ridge's corners: local corner 2j is column j on the near edge and 2j + 1 the same column on the far edge.
    private val cornerX = FloatArray(RIDGE_CORNERS)
    private val cornerY = FloatArray(RIDGE_CORNERS)
    private val cornerDepth = FloatArray(RIDGE_CORNERS)
    private val screenX = FloatArray(RIDGE_CORNERS)
    private val screenY = FloatArray(RIDGE_CORNERS)
    private val clipCorners = IntArray(3)
    private val polygon = IntArray(4)

    // Each column's colour this frame: the page's one hue on Prism and the look, the palette by band and walk on any other.
    private val columnRed = FloatArray(NUM_BARS + 1)
    private val columnGreen = FloatArray(NUM_BARS + 1)
    private val columnBlue = FloatArray(NUM_BARS + 1)

    // The strip under construction: its own hue, from the loudness when its music was heard, and the hue of its lit edge.
    private var ownShare = 1f
    private var shardRed = 0f
    private var shardGreen = 0f
    private var shardBlue = 1f
    private var edgeRed = 0f
    private var edgeGreen = 0f
    private var edgeBlue = 1f
    private val lifts = FloatArray(NUM_BARS + 1)
    private val cornerColour = IntArray(RIDGE_CORNERS)

    // The light at the far end of the corridor, which follows the loudness slowly.
    private var glow = 0f

    // This frame's view: the canvas middle, the lens, the roll, the light, and the two planes.
    private var frameWidth = 0f
    private var frameHeight = 0f
    private var middleX = 0f
    private var middleY = 0f
    private var focal = 0f
    private var cosRoll = 1f
    private var sinRoll = 0f
    private var light = 1f
    private val calmLight = CalmLight()
    private var floorY = 0f
    private var ceilingY = 0f

    override fun DrawScope.draw(state: VizRenderState) {
        advance(state)
        // A dim lit space: the palette's background lifted toward its low colour as the music gets louder.
        // The look reads Prism's own colours, so the clear matches Prism to the bit.
        val palette = state.palette
        val background = ownOr(palette.ownShare, { VizPalette.Prism.background }, { palette.background })
        val low = ownOr(palette.ownShare, { VizPalette.Prism.low }, { palette.low })
        val lift = CLEAR_LIFT * light
        drawRect(Color(
            background.red + (low.red - background.red) * lift,
            background.green + (low.green - background.green) * lift,
            background.blue + (low.blue - background.blue) * lift,
        ))
    }

    override fun DrawScope.drawFront(state: VizRenderState) {
        advance(state)
        if (size.width <= 0f || size.height <= 0f) return
        frameWidth = size.width
        frameHeight = size.height
        middleX = frameWidth / 2f
        middleY = frameHeight / 2f
        focal = middleY * FOCAL
        // group.position.y is -10 plus the squeeze and each strip sits 10 lower; the ceiling is the same turned over.
        floorY = PLANE_Y - GROUP_Y + squeeze
        ceilingY = GROUP_Y - PLANE_Y - squeeze
        colourColumns(state.palette)

        // Slot m holds strip (steps + m) mod 64, its near edge 10m - 15 - offset units ahead of the camera. Both
        // edges come from one expression, so neighbouring strips share their corners exactly.
        val steps = (travel / BAR_GAP).toInt().coerceIn(0, NUM_BANDS - 1)
        val offset = (travel - steps * BAR_GAP).toFloat()
        // Each strip shows the bands as they were when the music now reaching it was heard, four seconds across the corridor.
        for (slot in 0 until NUM_BANDS) {
            sliceRow[slot] = history.row(((slot * BAR_GAP + offset) / CORRIDOR * SLICE_SECONDS).toFloat())
        }

        mesh.clear()
        // The flat ground first: one band per strip on each surface. Nothing on a plane can hide a ridge.
        for (slot in NUM_BANDS - 1 downTo 0) {
            val far = (BAR_GAP_UNITS * slot - FAR_EDGE).toFloat() - offset
            if (far <= NEAR_CLIP) continue
            val near = max((BAR_GAP_UNITS * slot - NEAR_EDGE).toFloat() - offset, NEAR_CLIP)
            shardHue(slot)
            turn(slot, (steps + slot) % NUM_BANDS)
            spread((steps + slot) % NUM_BANDS)
            addBand(floorY, near, far)
            addBand(ceilingY, near, far)
        }
        // Then the ridges, far to near: the depth ranges of two strips never overlap, so the nearer one wins.
        for (slot in NUM_BANDS - 1 downTo 0) {
            val far = (BAR_GAP_UNITS * slot - FAR_EDGE).toFloat() - offset
            if (far <= NEAR_CLIP) continue
            val nearEdge = (BAR_GAP_UNITS * slot - NEAR_EDGE).toFloat() - offset
            val near = max(nearEdge, NEAR_CLIP)
            // A strip that reaches behind the camera starts where it crosses the clip, part way up its slope.
            val reach = if (nearEdge < NEAR_CLIP) (NEAR_CLIP - nearEdge) / STRIP_DEPTH else 0f
            val odd = (steps + slot) % NUM_BANDS % 2 != 0
            if (mesh.vertexCount + PAIR_VERTICES > mesh.maxVertices || mesh.indexCount + PAIR_INDICES > mesh.maxIndices) {
                drawMesh(mesh)
                mesh.clear()
            }
            shardHue(slot)
            turn(slot, (steps + slot) % NUM_BANDS)
            spread((steps + slot) % NUM_BANDS)
            addRidge(slot, floor = true, odd = odd, near = near, far = far, reach = reach)
            addRidge(slot, floor = false, odd = odd, near = near, far = far, reach = reach)
        }
        drawMesh(mesh)
        mesh.clear()

        // The cracks and the dust go over the strips, unturned by any shard's tilt and unmoved by a burst.
        floorY = PLANE_Y - GROUP_Y + squeeze
        ceilingY = GROUP_Y - PLANE_Y - squeeze
        cosRoll = cos(roll).toFloat()
        sinRoll = sin(roll).toFloat()
        // The far light takes its hue from the slow loudness, so it never blinks between two hues.
        edgeHues(hueFor(glow * GLOW_LOUDNESS) + keyTurn)
        addGlow()
        addCracks(state.frame.scope)
        dust.addTo(mesh, frameWidth, frameHeight, light, DUST_ALPHA, glint)
        drawMesh(mesh)
    }

    /** Fills the column colours: the page's hue on Prism and the look, or the palette by band and walk. */
    private fun colourColumns(palette: VizPalette) {
        // The page's hue moves with the loudness, turned towards the key as the palette is (#1474).
        keyTurn = palette.keyTurn.toDouble()
        val own = (palette.ownShare + palette.circleShare).coerceIn(0f, 1f)
        ownShare = own
        if (own >= 1f) return
        for (column in 0..NUM_BARS) {
            val colour = redSafe(palette.cycled(position = column / (NUM_BARS - 1f) * SHARD_SPAN + recipe.walk))
            columnRed[column] = colour.red
            columnGreen[column] = colour.green
            columnBlue[column] = colour.blue
        }
    }

    private var keyTurn = 0.0

    /** Works out the hues of the strip in [slot]: the page's hue at the loudness of the strip's own moment, and a warmer pale one for its edge. */
    private fun shardHue(slot: Int) {
        var sum = 0f
        for (k in 0 until HUE_SAMPLES) sum += sliceLevel(slot, (k + 0.5f) / HUE_SAMPLES)
        edgeHues(hueFor(sum / HUE_SAMPLES) + keyTurn)
    }

    private fun edgeHues(hue: Double) {
        setHue(hue - EDGE_TURN)
        edgeRed = red + (1f - red) * EDGE_PALE
        edgeGreen = green + (1f - green) * EDGE_PALE
        edgeBlue = blue + (1f - blue) * EDGE_PALE
        setHue(hue)
        shardRed = red
        shardGreen = green
        shardBlue = blue
    }

    /** The colour of [column] of the strip under construction: [body] of its own hue and [edge] of its lit edge. A change of palette mixes the two (#1463). */
    private fun shardColour(column: Int, body: Float, edge: Float): Int {
        var r = shardRed
        var g = shardGreen
        var b = shardBlue
        var er = edgeRed
        var eg = edgeGreen
        var eb = edgeBlue
        if (ownShare < 1f) {
            val cr = columnRed[column]
            val cg = columnGreen[column]
            val cb = columnBlue[column]
            r = cr + (r - cr) * ownShare
            g = cg + (g - cg) * ownShare
            b = cb + (b - cb) * ownShare
            er = cr + (1f - cr) * EDGE_PALE + (er - cr - (1f - cr) * EDGE_PALE) * ownShare
            eg = cg + (1f - cg) * EDGE_PALE + (eg - cg - (1f - cg) * EDGE_PALE) * ownShare
            eb = cb + (1f - cb) * EDGE_PALE + (eb - cb - (1f - cb) * EDGE_PALE) * ownShare
        }
        return colourAt(BRIGHTNESS_DEPTH, r * body + er * edge, g * body + eg * edge, b * body + eb * edge, light)
    }

    /** The light at the far end of the corridor: a soft lens along the horizon, turned by the roll. */
    private fun addGlow() {
        val share = glow * light
        if (share < 0.01f) return
        val tall = frameHeight * (0.05f + 0.13f * glow)
        val wide = tall * GLOW_WIDE
        val centre = mesh.vertex(middleX, middleY, soft(shardColour(BAND_COLUMN, 0f, 1f), 0.95f * share))
        val inside = shardColour(BAND_COLUMN, 0.5f, 0.5f)
        val outside = shardColour(BAND_COLUMN, 1f, 0f)
        val first = mesh.vertexCount
        for (k in 0 until GLOW_SPOKES) {
            val angle = k * TAU / GLOW_SPOKES
            val x = cos(angle) * wide
            val y = sin(angle) * tall
            val px = cosRoll * x + sinRoll * y
            val py = cosRoll * y - sinRoll * x
            mesh.vertex(middleX + px * 0.3f, middleY - py * 0.3f, soft(inside, 0.42f * share))
            mesh.vertex(middleX + px, middleY - py, soft(outside, 0f))
        }
        for (k in 0 until GLOW_SPOKES) {
            val a = first + k * 2
            val b = first + (k + 1) % GLOW_SPOKES * 2
            mesh.triangle(centre, a, b)
            mesh.quad(a, a + 1, b + 1, b)
        }
    }

    private fun soft(argb: Int, alpha: Float): Int = ((alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 24) or (argb and 0xFFFFFF)

    /** Places strip [strip]'s floor and ceiling, pushed from the axis by a burst. */
    private fun spread(strip: Int) {
        val factor = spreadOf(strip)
        floorY = (PLANE_Y - GROUP_Y + squeeze) * factor
        ceilingY = (GROUP_Y - PLANE_Y - squeeze) * factor
    }

    /**
     * Turns the view for the strip in [slot], which is strip [strip] of the corridor: the roll, and the shard's own
     * tilt by its level, alternate strips the other way, and the other way again while a snare has it flipped.
     */
    private fun turn(slot: Int, strip: Int) {
        val sign = (if (strip % 2 != 0) -1f else 1f) * (if (flip[strip] > 0.5f) -1f else 1f) * morphSign
        val tilt = (TILT * sliceLevel(slot, 0.5f) / 255f + FLIP_TURN * flip[strip]) * sign * tiltShare
        val angle = roll + tilt
        cosRoll = cos(angle).toFloat()
        sinRoll = sin(angle).toFloat()
    }

    /** Runs the page's frames that this display frame owes, then moves the corridor on by heard time. */
    private fun advance(state: VizRenderState) {
        jump.follow(state.frame) { reset() }
        val dt = step.of(state) ?: return
        val heard = dt * state.frame.audible
        gestures.update(state)
        evolution.update(state, gestures)
        // A pause holds the walk; a silence holds everything that moves on heard time.
        recipe.advance(gestures, if (state.frame.held) 0f else dt, evolution.morph)
        // The form chain: a drop bursts the shards, a breakdown fuses them, a turn or a surge ends the fuse, and a
        // morph turns the roll the other way.
        when {
            evolution.bloom -> {
                burst = 1f
                inCollapse = false
            }
            evolution.collapse -> inCollapse = true
            inCollapse && (gestures.turn || gestures.surge) -> inCollapse = false
            evolution.morph -> morph()
        }
        light = state.lightScale.coerceIn(0f, 1f) * calmLight.next(max(IDLE_LIGHT * (1f - state.frame.audible), lightFor(state.energy)), dt)
        val reads = if (!started) {
            // The page renders once as soon as the visualiser is made, whatever is playing.
            started = true
            1
        } else {
            owed = minOf(owed + heard, MAX_OWED)
            var due = 0
            // Rounded to the nearest page frame, so a jittery 60 Hz screen still reads once per frame.
            while (owed >= READ_PERIOD / 2f) {
                owed -= READ_PERIOD
                due++
            }
            due
        }
        if (reads > 0) read(state.frame, reads)
        heardTime += heard
        history.push(visual, heardTime)
        burst = maxOf(0f, burst - heard / gestures.cycleSeconds.coerceAtLeast(0.1f))
        fuse.advance(if (inCollapse) 1f else 0f, heard)
        fly(heard * PAGE_RATE * state.motionScale * (0.5f + 0.5f * state.drive.coerceIn(0f, 1f)))
        rollBy(heard, state.motionScale)
        if (evolution.birth) birth()
        glow += ((loudness / GLOW_LOUDNESS).coerceIn(0f, 1f) - glow) * (1f - exp(-heard / GLOW_SECONDS))
        strike(heard)
        dust.climbBy(heard * PAGE_RATE * state.motionScale)
        formName = FORMS[
            when {
                inCollapse -> FUSE_FORM
                burst > 0f -> SHATTER_FORM
                rollRate > SPIRAL_SHARE * ROLL_RATE && !gestures.surge -> SPIRAL_FORM
                else -> CORRIDOR_FORM
            }
        ]
    }

    /**
     * The roll is an integral of the music: faster when louder, turning one way in the first half of
     * each cycle and back in the second, and the other way round after a morph.
     */
    private fun rollBy(heard: Float, motionScale: Float) {
        rollRate = ROLL_RATE * (0.3f + 0.7f * (loudness / 255f).coerceIn(0f, 1f)) * tiltShare
        val sign = -sin(gestures.cyclePhase * TAU) * morphSign
        roll = (roll + heard * rollRate * sign * motionScale) % FULL_TURN
    }

    /** The hits: a kick runs cracks again, a snare flips a pane of shards and a hat glints the dust. Then the cracks grow. */
    private fun strike(heard: Float) {
        if (heard <= 0f) return
        if (gestures.kick > 0f) {
            repeat(KICK_CRACKS) {
                crackLength[nextCrack] = 0f
                nextCrack = (nextCrack + 1) % CRACKS
            }
        }
        val flipKeep = exp(-heard / FLIP_SECONDS)
        for (strip in 0 until NUM_BANDS) flip[strip] *= flipKeep
        if (gestures.snare > 0f) {
            // A strip near enough to see: slot 2 to 25 of the corridor.
            val steps = (travel / BAR_GAP).toInt().coerceIn(0, NUM_BANDS - 1)
            val first = steps + FLIP_NEAREST + (random.next() * FLIP_SLOTS).toInt()
            for (k in 0 until FLIP_WIDTH) flip[(first + k) % NUM_BANDS] = 1f
        }
        glint = maxOf(glint * exp(-heard / GLINT_SECONDS), gestures.hat.coerceIn(0f, 1f))
        // A fuse heals the cracks: none reaches further than the share of the tilt that is left.
        for (i in 0 until CRACKS) crackLength[i] = minOf(tiltShare, crackLength[i] + CRACK_GROW * heard)
    }

    /** `render()` up to the motion: the analyser, the bars, the loudness, the squeeze and the colour. */
    private fun read(frame: SpectrumFrame, reads: Int) {
        analyser.update(frame, reads)
        dust.listen(fed ?: analyser.frequencyBytes, reads)
        // The strips hear the engine's bands on the page's byte scale, so the page's laws keep their units.
        val bands = frame.bands
        var sum = 0f
        swings.begin(NUM_BARS, reads * READ_PERIOD)
        for (column in 0 until NUM_BARS) {
            visual[column] = swings.of(column, bands.sampleAt(column / (NUM_BARS - 1f)) * 255f)
            sum += visual[column]
        }
        val mean = sum / NUM_BARS
        // Reads that share one analysis find the same mean, and the page's average still runs once per read.
        repeat(reads) {
            loudness = (mean + lastLoudness) / 2f
            lastLoudness = loudness
        }
        squeeze = squeezeFor(loudness)
    }

    /**
     * The cracks on the floor and the ceiling, as thin strips of light. The main crack runs the floor's middle and
     * carries the waveform; a hat lifts its light.
     */
    private fun addCracks(scope: FloatArray) {
        val width = 1f
        // The cracks burn in the pale hue of the shards' edges.
        val colour = soft(shardColour(BAND_COLUMN, 0f, 1f), CRACK_LIGHT)
        for (i in 0 until CRACKS) {
            if (i == MAIN_CRACK) continue
            val segments = crackLength[i] * (CRACK_POINTS - 1)
            if (segments <= 0f) continue
            addCrack(i * CRACK_POINTS, segments, floorY, width, colour)
            addCrack(i * CRACK_POINTS, segments, ceilingY, width, colour)
        }
        // The main crack, sampled finely so the waveform shows along it.
        waveMax = 0f
        val mainReach = crackLength[MAIN_CRACK]
        if (mainReach <= 0f) return
        // On a narrow screen the waveform swings the crack through the same places again and again, so it
        // is dimmer there (#1105).
        val wide = ((frameWidth / frameHeight - 0.6f) / 0.9f).coerceIn(0f, 1f)
        val share = NARROW_CRACK + (1f - NARROW_CRACK) * wide
        val mainColour = soft(shardColour(BAND_COLUMN, 0f, 1f), (CRACK_LIGHT + MAIN_GLINT * glint) * share)
        val base = MAIN_CRACK * CRACK_POINTS
        var lastX = 0f
        var lastZ = 0f
        for (s in 0..WAVE_SAMPLES) {
            val along = s.toFloat() / WAVE_SAMPLES
            val u = along * mainReach * (CRACK_POINTS - 1)
            val k = u.toInt().coerceAtMost(CRACK_POINTS - 2)
            val t = u - k
            val sample = if (scope.isEmpty()) 0f else scope.sampleAt(along)
            waveMax = maxOf(waveMax, abs(sample))
            val z = crackDepth[base + k] + (crackDepth[base + k + 1] - crackDepth[base + k]) * t
            // The sideways reach grows with depth, so the waveform keeps one size on the screen.
            val x = crackX[base + k] + (crackX[base + k + 1] - crackX[base + k]) * t + sample * WAVE_REACH * z
            if (s > 0) addLine(lastX, floorY, lastZ, x, floorY, z, width * MAIN_WIDTH, mainColour)
            lastX = x
            lastZ = z
        }
    }

    /** The first [segments] pieces of the crack whose points start at [base], at height [y]. */
    private fun addCrack(base: Int, segments: Float, y: Float, width: Float, colour: Int) {
        var k = 0
        while (k < segments) {
            val t = minOf(1f, segments - k)
            val x0 = crackX[base + k]
            val z0 = crackDepth[base + k]
            val dx = crackX[base + k + 1] - x0
            val dz = crackDepth[base + k + 1] - z0
            // Each piece breaks into shorter ones, so a crack runs like a crack in glass.
            var lastX = x0
            var lastZ = z0
            for (part in 1..CRACK_PARTS) {
                val at = min(t, part / CRACK_PARTS.toFloat())
                val noise = sin((base + k) * 12.9898f + part * 78.233f) * 43_758.547f
                val off = if (part == CRACK_PARTS) 0f else (noise - floor(noise) - 0.5f) * CRACK_BREAK
                val x = x0 + dx * at - dz * off
                val z = z0 + dz * at + dx * off
                addLine(lastX, y, lastZ, x, y, z, width, colour)
                lastX = x
                lastZ = z
                if (part / CRACK_PARTS.toFloat() >= t) break
            }
            k++
        }
    }

    /** One straight piece of a crack from world point 0 to world point 1: a soft line of light, thinner the farther it is. */
    private fun addLine(x0: Float, y0: Float, z0: Float, x1: Float, y1: Float, z1: Float, width: Float, colour: Int) {
        if (z0 <= NEAR_CLIP || z1 <= NEAR_CLIP) return
        val ax = projectX(x0, y0, z0)
        val ay = projectY(x0, y0, z0)
        val bx = projectX(x1, y1, z1)
        val by = projectY(x1, y1, z1)
        val dx = bx - ax
        val dy = by - ay
        val length = sqrt(dx * dx + dy * dy)
        if (length < 1e-3f) return
        val nx = -dy / length
        val ny = dx / length
        if (mesh.vertexCount + 6 > mesh.maxVertices) return
        val wa = lineWidth(z0) * width
        val wb = lineWidth(z1) * width
        val clear = colour and 0xFFFFFF
        val a = mesh.vertex(ax + nx * wa, ay + ny * wa, clear)
        val b = mesh.vertex(bx + nx * wb, by + ny * wb, clear)
        val c = mesh.vertex(ax, ay, colour)
        val d = mesh.vertex(bx, by, colour)
        val e = mesh.vertex(ax - nx * wa, ay - ny * wa, clear)
        val f = mesh.vertex(bx - nx * wb, by - ny * wb, clear)
        mesh.quad(a, b, d, c)
        mesh.quad(c, d, f, e)
    }

    /** Half the width of a crack's soft line at [depth], in pixels. */
    private fun lineWidth(depth: Float): Float = (focal * CRACK_WIDTH / depth).coerceIn(1.2f, max(1.2f, frameHeight * CRACK_WIDEST))

    /** The flight for [frames] page frames, which may be a fraction of one. */
    private fun fly(frames: Float) {
        if (frames <= 0f || loudness <= 1f) return
        travel = (travel + flightStep(loudness) * frames) % CORRIDOR
    }

    /** `THREE.Color('hsl(h, 100%, 50%)')` in three.js r84, through its `setHSL`. */
    private fun setHue(degrees: Double) {
        val h = euclideanModulo(degrees / 360.0, 1.0)
        val saturation = 1.0
        val lightness = 0.5
        val p = if (lightness <= 0.5) lightness * (1.0 + saturation) else lightness + saturation - lightness * saturation
        val q = 2.0 * lightness - p
        val pure = Color(
            hueToRgb(q, p, h + 1.0 / 3.0).toFloat().coerceIn(0f, 1f),
            hueToRgb(q, p, h).toFloat().coerceIn(0f, 1f),
            hueToRgb(q, p, h - 1.0 / 3.0).toFloat().coerceIn(0f, 1f),
        )
        // A loud hit after a quiet part brings the whole corridor to red, which must never flash (#1457).
        val safe = redSafe(pure)
        red = safe.red
        green = safe.green
        blue = safe.blue
    }

    /** One flat band of the floor or the ceiling at height [y], from depth [near] to depth [far], 300 wide. */
    private fun addBand(y: Float, near: Float, far: Float) {
        // The flat ground is never darker than it looks GLOW_DEPTH units away: a faintly lit glass floor.
        // Loud music lights the ground, with a sheen of the edge's hue toward the far end.
        val lit = 1f + GROUND_LIFT * glow
        val nearColour = shardColour(BAND_COLUMN, max(near, GLOW_DEPTH) / BRIGHTNESS_DEPTH * lit, 0f)
        val farColour = shardColour(BAND_COLUMN, max(far, GLOW_DEPTH) / BRIGHTNESS_DEPTH * lit, GROUND_SHEEN * glow)
        val a = mesh.vertex(projectX(-BAR_LEN_F, y, near), projectY(-BAR_LEN_F, y, near), nearColour)
        val b = mesh.vertex(projectX(BAR_LEN_F, y, near), projectY(BAR_LEN_F, y, near), nearColour)
        val c = mesh.vertex(projectX(BAR_LEN_F, y, far), projectY(BAR_LEN_F, y, far), farColour)
        val d = mesh.vertex(projectX(-BAR_LEN_F, y, far), projectY(-BAR_LEN_F, y, far), farColour)
        if (a < 0 || d < 0) return
        val p = mesh.positions
        if (offScreen(p[a * 2], p[b * 2], p[c * 2], p[d * 2], frameWidth) ||
            offScreen(p[a * 2 + 1], p[b * 2 + 1], p[c * 2 + 1], p[d * 2 + 1], frameHeight)
        ) {
            return
        }
        mesh.quad(a, b, c, d)
    }

    /**
     * The lifted half of one strip on the floor or the ceiling: columns 0 to 128 of the page's geometry, bar
     * 0 at the outer edge and the flat column 128 by the middle. Odd strips lift the page's vertices 0 to 127
     * and even strips its vertices 255 down to 128, and the ceiling is the floor turned half a turn.
     */
    private fun addRidge(slot: Int, floor: Boolean, odd: Boolean, near: Float, far: Float, reach: Float) {
        val side = if (floor == odd) 1f else -1f
        val base = if (floor) floorY else ceilingY
        val up = if (floor) 1f else -1f
        val first = mesh.vertexCount
        for (column in 0 until NUM_BARS) lifts[column] = history.sample(sliceRow[slot], column / (NUM_BARS - 1f)) / HEIGHT_DIVISOR
        lifts[NUM_BARS] = 0f
        val away = min(1f, far / BRIGHTNESS_DEPTH)
        for (column in 0..NUM_BARS) {
            val x = side * columnX[column]
            val lift = lifts[column]
            // Each facet of the glass takes the light by the way it leans, and the lifted edge burns.
            val lean = lifts[min(column + 1, NUM_BARS)] - lifts[max(column - 1, 0)]
            val facet = (FACET_REST - FACET * lean).coerceIn(FACET_LEAST, FACET_MOST)
            val high = (lift / FULL_LIFT).coerceIn(0f, 1f)
            val edge = high * high * (EDGE_NEAR + (EDGE_FAR - EDGE_NEAR) * away) * facet
            // A strip that lies flat is the ground, so only a lifted one darkens at its foot.
            val stands = min(1f, high * 3f)
            corner(2 * column, x, base + up * reach * lift, near, shardColour(column, near / BRIGHTNESS_DEPTH * (1f - (1f - FOOT_SHADE) * stands), edge * reach))
            corner(2 * column + 1, x, base + up * lift, far, shardColour(column, away * (1f + (facet - 1f) * stands), edge))
        }
        // The page's two triangles per column, (a, b, d) and (b, c, d), outer columns first.
        for (column in 0 until NUM_BARS) {
            val near0 = 2 * column
            val far0 = near0 + 1
            val near1 = near0 + 2
            val far1 = near0 + 3
            if (odd) {
                ridgeTriangle(first, far0, near0, far1, floor)
                ridgeTriangle(first, near0, near1, far1, floor)
            } else {
                ridgeTriangle(first, far1, near1, far0, floor)
                ridgeTriangle(first, near1, near0, far0, floor)
            }
        }
    }

    private fun corner(index: Int, x: Float, y: Float, depth: Float, colour: Int) {
        cornerX[index] = x
        cornerY[index] = y
        cornerDepth[index] = depth
        val sx = projectX(x, y, depth)
        val sy = projectY(x, y, depth)
        screenX[index] = sx
        screenY[index] = sy
        cornerColour[index] = colour
        mesh.vertex(sx, sy, colour)
    }

    private fun ridgeTriangle(first: Int, a: Int, b: Int, c: Int, floor: Boolean) {
        val ax = screenX[a]
        val ay = screenY[a]
        val bx = screenX[b]
        val by = screenY[b]
        val cx = screenX[c]
        val cy = screenY[c]
        // The page's material is single sided: a triangle that turns clockwise on the page is its back.
        if ((bx - ax) * (cy - ay) - (by - ay) * (cx - ax) >= 0f) return
        if (offScreen(ax, bx, cx, frameWidth) || offScreen(ay, by, cy, frameHeight)) return
        val outA = beyond(cornerY[a], floor)
        val outB = beyond(cornerY[b], floor)
        val outC = beyond(cornerY[c], floor)
        if (!outA && !outB && !outC) {
            mesh.triangle(first + a, first + b, first + c)
        } else if (!(outA && outB && outC)) {
            clip(first, a, b, c, floor)
        }
    }

    /** Whether a height lies past the opposite surface, where the page's depth test always hid it. */
    private fun beyond(y: Float, floor: Boolean): Boolean = if (floor) y > ceilingY else y < floorY

    /** Adds the part of a triangle on the near side of the opposite surface, as one or two triangles. */
    private fun clip(first: Int, a: Int, b: Int, c: Int, floor: Boolean) {
        val limit = if (floor) ceilingY else floorY
        clipCorners[0] = a
        clipCorners[1] = b
        clipCorners[2] = c
        var count = 0
        for (k in 0 until 3) {
            val p = clipCorners[k]
            val q = clipCorners[(k + 1) % 3]
            val pOut = beyond(cornerY[p], floor)
            if (!pOut) polygon[count++] = first + p
            if (pOut != beyond(cornerY[q], floor)) {
                val t = (limit - cornerY[p]) / (cornerY[q] - cornerY[p])
                val x = cornerX[p] + (cornerX[q] - cornerX[p]) * t
                val depth = cornerDepth[p] + (cornerDepth[q] - cornerDepth[p]) * t
                val added = mesh.vertex(projectX(x, limit, depth), projectY(x, limit, depth), cornerColour[p])
                if (added < 0) return
                polygon[count++] = added
            }
        }
        for (k in 1 until count - 1) mesh.triangle(polygon[0], polygon[k], polygon[k + 1])
    }

    // The camera sits at the origin looking down -z, turned by the roll: the view is the world turned back.
    private fun projectX(x: Float, y: Float, depth: Float): Float = middleX + focal * (cosRoll * x + sinRoll * y) / depth

    private fun projectY(x: Float, y: Float, depth: Float): Float = middleY - focal * (cosRoll * y - sinRoll * x) / depth

    override fun reset() {
        jump.reset()
        step.reset()
        analyser.reset()
        visual.fill(0f)
        swings.reset()
        loudness = 0f
        lastLoudness = 0f
        squeeze = 0f
        travel = 0.0
        roll = 0.0
        red = 0f
        green = 0f
        blue = 1f
        owed = 0f
        started = false
        gestures.reset()
        evolution.reset()
        recipe.restart()
        history.clear()
        sliceRow.fill(-1)
        heardTime = 0.0
        morphSign = 1f
        rollRate = 0f
        formName = FORMS[CORRIDOR_FORM]
        light = 1f
        calmLight.reset()
        dust.reset()
        fed = null
        random.reset()
        crackSeed = 0
        seedCracks()
        waveMax = 0f
        flip.fill(0f)
        glint = 0f
        glow = 0f
        burst = 0f
        inCollapse = false
        fuse.reset()
    }

    internal companion object {
        const val SEED = 2_131L

        /** Fracture's own look: Prism's colours, with the strips in the page's one hue from the loudness. */
        val LOOK = VizPalette.Prism.let { ArtistLook(it.background, it.low, it.mid, it.high, it.cap, walks = it) }
        val FORMS = listOf("Corridor", "Spiral", "Shatter", "Fuse")
        const val CORRIDOR_FORM = 0
        const val SPIRAL_FORM = 1
        const val SHATTER_FORM = 2
        const val FUSE_FORM = 3

        /** The fall of a column that shows as a change of the picture, as a share of a full band. */
        const val SWING = 0.11f

        /** The light kept in a silence, and how far the clear lifts toward the palette's low colour at full light. */
        const val IDLE_LIGHT = 0.25f
        const val CLEAR_LIFT = 0.15f

        /** Radians a heard second the roll turns at full loudness, and the share of that above which the form is Spiral. */
        const val ROLL_RATE = 0.4f
        const val SPIRAL_SHARE = 0.6f

        /** Radians a shard tilts at full level, and the heard seconds the corridor's strips reach back. */
        const val TILT = 0.12f
        const val SLICE_SECONDS = 4.0
        const val HISTORY_ROWS = 256

        /** How far a burst pushes the strips from the axis at most, and the fuse's rise and fall a second. */
        const val BURST = 0.6f
        const val FUSE_RISE = 4f
        const val FUSE_FALL = 0.5f

        /** The dust's opacity over the corridor. */
        const val DUST_ALPHA = 0.7f

        /** The cracks: how many, their corners, how fast one grows (reach a second), and how a kick restarts one. */
        const val CRACKS = 12
        const val CRACK_POINTS = 7
        const val CRACK_GROW = 2f
        const val CRACK_SECONDS = 0.5f
        const val KICK_CRACKS = 4
        const val MAIN_CRACK = 0

        /** Where the branches leave the main crack, how far one wanders as a share of that depth, and where the main crack runs, in world units. */
        const val CRACK_NEAR = 25f
        const val CRACK_FAR = 450f
        const val CRACK_JITTER = 0.05f
        const val MAIN_JITTER = 4f
        const val MAIN_NEAR = 20f
        const val MAIN_FAR = 600f

        /** Half a crack's width in world units, its widest as a share of the frame height, its light, and what a hat adds to the main crack. */
        const val CRACK_WIDTH = 0.42f
        const val CRACK_WIDEST = 0.007f
        const val CRACK_LIGHT = 0.7f

        /** The shorter pieces each piece of a crack breaks into, and how far they step aside as a share of it. */
        const val CRACK_PARTS = 4
        const val CRACK_BREAK = 0.22f

        /** The samples that find a strip's loudness, and how far round and how pale its lit edge is. */
        const val HUE_SAMPLES = 8
        const val EDGE_TURN = 45.0
        const val EDGE_PALE = 0.4f

        /** The lift of a full ridge, and the light of its edge near the camera and far from it. */
        const val FULL_LIFT = 20f
        const val EDGE_NEAR = 0.3f
        const val EDGE_FAR = 1f

        /** A facet's light on the level, how much a lean changes it, its range, and the share at a shard's foot. */
        const val FACET_REST = 0.85f
        const val FACET = 0.22f
        const val FACET_LEAST = 0.3f
        const val FACET_MOST = 1.5f
        const val FOOT_SHADE = 0.45f

        /** The far light: full at this loudness, how slowly it follows, how wide it is for its height, and its corners. */
        const val GLOW_LOUDNESS = 60f
        const val GLOW_SECONDS = 0.5f

        /** What loud music adds to the light of the ground, and the sheen on each strip's far edge. */
        const val GROUND_LIFT = 0.6f
        const val GROUND_SHEEN = 0.12f
        const val GLOW_WIDE = 3.4f
        const val GLOW_SPOKES = 32
        const val MAIN_GLINT = 0.3f
        const val NARROW_CRACK = 0.55f

        /**
         * The waveform on the main crack: samples drawn along it, the sideways reach of a full-scale sample per unit
         * of depth (about a ninth of the frame height to the side), and the main crack's width against the others.
         */
        const val WAVE_SAMPLES = CRACK_POINTS * 8
        const val WAVE_REACH = 0.08f
        const val MAIN_WIDTH = 1.7f

        /** A snare's flip and a hat's glint fade with these time constants, in heard seconds. */
        const val FLIP_SECONDS = 0.3f
        const val GLINT_SECONDS = 0.2f
        private const val FLIP_NEAREST = 2
        private const val FLIP_SLOTS = 24

        /** A snare flips this many neighbouring strips, each turned this far at the start of the flip, in radians. */
        const val FLIP_WIDTH = 4
        // At 0.35 the lit panes gave four flashes a second on a drum loop, one over the limit (#1919).
        const val FLIP_TURN = 0.12f

        /** How much of the palette's span the columns cover. */
        const val SHARD_SPAN = 0.6f

        const val FFT_SIZE = 4096
        const val PAGE_SAMPLE_RATE = 44_100

        /** `numBars`: bars per read, and the lifted columns of every strip. */
        const val NUM_BARS = 128

        /** The column the flat bands take their colour from. */
        private const val BAND_COLUMN = NUM_BARS / 2

        /** `numBands`: strips on the floor, and the same strips again on the ceiling. */
        const val NUM_BANDS = 64
        const val SPECTRUM_START = -200
        const val SPECTRUM_END = 1300

        /** `barLen`: half of a strip's width. */
        const val BAR_LEN = 150.0
        private const val BAR_LEN_F = 150f

        /** `(numBars * 2) - 1` segments: 256 columns across a strip. */
        const val COLUMNS = 256

        /** `barGap`: the distance between two strips, and the depth of each. */
        const val BAR_GAP = 10.0
        private const val BAR_GAP_UNITS = 10
        const val STRIP_DEPTH = 10f

        /** The near and the far edge of slot 0, behind the camera: the first strip starts at z = 10. */
        private const val NEAR_EDGE = 15
        private const val FAR_EDGE = 5

        /** `numBands * barGap`: a strip that passes 20 units behind the camera goes back 640. */
        const val CORRIDOR = 640.0

        /** `plane.position.y` and the rest height of `group.position.y`. */
        const val PLANE_Y = -10f
        const val GROUP_Y = 10f

        /** `min(loudness / 255 * 20, 9.8)`: how far the floor and the ceiling close in. */
        const val SQUEEZE_SCALE = 20f
        const val SQUEEZE_MAX = 9.8f

        /** `visualArray[i] / 10`: a bar of 255 lifts its column 25.5 units. */
        const val HEIGHT_DIVISOR = 10f

        /** The fragment shader's `-pos.z / 500.0`: a strip is black at the camera and full colour 500 units away. */
        const val BRIGHTNESS_DEPTH = 500f

        /** The flat ground under the strips keeps the shade of this depth near the camera, 18 percent of its colour. */
        const val GLOW_DEPTH = 90f

        /** `1 / tan(35 degrees)` for the page's vertical field of view of 70 degrees. */
        val FOCAL: Float = (1.0 / tan(35.0 * PI / 180.0)).toFloat()

        /**
         * The page clips at 0.01 units. Clipping at 0.1 keeps every corner inside what a raster can hold. What lies
         * between the two is off the frame, except a ridge seen edge on at eye level for a frame.
         */
        const val NEAR_CLIP = 0.1f

        /** The page draws at most 60 frames a second, and every constant is per frame. */
        const val PAGE_RATE = 60f
        const val READ_PERIOD = 1f / PAGE_RATE
        private const val MAX_OWED = 6f * READ_PERIOD

        /** The analyser's smoothing of 0.8 per read, as a time constant: about 75 ms. */
        val ANALYSER_SECONDS: Float = (-1.0 / (PAGE_RATE * ln(0.8))).toFloat()

        private const val FULL_TURN = 2.0 * PI
        private const val RIDGE_CORNERS = (NUM_BARS + 1) * 2

        // A strip pair is two ridges, and a cut can add two corners and one triangle to any triangle.
        private const val PAIR_VERTICES = 2 * RIDGE_CORNERS + 4 * 2 * NUM_BARS
        private const val PAIR_INDICES = 2 * 2 * NUM_BARS * 2 * 3
        private const val MESH_VERTICES = 32_000
        private const val MESH_INDICES = 131_072

        /** `(loudness / 8192 + 1)^2 - 1`, the page's rate for the roll and the flight. Zero at a loudness of 1 or less. */
        fun rate(loudness: Float): Double = if (loudness <= 1f) 0.0 else (loudness / 8192.0 + 1.0).pow(2) - 1.0

        /** Units every strip flies toward the camera per page frame: `rate * loudness * 1.7`. */
        fun flightStep(loudness: Float): Double = rate(loudness) * loudness * 1.7

        fun squeezeFor(loudness: Float): Float = if (loudness <= 1f) 0f else minOf(loudness / 255f * SQUEEZE_SCALE, SQUEEZE_MAX)

        /** `modn(250 - loudness * 2.2, 360)`, in degrees. */
        fun hueFor(loudness: Float): Double = euclideanModulo(250.0 - loudness * 2.2, 360.0)

        /** A corner's colour at [depth]: `-viewZ / 500` times the strip colour, clamped as the frame buffer does, times [light]. */
        fun colourAt(depth: Float, red: Float, green: Float, blue: Float, light: Float): Int {
            val shade = depth / BRIGHTNESS_DEPTH
            return (0xFF shl 24) or (channel(shade * red, light) shl 16) or
                (channel(shade * green, light) shl 8) or channel(shade * blue, light)
        }

        private fun channel(value: Float, light: Float): Int = (value.coerceIn(0f, 1f) * light * 255f + 0.5f).toInt()

        /** three.js `Math.euclideanModulo`, and the page's `modn`. */
        fun euclideanModulo(n: Double, m: Double): Double = ((n % m) + m) % m

        /** three.js `hue2rgb` inside `Color.setHSL`. */
        fun hueToRgb(p: Double, q: Double, hue: Double): Double {
            var t = hue
            if (t < 0.0) t += 1.0
            if (t > 1.0) t -= 1.0
            if (t < 1.0 / 6.0) return p + (q - p) * 6.0 * t
            if (t < 1.0 / 2.0) return q
            if (t < 2.0 / 3.0) return p + (q - p) * 6.0 * (2.0 / 3.0 - t)
            return p
        }

        private fun offScreen(a: Float, b: Float, c: Float, extent: Float): Boolean =
            (a < 0f && b < 0f && c < 0f) || (a > extent && b > extent && c > extent)

        private fun offScreen(a: Float, b: Float, c: Float, d: Float, extent: Float): Boolean =
            (a < 0f && b < 0f && c < 0f && d < 0f) || (a > extent && b > extent && c > extent && d > extent)
    }
}
