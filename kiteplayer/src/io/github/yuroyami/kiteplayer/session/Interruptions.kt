package io.github.yuroyami.kiteplayer.session

/**
 * What to do when something takes the right to make sound away.
 *
 * A call arrives, another app starts playing, the headphones come out. Each platform reports these
 * differently and each one expects a player to react. This is the one set of choices behind all of
 * them; the platform guard maps its own signals onto [InterruptionEvent] and follows what is here.
 */
public class InterruptionPolicy(
    /** Pause when the sound is gone for good, for example another app took over playback. */
    public val pauseOnLoss: Boolean = true,
    /**
     * On a short loss that allows quiet playback, duck by [duckVolume] instead of pausing. Android
     * reads it. Apple platforms duck in the system and give the ducked app no notice, so they
     * ignore it, and [duckVolume] too.
     */
    public val duckOnTransient: Boolean = true,
    /**
     * The share of the listener's volume that plays while ducked: 0.2 plays at a fifth of it. A
     * duck only ever lowers the sound, and the listener's own volume setting is left alone.
     * Android reads it; Apple platforms duck to a level of their own.
     */
    public val duckVolume: Float = 0.2f,
    /** Play again after a short loss ends, but only when this policy was the one that paused. */
    public val resumeAfterTransient: Boolean = true,
    /** Pause when the route stops being audible: wired headphones out, Bluetooth gone. */
    public val pauseWhenBecomingNoisy: Boolean = true,
    /**
     * The kind of audio focus to ask for (#451): [AudioFocusKind.Permanent] for music and films,
     * or a transient kind for a short sound, such as a voice message or a notification, so the
     * music it interrupts resumes after it. Android reads it; the other platforms have no such
     * request and ignore it.
     *
     * A permanent request also accepts delayed focus. Asked during a phone call, Android answers
     * "later" rather than refusing, and the player then waits, paused, and starts when the call
     * ends and the focus arrives, unless something paused, played or opened in between. A
     * transient request is refused during a call, and the player pauses, because a short sound
     * that could not play now has no reason to play after it.
     */
    public val focus: AudioFocusKind = AudioFocusKind.Permanent,
) {
    init {
        require(duckVolume.isFinite() && duckVolume in 0f..1f) {
            "duckVolume must be between 0 and 1, was $duckVolume"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is InterruptionPolicy) return false
        return pauseOnLoss == other.pauseOnLoss &&
            duckOnTransient == other.duckOnTransient &&
            duckVolume.compareTo(other.duckVolume) == 0 &&
            resumeAfterTransient == other.resumeAfterTransient &&
            pauseWhenBecomingNoisy == other.pauseWhenBecomingNoisy &&
            focus == other.focus
    }

    override fun hashCode(): Int {
        var result = pauseOnLoss.hashCode()
        result = 31 * result + duckOnTransient.hashCode()
        result = 31 * result + duckVolume.hashCode()
        result = 31 * result + resumeAfterTransient.hashCode()
        result = 31 * result + pauseWhenBecomingNoisy.hashCode()
        result = 31 * result + focus.hashCode()
        return result
    }

    override fun toString(): String =
        "InterruptionPolicy(pauseOnLoss=$pauseOnLoss, duckOnTransient=$duckOnTransient, " +
            "duckVolume=$duckVolume, resumeAfterTransient=$resumeAfterTransient, " +
            "pauseWhenBecomingNoisy=$pauseWhenBecomingNoisy, focus=$focus)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        pauseOnLoss: Boolean = this.pauseOnLoss,
        duckOnTransient: Boolean = this.duckOnTransient,
        duckVolume: Float = this.duckVolume,
        resumeAfterTransient: Boolean = this.resumeAfterTransient,
        pauseWhenBecomingNoisy: Boolean = this.pauseWhenBecomingNoisy,
        focus: AudioFocusKind = this.focus,
    ): InterruptionPolicy = InterruptionPolicy(
        pauseOnLoss = pauseOnLoss,
        duckOnTransient = duckOnTransient,
        duckVolume = duckVolume,
        resumeAfterTransient = resumeAfterTransient,
        pauseWhenBecomingNoisy = pauseWhenBecomingNoisy,
        focus = focus,
    )
}

/** How long a player asks to hold the right to make sound for. See [InterruptionPolicy.focus]. */
public enum class AudioFocusKind {
    /** Until it is done, as music and films ask: Android's `AUDIOFOCUS_GAIN`. */
    Permanent,

