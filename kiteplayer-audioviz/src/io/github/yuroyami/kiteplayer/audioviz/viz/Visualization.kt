package io.github.yuroyami.kiteplayer.audioviz.viz

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.audioviz.AudioVizAuthoringApi
import io.github.yuroyami.kiteplayer.audioviz.AudioEventKind
import io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.UpcomingAudioEvent
import io.github.yuroyami.kiteplayer.audioviz.viz.ground.Detail
import io.github.yuroyami.kiteplayer.audioviz.viz.ground.Ground
import io.github.yuroyami.kiteplayer.audioviz.viz.motion.Genes
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.WarpSpec
import kotlin.math.log2
import kotlin.math.pow

/**
 * How busy a drawing is, so something choosing for the listener can match it to the music.
 *
 * A slow cloud under a drum solo looks broken, and a strobe under a piano ballad looks rude.
 */
public enum class VizEnergy {
    /** Slow, soft, few edges. Right for an intro or a breakdown. */
    Calm,

    /** The everyday middle. Right for most of most songs. */
    Mid,

    /** Fast, hard, bright. Right for a chorus or a drop. */
    High,
}

/**
 * Feedback settings for calm music and for lively music, blended between as the mood moves.
 *
 * A fixed trail makes a drawing look the same through a whole album. Long soft
 * echoes suit a quiet passage and read as smeared mush under a drum break, and the short hard
 * echoes that suit the drum break look lifeless under the quiet passage. So both are declared
 * and the surface picks the mixture.
 *
 * The one rule of the feedback loop still applies at both ends: whatever comes back must total
 * less than one, or the picture multiplies itself and the screen is white inside a second.
 */
@AudioVizAuthoringApi
public class MoodSpec(
    public val calmTrail: Float,
    public val livelyTrail: Float,
    public val calmZoom: Float = 1f,
    public val livelyZoom: Float = 1f,
    public val calmSpin: Float = 0f,
    public val livelySpin: Float = 0f,
    /** How much of the trail's budget goes to the wide, faint copies. */
    public val calmBloomShare: Float = 0.4f,
    public val livelyBloomShare: Float = 0.4f,
    /** How hard the per-pixel warp bends the returning frame. */
    public val calmWarp: Float = 0f,
    public val livelyWarp: Float = 0f,
    /** How far the echoes stream each second, across and down, as shares of the screen. */
    public val calmDriftX: Float = 0f,
    public val livelyDriftX: Float = 0f,
    public val calmDriftY: Float = 0f,
    public val livelyDriftY: Float = 0f,
) {
    public fun trail(mood: Float): Float = mix(calmTrail, livelyTrail, mood).coerceIn(0f, 0.995f)

    public fun zoom(mood: Float): Float = mix(calmZoom, livelyZoom, mood)

    public fun spin(mood: Float): Float = mix(calmSpin, livelySpin, mood)

    public fun bloomShare(mood: Float): Float = mix(calmBloomShare, livelyBloomShare, mood)

    public fun warp(mood: Float): Float = mix(calmWarp, livelyWarp, mood)

    public fun driftX(mood: Float): Float = mix(calmDriftX, livelyDriftX, mood)

    public fun driftY(mood: Float): Float = mix(calmDriftY, livelyDriftY, mood)

    private fun mix(calm: Float, lively: Float, mood: Float): Float =
        calm + (lively - calm) * mood.coerceIn(0f, 1f)
}

/**
 * How the last frame comes back this frame: zoomed ([zoomX], [zoomY] per sixtieth of a second),
 * turned ([spin], radians a second) about a centre that can move, and drifted (shares of the
 * screen a second). [copy] adds a second, fainter, turned or mirrored copy.
 */
@AudioVizAuthoringApi
public class EchoFrame(
    public val zoomX: Float = 1f,
    public val zoomY: Float = zoomX,
    public val spin: Float = 0f,
    public val driftX: Float = 0f,
    public val driftY: Float = 0f,
    public val centreX: Float = 0.5f,
    public val centreY: Float = 0.5f,
    public val copy: EchoCopy? = null,
)

/**
 * A second copy of the last frame, scaled by [zoom], turned by [angle] radians and mirrored.
 * [share] is taken out of the trail, so what comes back still totals less than one.
 */
