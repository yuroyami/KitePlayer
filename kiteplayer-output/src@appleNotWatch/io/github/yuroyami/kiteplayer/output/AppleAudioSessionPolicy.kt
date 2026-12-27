package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.AudioPurpose
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** Who owns the process-wide iOS audio-session category and activation policy. */
public enum class AppleAudioSessionPolicy {
    /**
     * KitePlayer acquires a shared playback lease around every open Apple audio sink. The session
     * mixes with other apps' sound from the open until something first plays, so a paused open
     * leaves another app's music playing and the first play stops it. An item with more than two
     * channels tells the system so and asks the route for that many (#502), which is what lets a
     * receiver take surround and lets headphones that place sound in space do it.
     */
    ManagedPlayback,

    /**
     * The embedding application configures and activates its audio session. For surround it calls
     * `setSupportsMultichannelContent` and `setPreferredOutputNumberOfChannels` itself, before the
     * player opens: the sink opens with the channels the route offers at that moment.
     */
    ApplicationManaged,
}

internal interface AppleAudioSessionController {
    /** Sets the category, the mode and the options of [shape], as [appleSessionShape] chose them. */
    fun setCategory(shape: AppleSessionShape)
    fun setActive(active: Boolean, notifyOthers: Boolean)

    /** Tells the system whether this app's sound has more than two channels (#502). */
    fun setMultichannelContent(offered: Boolean) = Unit

    /** The most output channels the active route offers, or zero when the session does not say. */
    fun maximumOutputChannels(): Int = 0

    /** Asks the active route for [channels] output channels (#502). The route decides what it gives. */
    fun preferOutputChannels(channels: Int) = Unit
}

internal fun interface AppleAudioSessionLease {
    fun close()

    /**
     * Turns the session on for playback, before every start and resume. The first one stops the
     * session mixing with other apps, which is when their sound stops (#436). It also turns the
     * session on again after an interruption such as a phone call, which iOS ends by turning an
     * app's session off and nothing turns it back on by itself.
     */
    fun reactivate() = Unit

    /**
     * Asks the new route for the channels the item has (#563). The route was asked at the open for
     * no more than it offered then, so a receiver that joins later is asked again.
     */
    fun routeChanged() = Unit

    /**
     * Sets the session up again after the system reset its media services, which forgets every
     * setting an app made (#837).
     */
    fun servicesReset() = Unit
}

internal expect fun platformAppleAudioSessionController(): AppleAudioSessionController

internal val sharedAppleAudioSessionLeaseManager: AppleAudioSessionLeaseManager by lazy {
    AppleAudioSessionLeaseManager(platformAppleAudioSessionController())
}

/**
 * Process-wide audio-session ownership shared by every Apple sink.
 *
 * Session calls are lifecycle work, never render-callback work. The first managed lease configures and
 * activates the session; the last one deactivates it. The session is active from the open, because
 * the output unit is made against it, but it mixes with other apps until something first plays, so
 * opening a paused item leaves another app's music playing and the first play stops it (#436). A
 * lease taken for other content while the session is active sets the mode again, so the item that
 * opened last decides it. The same item decides the channels: one with more than two declares
 * multichannel content before the activation and asks the route for its count after it, and a
 * stereo one that follows takes both back (#502). A refusal of either leaves the open alone, because
 * the output unit bounds its channels by what the route really gives. Application-managed leases
 * deliberately do none of this. Activation is part of
 * the transaction: a refusal leaves the count at zero so the next open retries rather than
 * inheriting a session that was never activated.
 */
