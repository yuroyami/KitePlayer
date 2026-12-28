package io.github.yuroyami.kiteplayer.internal

import java.lang.ref.PhantomReference
import java.lang.ref.ReferenceQueue
import kotlin.concurrent.thread

// `java.lang.ref.Cleaner` does the same, and Android has it only from API 33 on.

internal actual fun whenDropped(player: Any, dropped: () -> Unit): DropWatch {
    val reference = PlayerReference(player, dropped)
    Watcher.add(reference)
    return DropWatch(held = null, cancel = reference::cancel)
}

private class PlayerReference(player: Any, private var dropped: (() -> Unit)?) : PhantomReference<Any>(player, Watcher.queue) {
    fun cancel() {
        synchronized(this) { dropped = null }
        // The thread ends once the last player is closed, and a reference in the queue wakes it.
        enqueue()
    }

    fun tell() {
        synchronized(this) { dropped.also { dropped = null } }?.invoke()
    }
}

private object Watcher {
    val queue = ReferenceQueue<Any>()
    private val open = HashSet<PlayerReference>()

    fun add(reference: PlayerReference): Unit = synchronized(open) {
        if (open.isEmpty()) thread(name = "kiteplayer-dropped", isDaemon = true, block = ::watch)
        open += reference
    }

    /** Parked while players are open. One thread takes over from another, for the last one leaves inside the lock. */
    private fun watch() {
        while (true) {
            val reference = queue.remove() as PlayerReference
            // A failure here would leave every later player without its watch.
            runCatching(reference::tell)
            val last = synchronized(open) { open.remove(reference) && open.isEmpty() }
            if (last) return
        }
    }
}
