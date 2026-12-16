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
import io.github.yuroyami.kiteplayer.audioviz.viz.VizParam
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.VizResponse
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.lightFor
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.TriangleMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.drawMesh
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Twin Bloom: two macro poppies touching on black, a vermilion one for the bass and a shell pink
 * one for the treble.
 *
 * In a wide view the red flower sits left of the middle and leaves the view at the top, the left
 * and the bottom. The pale flower sits to its right and a little lower, and one of its folded
 * petals spills over the red one. A tall view sets the two on a rising diagonal. Each flower is a
 * [BloomHead] of two unequal whorls of curved [PoppyPetal] sheets round a golden heart of dark
 * stamens with yellow tips, lit by [BloomLight].
 *
 * The bass and the lower mids open the red cup, with an attack of 0.025 s and a recovery of about
 * 0.65 s. The treble and the upper mids open the pale cup and ruffle its lip, with an attack of
 * 0.012 s and a recovery of about 0.18 s. The two paths are independent. The analyser's bands are
 * grouped onto 32 groups, and each petal follows its own neighbouring groups by up to 0.14 of its
 * opening. A wide stereo image moves the flowers apart, and two open cups draw them together.
 *
 * A breakdown gathers the pale head into a folded bud and a drop opens it again. A morph changes the
 * depth of the cups, and a birth lets one furled petal unfurl in place. The view never moves: there
 * is no camera, trail, glow or loose confetti. Reduced motion holds the centres and slows the lip.
 */