@AudioVizAuthoringApi
public class EchoCopy(
    public val zoom: Float = 1f,
    public val angle: Float = 0f,
    public val mirrorX: Boolean = false,
    public val mirrorY: Boolean = false,
    public val share: Float = 0.3f,
)

/** How the echo layer is laid over the ground: covering it, or adding its light to it. */
@AudioVizAuthoringApi
public enum class EchoBlend { Over, Add }

/**
 * How much light a picture gives at this level, from a floor in silence to all of it when loud.
 *
 * Every drawing's brightness follows this shared contract.
 *
 * The curve is not straight. Straight, a calm pad reading 0.10 was drawn at 0.15 of full light,
 * which put several drawings under the level a viewer can see at all: quieter has to mean quieter,
 * not invisible. The power of 0.6 lifts that pad to 0.25 and still leaves a clear fall from loud to
 * quiet, 0.61 against 0.47 across 12 dB, while silence keeps the floor. *Judgement.*
 */
internal fun lightFor(energy: Float): Float =
    0.06f + 0.94f * energy.coerceIn(0f, 1f).pow(0.6f)

/**
 * Everything a drawing needs to know about this instant.
 *
 * Two clocks live here on purpose. [timeSeconds] is the wall clock and never stops. [musicTime]
 * only moves while there is something to listen to, so anything driven by it stands still in a
 * silence instead of drifting on alone. [stepSeconds] is the frame's share of that: the seconds
 * to move a camera or a path by, and zero while the player is paused or the audio is silent.
 */