internal class AppleAudioSessionLeaseManager(
    private val controller: AppleAudioSessionController,
) {
    private val lock = SynchronizedObject()
    private var leases: Int = 0
    private var mode: Sound? = null

    /* True once something has played since the session was activated, which is when it stopped mixing. */
    private var claimed = false

    /* True while the system has been told this app plays more than two channels. */
    private var multichannel = false

    /* The channels of the item that opened last, which a new route is asked for again. */
    private var wanted = 2

    /* What the route was last asked for, or zero when it was asked for nothing. */
    private var asked = 0

    /* What the item that opened last holds, and what it is for (#446, #1808). */
    private data class Sound(val content: AudioContent, val purpose: AudioPurpose)

    private fun setCategory(sound: Sound?, mixesWithOthers: Boolean) {
        val wanted = sound ?: Sound(AudioContent.Movie, AudioPurpose.Media)
        controller.setCategory(appleSessionShape(wanted.purpose, wanted.content, mixesWithOthers))
    }

    internal val activeLeaseCount: Int get() = synchronized(lock) { leases }

    /** @param channels how many channels the item about to open carries. */
    fun acquire(
        policy: AppleAudioSessionPolicy,
        content: AudioContent = AudioContent.Movie,
        channels: Int = 2,
        purpose: AudioPurpose = AudioPurpose.Media,
    ): AppleAudioSessionLease {
        if (policy == AppleAudioSessionPolicy.ApplicationManaged) return ApplicationManagedLease
        val sound = Sound(content, purpose)

        synchronized(lock) {
            if (leases == 0) {
                setCategory(sound, mixesWithOthers = true)
                declareChannels(channels)
                controller.setActive(active = true, notifyOthers = false)
                mode = sound
            } else {
                // The session is already active, so a refused mode change leaves the one it had
                // rather than refusing the open: the sound is right, only its processing is not.
                if (mode != sound &&
                    runCatching { setCategory(sound, mixesWithOthers = !claimed) }.isSuccess
                ) {
                    mode = sound
                }
                declareChannels(channels)
            }
            askRouteFor(channels)
            leases++
        }
        return ManagedLease(this)
    }

    /**
     * One more lease on a session that a sink made active, so it stays active between two sinks
     * (#1134). Null when no sink holds one: a player with no sound never takes the output.
     */
    fun hold(): AutoCloseable? {
        synchronized(lock) {
            if (leases == 0) return null
            leases++
        }
        val lease = ManagedLease(this)
        return AutoCloseable { lease.close() }
    }

    /* Before the activation, as VLC does it: the route is chosen with the declaration in hand. */
    private fun declareChannels(channels: Int) {
        val surround = channels > 2
        if (surround == multichannel) return
        if (runCatching { controller.setMultichannelContent(surround) }.isSuccess) multichannel = surround
    }

    /*
     * After the activation, because only an active session knows what its route offers. A surround
     * item asks for its own count or for the most the route offers, and a stereo item that follows
     * one asks for two again. The same answer is not asked for twice, so a route notice that this
     * call itself caused ends here.
     */
    private fun askRouteFor(channels: Int) {
        wanted = channels
        val surround = channels > 2
        if (!surround && asked == 0) return
        val target = if (surround) {
            val offered = runCatching { controller.maximumOutputChannels() }.getOrDefault(0)
            if (offered <= 0) return
            minOf(channels, offered)
        } else {
            2
        }
        if (surround && target == asked) return
        if (runCatching { controller.preferOutputChannels(target) }.isSuccess) asked = if (surround) target else 0
    }

    /** Asks the route again for the channels of the item that opened last, while a lease is held. */
    fun routeChanged() {
        synchronized(lock) { if (leases > 0) askRouteFor(wanted) }
    }

    /**
     * After the system reset its media services every session setting is gone, and what this
     * manager believes it set is stale (#837). While a lease is held, the category, the channels
     * and the activation are set again, and the claim to stop mixing is made again at the next start.
     */
    fun servicesReset() {
        synchronized(lock) {
            if (leases == 0) return
            claimed = false
            multichannel = false
            asked = 0
            val _ = runCatching { setCategory(mode, mixesWithOthers = true) }
            declareChannels(wanted)
            val _ = runCatching { controller.setActive(active = true, notifyOthers = false) }
            askRouteFor(wanted)
        }
    }

    /**
     * Activates the session again while a managed lease is held. A refusal is not thrown: the
     * device start that follows reports whatever still stops playback.
     */
    fun reactivate() {
        synchronized(lock) {
            if (leases == 0) return
            if (!claimed) {
                // A refusal leaves the session mixing, and the next start tries again.
                claimed = runCatching {
                    setCategory(mode, mixesWithOthers = false)
                }.isSuccess
            }
            runCatching { controller.setActive(active = true, notifyOthers = false) }
        }
    }

    private fun release() {
        synchronized(lock) {
            check(leases > 0) { "an Apple audio-session lease was released without being acquired" }
            leases--
            if (leases == 0) {
                mode = null
                claimed = false
                // The next app on this route must not inherit a width or a claim nobody holds.
                if (asked != 0) { val _ = runCatching { controller.preferOutputChannels(2) } }
                if (multichannel) { val _ = runCatching { controller.setMultichannelContent(false) } }
                asked = 0
                wanted = 2
                multichannel = false
                controller.setActive(active = false, notifyOthers = true)
            }
        }
    }

    private class ManagedLease(
        private val manager: AppleAudioSessionLeaseManager,
    ) : SynchronizedObject(), AppleAudioSessionLease {
        private var closed: Boolean = false

        override fun close() {
            val release = synchronized(this) {
                if (closed) false else {
                    closed = true
                    true
                }
            }
            if (release) manager.release()
        }

        override fun reactivate() {
            if (!synchronized(this) { closed }) manager.reactivate()
        }

        override fun routeChanged() {
            if (!synchronized(this) { closed }) manager.routeChanged()
        }

        override fun servicesReset() {
            if (!synchronized(this) { closed }) manager.servicesReset()
        }
    }

    private object ApplicationManagedLease : AppleAudioSessionLease {
        override fun close() = Unit
    }
}
