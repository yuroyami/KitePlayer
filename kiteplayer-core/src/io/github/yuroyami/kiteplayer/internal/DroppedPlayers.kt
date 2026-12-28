package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KiteLog
import kotlinx.atomicfu.atomic

/** How many players are open, and what happens to one that the application dropped without a close (#1816). */
internal object DroppedPlayers {
    private val opened = atomic(0)

    val open: Int get() = opened.value

    /**
     * Counts the player of [core] until its close is asked for. The answer has to stay in a field of [player], and
     * [core] must never lead back to [player] or to the answer, or the garbage collector does not take them.
     */
    fun watch(player: Any, core: PlaybackCore): Any? {
        opened.incrementAndGet()
        // Text only: the frames of a coroutine can lead to the player.
        val madeAt = if (KiteLog.tracePlayers) Throwable("the player was made here").stackTraceToString() else null
        val watch = whenDropped(player) {
            if (!core.isClosed) {
                KiteLog.log(
                    "kiteplayer",
                    "a player was never closed, so it closes itself now. Call close() when the screen that made it goes away. " +
                        (madeAt ?: "Set KiteLog.tracePlayers to see where it was made."),
                )
                core.close()
            }
        }
        val cancel = watch.cancel
        core.whenCloseIsAsked {
            opened.decrementAndGet()
            cancel()
        }
        return watch.held
    }
}

/**
 * @param held what the player has to hold for its life, and nothing else may.
 * @param cancel ends the watch. It does not lead to [held].
 */
internal class DropWatch(val held: Any?, val cancel: () -> Unit)

/**
 * Calls [dropped] once after the garbage collector took [player]. It must not hold [player].
 */
internal expect fun whenDropped(player: Any, dropped: () -> Unit): DropWatch