@AudioVizAuthoringApi
public class VizRenderState(
    /** The analysed audio, already lined up with what is audible. */
    public val frame: SpectrumFrame,
    /** Seconds since this visualiser started. Use it for anything that must never stop. */
    public val timeSeconds: Float,
    /**
     * Seconds since the surface's previous step. Move particles by this, not by a fixed step. It is 0
     * when the surface draws the same step again, so no stretch of time is counted twice.
     */
    public val deltaSeconds: Float,
    public val palette: VizPalette,
    /**
     * Seconds of music, not of clock: it advances with how much is playing. Prefer this for
     * anything whose speed should belong to the song.
     */
    public val musicTime: Float = timeSeconds,
    /** The queued audio that has been analysed but not yet heard, when a player supplies one. */
    public val future: VizFuture? = null,
) {
    /**
     * How much of the picture's own movement to keep, 0 to 1.
     *
     * The surface sets it. It is 1 ordinarily and small under a reduced-motion setting, where it
     * damps the camera's punch, shake and cuts, the trail's swim and the size of a flash, while
     * leaving the spectrum, the colours and the shapes alone.
     */
    public var motionScale: Float = 1f
        internal set

    /**
     * How much of the light the picture may give this frame, 0 to 1.
     *
     * The surface sets it from the flash guard. It is 1 nearly always, and less for the frames
     * where giving the light a drawing asked for would be the fourth flash of a second. Every
     * drawing's brightness follows it, through `lift`, so the guard works on what the drawings
     * draw rather than on a guess at the finished frame.
     */
    public var lightScale: Float = 1f
        internal set

    /**
     * The surface's clock as a Double, which keeps counting exactly where a Float [timeSeconds] stops.
     * A Float clock stops adding one frame to itself after about 36 hours at 144 Hz. Compare this,
     * not [timeSeconds], to tell one display step from the next.
     */
    internal var instant: Double = timeSeconds.toDouble()

    /**
     * The share of each spawned pool's cap the surface allows this frame, 1 unless its governor has
     * given up [VizQualityStep.BoundedPool]. A layered drawing's kit applies it to its pools.
     */
    internal var poolShare: Float = 1f

    /**
     * Seconds the echo layer's replay covers: [deltaSeconds], or more for an echo layer that was
     * not drawn on the frames before, as an outgoing drawing at half rate is not (#682).
     */
    internal var echoSeconds: Float = deltaSeconds

    /**
     * Seconds of audible time this frame, for anything that travels: [deltaSeconds] while there is
     * something to hear, zero while the player is paused or the audio is silent. Springs and fades
     * keep settling on [deltaSeconds]; a camera, a ground or a scrolling field moves by this.
     */
    public val stepSeconds: Float get() = deltaSeconds * frame.audible

    /** Calm at 0, lively at 1. */
    public val mood: Float get() = frame.mood

    /** The other way round, because half the uses want it that way. */
    public val calm: Float get() = 1f - frame.mood

    /** How loud this moment is for this song, 0 to 1. */
    public val energy: Float get() = frame.energy

    /**
     * How hard the music is pushing: loud for this song AND busy.
     *
     * Use this for speed. [energy] alone is not enough, because it is measured against the song's
     * own range, so the loudest moment of a lullaby scores the same as the loudest moment of a
     * drum track. That is right for deciding how big to draw something, and wrong for deciding
     * how fast to fly: it would send the camera hurtling through a ballad. Mixing in [mood], which
     * knows how often things are happening, keeps a calm song calm while still letting it breathe.
     *
     * It is zero while nothing is audible. A paused player keeps its levels and its mood on
     * screen, and a song's silent opening carries the section's mood, so the parts alone would
     * keep pushing; the music pushes only while it is heard.
     */
    public val drive: Float get() = frame.audible * (0.30f * frame.energy + 0.35f * frame.mood +
        0.20f * frame.density + 0.15f * frame.kickPulse).coerceIn(0f, 1f)

    /** Weight and attack are separate from section mood: a kick moves the picture NOW. */
    public val bassMotion: Float get() = (0.68f * frame.bassRel + 0.32f * frame.kickPulse).coerceIn(0f, 1f)

    /** Sustained voices/instruments bend surfaces instead of triggering a drum flash. */
    public val body: Float get() = (0.7f * frame.midRel + 0.3f * frame.loudShort).coerceIn(0f, 1f)

    /** Fine detail follows high frequencies and short cymbal envelopes. */
    public val air: Float get() = (0.65f * frame.trebleRel + 0.35f * frame.hatPulse).coerceIn(0f, 1f)

    /** Texture density, independent of how loud the track was mastered. */
    public val texture: Float get() = (0.35f * frame.density + 0.35f * frame.flatness +
        0.20f * frame.energy + 0.10f * frame.width).coerceIn(0f, 1f)

    /** Audible presence; quiet sustained music should still occupy a scene. */
    public val presence: Float get() = ((frame.level - 0.08f) / 0.32f).coerceIn(0f, 1f)

    /**
     * A speed, scaled by how lively the music is.
     *
     * This is the most important line in the library. How fast something moves is the strongest
     * signal a viewer has for how busy the music is, so a rate that ignores the music makes a ballad and a drum track look alike
     * however carefully the sizes are mapped. A slow idle drift keeps silence alive; short
     * energy and kick envelopes respond immediately while section mood changes more gradually.
     */
    public fun paced(base: Float): Float = base * frame.motionRate

    /**
     * Continuous features [seconds] from now, or null when unavailable. For a future hit and its
     * strength, use [VizFuture.nextEvent]; feature-window times are separate from event times.
     */
    public fun ahead(seconds: Float): SpectrumFrame? = future?.at(seconds)

    /** Seconds until the next onset that is already in the queue, or -1 when it is not known. */
    public val nextOnsetIn: Float get() = future?.nextOnsetSeconds ?: -1f

    /**
     * How close the next onset is, 1 right on it and 0 further away than [window].
     *
     * A drawing that swells over this is already moving when the beat arrives, the way a dancer
     * is. Falls back to the beat the tempo tracker predicts when no queue is attached, and to
     * nothing at all when there is no tempo either.
     */
    public fun anticipation(window: Float = 0.15f): Float {
        val queued = nextOnsetIn
        val seconds = if (queued >= 0f) queued else frame.beatInSeconds
        if (seconds < 0f || seconds > window) return 0f
        return 1f - seconds / window
    }

    /**
     * The value that [fraction] of this frame's bars sit below.
     *
     * A rank inside one frame makes a quiet passage as busy as a loud one. Compare a bar's height
     * with a fixed level instead: heights already share one gain, so a level means the same thing
     * in every song.
     */
    @Suppress("DEPRECATION")
    @Deprecated("A rank inside one frame hides how loud the music is. Compare the height with a fixed level.")
    public fun percentile(fraction: Float): Float = frame.bandPercentile(fraction)
}

/** A window onto audio that has been analysed but not yet played. */
@AudioVizAuthoringApi
public interface VizFuture {
    /** The frame [secondsAhead] from what is audible now, or null when the queue is too short. */
    public fun at(secondsAhead: Float): SpectrumFrame?

