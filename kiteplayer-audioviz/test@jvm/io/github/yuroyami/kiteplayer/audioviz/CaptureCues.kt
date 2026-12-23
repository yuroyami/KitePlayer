package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioDetection
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioEvent
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioEventDelivery
import io.github.yuroyami.kiteplayer.audioviz.readings.DeliveredAudioEvent
import io.github.yuroyami.kiteplayer.audioviz.readings.RhythmEstimate
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * The scripted musical moment of one drawing, for [ScriptedCaptureTool].
 *
 * Every time is in seconds from the key instant H, which is frame [keyFrame] at 60 frames a
 * second. A cue describes the music only. A drawing never reads these positions or times.
 */
internal data class Cue(
    /** The catalogue name of the drawing. */
    val name: String,
    /** The key instant H as a frame number at 60 Hz. Frame 480 is 8 s. */
    val keyFrame: Int = 480,
    /** The lobes of the band bed at a time from H. */
    val lobes: (Float) -> List<Lobe> = { DEFAULT_LOBES },
    /** Changes the bands after the bed is drawn, at a time from H. Positions are x from 0 to 1. */
    val shape: ((Float, FloatArray) -> Unit)? = null,
    /** The continuous readings at a time from H. */
    val readings: (Float) -> Readings = { Readings() },
    /** The hits and structure events, each delivered once. */
    val hits: List<Hit> = emptyList(),
    /** A steady usable pulse at this rate, or 0 for no pulse. */
    val bpm: Float = 0f,
    /** Extra frames to render, in seconds from H, from the drawing's issue. */
    val checkpoints: List<Float> = emptyList(),
    /** Scales the bed, the readings and the trace, for a quieter copy of the same moment. */
    val amplitude: Float = 1f,
    /** Other runs of this drawing's issue, by name. */
    val variants: Map<String, Cue> = emptyMap(),
)

/** One Gaussian lobe of the band bed: centre [m], width [w] and height [a], as shares of the band axis. */
internal data class Lobe(val m: Float, val w: Float, val a: Float)

/** The continuous readings of a frame, before the fade in. */
internal data class Readings(
    val energy: Float = 0.47f,
    val slow: Float = 0.42f,
    val bass: Float = 0.44f,
    val mid: Float = 0.33f,
    val treble: Float = 0.24f,
    val width: Float = 0.36f,
)

/** A hit or a structure event at [at] seconds from H. */
internal data class Hit(val kind: AudioEventKind, val at: Float, val strength: Float = 0.9f)

internal val DEFAULT_LOBES = listOf(Lobe(0.12f, 0.08f, 0.29f), Lobe(0.43f, 0.12f, 0.19f), Lobe(0.76f, 0.06f, 0.14f))

private fun low(at: Float, strength: Float = 0.9f) = Hit(AudioEventKind.LowTransient, at, strength)
private fun body(at: Float) = Hit(AudioEventKind.BodyTransient, at)
private fun high(at: Float) = Hit(AudioEventKind.HighTransient, at)
private fun drop(at: Float, strength: Float = 0.9f) = Hit(AudioEventKind.Drop, at, strength)
private fun breakdown(at: Float) = Hit(AudioEventKind.Breakdown, at)
private fun section(at: Float) = Hit(AudioEventKind.SectionBoundary, at)

private fun sat(x: Float) = x.coerceIn(0f, 1f)
private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * sat(t)

/** Sets the bands in [from] until [until], clamped to the band count. */
private fun FloatArray.hold(from: Int, until: Int, value: Float) {
    for (i in from.coerceAtLeast(0) until until.coerceAtMost(size)) this[i] = value
}

/**
 * The cues of the 15 drawings, from the "Scripted capture" line of each drawing issue (#1055 to
 * #1069). Values the issues leave open, such as cluster heights and zone positions, are
 * starting values for the study.
 */
internal object CaptureCues {

