package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.audioviz.viz.ArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.BandProjector
import io.github.yuroyami.kiteplayer.audioviz.viz.Camera2D
import io.github.yuroyami.kiteplayer.audioviz.viz.FormReadout
import io.github.yuroyami.kiteplayer.audioviz.viz.HasArtistLook
import io.github.yuroyami.kiteplayer.audioviz.viz.Kit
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
import io.github.yuroyami.kiteplayer.audioviz.viz.colourOf
import io.github.yuroyami.kiteplayer.audioviz.viz.lightFor
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.SilkWeave
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Pipe: a near-black ceramic tunnel, seen from inside, that bends out of sight. Each hit becomes a
 * warm hoop of light that travels toward the viewer, so the tunnel shows the last few seconds of
 * sound.
 *
 * The view looks into a bend near (0.68, 0.47) of the frame. The rings of the tunnel are nested
 * ellipses whose centres move left as they grow (see [BendProjection]), so a hoop comes out high
 * on the left, passes over the top edge and fades at grazing angles along the lower right wall. A
 * lip hides the deep arc of the bend, and the near edge of the turn hides the far side of every
 * ring and catches a bright crescent. Every hoop takes [BendProjection.TRAVEL] seconds of heard time
 * from the far end to the viewer, so the spacing of the hoops is the spacing of the hits. Each hoop
 * throws a row of short warm streaks down the wet floor, strongest under the nearest hoops.
 *
 * A low hit queues one warm hoop at the exact time of the hit and lights the nearest visible rib at
 * once for about 0.12 s. A body hit adds one thinner, cooler hoop. The bands light the wall round
 * the tunnel, the bass along the floor and the treble across the ceiling, and a held bass note
 * lights the floor. The treble brightens the rib crests and the broad sheen, and while there
 * is sound the glaze flows slowly toward the viewer. A sustained loud passage slowly eases
 * the lip back to show more depth. A section, and a drop, ease the bend and the roll to a new pose
 * over about six seconds and swing the sheen; a drop also opens the depth for a while and a
 * breakdown closes it. A morph changes the layout of the sheen, and a birth uncovers a recessed expansion joint.
 * Nothing moves the view itself, and an impact never changes the speed of the hoops.
 *
 * With reduced motion the hoops stay away: each hit lights the next rib in turn instead, from the
 * far end toward the viewer. Pipe has no canvas path on surfaces without runtime shaders;
 * [drawFallback] draws the hoops as ellipses for a snapshot taken where a shader cannot run.
 */