    /** Seconds until the next queued onset, or -1 when there is none in the queue. */
    public val nextOnsetSeconds: Float

    /** An already detected future event, or null when this provider has no event lookahead. */
    public fun nextEvent(kind: AudioEventKind): UpcomingAudioEvent? = null
}

/**
 * One drawing.
 *
 * Instances hold their own state, so a visualisation with particles or trails keeps them between
 * frames and clears them in [reset]. Create one per use rather than sharing.
 *
 * [draw] is declared on [DrawScope] so a body reads like ordinary canvas code. Call it as
 * `with(visualization) { draw(state) }` from inside a canvas.
 */
public interface Visualization {

    public val name: String

    /** How busy this drawing is, so something choosing for the listener can match it to the music. */
    public val bucket: VizEnergy get() = VizEnergy.Mid

    /** Different settings for calm and lively music. Overrides [trail], [feedbackZoom], [feedbackSpin]. */
    public val moodSpec: MoodSpec? get() = null

    /**
     * How the previous frame is bent on its way back, per pixel.
     *
     * Null keeps the plain behaviour: the frame returns scaled and turned, which is all a whole
     * picture can be put through in one go. A [WarpSpec] lets every pixel work out where it came
     * from separately, which is what turns the feedback loop from an echo into a shape.
     *
     * Declare it as a property rather than a getter. The shader behind it is compiled once and
     * kept, and a getter would build a new one sixty times a second.
     */
    public val warp: WarpSpec? get() = null

    /**
     * How much of the previous frame survives, 0 to just under 1.
     *
     * Zero clears the canvas every frame. Higher values leave the last frame faintly behind, which
     * is what turns a moving dot into a streak. Above about 0.95 the picture never fully clears.
     */
    public val trail: Float get() = moodSpec?.trail(0.5f) ?: 0f

    /**
     * How much the surviving frame grows before the new one is drawn on top. 1 leaves it alone.
     *
     * This is the difference between a smear and a trip. A frame that comes back slightly larger
     * every time turns every mark into a tunnel rushing at the viewer, because the mark's own echo
     * keeps expanding behind it. Below 1 the echoes fall inward instead, which reads as being
     * pulled down a drain. Small numbers go a long way: 1.02 is already strong.
     */
    public val feedbackZoom: Float get() = moodSpec?.zoom(0.5f) ?: 1f

    /** Radians per second the surviving frame turns by. Echoes spiral instead of expanding straight. */
    public val feedbackSpin: Float get() = moodSpec?.spin(0.5f) ?: 0f

    /**
     * Extra copies of the surviving frame at slightly different sizes, which reads as light bleed.
     *
     * A real blur means sampling every pixel's neighbours. Drawing the same frame two or three
     * times, each a little larger and fainter, costs three blits instead and looks close enough
     * once it is moving. Zero is off.
     */
    public val bloom: Int get() = 0

    /** The trail for this mood. The surface calls this rather than reading [trail]. */
    public fun trailAt(mood: Float): Float = moodSpec?.trail(mood) ?: trail

    /**
     * How long the trail takes to fade to half, in seconds, for this mood.
     *
     * A drawing declares its trail as the share of the picture that survives one sixtieth of a
     * second, which is how it was authored. This is the same number as a time, which is what the
     * surface fades by, so a drawing fades at the same rate on any refresh rate. Most drawings sit
     * between 50 and 250 ms; the ones built to look like a long exposure sit above that on purpose.
     */
    public fun trailHalfLifeAt(mood: Float): Float {
        val share = trailAt(mood).coerceIn(0f, 0.995f)
        if (share <= 0f) return 0f
        return (-1.0 / (60.0 * log2(share.toDouble()))).toFloat()
    }

    /** The feedback zoom for this mood. */
    public fun feedbackZoomAt(mood: Float): Float = moodSpec?.zoom(mood) ?: feedbackZoom

    /** The feedback spin for this mood. */
    public fun feedbackSpinAt(mood: Float): Float = moodSpec?.spin(mood) ?: feedbackSpin

    /** How much of the trail's budget the wide copies take, for this mood. */
    public fun bloomShareAt(mood: Float): Float = moodSpec?.bloomShare(mood) ?: 0.4f

