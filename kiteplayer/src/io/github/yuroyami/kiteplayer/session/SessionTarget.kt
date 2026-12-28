package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PauseReason
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.TrackKind

/**
 * The small part of a player a session guard actually touches.
 *
 * It exists so the deciding and the doing can be tested without a real player, a real device or a
 * real platform. [PlayerSessionTarget] is the only implementation that ships.
 */
internal interface SessionTarget {
    val playing: Boolean

    /** A count that moves with every play, pause, stop, open and queue move a caller makes. */
    val transportMark: Long
    val videoEnabled: Boolean

    /**
     * Whether the item plays a picture, which the background policy parks (#834). Embedded cover art
     * is selected as the video track of a song, and it is no picture to park (#1023).
     */
    val hasPicture: Boolean
    fun play()

    /** Pauses for [reason]. [resumes] says that the guard plays again by itself later (#1758). */
    fun pause(reason: PauseReason, resumes: Boolean)

    /** The guard that paused gave up its later play, so the player stays paused for [reason]. */
    fun staysPaused(reason: PauseReason)
    /** The duck multiplier on top of the volume. 1 is no duck. */
    fun setDuckLevel(level: Float)
    fun setVideoEnabled(enabled: Boolean)
}

/**
 * Play and pause for a press from outside the application: the lock screen, a headset, a car, the
 * system. Such a press can arrive after the player closed, when both calls throw, so it is dropped.
 */
internal fun KitePlayer.playFromRemote() {
    reportViewerAct()
    val _ = runCatching { play() }
}

internal fun KitePlayer.pauseFromRemote() {
    val _ = runCatching { pause(PauseReason.Remote) }
}

/** Whether the item plays a picture, and not only a cover. See [SessionTarget.hasPicture]. */
internal val PlayerSnapshot.playsPicture: Boolean
    get() = tracks.selectedTrack(TrackKind.Video)?.isCoverArt == false

/**
 * Whether the player is silent for a moment at a marker or between two rounds, and goes on by itself (#1763). For
 * another app, for headphones and for the processor that is playback, and not a pause.
 */
internal val PlayerSnapshot.waitsToGoOn: Boolean
    get() = resumesByItself && (pauseReason == PauseReason.Marker || pauseReason == PauseReason.LoopRounds)

/**
 * The status that decides who holds the sound: an item that starts again by itself has not ended, and neither has one
 * that a call paused in the silence before it does. A sound given back during the call would never come back.
 */
internal val PlayerSnapshot.statusForFocus: PlaybackStatus
    get() = if (status == PlaybackStatus.Ended && resumesByItself) PlaybackStatus.Paused else status

internal class PlayerSessionTarget(private val player: KitePlayer) : SessionTarget {
    // Buffering and a queue's next open count: the engine starts the sound by itself once data
    // arrives, so a guard that waited for Playing let it start over a call (#226).
    override val playing: Boolean get() = player.state.value.let { it.playRequested || it.waitsToGoOn }
    override val transportMark: Long get() = player.transportMark
    override val videoEnabled: Boolean get() = player.state.value.videoEnabled
    override val hasPicture: Boolean
        get() = player.state.value.playsPicture
    override fun play() {
        // No press: the guard gives back what it paused.
        val _ = runCatching { player.play() }
    }
    @OptIn(KitePlayerInternalApi::class)
    override fun pause(reason: PauseReason, resumes: Boolean) {
        val _ = runCatching { if (resumes) player.pauseForNow(reason) else player.pause(reason) }
    }
    override fun staysPaused(reason: PauseReason) = pause(reason, resumes = false)
    override fun setDuckLevel(level: Float) = player.setDuckLevel(level)
    override fun setVideoEnabled(enabled: Boolean) = player.setVideoEnabled(enabled)
}

/**
 * Makes a policy's pause and its later resume, and resumes only a pause nobody overrode.
 *
 * The count of transport commands is read right after the policy's own pause. A play, a pause, an
 * open or a queue move after that, by the listener or the application, moves the count, and the
 * resume that would have undone the policy's pause does nothing instead (#278).
 */
internal class PauseClaim(private val target: SessionTarget) {
    private var markAtPause: Long? = null

    /** [resumes] says that a [SessionTransport.Resume] may follow this pause. */
    fun apply(transport: SessionTransport, reason: PauseReason, resumes: Boolean) {
        when (transport) {
            SessionTransport.Pause -> {
                target.pause(reason, resumes)
                markAtPause = target.transportMark
            }
            SessionTransport.Resume -> {
                val mark = markAtPause
                markAtPause = null
                if (mark != null && mark == target.transportMark) target.play()
            }
            SessionTransport.None -> Unit
        }
    }

