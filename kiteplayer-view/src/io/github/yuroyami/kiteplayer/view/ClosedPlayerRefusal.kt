package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KiteLog

/**
 * The `refusesAttach` rule of the views' surface binding. A closed player refuses every command with
 * [IllegalStateException], and the view then shows nothing instead of throwing from inside a
 * platform callback that the app cannot wrap (#603). The refusal is logged once for each attach.
 */
internal fun closedPlayerRefusal(failure: Throwable): Boolean {
    if (failure !is IllegalStateException) return false
    KiteLog.log("KitePlayerView", "the view shows nothing, because its player refused the renderer: ${failure.message}")
    return true
}
