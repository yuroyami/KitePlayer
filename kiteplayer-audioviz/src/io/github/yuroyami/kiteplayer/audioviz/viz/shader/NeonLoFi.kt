package io.github.yuroyami.kiteplayer.audioviz.viz.shader

import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.audioviz.viz.*
import io.github.yuroyami.kiteplayer.audioviz.viz.mesh.drawMesh
import kotlin.math.*

/**
 * A drive along a coast road after sunset, toward a still striped sun on a level horizon, shown as
 * Night Drive. Its former names, Neon Lo-Fi and Terrain March, resolve to it.
 *
 * The road bends gently right toward the sun. Dark hills and poles with sagging wires stand on the
 * left, the sea lies on the right behind a rail with one cyan inlay, and amber lamps hang over the
 * road. The dark wet asphalt carries a narrow, rippled column of the sun's light. Every part has a
 * world place and goes through one projection ([NeonLoFiFlight]), so the car drives past it and the
 * sun and the horizon never move.
 *
 * The music: the road passes one lane dash a beat. A low hit leaves a warm flare in the column
 * that slides under the car, and flares the column and the lamp lines for a moment. A body hit
 * lights a run of the rail and its sheen. The treble breaks the column up and sets glints on the
 * far sea. The bands raise the hills, from the heard song's history, and set how wet each lane of
 * the road is. Over a few seconds low bands widen the column and warm the sky, and high bands add
 * sparkle to the column and lighten the sky. A section brings a headland past the sun, a drop
 * lowers the land and opens the view, and a breakdown wets the road. The level sets the light.
 *
 * The forms are the regions: Highway, Mountain pass, City and Coast, the one with the most weight.
 * A morph turns the bend a little, and a birth seeds a new headland.
 */