internal class Pipe : ShaderPreset(
    source = CeramicShader.SOURCE,
    name = "Pipe",
    bucket = VizEnergy.Mid,
    seed = 7f,
    kit = Kit(701L, detailKind = null,
        camera = Camera2D(wander = 0f, punch = 0f, roll = 0f, shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f, seed = 701)),
), HasArtistLook {

    override val artistLook: ArtistLook get() = LOOK

    override val mapping: VizMapping by mappingOf(
        // A low hit sends a warm hoop toward the viewer, a body hit a thinner, cooler one.
        VizDrive(VizDriver.LowHit, VizProperty.Spawn, VizCurve.Scaled, VizResponse.lifetime(BendProjection.TRAVEL)),
        VizDrive(VizDriver.BodyHit, VizProperty.Spawn, VizCurve.Scaled, VizResponse.lifetime(BendProjection.TRAVEL)),
        // The same low hit lights the nearest visible rib at once.
        VizDrive(VizDriver.LowHit, VizProperty.Brightness, VizCurve.Scaled, VizResponse.envelope(ACCENT_SETTLE)),
        // The bands light the wall round the tunnel, and a held bass lights the floor.
        VizDrive(VizDriver.Bands, VizProperty.Brightness, response = VizResponse.envelope(BAND_TAU * 3f)),
        VizDrive(VizDriver.Bass, VizProperty.Brightness, response = VizResponse.envelope(BASS_TAU * 3f)),
        VizDrive(VizDriver.Level, VizProperty.Brightness, response = VizResponse.envelope(LIGHT_SECONDS)),
        // The treble brightens the rib crests and the broad sheen.
        VizDrive(VizDriver.Treble, VizProperty.Texture, response = VizResponse.envelope(TREBLE_TAU * 3f)),
        // A loud passage eases the lip back; a section, a drop and a breakdown change the bend and the depth.
        VizDrive(VizDriver.SlowLevel, VizProperty.Shape, response = VizResponse.envelope(DEPTH_TAU * 3f)),
        VizDrive(VizDriver.Section, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(POSE_SECONDS)),
        VizDrive(VizDriver.Drop, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(POSE_SECONDS)),
        VizDrive(VizDriver.Breakdown, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(DEPTH_TAU * 3f)),
        silence = VizSilence.Still,
    )

    override val post: PostSpec get() = PostSpec.Off
    override val frontParallax: Float get() = 0f

    private val bendParam = VizParam("Bend", 0f, 1.4f, 1f)
    private val afterglowParam = VizParam("Afterglow", 0f, 1f, 0.4f)
    private val glazeParam = VizParam("Glaze", 0f, 1.5f, 1f)
    override val params: List<VizParam> = listOf(bendParam, afterglowParam, glazeParam)

    /** How far the bend reaches; a morph walks it a little. */
    private val bendGene = genes.number("bend", 0.9f, 1.1f, 1f)

    internal val projection = BendProjection()
    internal val hoops = HoopHistory()
    private val projector = BandProjector()
    private val groups = FloatArray(GROUPS)
    private val bandLight = FloatArray(GROUPS)
    private val shades = Shades()
    private val anchorPoint = FloatArray(2)

    // The pose of the bend: where it eases from and to, and how far it has gone.
    private var poseFrom = 0
    private var poseTo = 0
    private var poseProgress = 1f
    private var poseCount = 0
    internal var bendX = BendProjection.BEND_X
        private set
    internal var bendY = BendProjection.BEND_Y
        private set
    internal var roll = 0f
        private set

    // The depth: the lip eases back on a loud passage and on a drop, and in on a breakdown.
    private var depthOpen = 0f
    private var dropOpen = 0f
    private var closed = false
    private var closing = 0f

    /** The lip's scale against its resting size: below one shows more depth. */
    internal val lipScale: Float
        get() = (1f - 0.4f * depthOpen - 0.25f * dropOpen) * (1f + 0.8f * closing)

    private var bass = 0f
    private var treble = 0f
    private var drift = 0f
    private var layout = 0f
    private var layoutAim = 0f
    private var jointZ = JOINTS[0]
    private var joint = 0f
    private var jointAim = 0f
    private var joints = 0

    // The rib a reduced motion hit lights next, counted from the far end.
    private var nextRib = RIB_SEQUENCE_FIRST

    /** The rib last lit by a low hit, or -1, so a test can find the near marker. */
    internal var accentRib = -1
        private set

    private var light = Float.NaN
    private var allowed = 1f
    private var motion = 1f
    private var hoopShare = 1f

    // What the last frame was, to see a seek.
    private var lastGeneration: Generation? = null
    private var lastRevision = 0L
    private var lastPts = Long.MIN_VALUE

    override val forms: FormReadout get() = FormReadout(FORMS[if (layout < 0.5f) 0 else 1], evolution.morphs, evolution.births)

    /** A morph: the reflections turn to the other layout. */
    internal fun morph() {
        layoutAim = if (layoutAim < 0.5f) 1f else 0f
    }

    /** A birth: an expansion joint is uncovered at the next place. */
    internal fun birth() {
        jointZ = JOINTS[joints % JOINTS.size]
        joints++
        joint = 0f
        jointAim = 1f
    }

    /** A section or a drop: the bend eases to the next pose. */
    internal fun nextPose() {
        poseFrom = poseTo
        poseCount++
        poseTo = (poseFrom + 1 + (random.next() * (POSES.size - 1)).toInt().coerceAtMost(POSES.size - 2)) % POSES.size
        // The pose already reached is the start, so a second section mid-glide does not jump.
        poseProgress = 0f
        poseStartX = bendX
        poseStartY = bendY
        poseStartRoll = roll
        // The broad sheen swings to a new side of the tube over a fraction of a second.
        sheenAim = SHEEN_TURNS[poseCount % SHEEN_TURNS.size]
    }

    private var sheenTurn = 0f
    private var sheenAim = 0f

    private var poseStartX = BendProjection.BEND_X
    private var poseStartY = BendProjection.BEND_Y
    private var poseStartRoll = 0f

    override fun advance(state: VizRenderState) {
        val frame = state.frame
        val step = state.stepSeconds
        motion = state.motionScale.coerceIn(0f, 1f)
        hoopShare = smooth(0.3f, 0.7f, motion)
        projection.layout(kit.aspect, 1f)

        // A seek, a new analysis or a jump back clears what the past left before the new audio lands.
        val jumped = lastPts != Long.MIN_VALUE && frame.ptsMicros < lastPts - SEEK_MICROS
        val reset = frame.events?.reset == true
        if ((lastGeneration != null && frame.generation != lastGeneration) || frame.analysisRevision != lastRevision || jumped || reset) {
            hoops.clear()
            accentRib = -1
        }
        lastGeneration = frame.generation
        lastRevision = frame.analysisRevision
        lastPts = frame.ptsMicros

        hoops.advance(step, longestAge())
        hoops.fadeRibs(step, if (hoopShare > 0.5f) ACCENT_SETTLE / 3f else SEQUENCE_TAU)
        if (!reset) {
            HoopHistory.forEachHit(frame) { kind, hit, late ->
                val strength = hit * (0.25f + 0.75f * motion)
                if (hoopShare > 0f) hoops.add(kind, strength, late, frame.centroid, frame.flatness)
                if (kind == HoopHistory.LOW) {
                    accentRib = nearestVisibleRib()
                    if (accentRib >= 0) hoops.lightRib(accentRib, ACCENT * hit * hoopShare)
                }
                if (hoopShare < 1f) {
                    hoops.lightRib(nextRib, hit * (1f - hoopShare))
                    nextRib = if (nextRib <= 0) RIB_SEQUENCE_FIRST else nextRib - 1
                }
            }
        }

        // One structure event a frame: a drop or a breakdown before a plain section.
        if (gestures.drop) {
            nextPose()
            dropOpen = 1f
            closed = false
        } else if (gestures.breakdown) {
            closed = true
        } else if (gestures.section) {
            nextPose()
            closed = false
        }
        if (evolution.morph) morph()
        if (evolution.birth) birth()

        // The pose eases out over POSE_SECONDS of heard time; reduced motion keeps it close to rest.
        if (poseProgress < 1f) poseProgress = (poseProgress + step / POSE_SECONDS).coerceAtMost(1f)
        val e = 1f - (1f - poseProgress).pow(5)
        val reach = bendGene.value * bendParam.value
        val aim = POSES[poseTo]
        val aimX = BendProjection.BEND_X + (aim[0] - BendProjection.BEND_X) * motion
        val aimY = BendProjection.BEND_Y + (aim[1] - BendProjection.BEND_Y) * motion
        bendX = poseStartX + (aimX - poseStartX) * e
        bendY = poseStartY + (aimY - poseStartY) * e
        roll = poseStartRoll + (aim[2] * motion - poseStartRoll) * e
        projection.roll = roll
        projection.bend(bendX * reach, bendY * reach)

        // The depth eases slowly; an impact never touches it.
        depthOpen += (smooth(LOUD_FROM, LOUD_FULL, frame.loudLong) - depthOpen) * ease(step, DEPTH_TAU)
        dropOpen *= exp(-step / DROP_TAU)
        closing += ((if (closed) 1f else 0f) - closing) * ease(step, CLOSE_TAU)

        projector.project(frame.bands, groups)
        for (k in 0 until GROUPS) bandLight[k] += (f(groups[k], BAND_FULL) - bandLight[k]) * ease(step, BAND_TAU)
        bass += (f(frame.bass, BASS_FULL) - bass) * ease(step, BASS_TAU)
        treble += (f(frame.treble, TREBLE_FULL) - treble) * ease(step, TREBLE_TAU)
        // The glaze flows toward the viewer while there is sound, and rests in silence.
        drift += step * DRIFT_SPEED * smooth(0.02f, 0.25f, frame.loudShort)
        if (drift > 1_000f) drift -= 1_000f
        layout += (layoutAim - layout) * ease(step, LAYOUT_TAU)
        sheenTurn += (sheenAim - sheenTurn) * ease(step, SHEEN_TAU) * motion
        joint += (jointAim - joint) * ease(step, JOINT_TAU)

        // The light eases on the wall clock, so it settles in a pause and a silence alike.
        allowed = state.lightScale.coerceIn(0f, 1f)
        val wanted = lightFor(state.energy)
        light = if (light.isNaN()) wanted else light + (wanted - light) * ease(state.deltaSeconds, LIGHT_SECONDS)

        placeAnchors()
    }

    /** The oldest age a hoop is kept to: until the largest has left the frame by a margin. */
    private fun longestAge(): Float =
        min(BendProjection.LONGEST, BendProjection.ageOfRadius(projection.radiusAtCorners * 1.05f))

    /** The rib nearest the viewer that is still well inside the frame, or -1. */
    internal fun nearestVisibleRib(): Int {
        val limit = projection.radiusAtCorners * NEAR_RIB_SHARE
        for (k in 0 until BendProjection.RIBS) if (BendProjection.ribRadius(k) < limit) return k
        return -1
    }

    /** The newest visible hoop's hot point, or the far bend; then the far bend. */
    private fun placeAnchors() {
        val point = anchorPoint
        val hot = projection.angleOfDirection(HOT_X, HOT_Y)
        var placed = false
        for (i in hoops.count - 1 downTo 0) {
            val r = BendProjection.radiusOfAge(hoops.ageOf(i))
            if (r < 0.13f || r > projection.radiusAtCorners) continue
            projection.toView(r, hot, point)
            if (point[0] in 0f..projection.width && point[1] in 0f..projection.height) {
                kit.place(0, point[0] / projection.width, point[1] / projection.height, parallax = 0f)
                placed = true
                break
            }
        }
        if (!placed) kit.place(0, projection.originX / projection.width, projection.originY / projection.height, parallax = 0f)
        kit.place(1, projection.originX / projection.width, projection.originY / projection.height, parallax = 0f)
    }

    /** The near edge of the turn: a line through two points on the frame, turned with the roll round the bend. */
    private fun edgeUniform(program: ShaderProgram): Float {
        val c = cos(roll)
        val s = sin(roll)
        val ax = (EDGE_TOP_X * view.width - projection.originX)
        val ay = (EDGE_TOP_Y * view.height - projection.originY)
        val bx = (EDGE_LOW_X * view.width - projection.originX)
        val by = (EDGE_LOW_Y * view.height - projection.originY)
        val tx = (ax - bx) * c - (ay - by) * s
        val ty = (ax - bx) * s + (ay - by) * c
        val length = kotlin.math.hypot(tx, ty).coerceAtLeast(1e-3f)
        // The normal points out of the tube, to the right of the line from its low end to its top.
        val nx = -ty / length
        val ny = tx / length
        val px = bx * c - by * s
        val py = bx * s + by * c
        // Measured along the line from the middle of the chord, so both ends stay on their points.
        val half = length / 2f
        val middle = px * -ny + py * nx - half
        val bow = EDGE_BOW / projection.side
        program.uniform("uEdge", nx, ny, px * nx + py * ny - bow * half * half, bow)
        return middle
    }

    override fun extraUniforms(program: ShaderProgram, state: VizRenderState) {
        shades.prepare(state.palette)
        val width = view.width
        val height = view.height
        projection.layout(width, height)
        hoops.pack()
        program.child("uLut", hoops.lut.image)
        val turn = projection.turn
        val low = min(width, height) < TILE_SIDE
        program.uniform("uView", projection.originX, projection.originY, projection.side, cos(turn))
        program.uniform("uTurn", sin(turn), BendProjection.SQUASH, projection.radiusAtCorners, max(projection.side / 1080f, 0.5f))
        program.uniform("uBend", projection.bendX, projection.bendY, lipScale, if (low) 0f else 1f)
        program.uniform("uDepth", BendProjection.K, BendProjection.Z_FAR, BendProjection.Z_NEAR, BendProjection.TRAVEL)
        program.uniform("uAges", BendProjection.LONGEST, HoopHistory.SAMPLES.toFloat(), HoopHistory.WINDOW, HoopHistory.NEIGHBOUR)
        val lift = light * allowed
        program.uniform("uLight", AMBIENT * allowed, lift, allowed * (HOOP_FLOOR + (1f - HOOP_FLOOR) * light), glazeParam.value)
        program.uniform("uWall", bass, AFTERGLOW_MOST * afterglowParam.value, layout, drift)
        program.uniform("uAngles",
            projection.angleOfDirection(0f, 1f),
            projection.angleOfDirection(HOT_X, HOT_Y),
            projection.angleOfDirection(LIP_X, LIP_Y),
            treble)
        program.uniform("uBandsA", bandLight[0], bandLight[1], bandLight[2], bandLight[3])
        program.uniform("uBandsB", bandLight[4], bandLight[5], bandLight[6], bandLight[7])
        program.uniform("uJoint", jointZ, joint, 1f, hoopShare)
        program.uniform("uSheen", sheenTurn)
        val middle = edgeUniform(program)
        program.uniform("uRim", projection.radiusAt(RIM_X * width, projection.originY), projection.angleOfDirection(RIM_LOW_X, RIM_LOW_Y), RIM_LIGHT, middle)
        program.uniform("uBlack", shades.black[0], shades.black[1], shades.black[2])
        program.uniform("uSmoke", shades.smoke[0], shades.smoke[1], shades.smoke[2])
        program.uniform("uClay", shades.clay[0], shades.clay[1], shades.clay[2])
        program.uniform("uBone", shades.bone[0], shades.bone[1], shades.bone[2])
        program.uniform("uCool", shades.cool[0], shades.cool[1], shades.cool[2])
    }

    private var view = androidx.compose.ui.geometry.Size(1f, 1f)

    override fun shaderSize(width: Float, height: Float) {
        view = androidx.compose.ui.geometry.Size(width, height)
    }

    private val fallbackPath = Path()
    private val fallbackPoint = FloatArray(2)

    /**
     * The hoops and ribs as ellipses, each in [FALLBACK_SEGMENTS] segments, with the arcs inside the
     * lip left out and the real ages. Only a snapshot where a shader cannot run draws this.
     */
    override fun DrawScope.drawFallback(state: VizRenderState) {
        shades.prepare(state.palette)
        projection.layout(size.width, size.height)
        val lift = light.takeIf { !it.isNaN() } ?: 0f
        val wall = (AMBIENT + lift) * allowed
        drawRect(shades.colour(shades.smoke, 0.12f * wall))
        for (k in 0 until BendProjection.RIBS) {
            ellipse(BendProjection.ribRadius(k), shades.colour(shades.clay, 0.08f * wall), 1f)
        }
        val hoopLight = allowed * (HOOP_FLOOR + (1f - HOOP_FLOOR) * lift) * hoopShare
        for (i in 0 until hoops.count) {
            val r = BendProjection.radiusOfAge(hoops.ageOf(i))
            if (r < 0.09f || r > projection.radiusAtCorners) continue
            val fade = smooth(0.075f, 0.13f, r) * (1f - smooth(0.75f, 1f, r / projection.radiusAtCorners))
            val tone = if (hoops.kindOf(i) == HoopHistory.BODY) shades.cool else shades.bone
            ellipse(r, shades.colour(tone, hoops.strengthOf(i) * fade * hoopLight),
                if (hoops.kindOf(i) == HoopHistory.BODY) 1f else 1.6f)
        }
    }

    private fun DrawScope.ellipse(r: Float, colour: Color, width: Float) {
        val lip = 0.16f * lipScale
        fallbackPath.reset()
        var drawing = false
        for (s in 0..FALLBACK_SEGMENTS) {
            val theta = s * TAU_F / FALLBACK_SEGMENTS
            projection.toView(r, theta, fallbackPoint)
            if (r < lip) {
                drawing = false
                continue
            }
            if (drawing) fallbackPath.lineTo(fallbackPoint[0], fallbackPoint[1])
            else fallbackPath.moveTo(fallbackPoint[0], fallbackPoint[1])
            drawing = true
        }
        drawPath(fallbackPath, colour, style = Stroke(width = width))
    }

    override fun DrawScope.drawTop(state: VizRenderState) {}

    override fun onReset() {
        hoops.clear()
        sheenTurn = 0f
        sheenAim = 0f
        projection.roll = 0f
        poseFrom = 0
        poseTo = 0
        poseProgress = 1f
        poseCount = 0
        bendX = BendProjection.BEND_X
        bendY = BendProjection.BEND_Y
        roll = 0f
        poseStartX = bendX
        poseStartY = bendY
        poseStartRoll = 0f
        depthOpen = 0f
        dropOpen = 0f
        closed = false
        closing = 0f
        bandLight.fill(0f)
        bass = 0f
        treble = 0f
        drift = 0f
        layout = 0f
        layoutAim = 0f
        jointZ = JOINTS[0]
        joint = 0f
        jointAim = 0f
        joints = 0
        nextRib = RIB_SEQUENCE_FIRST
        accentRib = -1
        light = Float.NaN
        allowed = 1f
        motion = 1f
        hoopShare = 1f
        lastGeneration = null
        lastRevision = 0L
        lastPts = Long.MIN_VALUE
    }

    /** The tunnel's colours for one palette, in linear light, worked out once per palette. */
    private class Shades {
        val black = FloatArray(3)
        val smoke = FloatArray(3)
        val clay = FloatArray(3)
        val bone = FloatArray(3)
        val cool = FloatArray(3)
        private var preparedFor: VizPalette? = null

        fun prepare(palette: VizPalette) {
            if (palette === preparedFor) return
            preparedFor = palette
            if (palette === LOOK.palette) {
                linear(BLACK, black)
                linear(SMOKE, smoke)
                linear(CLAY, clay)
                linear(BONE, bone)
                linear(COOL, cool)
                return
            }
            // Another palette keeps the values of the look and takes only its hues, so the smoke and
            // the warm bone ends stay far apart whatever the palette, and no light turns saturated red.
            linear(held(palette.background, 0.14f, 0.02f), black)
            linear(held(palette.low, 0.33f, 0.08f), smoke)
            linear(SilkWeave.redSafe(held(palette.mid, 0.64f, 0.16f)), clay)
            linear(SilkWeave.redSafe(held(palette.high, 0.93f, 0.08f)), bone)
            linear(SilkWeave.redSafe(held(palette.low, 0.86f, 0.035f)), cool)
        }

        /** [colour]'s hue at a fixed [lightness], with its chroma held under [chroma]. */
        private fun held(colour: Color, lightness: Float, chroma: Float): Color {
            val lch = colour.toOklab().toOklch()
            return colourOf(lightness, min(lch.chroma, chroma), lch.hue)
        }

        /** A drawable colour of [linear] light times [light], encoded back. */
        fun colour(linear: FloatArray, light: Float): Color =
            Color(encode(linear[0] * light), encode(linear[1] * light), encode(linear[2] * light))

        private fun linear(colour: Color, into: FloatArray) {
            into[0] = toLinear(colour.red)
            into[1] = toLinear(colour.green)
            into[2] = toLinear(colour.blue)
        }

        private fun toLinear(channel: Float): Float =
            if (channel <= 0.04045f) channel / 12.92f else ((channel + 0.055f) / 1.055f).pow(2.4f)

        private fun encode(value: Float): Float {
            val v = value.coerceIn(0f, 1f)
            return if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f
        }
    }

    internal companion object {
        val FORMS = listOf("Long window", "Split strips")

        // The look: near-black ceramic, smoke, clay and warm bone.
        val BLACK = Color(0xFF080808)
        val SMOKE = Color(0xFF342D29)
        val CLAY = Color(0xFFA68977)
        val BONE = Color(0xFFFFE5C7)

        /** A body hit's hoop: a thinner, cooler pale. */
        val COOL = Color(0xFFD8D6CF)
        val LOOK = ArtistLook(background = BLACK, low = SMOKE, mid = CLAY, high = BONE, cap = BONE,
            materials = mapOf("ceramic" to BLACK, "smoke" to SMOKE, "clay" to CLAY, "bone" to BONE, "cool" to COOL))

        /** The bend poses a section eases between: b and the roll in radians. */
        val POSES = arrayOf(
            floatArrayOf(-0.55f, -0.4f, 0f),
            floatArrayOf(-0.66f, -0.28f, 0.08f),
            floatArrayOf(-0.46f, -0.52f, -0.07f),
            floatArrayOf(-0.6f, -0.44f, 0.05f),
        )

        /** Depths of the expansion joints a birth uncovers, between ribs. */
        val JOINTS = floatArrayOf(1.25f, 0.92f, 1.7f)

        const val GROUPS = 8

        /** Full scales for F(x, k) = sat(x / k)^0.8: fixed, never the song's own. */
        const val BAND_FULL = 0.45f
        const val BASS_FULL = 0.8f
        const val TREBLE_FULL = 0.5f
        /** A long loudness from LOUD_FROM to LOUD_FULL eases the lip back. */
        const val LOUD_FROM = 0.35f
        const val LOUD_FULL = 0.8f

        const val BAND_TAU = 0.25f
        const val BASS_TAU = 0.35f
        const val TREBLE_TAU = 0.15f
        const val DEPTH_TAU = 0.8f
        const val CLOSE_TAU = 0.25f
        const val DROP_TAU = 2.5f
        const val LAYOUT_TAU = 1f
        const val JOINT_TAU = 0.8f

        /** Seconds a section takes to ease the bend to its new pose. */
        const val POSE_SECONDS = 6.5f

        /** The rib accent of a low hit settles in this many seconds. */
        const val ACCENT_SETTLE = 0.12f
        const val ACCENT = 0.8f

        /** Reduced motion: the light of a rib lit in turn fades with this time constant. */
        const val SEQUENCE_TAU = 0.35f
        const val RIB_SEQUENCE_FIRST = 7

        /** The near marker goes on the nearest rib whose radius is under this share of the corners' radius. */
        const val NEAR_RIB_SHARE = 0.4f

        /** The turns of the broad sheen, in radians, that each section moves it to. */
        val SHEEN_TURNS = floatArrayOf(0.55f, -0.35f, 0.25f, -0.6f)
        const val SHEEN_TAU = 0.25f

        /** Afterglow behind a hoop at its strongest, in seconds. */
        const val AFTERGLOW_MOST = 0.12f

        const val LIGHT_SECONDS = 0.3f
        const val AMBIENT = 0.24f
        const val HOOP_FLOOR = 0.5f

        /** The glaze and its reflections flow along the tunnel this fast, per heard second. */
        const val DRIFT_SPEED = 0.6f

        /** Where on the view the hoops burn hottest, and the side of the lip, as screen directions. */
        const val HOT_X = -0.55f
        const val HOT_Y = -0.83f
        const val LIP_X = 0.9f
        const val LIP_Y = 0.2f

        /** The rim catches the light where the tube's near edge turns: it crosses this share of the width level with the bend. */
        const val RIM_X = 0.94f

        /** The near edge of the turn runs between these two points of the frame, bowed outward. */
        const val EDGE_TOP_X = 0.9f
        const val EDGE_TOP_Y = 0f
        const val EDGE_LOW_X = 0.71f
        const val EDGE_LOW_Y = 0.62f
        const val EDGE_BOW = -0.35f
        const val RIM_LOW_X = -0.75f
        const val RIM_LOW_Y = 0.65f
        const val RIM_LIGHT = 0.5f

        const val SEEK_MICROS = 250_000L
        const val TILE_SIDE = 120f
        const val FALLBACK_SEGMENTS = 64
        private const val TAU_F = 6.2831855f

        /** F(x, k) = sat(x / k)^0.8. */
        fun f(x: Float, k: Float): Float = (x / k).coerceIn(0f, 1f).pow(0.8f)

        fun smooth(from: Float, to: Float, x: Float): Float {
            val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private fun ease(seconds: Float, tau: Float): Float = 1f - exp(-seconds / tau)
    }
}
