package io.github.yuroyami.kiteplayer.view

/**
 * Keeps one session attached to one owner while a surface exists, in the order that a native
 * surface needs.
 *
 * A session is the object that draws into the surface, for example a video renderer.
 * The owner is the object that feeds the session, for example a player.
 * The binding creates a session when it has an owner and a ready surface, and it attaches the
 * session to the owner. It follows three rules:
 *
 * 1. When the surface goes, the binding closes the session and detaches it before [surfaceGone]
 *    returns. Call [surfaceGone] from the platform callback, so the session stops drawing before
 *    the platform destroys the surface.
 * 2. When the owner changes, the binding closes and detaches the old session before it creates
 *    the session for the new owner.
 * 3. A repeated callback does nothing: a second [surfaceReady], a second [surfaceGone], or
 *    [setOwner] with the current owner.
 *
 * A failure to close or to detach the old session is thrown after the binding has built the
 * session for the new state, so one bad renderer does not keep the next one out.
 *
 * The class is not thread-safe. Make every call on the main thread of the platform.
 *
 * @param createSession makes a new session. Return `null` when no session can be made now.
 *   Call [configurationChanged] when that changes.
 * @param attach connects a new session to the owner.
 * @param detach disconnects a session from the owner. The binding calls it after [close].
 * @param close stops the session. After it returns, the session draws nothing more.
 * @param sessionNeedsSurface `true` when a session can exist only while a surface is ready.
 *   With `false`, a session lives without a surface, and a surface loss keeps it.
 * @param refusesAttach returns `true` for a failure of [attach] that means the owner refuses
 *   any session, for example because the owner is closed. The binding then closes the session
 *   and stays empty without throwing. Other failures of [attach] are thrown.
 */
internal class SurfaceBinding<Owner : Any, Session : Any>(
    private val createSession: () -> Session?,
    private val attach: (Owner, Session) -> Unit,
    private val detach: (Owner, Session) -> Unit,
    private val close: (Session) -> Unit,
    private val sessionNeedsSurface: Boolean = true,
    private val refusesAttach: (Throwable) -> Boolean = { false },
) {
    private var owner: Owner? = null
    private var hasSurface = false
    private var session: Session? = null

    /** The session that is attached now, or `null` when there is none. */
    val activeSession: Session?
        get() = session

    /**
     * Sets the owner. A different owner closes and detaches the current session first.
     * `null` removes the owner.
     */
    fun setOwner(next: Owner?) {
        if (next === owner) return
        val old = owner
        owner = next
        replaceSession(old)
    }

    /** Reports that the surface of the view is ready. */
    fun surfaceReady() {
        if (hasSurface) return
        hasSurface = true
        buildIfReady()
    }

    /**
     * Reports that the surface of the view is about to go. The binding closes and detaches the
     * session before this function returns, unless the session needs no surface.
     */
    fun surfaceGone() {
        if (!hasSurface) return
        hasSurface = false
        if (sessionNeedsSurface) dropSession(owner)?.let { throw it }
    }

    /** Replaces the session, for example after the settings that [createSession] reads changed. */
    fun configurationChanged(): Unit = replaceSession(owner)

    private fun replaceSession(oldOwner: Owner?) {
        val failure = dropSession(oldOwner)
        try {
            buildIfReady()
        } catch (e: Throwable) {
            failure?.let { e.addSuppressed(it) }
            throw e
        }
        failure?.let { throw it }
    }

    private fun buildIfReady() {
        if (session != null) return
        val owner = owner ?: return
        if (sessionNeedsSurface && !hasSurface) return
        val built = createSession() ?: return
        session = built
        try {
            attach(owner, built)
        } catch (e: Throwable) {
            session = null
            try {
                close(built)
            } catch (closeFailure: Throwable) {
                e.addSuppressed(closeFailure)
            }
            if (refusesAttach(e)) return
            throw e
        }
    }

    // Close first, so the session stops drawing before the owner lets go of it. Returns the failure, if any.
    private fun dropSession(owner: Owner?): Throwable? {
        val dropped = session ?: return null
        session = null
        var failure: Throwable? = null
        try {
            close(dropped)
        } catch (e: Throwable) {
            failure = e
        }
        if (owner != null) {
            try {
                detach(owner, dropped)
            } catch (e: Throwable) {
                val first = failure
                if (first == null) failure = e else first.addSuppressed(e)
            }
        }
        return failure
    }
}
