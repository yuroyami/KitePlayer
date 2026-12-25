package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.Runnable

/** A dispatcher whose work waits while [held], as a raster lane another user holds does. */
internal class GatedDispatcher(private val inner: kotlinx.coroutines.CoroutineDispatcher) : kotlinx.coroutines.CoroutineDispatcher() {
    var held = false
        set(value) {
            field = value
            if (!value) waiting.toList().also { waiting.clear() }.forEach { (context, block) -> inner.dispatch(context, block) }
        }
    private val waiting = ArrayList<Pair<kotlin.coroutines.CoroutineContext, Runnable>>()

    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
        if (held) waiting += context to block else inner.dispatch(context, block)
    }
}
