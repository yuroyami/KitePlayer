package io.github.yuroyami.kiteplayer.internal

import kotlinx.atomicfu.atomic
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner

@OptIn(ExperimentalNativeApi::class)
internal actual fun whenDropped(player: Any, dropped: () -> Unit): DropWatch {
    val told = Told(dropped)
    return DropWatch(held = createCleaner(told) { it.tell() }, cancel = told::cancel)
}

private class Told(dropped: () -> Unit) {
    private val action = atomic<(() -> Unit)?>(dropped)

    fun tell() {
        action.getAndSet(null)?.invoke()
    }

    fun cancel() {
        action.value = null
    }
}
