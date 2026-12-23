package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable

/**
 * What the player's coroutines run on in a browser (#1153): kotlinx.coroutines' own dispatcher on a
 * page and in Node, and in a Web Worker one that no browser timer holds back.
 *
 * In a worker the default dispatcher starts its queue with `setTimeout`, and a browser gives a timer
 * that a timer started at least 4 ms. The engine takes a turn for each packet, so a worker read about
 * 250 packets in a second on any machine.
 */
@KitePlayerInternalApi
public val webWorkDispatcher: CoroutineDispatcher by lazy {
    if (inWebWorker()) MessageDispatcher() else Dispatchers.Default
}

/** Runs its queue from the messages of a `MessageChannel`, which a browser delivers with no least wait. */
internal class MessageDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()
    private var posted = false
    private val port = openPort(::runBatch)

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.addLast(block)
        post()
    }

    private fun post() {
        if (posted) return
        posted = true
        postToPort(port)
    }

    /** One batch and then the browser's turn, so a busy queue never keeps the page's messages or a frame waiting. */
    private fun runBatch() {
        posted = false
        try {
            repeat(minOf(queue.size, BATCH)) { queue.removeFirst().run() }
        } finally {
            if (queue.isNotEmpty()) post()
        }
    }

    private companion object {
        /** As many as kotlinx.coroutines runs before it yields to the browser. */
        const val BATCH = 16
    }
}

private fun inWebWorker(): Boolean =
    js("typeof WorkerGlobalScope !== 'undefined' && globalThis instanceof WorkerGlobalScope")

private fun openPort(run: () -> Unit): JsAny =
    js("{ const channel = new MessageChannel(); channel.port1.onmessage = () => run(); return channel.port2; }")

private fun postToPort(port: JsAny): Unit = js("port.postMessage(0)")
