@file:OptIn(ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.internal

/** The browser holds the number of a player only, and tells it back once the player is gone. */
private val watched = HashMap<Int, () -> Unit>()
private var last = 0

internal actual fun whenDropped(player: Any, dropped: () -> Unit): DropWatch {
    val number = ++last
    watched[number] = dropped
    registry?.let { register(it, player.toJsReference(), number) }
    return DropWatch(held = null, cancel = { watched.remove(number) })
}

private val registry: JsAny? by lazy { makeRegistry { number -> watched.remove(number)?.invoke() } }

@JsFun("(tell) => typeof FinalizationRegistry === 'undefined' ? null : new FinalizationRegistry(tell)")
private external fun makeRegistry(tell: (Int) -> Unit): JsAny?

@JsFun("(registry, player, number) => { try { registry.register(player, number) } catch (refused) { } }")
private external fun register(registry: JsAny, player: JsAny, number: Int)