    /**
     * The finishing pass over this drawing: glow around bright parts, darker corners, a little
     * grain. Drawings that already glow through the feedback loop get a gentler version, so the two
     * do not stack up into a haze.
     */
    public val post: PostSpec get() = when {
        bloom > 0 && bucket == VizEnergy.Calm -> PostSpec.SoftCalm
        bloom > 0 -> PostSpec.Soft
        bucket == VizEnergy.Calm -> PostSpec.DefaultCalm
        else -> PostSpec.Default
    }

    /** Settings a person may change while it runs. Most drawings have none. */
    public val params: List<VizParam> get() = emptyList()

    /**
     * What this drawing does with the audio, in a form a test and a menu can read.
     *
     * Every built-in drawing declares one. Null means a drawing has declared nothing, which is
     * allowed for a drawing from outside this library and leaves it out of the mapping tests.
     */
    public val mapping: VizMapping? get() = null

    /** A live field drawn under everything else. Null keeps the plain background colour. */
    public val ground: Ground? get() = null

    /** A fine moving texture added over everything, the smallest of the three scales. Null for none. */
    public val detail: Detail? get() = null

    /** True for drawings that paint every pixel themselves, such as the full-screen shaders. */
    public val paintsWholeScreen: Boolean get() = false

    /** How the echo layer is laid over the ground. */
    public val echoBlend: EchoBlend get() = EchoBlend.Over

    /**
     * How the last frame comes back this frame. The default reads the zoom, spin and drift for the
     * mood, and settles all three towards neutral as the music goes quiet.
     *
     * The mood alone does not settle them. It reads 0 in a silence, which gives a drawing its calm
     * zoom rather than none, and a trail that swims at the same rate with nothing playing is the
     * clearest way for a drawing to look like a screen saver. A paused player or a silence holds
     * the trail still.
     */
    public fun echo(state: VizRenderState): EchoFrame {
        val mood = state.frame.mood
        val pace = (0.08f + 1.6f * state.frame.energy).coerceIn(0f, 1f) * state.motionScale * state.frame.audible
        return EchoFrame(
            zoomX = 1f + (feedbackZoomAt(mood) - 1f) * pace,
            spin = feedbackSpinAt(mood) * pace,
            driftX = (moodSpec?.driftX(mood) ?: 0f) * pace,
            driftY = (moodSpec?.driftY(mood) ?: 0f) * pace,
        )
    }

    /** Where this drawing's actors are on screen, as shares. The first is the main one. */
    public val anchors: List<Anchor> get() = emptyList()

    /** The parts of the recipe the song changes. Null for a drawing with none. */
    public val genes: Genes? get() = null

    /** The form on screen and the count of its changes, or null for a drawing with no named forms. */
    public val forms: FormReadout? get() = null

    /** Drawn after the echo layer, straight on the canvas, for things that must stay sharp. */
    public fun DrawScope.drawFront(state: VizRenderState) {}

    /**
     * The echo layer as it stood a frame ago, handed over just before [draw], or null when there is no
     * echo buffer yet. Most drawings ignore it; one that breaks the picture apart cuts its pieces from it.
     */
    public fun onPreviousFrame(picture: ImageBitmap?) {}

    /**
     * The ways this drawing can arrive. The director picks among these and what suits the music. A
     * drawing with no trail has no echoes to inherit, so the hand-off is only on offer to drawings
     * that feed their frames back.
     */
    public val transitions: List<VizTransition>
        get() = if (moodSpec != null || trail > 0f || warp != null) VizTransition.entries else WITHOUT_ECHOES

    /** Drops any carried state. Called when this drawing is shown. */
    public fun reset() {}

    public fun DrawScope.draw(state: VizRenderState)
}

private val WITHOUT_ECHOES: List<VizTransition> = VizTransition.entries - VizTransition.WarpHandoff

/**
 * Resets a drawing and what its warp keeps between frames, so a drawing shown a second time starts
 * the way it did the first time rather than from the music it last heard.
 */
internal fun Visualization.restart() {
    reset()
    warp?.restart()
}

/** Whether it echoes at all, in a calm song or a loud one. */
internal val Visualization.hasTrail: Boolean get() = trailAt(0f) > 0f || trailAt(0.5f) > 0f || trailAt(1f) > 0f

/** Whether the governor can make a frame of it cheaper: see [VizQualityStep]. */
internal val Visualization.simplifies: Boolean
    get() = post.bloom > 0f || hasTrail || mapping?.quality?.contains(VizQualityControl.BoundedPool) == true