    /** The play that [apply] promised does not come. A pause that somebody overrode is not touched. */
    fun giveUp(reason: PauseReason) {
        val mark = markAtPause ?: return
        markAtPause = null
        if (mark == target.transportMark) target.staysPaused(reason)
    }
}

/**
 * Turns interruption decisions into calls.
 *
 * A duck is a multiplier on top of the volume, never a write to it, so it only ever lowers the
 * sound and a volume the listener changes while ducked is still theirs when it ends (#280).
 */
internal class InterruptionApplier(
    private val target: SessionTarget,
    private val policy: InterruptionPolicy,
) {
    private val machine = InterruptionMachine(policy)
    private val claim = PauseClaim(target)
    private var ducked = false

    fun handle(event: InterruptionEvent) {
        val waited = machine.waitsToResume
        val reason = if (event == InterruptionEvent.BecameNoisy) PauseReason.HeadphonesUnplugged else PauseReason.Interruption
        val decision = machine.on(event, target.playing)
        apply(decision, reason)
        // A loss for good, or headphones that came out, during a call: its end plays nothing now.
        if (waited && !machine.waitsToResume && decision.transport == SessionTransport.None) claim.giveUp(reason)
    }

    /** A short loss is over and the platform wants nothing played, or it will never say so (#1758). */
    fun endedForGood() {
        if (machine.forgetPause()) claim.giveUp(PauseReason.Interruption)
    }

    /** The platform will hand the sound over later (#451): pause now, and its gain plays. */
    fun focusDelayed() = apply(machine.onDelayed(target.playing), PauseReason.Interruption)

    private fun apply(decision: InterruptionDecision, reason: PauseReason) {
        // Volume first: a permanent loss arriving while ducked has to give the volume back BEFORE
        // it pauses, or the next press of play is quiet for no reason the listener can see.
        applyDuck(decision.ducked)
        claim.apply(decision.transport, reason, resumes = machine.waitsToResume)
    }

    private fun applyDuck(ducked: Boolean) {
        if (ducked == this.ducked) return
        this.ducked = ducked
        target.setDuckLevel(if (ducked) policy.duckVolume else 1f)
    }

    /** Ends a duck on close, so an application that stops listening is not left quiet. */
    fun release() = applyDuck(false)
}

/**
 * When to ask the platform for the right to make sound and when to give it back.
 *
 * Held from a granted request until the player goes idle, across a pause, and only for an item
 * with sound. Giving it back at a
 * pause would look tidier and would break resuming after a phone call: the platform only tells a
 * holder that the sound is theirs again.
 *
 * Only a grant holds it. A denied request, or a permanent loss, leaves nothing held, so the next
 * play asks again (#282). A request the platform answers "later" leaves it waiting: nothing is held
 * yet, the gain that arrives later holds it, and going idle gives the waiting request back as it
 * would a held one (#451). A play while waiting asks again. A request still on its way to the platform when [release] closes the
 * lifecycle answers [FocusAnswer.AfterClose], so a grant nobody would otherwise give back is given
 * back at once (#415). Not thread safe: a platform guard calls it from one thread at a time.
 */
internal class SessionFocusLifecycle {
    /** Whether the sound is ours now, and not lent to another app. */
    val holds: Boolean get() = held && !suspended && !closed

    private var held = false
    private var waiting = false
    private var closed = false

    /**
     * Held, but lent to another app for a while, such as a call (#835). A play then asks again,
     * because the platform answers a request during the call with a refusal or a wait, while the
     * hold alone would play over it.
     */
    private var suspended = false

    /**
     * True to request, false to give back, null when nothing needs to change. Always null once closed.
     *
     * [hasSound] is false for an item with no audio track selected, such as a muted preview in a
     * feed. Such an item asks for nothing, so another app's music plays on, and gives back what an
     * item before it held, playing or paused (#436). An item that is still opening keeps what is
     * held, because its tracks are not known yet.
     */
    fun on(status: PlaybackStatus, hasSound: Boolean = true): Boolean? = if (closed) null else when (status) {
        PlaybackStatus.Playing, PlaybackStatus.Buffering ->
            if (hasSound) (if (held && !suspended) null else true) else giveBack()
        PlaybackStatus.Paused -> if (hasSound) null else giveBack()
        PlaybackStatus.Idle, PlaybackStatus.Ended, PlaybackStatus.Failed -> giveBack()
        PlaybackStatus.Opening -> null
    }

    private fun giveBack(): Boolean? = if (held || waiting) {
        held = false
        waiting = false
        suspended = false
        false
    } else {
        null
    }