internal class NeonLoFi : ShaderPreset(NeonLoFiSky.SOURCE, "Night Drive", VizEnergy.Mid, 31f, Kit(31_007L, camera = Camera2D(wander = 0f, punch = 0f, roll = 0f,
        shake = 0f, cuts = false, minZoom = 1f, maxZoom = 1f))), HasArtistLook {
    override val artistLook: ArtistLook get() = NeonLoFiPaint.LOOK
    override val hasFallback: Boolean get() = true
    override val frontParallax: Float get() = 0f
    override val fallbackParallax: Float get() = 0f
    override val useRuntimeShader: Boolean get() = !forcePortable
    private val scene = VizParam("Scene", 0f, 4f, 0f).apply {
        step = 1f; choices = listOf("Auto", "Highway", "Mountain pass", "City", "Coast")
    }
    override val params = listOf(scene,
        VizParam("Spectrum floor", 0f, 2f, 1f), VizParam("Musical mountains", 0f, 2f, 1f),
        VizParam("Brightness", 0.3f, 1.5f, 1f), VizParam("Tape finish", 0f, 1.5f, 0.5f),
        VizParam("Journey pace", 0.35f, 2f, 1f), VizParam("Flight speed", 0f, 2f, 1f),
        VizParam("Sun size", 0.5f, 1.5f, 1f), VizParam("Sky ribbons", 0f, 1f, 0.6f),
        VizParam("Rain", 0f, 2f, 1f), VizParam("Hit accents", 0f, 1.5f, 0.7f),
        VizParam("Neon intensity", 0f, 1.8f, 1f), VizParam("Vividness", 0.8f, 1.4f, 1.1f))
    internal val layoutGene = genes.number("Route variation", 0f, 1f, 0.37f)
    private var previewLayout: Float? = null
    internal val configurationLayout: Float get() = previewLayout ?: layoutGene.value
    private val values = FloatArray(13)
    internal val world = NeonLoFiWorld()
    internal val floor = NeonLoFiFloor()
    internal val decor = NeonLoFiDecor()
    internal val paint = NeonLoFiPaint()
    internal val view = NeonLoFiView()
    internal val fallback = NeonLoFiFallback()
    private val ridges by lazy { PixelImage(NeonLoFiWorld.RIDGE_COLUMNS, 2) }
    private val anchor = FloatArray(2)
    internal var forcePortable = false
    // No bloom, grain or scan lines from the surface: they would lift moving detail into flashes.
    override val post: PostSpec get() = PostSpec.Off
    override val mapping: VizMapping by mappingOf(
        // The bands raise the hills from the heard history and set the wetness of the road's lanes.
        VizDrive(VizDriver.Bands, VizProperty.Shape),
        VizDrive(VizDriver.Level, VizProperty.Brightness),
        // The treble breaks the sun's reflection up and sets glints on the far sea.
        VizDrive(VizDriver.Treble, VizProperty.Texture),
        VizDrive(VizDriver.LowHit, VizProperty.Spawn, VizCurve.Scaled, VizResponse.lifetime(2.5f)),
        VizDrive(VizDriver.BodyHit, VizProperty.Brightness, VizCurve.Scaled, VizResponse.envelope(0.6f)),
        VizDrive(VizDriver.Mood, VizProperty.Speed, response = VizResponse.Rate),
        // A section brings a headland past the sun over several seconds, and may change the region.
        VizDrive(VizDriver.Section, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(7f, delaySeconds = 0.5f)),
        // A drop lowers the land and opens the view for a while.
        VizDrive(VizDriver.Drop, VizProperty.Shape, VizCurve.Discrete, VizResponse.envelope(8f, delaySeconds = 0.1f)),
        // A breakdown wets the road, so the sun and the lamps mirror in it.
        VizDrive(VizDriver.Breakdown, VizProperty.Colour, VizCurve.Discrete, VizResponse.envelope(3f)),
        silence = VizSilence.Still, silenceSettleSeconds = 3f,
    )

    /** Preview is an independent simulation with the same selected recipe, not shared actors/history. */
    internal fun copyRecipeFrom(source: NeonLoFi) {
        for (i in params.indices) params[i].value = source.params[i].value
        previewLayout = source.configurationLayout
        world.flight.layout = source.world.flight.layout
    }
    override fun advance(state: VizRenderState) {
        for (i in params.indices) values[i] = params[i].value
        world.advance(state, values, configurationLayout, if (gestures.pulseUsable) gestures.beatSeconds else 0f, evolution)
        placeAnchors()
    }
    override val forms: FormReadout
        get() = FormReadout(NeonLoFiWorld.FORMS[world.form], evolution.morphs, evolution.births)

    /**
     * Anchor 0 is the head of the nearest lamp at least [ANCHOR_NEAR] ahead, a lit post fixed by its
     * world place. Anchor 1 is the headland's tip on the horizon.
     */
    private fun placeAnchors() {
        val w = view.width; val h = view.height
        if (w <= 1f || h <= 1f) return
        val f = world.flight
        val first = ceil((f.travel + ANCHOR_NEAR) / NeonLoFiDecor.LAMP_SPACING).toLong()
        for (k in first until first + 8) {
            if (!NeonLoFiDecor.lampStands(k)) continue
            val d = (k * NeonLoFiDecor.LAMP_SPACING - f.travel).toFloat()
            f.projectLocal(NeonLoFiDecor.LAMP_HEAD_X, NeonLoFiDecor.lampHeight(k), d, w, h, anchor)
            kit.place(0, anchor[0] / w, anchor[1] / h, parallax = 0f)
            break
        }
        val column = (world.headlandTip.coerceIn(0f, 1f) * (NeonLoFiWorld.RIDGE_COLUMNS - 1)).roundToInt()
        kit.place(1, world.headlandTip, NeonLoFiFlight.horizonFor(w, h) - world.profile[column] * 0.5f, parallax = 0f)
    }

    private fun prepare(state: VizRenderState, width: Float, height: Float) {
        paint.prepare(state, world); view.prepare(width, height, world)
    }

    /** Takes the uniform [name]: [count] numbers of [values] from [from] on, which are only good during the call. */
    internal fun interface UniformSink {
        fun put(name: String, values: FloatArray, from: Int, count: Int)
    }

    private val scratch = FloatArray(4)

    private fun UniformSink.put(name: String, x: Float, y: Float) {
        scratch[0] = x; scratch[1] = y
        put(name, scratch, 0, 2)
    }

    private fun UniformSink.put(name: String, x: Float, y: Float, z: Float, w: Float) {
        scratch[0] = x; scratch[1] = y; scratch[2] = z; scratch[3] = w
        put(name, scratch, 0, 4)
    }

    /** Hands [sink] every value the shader reads, by name, so the device fixture writes exactly what the screen gets. */
    internal fun shaderUniforms(sink: UniformSink) {
        val f = world.flight
        val h = view.height
        for (i in ROLE_NAMES.indices) sink.put(ROLE_NAMES[i], paint.roles, ROLES[i] * 3, 3)
        val sea = max(world.regions.weights[NeonLoFiRegions.COAST], NeonLoFiFallback.SEA_FLOOR)
        sink.put("nLight", paint.exposure, paint.skyExposure, world.wet, view.sunVisible)
        sink.put("nView", view.horizon / h, f.horizontalFocal(view.width, h) / h, NeonLoFiFlight.FOCAL, NeonLoFiFlight.EYE)
        sink.put("nSun", view.sun[0] / h, view.sun[1] / h, view.sun[2] / h, view.sunVisible * (0.4f + world.controls[8]))
        sink.put("nArcs", f.arcSin[0], f.arcCos[0], f.arcSin[1], f.arcCos[1])
        sink.put("nArcK", NeonLoFiFlight.AMPLITUDE[0], NeonLoFiFlight.OMEGA[0].toFloat(),
            NeonLoFiFlight.AMPLITUDE[1], NeonLoFiFlight.OMEGA[1].toFloat())
        sink.put("nRoute", NeonLoFiFlight.BEND + f.steer, NeonLoFiFlight.CAMERA_X,
            (f.travel % NeonLoFiSky.Z_PERIOD).toFloat(), world.air.coerceIn(0f, 1f))
        sink.put("nScene", sea, world.rain * world.controls[9], world.flare, world.controls[4])
        for (i in 0 until 2) {
            sink.put(STAIN_NAMES[i], NeonLoFiFallback.stainOf(world, i * 4), NeonLoFiFallback.stainOf(world, i * 4 + 1),
                NeonLoFiFallback.stainOf(world, i * 4 + 2), NeonLoFiFallback.stainOf(world, i * 4 + 3))
        }
        for (i in LAMP_NAMES.indices) sink.put(LAMP_NAMES[i], view.lamps, i * 4, 4)
        val rail = NeonLoFiPaint.RAIL * 3
        sink.put("nRail", paint.roles[rail] * world.controls[11], paint.roles[rail + 1] * world.controls[11],
            paint.roles[rail + 2] * world.controls[11], world.railLight)
        scratch[0] = world.bass
        sink.put("nBass", scratch, 0, 1)
        sink.put("nVoice", world.skyLows, world.skyHighs)
    }

    private var target: ShaderProgram? = null

    // Kept, so a frame makes no new object to hand the uniforms on (#1308).
    private val toProgram = UniformSink { name, values, from, count ->
        val program = target ?: return@UniformSink
        when (count) {
            1 -> program.uniform(name, values[from])
            2 -> program.uniform(name, values[from], values[from + 1])
            3 -> program.uniform(name, values[from], values[from + 1], values[from + 2])
            else -> program.uniform(name, values[from], values[from + 1], values[from + 2], values[from + 3])
        }
    }

    override fun extraUniforms(program: ShaderProgram, state: VizRenderState) {
        prepare(state, view.width, view.height)
        target = program
        shaderUniforms(toProgram)
        // The land changes with the history, so the ridge table goes up each frame: near row, then far.
        for (i in world.profile.indices) {
            val byte = (world.profile[i].coerceIn(0f, 0.5f) * 2f * 255f).roundToInt()
            ridges.pixels[i] = -0x1000000 or (byte shl 16) or (byte shl 8) or byte
        }
        ridges.upload()
        program.child("nRidges", ridges.image)
    }
    override fun shaderSize(width: Float, height: Float) { view.prepare(width, height, world) }
    override fun DrawScope.drawFallback(state: VizRenderState) {
        prepare(state, size.width, size.height)
        with(fallback) { draw(world, paint, view) }
    }
    override fun DrawScope.drawTop(state: VizRenderState) {
        prepare(state, size.width, size.height)
        floor.portable = forcePortable || neonLoFiLimitedMesh
        floor.build(world, paint, size.width, size.height, view.sun[0])
        decor.build(world, paint, size.width, size.height, floor.portable)
        drawMesh(floor.mesh); drawMesh(decor.far); drawMesh(decor.wires); drawMesh(decor.near)
        drawMesh(decor.glow, BlendMode.Plus)
    }
    override fun onReset() {
        world.reset(); paint.reset()
    }

    internal companion object {
        /** The nearest a lamp may stand and still be anchor 0, in world units. */
        const val ANCHOR_NEAR = 4.0

        /** The uniforms that are one colour of the paint each, and which colour. */
        private val ROLE_NAMES = arrayOf(
            "nSkyTop", "nSkyLow", "nSunTop", "nSunLow", "nAsphalt", "nLand", "nFarLand", "nSea", "nLamp", "nWarm",
        )
        private val ROLES = intArrayOf(
            NeonLoFiPaint.SKY_TOP, NeonLoFiPaint.SKY_LOW, NeonLoFiPaint.SUN_TOP, NeonLoFiPaint.SUN_LOW, NeonLoFiPaint.ASPHALT,
            NeonLoFiPaint.LAND, NeonLoFiPaint.FAR_LAND, NeonLoFiPaint.SEA, NeonLoFiPaint.LAMP, NeonLoFiPaint.WARM,
        )
        private val STAIN_NAMES = arrayOf("nStainA", "nStainB")
        private val LAMP_NAMES = arrayOf("nLampA", "nLampB", "nLampC", "nLampD")
    }
}

/** API 26-28 hardware meshes emit individual triangle paths, and need a deliberately smaller tier. */
internal expect val neonLoFiLimitedMesh: Boolean