    val all: List<Cue> = listOf(
        // #1055: four clusters, lowered by 0.05 just before H.
        Cue(
            name = "Bars",
            lobes = { listOf(Lobe(0.13f, 0.035f, 0.30f), Lobe(0.38f, 0.035f, 0.42f), Lobe(0.58f, 0.035f, 0.22f), Lobe(0.86f, 0.035f, 0.34f)) },
            shape = { s, bands -> if (s >= -0.067f) for (i in bands.indices) bands[i] = (bands[i] - 0.05f).coerceAtLeast(0.026f) },
            checkpoints = listOf(0.12f, 0.30f),
        ),
        // #1057: five low hits and one high hit; a variant adds a drop at H.
        Cue(
            name = "Ocean Mist",
            hits = listOf(low(-2.9f), low(-2.05f), low(-1.35f), low(-0.61f), low(-0.04f), high(-0.1f)),
            variants = mapOf("drop" to Cue(
                name = "Ocean Mist",
                hits = listOf(low(-2.9f), low(-2.05f), low(-1.35f), low(-0.61f), low(-0.04f), high(-0.1f), drop(0f)),
            )),
        ),
        // #1063: two strong neighbouring bands in each voice, lowered at H; variants play one voice.
        twinBloom("Twin Bloom", lowVoice = true, highVoice = true).copy(
            variants = mapOf(
                "low-voice" to twinBloom("Twin Bloom", lowVoice = true, highVoice = false),
                "high-voice" to twinBloom("Twin Bloom", lowVoice = false, highVoice = true),
            ),
        ),
        // #1065: two upper-mid groups held at 0.40, the group next to them rising to 0.38.
        Cue(
            name = "Contour",
            shape = { s, bands ->
                if (s >= -2.5f) {
                    bands.hold(26, 34, 0.40f)
                    val rise = mix(0.05f, 0.38f, (s + 2.5f) / 2.5f)
                    for (i in 34 until 38) bands[i] = maxOf(bands[i], rise)
                }
            },
            hits = listOf(low(-0.07f)),
            checkpoints = listOf(0.5f),
        ),
        // #1066: the mids rise over the 2 s before H, two low hits and a drop.
        Cue(
            name = "Alchemy 2",
            lobes = { s -> val mid = mix(0.19f, 0.55f, (s + 2f) / 2f); listOf(DEFAULT_LOBES[0], DEFAULT_LOBES[1].copy(a = 0.19f * mid / 0.33f), DEFAULT_LOBES[2]) },
            readings = { s -> Readings(mid = mix(0.19f, 0.55f, (s + 2f) / 2f)) },
            hits = listOf(drop(-1.0f), low(-0.9f), low(-0.22f)),
            checkpoints = (1..8).map { it * 0.25f },
        ),
        // #1067: seven low hits with one close pair and two body hits.
        Cue(
            name = "Pipe",
            hits = listOf(
                low(-2.93f), low(-2.67f), low(-2.35f), low(-1.96f), low(-1.44f), low(-0.88f), low(-0.25f),
                body(-2.25f), body(-1.89f),
            ),
        ),
        // #1061: low and body hits in pairs and one high hit; a variant sends one pair alone.
        Cue(
            name = "Thin Ice",
            hits = listOf(low(-1.35f), low(-0.81f), low(-0.15f), body(-1.28f), body(-0.69f), body(-0.09f), high(-0.04f)),
            variants = mapOf("pair" to Cue(name = "Thin Ice", hits = listOf(low(-0.15f), body(-0.15f)))),
        ),
        // #1062: a broad dense signal with a few dark bands for 2.4 s, a body hit just before H.
        Cue(
            name = "Glitch",
            shape = { s, bands ->
                if (s in -2.4f..0f) {
                    for (i in bands.indices) bands[i] = 0.55f + 0.08f * sin(i * 0.9f)
                    for (dark in intArrayOf(9, 10, 22, 35)) bands[dark] = 0.04f
                }
            },
            readings = { s -> if (s in -2.4f..0f) Readings(energy = 0.62f, bass = 0.55f, mid = 0.55f, treble = 0.5f) else Readings() },
            hits = listOf(body(-0.033f)),
            checkpoints = listOf(0.067f),
            variants = mapOf("drop" to Cue(name = "Glitch", hits = listOf(body(-0.033f), drop(0.5f)), checkpoints = listOf(0.067f, 0.5f, 0.75f))),
        ),
        // #1068: a strong drop starts the sunrise, then a low hit and a short high hit.
        Cue(
            name = "Odyssey",
            hits = listOf(drop(-6.6f, strength = 1f), low(-0.32f), high(-0.04f)),
            checkpoints = listOf(0.38f, 1.4f),
        ),
        // #1069: a steady 120 BPM pulse, a low hit, then a section that hides the sun.
        Cue(
            name = "Night Drive",
            readings = { Readings(slow = 0.5f, treble = 0.32f) },
            bpm = 120f,
            hits = listOf(low(-0.10f), section(0.5f)),
            checkpoints = listOf(0.5f, 1f, 2f, 4f, 8f),
        ),
        // #1058: a low hit carried across the scarf; a variant plays the same moment at 0.25.
        Cue(
            name = "Silk",
            readings = { Readings(mid = 0.51f, bass = 0.27f, treble = 0.38f) },
            hits = listOf(low(-0.41f)),
            checkpoints = listOf(0.49f),
            variants = mapOf("quarter" to Cue(
                name = "Silk", readings = { Readings(mid = 0.51f, bass = 0.27f, treble = 0.38f) },
                hits = listOf(low(-0.41f)), checkpoints = listOf(0.49f), amplitude = 0.25f,
            )),
        ),
        // #1060: new lobes 1.4 s before H, tapered toward 5 percent; a low hit after H.
        Cue(
            name = "Lines",
            lobes = { s ->
                if (s < -1.40f) DEFAULT_LOBES else {
                    val taper = if (s < -0.92f) 1f else mix(1f, 0.05f, (s + 0.92f) / 0.92f)
                    listOf(Lobe(0.22f, 0.072f, 0.12f * taper), Lobe(0.49f, 0.11f, 0.18f * taper), Lobe(0.76f, 0.058f, 0.43f * taper))
                }
            },
            hits = listOf(low(0.1f)),
            checkpoints = listOf(0.7f, 1.3f),
        ),
        // #1056: five adjoining zones of four bands at 0.32, their neighbours at 0.17, the rest at
        // 0.035, two hits before H, and every group lowered after the samples.
        Cue(
            name = "Honeycomb",
            shape = { s, bands ->
                if (s < 0.35f) {
                    bands.hold(0, bands.size, 0.035f)
                    bands.hold(12, 16, 0.17f)
                    bands.hold(16, 36, 0.32f)
                    bands.hold(36, 40, 0.17f)
                } else {
                    bands.hold(0, bands.size, 0.035f)
                }
            },
            hits = listOf(low(-0.21f), high(-0.03f)),
            checkpoints = (1..5).map { it * 0.07f } + 0.5f,
        ),
        // #1059: a drop and a body hit just before H; a variant sends a low hit alone.
        Cue(
            name = "Fracture",
            readings = { Readings(treble = 0.32f) },
            hits = listOf(drop(-0.16f), body(-0.05f)),
            checkpoints = listOf(1.2f),
            variants = mapOf("low-only" to Cue(name = "Fracture", readings = { Readings(treble = 0.32f) }, hits = listOf(low(-0.05f)), checkpoints = listOf(1.2f))),
        ),
        // #1064: a strong bass and mid group, and a full-strength low hit at H; a variant sends a
        // breakdown and then a drop.
        Cue(
            name = "Iris",
            lobes = { listOf(DEFAULT_LOBES[0], DEFAULT_LOBES[1].copy(a = 0.40f), DEFAULT_LOBES[2]) },
            readings = { Readings(bass = 0.56f, mid = 0.5f) },
            hits = listOf(low(0f, strength = 1f)),
            checkpoints = listOf(0.35f),
            variants = mapOf("breakdown-drop" to Cue(
                name = "Iris",
                lobes = { listOf(DEFAULT_LOBES[0], DEFAULT_LOBES[1].copy(a = 0.40f), DEFAULT_LOBES[2]) },
                readings = { Readings(bass = 0.56f, mid = 0.5f) },
                hits = listOf(breakdown(-2f), drop(0f)),
                checkpoints = listOf(0.35f, 1f),
            )),
        ),
    )

