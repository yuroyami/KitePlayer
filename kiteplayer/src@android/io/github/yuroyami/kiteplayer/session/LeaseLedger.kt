package io.github.yuroyami.kiteplayer.session

/**
 * Who owns, borrows and drives each platform session, with no platform type in it, so a host test
 * can check every rule.
 *
 * [S] is the platform session and [B] a borrower, one per [KitePlayerMediaSession].
 *
 * - While no service holds the host, each borrower owns a session of its own, as before the host
 *   existed, and releases it when it leaves.
 * - While a service holds the host, the host keeps one session for the service's token. A new
 *   borrower uses that session instead of making one.
 * - The newest borrower of the hosted session drives it. When it leaves, the next newest drives.
 *   With no borrower left, the hosted session is idle.
 * - The host opens on the newest live session when there is one, so a car that connects during
 *   playback controls what plays.
 * - The hosted session is released only when no service holds the host and no borrower uses it.
 *
 * Not thread safe: the caller holds one lock around every call.
 */
internal class LeaseLedger<S : Any, B : Any> {

    private class Entry<S, B>(val borrower: B, var own: S?)

    /** Oldest first. An entry with no session of its own borrows the hosted one. */
    private val entries = mutableListOf<Entry<S, B>>()
    private var hosted: S? = null
    private var holders = 0

    /** Whether a service holds the host. */
    val hostOpen: Boolean get() = holders > 0

    /** The session the host keeps, or null. */
    val hostedSession: S? get() = hosted

    /** The borrower that drives the hosted session, or null when it is idle or there is none. */
    val driver: B? get() = entries.lastOrNull { it.own == null }?.borrower

    /** The session [borrower] writes to: its own, or the hosted one. */
    fun sessionOf(borrower: B): S? {
        val entry = entries.firstOrNull { it.borrower === borrower } ?: return null
        return entry.own ?: hosted
    }

    /** Whether [borrower] may write to its session now: it owns it, or it drives the hosted one. */
    fun drives(borrower: B): Boolean {
        val entry = entries.firstOrNull { it.borrower === borrower } ?: return false
        return entry.own != null || driver === borrower
    }

    /** Adds [borrower]. It borrows the hosted session when the host is open, else it owns one that [create] makes. */
    fun attach(borrower: B, create: () -> S): Attached<S> {
        val shared = hosted
        if (holders > 0 && shared != null) {
            entries += Entry(borrower, null)
            return Attached(shared, borrowed = true)
        }
        val own = create()
        entries += Entry(borrower, own)
        return Attached(own, borrowed = false)
    }

    /** Removes [borrower] and says what happens to the session it used. */
    fun detach(borrower: B): Detached<S, B> {
        val index = entries.indexOfFirst { it.borrower === borrower }
        if (index < 0) return Detached.Unchanged()
        val wasDriver = driver === borrower
        val entry = entries.removeAt(index)
        entry.own?.let { return Detached.Release(it) }
        val shared = hosted ?: return Detached.Unchanged()
        val next = driver
        return when {
            next != null -> if (wasDriver) Detached.HandOver(shared, next) else Detached.Unchanged()
            holders > 0 -> Detached.Idle(shared)
            else -> {
                hosted = null
                Detached.Release(shared)
            }
        }
    }

    /** A service holds the host. The first holder adopts the newest live session, or [createIdle] makes one. */
    fun open(createIdle: () -> S): Opened<S, B> {
        holders++
        hosted?.let { return Opened(it, driver, created = false) }
        val newest = entries.lastOrNull { it.own != null }
        if (newest != null) {
            val adopted = checkNotNull(newest.own)
            newest.own = null
            hosted = adopted
            return Opened(adopted, newest.borrower, created = false)
        }
        val idle = createIdle()
        hosted = idle
        return Opened(idle, null, created = true)
    }

    /** A service lets go of the host. Returns the session to release, when nothing else uses it. */
    fun close(): S? {
        if (holders == 0) return null
        holders--
        if (holders > 0) return null
        val shared = hosted ?: return null
        if (entries.any { it.own == null }) return null
        hosted = null
        return shared
    }
}

/** What [LeaseLedger.attach] gave a borrower. */
internal class Attached<S>(val session: S, val borrowed: Boolean)

/** What [LeaseLedger.open] did: the hosted session, and who drives it (null: idle). */
internal class Opened<S, B>(val session: S, val driver: B?, val created: Boolean)

/** What happens to a session when its borrower leaves. */
internal sealed class Detached<S, B> {
    /** Nothing changes. */
    class Unchanged<S, B> : Detached<S, B>()

    /** Release [session]: nobody uses it any more. */
    class Release<S, B>(val session: S) : Detached<S, B>()

    /** [to] drives [session] now and publishes its own state again. */
    class HandOver<S, B>(val session: S, val to: B) : Detached<S, B>()

    /** [session] has no borrower left and the host holds it: it shows the idle state. */
    class Idle<S, B>(val session: S) : Detached<S, B>()
}
