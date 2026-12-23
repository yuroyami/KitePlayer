package io.github.yuroyami.kiteplayer.session

import android.app.PendingIntent
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlayerMemento
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Keeps one framework media session for a library service, for the whole life of that service.
 *
 * The framework takes a browser service's session token only once, and a car keeps that token. So
 * while a library service holds the host, every [KitePlayerMediaSession] borrows the hosted
 * session instead of making its own, and gives it back when it closes. [LeaseLedger] holds the
 * rules. While no service holds the host, each session owns its own, exactly as before.
 *
 * One lock guards the ledger and every write to a framework session, so a hand-over cannot
 * interleave with a write of the borrower that lost the session.
 */
internal object SessionHost {
    private val lock = Any()
    private val ledger = LeaseLedger<MediaSession, HostLease>()
    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** What the hosted session shows and answers while no borrower drives it. */
    private var idle: HostIdle? = null

    /** Whether a library service holds the host. */
    val isOpen: Boolean get() = synchronized(lock) { ledger.hostOpen }

    /** The idle behaviour of the service that holds the host, or null. */
    val idleOwner: HostIdle? get() = synchronized(lock) { if (ledger.hostOpen) idle else null }

    /** The library of the service that holds the host, or null. A session under it answers a car's picks. */
    val library: HostLibrary? get() = idleOwner as? HostLibrary

    /** The callback of the session that drives the hosted session, or null while it is idle. */
    fun driverCallback(): MediaSession.Callback? = synchronized(lock) { if (ledger.hostOpen) ledger.driver?.callback else null }

    /** A lease for a new [KitePlayerMediaSession]: the hosted session when the host is open, else its own from [create]. */
    fun lease(callback: MediaSession.Callback, activity: () -> PendingIntent?, create: () -> MediaSession): HostLease =
        synchronized(lock) {
            val lease = HostLease(callback, activity)
            val attached = ledger.attach(lease, create)
            lease.session = attached.session
            lease.borrowed = attached.borrowed
            lease
        }

    /** A library service holds the host, from its `onCreate`. Returns the token the service sets, once. */
    fun open(context: Context, owner: HostIdle): MediaSession.Token = synchronized(lock) {
        idle = owner
        val opened = ledger.open {
            MediaSession(context.applicationContext, "KitePlayerLibrary").also { KitePlayerMediaButtonReceiver.nameTo(it, context.applicationContext) }
        }
        // An adopted session publishes again, now with the library's actions.
        opened.driver?.handedOver() ?: showIdle(opened.session, owner)
        opened.session.sessionToken
    }

    /** The service that called [open] lets go, from its `onDestroy`. */
    fun close(owner: HostIdle) {
        synchronized(lock) {
            val released = ledger.close() ?: run {
                if (!ledger.hostOpen && idle === owner) idle = null
                return
            }
            if (idle === owner) idle = null
            released.isActive = false
            released.release()
        }
    }

    /** Shows the idle state again when nobody drives the hosted session, for example after a save. */
    fun refreshIdle() {
        synchronized(lock) {
            val owner = idle ?: return
            val session = ledger.hostedSession ?: return
            if (ledger.hostOpen && ledger.driver == null) showIdle(session, owner)
        }
    }

    /** A pick with no player yet: the idle hosted session shows connecting until a player attaches. */
    fun showConnecting() {
        synchronized(lock) {
            val session = ledger.hostedSession ?: return
            if (!ledger.hostOpen || ledger.driver != null) return
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY or LIBRARY_ACTIONS)
                    .setState(PlaybackState.STATE_CONNECTING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
                    .build(),
            )
        }
    }

    /** Runs [block] on the lease's session, only while the lease may write to it. */
    internal fun write(lease: HostLease, block: (MediaSession) -> Unit) {
        synchronized(lock) {
            if (ledger.drives(lease)) ledger.sessionOf(lease)?.let(block)
        }
    }

    /** Whether [lease] drives its session now. */
    internal fun drives(lease: HostLease): Boolean = synchronized(lock) { ledger.drives(lease) }

    internal fun giveBack(lease: HostLease) {
        synchronized(lock) {
            when (val detached = ledger.detach(lease)) {
                is Detached.Release -> {
                    detached.session.isActive = false
                    detached.session.release()
                }
                is Detached.HandOver -> takeOver(detached.session, detached.to)
                is Detached.Idle -> idle?.let { showIdle(detached.session, it) }
                is Detached.Unchanged -> Unit
            }
        }
    }

    private fun takeOver(session: MediaSession, lease: HostLease) {
        session.setCallback(lease.callback, main)
        session.setSessionActivity(lease.activity())
        session.isActive = true
        lease.handedOver()
    }

    private fun showIdle(session: MediaSession, owner: HostIdle) {
        session.setCallback(owner.callback, main)
        session.setPlaybackState(owner.idleState())
        session.setMetadata(owner.idleMetadata())
        session.isActive = false
    }
}

/** What a hosted session shows and answers while no player drives it. Supplied by the library service. */
internal interface HostIdle {
    val callback: MediaSession.Callback
    fun idleState(): PlaybackState
    fun idleMetadata(): MediaMetadata?
}

/** A [HostIdle] that also holds the app's [MediaLibrary], so a session under it plays a car's picks. */
@OptIn(KitePlayerInternalApi::class)
internal interface HostLibrary : HostIdle {
    val browser: LibraryBrowser

    /** What the resume card would play, for a search with no search handler. */
    fun savedMemento(): PlayerMemento?
}

/**
 * The playback state of an idle hosted session: paused on the saved item when there is one, so a
 * car offers play, and none when nothing is saved. Both answer a play, a pick and a search.
 */
internal fun libraryIdlePlayback(saved: Boolean): SessionPlayback = SessionPlayback(
    state = if (saved) PlaybackState.STATE_PAUSED else PlaybackState.STATE_NONE,
    positionMillis = PlaybackState.PLAYBACK_POSITION_UNKNOWN,
    speed = 0f,
    actions = PlaybackState.ACTION_PLAY or LIBRARY_ACTIONS,
    customActions = emptyList(),
)

/** Whether a play request that the app's own handler did not take goes to the library. A prepare never does. */
internal fun libraryAnswers(delivered: Boolean, play: Boolean, libraryHosted: Boolean): Boolean =
    !delivered && play && libraryHosted

/**
 * One [KitePlayerMediaSession]'s hold on a framework session: its own, or the hosted one. Every
 * write goes through [write], so a session that lost the hosted one to a newer borrower writes
 * nothing.
 */
internal class HostLease(
    val callback: MediaSession.Callback,
    val activity: () -> PendingIntent?,
) {
    lateinit var session: MediaSession

    /** True when this lease borrows the hosted session. A borrowing session ignores its tag. */
    var borrowed: Boolean = false

    private val handOvers = MutableStateFlow(0)

    /** Moves each time this lease takes the hosted session over from an older borrower that left. */
    val epoch: StateFlow<Int> get() = handOvers

    val drives: Boolean get() = SessionHost.drives(this)

    fun write(block: (MediaSession) -> Unit) = SessionHost.write(this, block)

    fun giveBack() = SessionHost.giveBack(this)

    fun handedOver() {
        handOvers.update { it + 1 }
    }
}