    private fun twinBloom(name: String, lowVoice: Boolean, highVoice: Boolean) = Cue(
        name = name,
        readings = { s -> if (s < 0f) Readings(bass = 0.55f, treble = 0.34f, width = 0.20f) else Readings(bass = 0.3f, treble = 0.2f, width = 0.20f) },
        shape = { s, bands ->
            val strong = if (s < 0f) 1f else 0.35f
            if (lowVoice) { bands[3] = maxOf(bands[3], 0.72f * strong); bands[4] = maxOf(bands[4], 0.66f * strong) }
            if (highVoice) { bands[34] = maxOf(bands[34], 0.6f * strong); bands[35] = maxOf(bands[35], 0.56f * strong) }
        },
        checkpoints = listOf(0.18f, 0.65f),
    )

    /** The cue of the drawing with this catalogue name, or null. */
    fun of(name: String): Cue? = all.firstOrNull { it.name == name }
}

/**
 * Builds the frames of one cue at 60 Hz: frame j shows t = j / 60 seconds.
 *
 * The first second is still. A bed of bands then fades in over 0.6 s and holds. Each hit is
 * delivered once, as an event, on the first frame at or after its time, and keeps its own
 * timestamp. An accent also raises the bands at its register for 90 ms.
 *
 * [mirrored] turns the band axis round and runs the trace the other way. [events] false keeps
 * the band bumps and sends no event, and [bumps] false sends the events without the bumps, so
 * the two routes can be told apart.
 */
