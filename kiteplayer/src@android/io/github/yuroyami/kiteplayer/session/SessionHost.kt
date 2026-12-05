package io.github.yuroyami.kiteplayer.session

import android.app.PendingIntent
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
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
        val opened = ledger.open { MediaSession(context.applicationContext, "KitePlayerLibrary") }
        if (opened.driver == null) showIdle(opened.session, owner)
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
