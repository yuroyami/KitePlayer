package io.github.yuroyami.kiteplayer.internal

/** The browser holds the number of a player only, and tells it back once the player is gone. */
private val watched = HashMap<Int, () -> Unit>()
private var last = 0

internal actual fun whenDropped(player: Any, dropped: () -> Unit): DropWatch {
    val number = ++last
    watched[number] = dropped
    registry?.register(player, number)
    return DropWatch(held = null, cancel = { watched.remove(number) })
}

private val registry: dynamic by lazy {
    val tell = { number: Int -> watched.remove(number)?.invoke() }
    js("typeof FinalizationRegistry === 'undefined' ? null : new FinalizationRegistry(tell)")
}
