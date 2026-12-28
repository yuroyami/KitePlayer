package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.internal.SocksRefusal
import io.github.yuroyami.kiteplayer.internal.SocksTarget
import io.github.yuroyami.kiteplayer.internal.socksConnect
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/** A socket call failed. */
internal class WireFailure(message: String) : Exception(message)

/** One TCP connection whose calls block their thread. */
internal interface Wire {
    /** Reads up to the size of [into], and answers how many bytes came, or -1 at the end. */
    fun read(into: ByteArray): Int
    fun write(from: ByteArray, length: Int)

    /** Ends each call in progress, from any thread. The descriptor stays until [release]. */
    fun hangUp()

    /** Gives the descriptor back. Only when no call is in progress any more. */
    fun release()
}

/** A listening socket on this device, which no other device reaches. */
internal interface WireListener {
    val port: Int

    /** The next connection, or null once [hangUp] was called. */
    fun accept(): Wire?
    fun hangUp()
    fun release()
}

/** Connects to [host] at [port]. @throws WireFailure when nothing answers. */
internal expect fun connectWire(host: String, port: Int): Wire
internal expect fun listenOnThisDevice(): WireListener

/** The 4 or 16 bytes of the first address of [host]. An address in digits asks nobody. */
internal expect fun addressOf(host: String): ByteArray

internal actual fun openProxyRelay(server: StreamServer, proxy: NetworkProxy): ProxyRelay? = SocksRelay(server, proxy)

/**
 * Carries every connection that FFmpeg makes to [port] to one server, through the SOCKS proxy [proxy] (#1577). FFmpeg has no
 * SOCKS client, and its RTMP and RTSP readers open their sockets themselves.
 */
internal class SocksRelay(private val server: StreamServer, private val proxy: NetworkProxy) : ProxyRelay {
    private val listener = listenOnThisDevice()
    private val scope = CoroutineScope(SupervisorJob() + blockingWork)
    private val lock = SynchronizedObject()
    private val wires = HashSet<Wire>()
    private var closed = false

    override val port: Int = listener.port

    @Volatile
    override var failure: String? = null
        private set

    init {
        val _ = scope.launch {
            try {
                while (true) {
                    val near = listener.accept() ?: break
                    if (!hold(near)) break
                    val _ = launch { serve(near) }
                }
            } catch (gone: WireFailure) {
                failure = gone.message
            } finally {
                listener.release()
            }
        }
    }

    private suspend fun CoroutineScope.serve(near: Wire) {
        var up: Job? = null
        var far: Wire? = null
        try {
            far = connectWire(proxy.host.removeSurrounding("[", "]"), proxy.port)
            if (!hold(far)) return
            val reached = far
            val asIs = isAddress(server.host)
            val target = if (proxy.looksUpNames && !asIs) SocksTarget.name(server.host) else SocksTarget.address(addressOf(server.host))
            socksConnect(proxy, target, server.port, read = { count -> reached.exactly(count) }, write = { reached.write(it, it.size) })
            failure = null
            up = scope.launch { carry(near, reached, null) }
            carry(reached, near, if (server.scheme == "rtsp") RtspRedirects() else null)
        } catch (refused: SocksRefusal) {
            failure = refused.message
        } catch (broken: WireFailure) {
            failure = broken.message
        } finally {
            // Both ends go together, so neither way is left waiting, and the descriptors go once nobody uses them.
            near.hangUp()
            far?.hangUp()
            up?.join()
            drop(near)
            far?.let(::drop)
        }
    }

    private fun carry(from: Wire, to: Wire, redirects: RtspRedirects?) {
        val bytes = ByteArray(CHUNK)
        try {
            while (true) {
                val count = from.read(bytes)
                if (count < 0) break
                if (redirects != null && redirects.sendsAway(bytes, count)) {
                    failure = "the RTSP server sends the player to another address, which a SOCKS proxy cannot follow"
                    break
                }
                to.write(bytes, count)
            }
        } catch (_: WireFailure) {
            // One side has gone, and the player sees that as the end of its connection.
        }
        from.hangUp()
        to.hangUp()
    }

    private fun Wire.exactly(count: Int): ByteArray {
        val all = ByteArray(count)
        var got = 0
        while (got < count) {
            val part = ByteArray(count - got)
            val now = read(part)
            if (now < 0) throw WireFailure("the SOCKS proxy hung up")
            part.copyInto(all, got, 0, now)
            got += now
        }
        return all
    }

    /** Keeps [wire] for [close], or ends it at once when that was already called. */
    private fun hold(wire: Wire): Boolean {
        val kept = synchronized(lock) { if (!closed) wires += wire; !closed }
        if (!kept) wire.hangUp()
        return kept
    }

    private fun drop(wire: Wire) {
        synchronized(lock) { val _ = wires.remove(wire) }
        wire.release()
    }

    /** Ends every connection. The threads let go of them by themselves, so nothing here waits. */
    override fun close() {
        val open = synchronized(lock) {
            if (closed) return
            closed = true
            wires.toList()
        }
        listener.hangUp()
        // Under the lock no descriptor goes back to the system, so none that was given to someone else is hung up.
        synchronized(lock) { open.filter { it in wires }.forEach { it.hangUp() } }
    }

    private companion object {
        const val CHUNK = 64 * 1024
    }
}

/** Whether [host] is an address in digits, and no name. */
internal fun isAddress(host: String): Boolean =
    ':' in host || host.split('.').let { parts -> parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 } }