internal class TwinBloom : Layered(
    name = "Twin Bloom",
    bucket = VizEnergy.Mid,
    kit = Kit(
        seed = 164L,
        camera = Camera2D(wander = 0f, punch = 0f, roll = 0f, shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f, seed = 164),
    ),
), HasArtistLook {

    override val artistLook: ArtistLook = BloomLight.LOOK

    // The composition is fixed: the music moves the petals, not the view.
    override val cameraOnEcho: Boolean get() = false
    override val frontParallax: Float get() = 0f
    override val post: PostSpec get() = PostSpec.Off
    override val paintsWholeScreen: Boolean get() = true

    override val mapping: VizMapping by mappingOf(
        VizDrive(VizDriver.Bass, VizProperty.Size),
        VizDrive(VizDriver.Mid, VizProperty.Size),
        VizDrive(VizDriver.Bands, VizProperty.Shape),
        VizDrive(VizDriver.Width, VizProperty.Shape),
        VizDrive(VizDriver.Treble, VizProperty.Texture),
        VizDrive(VizDriver.Level, VizProperty.Brightness),
        VizDrive(VizDriver.Breakdown, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(2f, delaySeconds = 0.15f)),
        VizDrive(VizDriver.Drop, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(1f)),
        silence = VizSilence.Still,
    )

    /** The fine crimp of every lip. */
    private val crimpGene = genes.number("Crimp", 0.45f, 1.1f, 0.75f)

    /** How far the lips tip back. */
    private val curlGene = genes.number("Curl", 0.6f, 1.3f, 0.9f)

    private val cupParam = VizParam("Cup", 0.4f, 1.6f, 1f)
    private val veiningParam = VizParam("Veining", 0f, 1f, 0.6f)
    private val separationParam = VizParam("Separation", 0f, 2f, 1f)
    override val params: List<VizParam> = listOf(cupParam, veiningParam, separationParam)

    internal val left = BloomHead(outer = 5, inner = 4, seed = 1_641, tiltX = LEFT_TILT_X, tiltY = LEFT_TILT_Y,
        lipAngle = LEFT_LIP, spillAngle = Float.NaN, firstGroup = 0, groupCount = GROUPS / 2,
        stamens = 104, seedRadius = 0.11f, foldScale = 1.6f)
    internal val right = BloomHead(outer = 4, inner = 3, seed = 1_642, tiltX = RIGHT_TILT_X, tiltY = RIGHT_TILT_Y,
        lipAngle = RIGHT_LIP, spillAngle = RIGHT_SPILL, firstGroup = GROUPS / 2, groupCount = GROUPS / 2,
        stamens = 80, seedRadius = 0.12f, foldScale = 0.6f)

    private val look = BloomLight()
    private val projector = BandProjector()
    private val groups = FloatArray(GROUPS)
    private val mesh = TriangleMesh(
        maxVertices = min(32_767, BloomHead.cornersOf(16, 184) + 64),
        maxIndices = MOST_INDICES,
    )

    /** How open each flower's cup is, 0 to 1, from its own voice. */
    private var openLeft = 0f
    private var openRight = 0f

    /** Each petal's own groups, eased with its head's voice. */
    private val petalDrive = FloatArray(left.petals.size + right.petals.size)

    /** How far each petal has unfurled since a birth, 1 when it is fully out. */
    private val unfurl = FloatArray(left.petals.size + right.petals.size) { 1f }
    private var births = 0

    private var widthSlow = 0f
    private var trebleSlow = 0f
    private var midSlow = 0f
    private var textureTreble = 0f
    private var lift = lightFor(0f)
    private var ruffle = 0f
    private var gather = 0f
    private var gathered = false
    private var light = Float.NaN

    private var formFrom = DEEP
    private var formTo = DEEP
    private var morph = 1f
    private var morphSeconds = 1f

    // The view as last drawn, which places the anchors of the next step.
    private var viewWidth = 0f
    private var viewHeight = 0f
    private val probe = FloatArray(2)

    // What the last frame was, to see a seek.
    private var lastGeneration: Generation? = null
    private var lastRevision = 0L
    private var lastPts = Long.MIN_VALUE

    override val forms: FormReadout
        get() = FormReadout(FORMS[if (morph < 0.5f) formFrom else formTo], evolution.morphs, evolution.births)

    /** How open the red and the pale cup are now. */
    internal val openingLeft: Float get() = openLeft
    internal val openingRight: Float get() = openRight

    /** How far the pale head is gathered into a bud, 0 to 1. */
    internal val gatherValue: Float get() = gather

    /** The cup depth of the current form, eased. */
    internal val cupForm: Float
        get() {
            val e = morph * morph * (3f - 2f * morph)
            return CUP[formFrom] + (CUP[formTo] - CUP[formFrom]) * e
        }

    /** How far petal [index] of both heads, left first, has unfurled. */
    internal fun unfurlOf(index: Int): Float = unfurl[index]

    /** The lip ruffle's travel so far, in radians. */
    internal val ruffleValue: Float get() = ruffle

    /** Starts a morph to [form], as the music's own morph does. */
    internal fun morphTo(form: Int) {
        formFrom = if (morph < 0.5f) formFrom else formTo
        formTo = form
        morph = 0f
        morphSeconds = gestures.cycleSeconds.coerceAtLeast(0.5f) * (2f + 2f * random.next())
    }

    /** Furls one petal so it unfurls in place, as the music's own birth does. The heads take turns. */
    internal fun birth() {
        val count = unfurl.size
        // Step through the petals so each birth lands somewhere new, never on a front lip.
        var index = (births * 5 + 2) % count
        if (index == left.lip || index == left.petals.size + right.lip) index = (index + 1) % count
        unfurl[index] = 0f
        births++
    }

    override fun advance(state: VizRenderState) {
        val frame = state.frame
        val step = state.stepSeconds
        // Envelopes fall in a silence too, so the flowers come to rest. A pause holds everything.
        val dt = if (frame.held) 0f else state.deltaSeconds
        val motion = state.motionScale.coerceIn(0f, 1f)
        val cycle = gestures.cycleSeconds.coerceAtLeast(0.5f)

        // A seek, a new analysis or a jump back clears the voices before the new audio lands.
        val jumped = lastPts != Long.MIN_VALUE && frame.ptsMicros < lastPts - SEEK_MICROS
        if ((lastGeneration != null && frame.generation != lastGeneration) || frame.analysisRevision != lastRevision || jumped) {
            openLeft = 0f
            openRight = 0f
            petalDrive.fill(0f)
        }
        lastGeneration = frame.generation
        lastRevision = frame.analysisRevision
        lastPts = frame.ptsMicros

        projector.project(frame.bands, groups)
        var lowerMids = 0f
        for (g in LOWER_MIDS) lowerMids += groups[g]
        lowerMids /= (LOWER_MIDS.last - LOWER_MIDS.first + 1)
        var upperMids = 0f
        for (g in UPPER_MIDS) upperMids += groups[g]
        upperMids /= (UPPER_MIDS.last - UPPER_MIDS.first + 1)

        val wantLeft = 0.68f * f(frame.bass, 0.55f) + 0.32f * f(lowerMids, BAND_FULL)
        val wantRight = 0.55f * f(frame.treble, 0.38f) + 0.45f * f(upperMids, BAND_FULL)
        openLeft = follow(openLeft, wantLeft, dt, LEFT_ATTACK, LEFT_RELEASE)
        openRight = follow(openRight, wantRight, dt, RIGHT_ATTACK, RIGHT_RELEASE)
        drivePetals(left, 0, dt, LEFT_ATTACK, LEFT_RELEASE)
        drivePetals(right, left.petals.size, dt, RIGHT_ATTACK, RIGHT_RELEASE)

        widthSlow += (frame.width - widthSlow) * ease(dt, WIDTH_SECONDS)
        trebleSlow += (frame.treble - trebleSlow) * ease(dt, TREBLE_SECONDS)
        midSlow += (frame.mid - midSlow) * ease(dt, MID_SECONDS)
        // The lift follows the shared light curve, eased, and settles exactly so a silence stands still.
        lift = follow(lift, lightFor(frame.energy), dt, ENERGY_SECONDS, ENERGY_SECONDS)
        val trebleF = f(trebleSlow, 0.38f)
        // The fine texture reads the treble on a wider knee, so a loud treble still adds crimp.
        textureTreble = f(trebleSlow, TEXTURE_FULL)
        ruffle += step * (RUFFLE_REST + RUFFLE_TREBLE * trebleF) * (0.25f + 0.75f * motion)

        // A drop and a breakdown come before a plain morph, and each frame reads them once.
        if (evolution.bloom) {
            gathered = false
        } else if (evolution.collapse) {
            gathered = true
        } else if (evolution.morph) {
            morphTo((formTo + 1) % FORMS.size)
        }
        if (evolution.birth) birth()
        if (!evolution.collapse && gathered && (gestures.turn || gestures.surge)) gathered = false
        gather += ((if (gathered) 1f else 0f) - gather) * ease(step, GATHER_SECONDS)
        morph = (morph + step / morphSeconds).coerceAtMost(1f)
        for (index in unfurl.indices) if (unfurl[index] < 1f) unfurl[index] = (unfurl[index] + step / (UNFURL_CYCLES * cycle)).coerceAtMost(1f)

        val crimp = crimpGene.value
        val curl = curlGene.value
        val cup = cupParam.value * cupForm
        pose(left, 0, openLeft, cup, crimp * (0.4f + 0.6f * textureTreble), curl, 0f)
        pose(right, left.petals.size, openRight, cup, crimp * (0.4f + 1.4f * textureTreble), curl * (1f + 0.3f * trebleF), gather)

        val allowed = state.lightScale.coerceIn(0f, 1f)
        light = if (light.isNaN()) allowed else light + (allowed - light) * (1f - exp(-state.deltaSeconds / LIGHT_SECONDS))

        if (viewWidth > 0f && viewHeight > 0f) {
            layout(viewWidth, viewHeight, motion)
            kit.place(0, left.centreX / viewWidth, left.centreY / viewHeight)
            kit.place(1, right.centreX / viewWidth, right.centreY / viewHeight)
            for (slot in TIP_HEADS.indices) {
                val head = if (TIP_HEADS[slot] == 0) left else right
                head.tip(head.order[TIP_ORDER[slot]], probe)
                kit.place(2 + slot, probe[0] / viewWidth, probe[1] / viewHeight)
            }
        }
    }

    /** Eases each petal of [head] toward the mean of its own band groups. */
    private fun drivePetals(head: BloomHead, offset: Int, dt: Float, attack: Float, release: Float) {
        for (index in head.petals.indices) {
            val petal = head.petals[index]
            var sum = 0f
            for (g in petal.group until petal.group + petal.groups) sum += f(groups[g], BAND_FULL)
            val wanted = sum / petal.groups
            petalDrive[offset + index] = follow(petalDrive[offset + index], wanted, dt, attack, release)
        }
    }

    /** Sets every petal's pose of [head] from its voice [open] and its own groups. */
    private fun pose(head: BloomHead, offset: Int, open: Float, cup: Float, crimp: Float, curl: Float, gathered: Float) {
        val base = OPEN_REST + (1f - OPEN_REST) * open
        for (index in head.poses.indices) {
            val pose = head.poses[index]
            val own = PETAL_SHARE * (petalDrive[offset + index] - open)
            val u = unfurl[offset + index]
            val furled = 1f - u * u * (3f - 2f * u)
            pose.open = ((base + own) * (1f - BUD_OPEN * gathered) * (1f - 0.5f * furled)).coerceIn(0f, 1f)
            pose.cup = cup + BUD_CUP * gathered + furled
            pose.crimp = crimp
            pose.curl = curl * (1f + 2f * furled) * (1f - 0.6f * gathered)
            pose.ruffle = ruffle
            pose.reach = (1f - BUD_REACH * gathered) * (1f - 0.42f * furled)
            pose.width = (1f - BUD_WIDTH * gathered) * (1f - 0.68f * furled)
        }
    }

    /** Places both heads for a view of [wide] by [tall], with the stereo width and the cups. */
    private fun layout(wide: Float, tall: Float, motion: Float) {
        val portrait = tall > wide
        val shortest = min(wide, tall)
        val l = if (portrait) PORTRAIT_LEFT else LANDSCAPE_LEFT
        val r = if (portrait) PORTRAIT_RIGHT else LANDSCAPE_RIGHT
        var lx = l[0] * wide
        var ly = l[1] * tall
        var rx = r[0] * wide
        var ry = r[1] * tall
        // Apart with the stereo width, together with the smaller of the two openings.
        val apart = separationParam.value * motion *
            (SPREAD * f(widthSlow, WIDTH_FULL) - PULL * min(openLeft, openRight)) * shortest
        var dx = rx - lx
        var dy = ry - ly
        val d = sqrt(dx * dx + dy * dy)
        if (d > 1e-3f) { dx /= d; dy /= d }
        lx -= dx * apart * 0.5f
        ly -= dy * apart * 0.5f
        rx += dx * apart * 0.5f
        ry += dy * apart * 0.5f
        left.centreX = lx
        left.centreY = ly
        // The mids grow both flowers a little.
        val grown = MID_REST + (1f - MID_REST) * f(midSlow, MID_FULL)
        left.radius = l[2] * shortest * grown
        right.centreX = rx
        right.centreY = ry
        right.radius = r[2] * shortest * grown
    }

    override fun DrawScope.drawEcho(state: VizRenderState) {
        val wide = size.width
        val tall = size.height
        viewWidth = wide
        viewHeight = tall
        val shown = if (light.isNaN()) state.lightScale.coerceIn(0f, 1f) else light
        look.prepare(state.palette, shown)
        drawRect(Color(look.ground))
        if (wide <= 0f || tall <= 0f) return
        layout(wide, tall, state.motionScale.coerceIn(0f, 1f))
        // The level lifts the petals on a steep curve, full at a usual level, and the flash guard's light dims them.
        val ratio = lift / LIFT_REFERENCE
        val shine = (AMBIENT + (1f - AMBIENT) * min(MOST_SHINE, ratio * ratio * ratio)) * shown
        val tile = state.poolShare < 1f || min(wide, tall) < TILE_SIZE
        val along = if (tile) TILE_ALONG else BloomHead.MOST_ALONG
        val across = if (tile) TILE_ACROSS else BloomHead.MOST_ACROSS
        val veinShare = if (tile) 0.35f else 1f
        val veinAlpha = VEIN_ALPHA * veiningParam.value * (0.6f + 0.8f * textureTreble)
        val stamenShare = if (tile) 0.5f else 1f
        mesh.clear()
        left.build(mesh, look, look.left, shine, along, across, veinShare, veinAlpha, stamenShare)
        right.build(mesh, look, look.right, shine, along, across, veinShare, veinAlpha * 0.8f, stamenShare)
        drawMesh(mesh)
    }

    override fun DrawScope.drawTop(state: VizRenderState) {}

    override fun onReset() {
        openLeft = 0f
        openRight = 0f
        petalDrive.fill(0f)
        unfurl.fill(1f)
        births = 0
        widthSlow = 0f
        trebleSlow = 0f
        midSlow = 0f
        textureTreble = 0f
        lift = lightFor(0f)
        ruffle = 0f
        gather = 0f
        gathered = false
        light = Float.NaN
        formFrom = DEEP
        formTo = DEEP
        morph = 1f
        morphSeconds = 1f
        lastGeneration = null
        lastRevision = 0L
        lastPts = Long.MIN_VALUE
        look.reset()
        pose(left, 0, 0f, cupParam.value * CUP[DEEP], crimpGene.value * 0.5f, curlGene.value, 0f)
        pose(right, left.petals.size, 0f, cupParam.value * CUP[DEEP], crimpGene.value * 0.6f, curlGene.value, 0f)
    }

    init {
        onReset()
    }

    internal companion object {
        /** The forms: a deep cup and a shallow one. The drawing opens on Deep. */
        val FORMS = listOf("Deep", "Shallow")
        const val DEEP = 0
        const val SHALLOW = 1
        private val CUP = floatArrayOf(1.6f, 1.05f)

        const val GROUPS = 32
        private val LOWER_MIDS = 9..15
        private val UPPER_MIDS = 16..23
        const val BAND_FULL = 0.45f

        /** The red voice's attack and recovery time constants; recovery to 5 percent takes 0.65 s. */
        const val LEFT_ATTACK = 0.025f
        const val LEFT_RELEASE = 0.217f

        /** The pale voice's, recovering to 5 percent in 0.18 s. */
        const val RIGHT_ATTACK = 0.012f
        const val RIGHT_RELEASE = 0.060f

        /** How open a cup is with its voice silent, as a share of full. */
        const val OPEN_REST = 0.6f

        /** How far a petal's own groups move it from its head's opening. */
        const val PETAL_SHARE = 0.14f

        // How a breakdown gathers the pale head into a bud.
        const val BUD_OPEN = 0.85f
        const val BUD_CUP = 0.9f
        const val BUD_REACH = 0.38f
        const val BUD_WIDTH = 0.45f
        const val GATHER_SECONDS = 0.6f
        const val UNFURL_CYCLES = 2f

        // The stereo width moves the centres out by up to 0.035 D; two open cups pull them in by 0.04 D.
        const val SPREAD = 0.035f
        const val PULL = 0.04f
        const val WIDTH_FULL = 0.5f

        const val WIDTH_SECONDS = 0.5f
        const val TREBLE_SECONDS = 0.15f
        const val MID_SECONDS = 0.3f

        /** The flowers' size with no mids, against their full size with loud mids. */
        const val MID_REST = 0.94f
        const val MID_FULL = 0.85f

        /** The treble that gives the fullest crimp and the strongest veins. */
        const val TEXTURE_FULL = 0.9f
        const val ENERGY_SECONDS = 0.5f
        const val LIGHT_SECONDS = 0.4f
        const val RUFFLE_REST = 0.15f
        const val RUFFLE_TREBLE = 2.2f

        /** The petals' light in silence, against the full light of loud music. */
        const val AMBIENT = 0.08f

        /** The lift of a usual music level, energy 0.58, where the petals show their own colours. */
        val LIFT_REFERENCE = lightFor(0.58f)

        /** The brightest the petals get on loud music, against their own colours. */
        const val MOST_SHINE = 2.5f
        const val VEIN_ALPHA = 0.32f

        // Centres as shares of the width and height, and outer radii as shares of the shorter side.
        private val LANDSCAPE_LEFT = floatArrayOf(0.36f, 0.57f, 0.60f)
        private val LANDSCAPE_RIGHT = floatArrayOf(0.72f, 0.68f, 0.44f)
        private val PORTRAIT_LEFT = floatArrayOf(0.36f, 0.66f, 0.55f)
        private val PORTRAIT_RIGHT = floatArrayOf(0.66f, 0.29f, 0.37f)

        // The tilt of each face and where its front lip and its spilling petal point, in radians.
        private const val LEFT_TILT_X = 0.42f
        private const val LEFT_TILT_Y = -0.18f
        private const val RIGHT_TILT_X = 0.22f
        private const val RIGHT_TILT_Y = 0.32f
        private const val LEFT_LIP = 2.05f
        private const val RIGHT_LIP = 1.75f
        private const val RIGHT_SPILL = 3.35f

        /** The three petal tips the anchors follow: the head, and the petal's place in its drawing order. */
        private val TIP_HEADS = intArrayOf(0, 1, 0)
        private val TIP_ORDER = intArrayOf(2, 1, 6)

        // A small view or a reduced pool draws tiles: fewer corners, the strongest veins only.
        const val TILE_SIZE = 140f
        const val TILE_ALONG = 13
        const val TILE_ACROSS = 17
        const val MOST_INDICES = 132_000

        private const val SEEK_MICROS = 250_000L

        /** Closer than this, an envelope lands on its target, so a silence settles to a still picture. */
        private const val SETTLED = 1e-3f

        /** F(x, k) = sat(x / k)^0.8, with a fixed k. */
        fun f(x: Float, k: Float): Float = (x / k).coerceIn(0f, 1f).pow(0.8f)

        /** One step of an envelope that rises with time constant [attack] and falls with [release]. */
        fun follow(value: Float, wanted: Float, dt: Float, attack: Float, release: Float): Float {
            val tau = if (wanted > value) attack else release
            val next = value + (wanted - value) * ease(dt, tau)
            return if (abs(wanted - next) < SETTLED) wanted else next
        }

        private fun ease(seconds: Float, tau: Float): Float = 1f - exp(-seconds / tau)

    }
}