internal class CueFrames(
    private val cue: Cue,
    private val mirrored: Boolean = false,
    private val events: Boolean = true,
    private val bumps: Boolean = true,
) {
    private val bands = InjectedFrames.BANDS
    private val peaks = FloatArray(bands)
    private val delivered = BooleanArray(cue.hits.size)
    private var transientSequence = 0L
    private var structureSequence = 0L
    private var lastStep = -1

    /** Seconds of frame [step] from H. */
    fun fromKey(step: Int): Float = (step - cue.keyFrame) / 60f

    private fun hitMicros(hit: Hit): Long = ((cue.keyFrame / 60.0 + hit.at) * 1_000_000.0).roundToLong()

    /** The frame for [step]. Steps must come in order, from 0. */
    fun frame(step: Int): SpectrumFrame {
        require(step == lastStep + 1) { "frames come in order: $step after $lastStep" }
        lastStep = step
        val pts = step * 1_000_000L / 60L
        val t = step / 60f
        val s = fromKey(step)
        val fade = sat((t - 1f) / 0.6f) * cue.amplitude

        // The bed, the drawing's own shape, then the accent bumps.
        val values = FloatArray(bands)
        val lobes = cue.lobes(s)
        for (i in 0 until bands) {
            val x = (i + 0.5f) / bands
            var b = 0.026f
            for (lobe in lobes) b += lobe.a * gauss(x - lobe.m, lobe.w)
            values[i] = b.coerceAtMost(0.85f)
        }
        cue.shape?.invoke(s, values)
        if (bumps) for (hit in cue.hits) {
            val at = hitMicros(hit)
            if (pts < at || pts >= at + 90_000L) continue
            val register = when (hit.kind) {
                AudioEventKind.LowTransient -> 0.07f
                AudioEventKind.BodyTransient -> 0.36f
                AudioEventKind.HighTransient -> 0.80f
                else -> continue
            }
            for (i in 0 until bands) values[i] += 0.3f * hit.strength * gauss((i + 0.5f) / bands - register, 0.04f)
        }
        for (i in 0 until bands) values[i] = (values[i] * fade).coerceIn(0f, 0.85f)
        if (mirrored) values.reverse()
        // Peaks hold the highest recent value and fall at 0.6 a second, as an analyser's would.
        for (i in 0 until bands) peaks[i] = maxOf(values[i], peaks[i] - 0.6f / 60f)

        val r = cue.readings(s)
        val energy = r.energy * fade
        val slow = r.slow * fade
        val (left, right) = trace(t, fade)
        val scope = FloatArray(left.size) { (left[it] + right[it]) * 0.5f }

        val pulse = cue.bpm > 0f && t >= 1f
        val beatPhase = if (pulse) (t * cue.bpm / 60f) % 1f else 0f
        val rhythm = if (!pulse) null else RhythmEstimate(
            ptsMicros = pts, availableMicros = pts, validUntilMicros = pts + 2_000_000L,
            revision = 1L, bpm = cue.bpm, tempoSupport = 0.9f, beatSupport = 0.9f, usable = true,
            beatPhase = beatPhase, alternativeBpm = 0f, alternativeSupport = 0f,
        )
        val frameBands = values.copyOf()
        return SpectrumFrame(
            ptsMicros = pts,
            bands = frameBands,
            peaks = peaks.copyOf(),
            scope = scope,
            level = energy,
            bass = r.bass * fade,
            mid = r.mid * fade,
            treble = r.treble * fade,
            beat = 0f,
            pulse = 0f,
            density = 0.4f * fade,
            mood = 0.45f * fade,
            loudLong = slow,
            trend = if (slow > 1e-4f) energy / slow else 1f,
            bpm = if (pulse) cue.bpm else 0f,
            beatConfidence = if (pulse) 0.9f else 0f,
            beatPhase = beatPhase,
            beatInSeconds = if (pulse) (1f - beatPhase) * 60f / cue.bpm else -1f,
            centroid = 0.35f * fade,
            flatness = 0.3f * fade,
            width = r.width * fade,
            scopeLeft = left,
            scopeRight = right,
            generation = Generation.Initial,
            hasTimestamp = true,
            power = InjectedFrames.powerOf(frameBands),
            events = delivery(pts),
            rhythm = rhythm,
        )
    }

    /** A sum of 3 and 7 cycles across the window, its phase moving with time; the right trace differs a little. */
    private fun trace(t: Float, fade: Float): Pair<FloatArray, FloatArray> {
        val n = InjectedFrames.SCOPE
        val way = if (mirrored) -1f else 1f
        val phase = way * 2f * PI.toFloat() * 0.35f * t
        val tau = 2f * PI.toFloat()
        val left = FloatArray(n) {
            fade * (0.43f * sin(tau * 3f * it / n + phase) + 0.18f * sin(tau * 7f * it / n + 1.6f * phase))
        }
        val right = FloatArray(n) {
            fade * 0.97f * (0.43f * sin(tau * 3f * it / n + phase + 0.2f) + 0.18f * sin(tau * 7f * it / n + 1.6f * phase + 0.35f))
        }
        return left to right
    }

    /** The events whose time has come and that were not delivered yet. Empty when [events] is false. */
    private fun delivery(pts: Long): AudioEventDelivery {
        val out = ArrayList<DeliveredAudioEvent>()
        if (events) for ((index, hit) in cue.hits.withIndex()) {
            val at = hitMicros(hit)
            if (delivered[index] || pts < at) continue
            delivered[index] = true
            val structural = hit.kind == AudioEventKind.Drop || hit.kind == AudioEventKind.Breakdown ||
                hit.kind == AudioEventKind.SectionBoundary
            val source = if (structural) AudioEventSource.LiveStructure else AudioEventSource.LiveTransient
            val sequence = if (structural) ++structureSequence else ++transientSequence
            out += DeliveredAudioEvent(
                AudioEvent(
                    Generation.Initial, 0L, sequence,
                    AudioDetection(hit.kind, at, pts, hit.strength, 1f, 0.5f),
                    source,
                ),
                0L,
            )
        }
        return AudioEventDelivery(Generation.Initial, 0L, pts, out.toTypedArray())
    }

    private fun gauss(d: Float, w: Float): Float = exp(-0.5f * (d / w) * (d / w))
}