    /** For a short while, after which the app it interrupted resumes: `AUDIOFOCUS_GAIN_TRANSIENT`. */
    Transient,

    /**
     * For a short while, and the app it interrupted may keep playing quietly under it:
     * `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`, as a navigation prompt asks.
     */
    TransientMayDuck,
}

/** What the platform said happened to the right to make sound. */
public enum class InterruptionEvent {
    /** Gone for good. Nothing resumes by itself after this. */
    Lost,

    /** Gone for a moment, and quiet playback is not allowed through it. */
    LostTransient,

    /** Gone for a moment, and quiet playback is allowed through it. */
    LostTransientCanDuck,

    /** It is ours again. */
    Gained,

    /** The route stopped being audible: headphones out, Bluetooth gone. */
    BecameNoisy,
}

/** What a guard should do to the transport. */
internal enum class SessionTransport { None, Pause, Resume }

/**
 * One answer, with the two halves apart on purpose.
 *
 * A single action cannot say "pause and give the volume back", which is exactly what a permanent
 * loss arriving while ducked has to do. Leaving the duck in force there would hand the listener a
 * quiet player the next time they pressed play, with nothing on screen to explain it.
 */
internal data class InterruptionDecision(
    val transport: SessionTransport,
    /** Whether the guard's volume duck should be in force once this event is handled. */
    val ducked: Boolean,
)

/**
 * The pure part of interruption handling: an event in, a decision out.
 *
 * It remembers whether it was the one that paused or ducked, so a regained focus never resumes
 * something the listener paused themselves. No platform types, so every branch is testable on any
 * target.
 */
internal class InterruptionMachine(private val policy: InterruptionPolicy) {
    private var pausedByPolicy = false
    private var ducked = false

    /** Whether the policy paused and plays again when the sound comes back. */
    val waitsToResume: Boolean get() = pausedByPolicy

    /** Forgets that pause, so nothing plays again. Says whether there was one. */
    fun forgetPause(): Boolean = pausedByPolicy.also { pausedByPolicy = false }

    fun on(event: InterruptionEvent, playing: Boolean): InterruptionDecision = when (event) {
        // A permanent loss never resumes: the platform gave the sound to somebody else for good.
        InterruptionEvent.Lost -> decide(
            pause = policy.pauseOnLoss && playing,
            resumable = false,
            ducked = false,
        )
        InterruptionEvent.LostTransient -> decideShort(playing)
        InterruptionEvent.LostTransientCanDuck ->
            if (policy.duckOnTransient) {
                // Set for a paused player too: the listener may press play while the prompt speaks,
                // and the gain ends it either way (#1480).
                ducked = true
                InterruptionDecision(SessionTransport.None, ducked)
            } else {
                decideShort(playing)
            }
        InterruptionEvent.Gained -> {
            val resume = pausedByPolicy
            pausedByPolicy = false
            ducked = false
            InterruptionDecision(if (resume) SessionTransport.Resume else SessionTransport.None, false)
        }
        // Pulling the plug is a deliberate act, so plugging back in does not start the sound again.
        InterruptionEvent.BecameNoisy -> decide(
            pause = policy.pauseWhenBecomingNoisy && playing,
            resumable = false,
            ducked = false,
        )
    }

    /**
     * The platform answered a request for the sound with "later" (#451), as Android does during a
     * phone call: no sound now, and a [InterruptionEvent.Gained] when it arrives. So a player that
     * meant to play pauses, and that gain starts it again, whatever [InterruptionPolicy.resumeAfterTransient]
     * says, because the listener asked to play and has not yet heard anything.
     */
    fun onDelayed(playing: Boolean): InterruptionDecision = decide(pause = playing, resumable = true, ducked = false)

    /**
     * A short loss. One that begins while another lasts finds a player the policy has paused
     * already, so it keeps the memory of that pause, and the last gain plays again (#1480).
     */
    private fun decideShort(playing: Boolean): InterruptionDecision {
        val pausedBefore = pausedByPolicy
        return decide(pause = playing, resumable = policy.resumeAfterTransient, ducked = false).also {
            if (!playing) pausedByPolicy = pausedBefore
        }
    }

    private fun decide(pause: Boolean, resumable: Boolean, ducked: Boolean): InterruptionDecision {
        this.ducked = ducked
        pausedByPolicy = pause && resumable
        return InterruptionDecision(if (pause) SessionTransport.Pause else SessionTransport.None, ducked)
    }
}