    /** The platform's answer to a request [on] asked for, and what the caller does with it. */
    fun answered(result: FocusResult): FocusAnswer = when {
        closed -> FocusAnswer.AfterClose
        result == FocusResult.Granted -> FocusAnswer.Held.also { held = true; waiting = false; suspended = false }
        result == FocusResult.Delayed -> FocusAnswer.Waiting.also { held = false; waiting = true; suspended = false }
        else -> FocusAnswer.Denied.also { held = false; waiting = false; suspended = false }
    }

    /** The sound arrived: a request that waited is now held (#451), and a short loss is over (#835). */
    fun gained() {
        suspended = false
        if (waiting && !closed) {
            waiting = false
            held = true
        }
    }

    /** Another app has the sound for a while; the hold stands, but the next play asks again (#835). */
    fun suspend() {
        if (held && !closed) suspended = true
    }

    /** The platform took the sound away for good, so the next play has to ask again. */
    fun lost() {
        held = false
        waiting = false
        suspended = false
    }

    /** Closes the lifecycle, and says whether something was held or waited for, to give back. */
    fun release(): Boolean {
        closed = true
        return (held || waiting).also {
            held = false
            waiting = false
        }
    }
}

/**
 * The right to make sound and what its loss does, together, for a platform that hands it out as focus.
 *
 * A lowered volume ends with the focus it came with (#1455). The platform tells only a holder that
 * the prompt is over, so a player that gives the focus back during one hears no gain. Not thread
 * safe: a platform guard calls it under one lock.
 */
internal class SessionFocus(target: SessionTarget, private val policy: InterruptionPolicy) {
    private val lifecycle = SessionFocusLifecycle()
    private val applier = InterruptionApplier(target, policy)
    private var closed = false

    /** As [SessionFocusLifecycle.holds]. */
    val holds: Boolean get() = !closed && lifecycle.holds

    /** As [SessionFocusLifecycle.on]. A request too starts at the full volume, whatever was held before. */
    fun on(status: PlaybackStatus, hasSound: Boolean = true): Boolean? {
        val change = lifecycle.on(status, hasSound)
        // At the request, not at its grant: a prompt that begins right after the grant can be heard
        // of before the grant is read here.
        if (change != null) applier.release()
        // Nothing is held any more, so no gain comes that would play.
        if (change == false) applier.endedForGood()
        return change
    }

    /** As [SessionFocusLifecycle.answered], with the pause that a refusal or a wait asks for. */
    fun answered(result: FocusResult): FocusAnswer = lifecycle.answered(result).also { answer ->
        when (answer) {
            FocusAnswer.Held, FocusAnswer.AfterClose -> Unit
            // "Later", during a call: pause now, and the gain that comes plays (#451).
            FocusAnswer.Waiting -> applier.focusDelayed()
            // No focus, no sound: a denied request is a loss, and the policy pauses.
            FocusAnswer.Denied -> applier.handle(InterruptionEvent.Lost)
        }
    }

    /** Something took the sound, or gave it back. A closed one reacts to nothing. */
    fun handle(event: InterruptionEvent) {
        if (closed) return
        when (event) {
            // A permanent loss ends this hold: the next play asks again (#282).
            InterruptionEvent.Lost -> lifecycle.lost()
            // The sound a request was told to wait for has arrived (#451), or a short loss is over.
            InterruptionEvent.Gained -> lifecycle.gained()
            // A short loss, such as a call, lends the sound: a play during it asks again, and is
            // refused or told to wait, instead of sounding over the call. A duckable one does only
            // when the policy pauses rather than ducks (#835).
            InterruptionEvent.LostTransient -> lifecycle.suspend()
            InterruptionEvent.LostTransientCanDuck -> if (!policy.duckOnTransient) lifecycle.suspend()
            InterruptionEvent.BecameNoisy -> Unit
        }
        applier.handle(event)
    }

    /** Closes it, and says whether something was held or waited for, to give back. */
    fun release(): Boolean {
        closed = true
        applier.release()
        applier.endedForGood()
        return lifecycle.release()
    }
}

/** What a caller does with the platform's answer to a focus request. */
internal enum class FocusResult {
    /** The sound is ours now. */
    Granted,

    /** The sound will be ours later, when the platform says so (#451). */
    Delayed,

    /** Refused. */
    Failed,
}

internal enum class FocusAnswer {
    /** Granted, and now held until the player goes idle or the lifecycle closes. */
    Held,

    /** Answered "later": the player waits, paused, for the gain that will start it (#451). */
    Waiting,

    /** Refused. Nothing is held, and there is no sound to make. */
    Denied,

    /** It came back after close, which gave back only what was held then: give a grant back now. */
    AfterClose,
}
