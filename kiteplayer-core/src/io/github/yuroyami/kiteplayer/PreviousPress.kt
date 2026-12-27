package io.github.yuroyami.kiteplayer

import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What one press of a previous button does. Shared with the modules that draw or answer one. */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public enum class PreviousPress { Restart, GoBack, Nothing }

/**
 * The rule every music player gives the previous button, and the one [KitePlayer.previousChapter]
 * keeps for chapters: more than three seconds into a seekable item it starts the item again; nearer
 * its start it goes to the item before, and starts this one again when there is none (#424). A live
 * stream has no start to go back to: its oldest picture moves on all the time. So in a list of live
 * channels the button always goes to the channel before (#1760).
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public fun previousPress(position: Duration, canSeek: Boolean, hasPrevious: Boolean, isLive: Boolean): PreviousPress = when {
    isLive && hasPrevious -> PreviousPress.GoBack
    canSeek && (position >= PREVIOUS_RESTART_WINDOW || !hasPrevious) -> PreviousPress.Restart
    hasPrevious -> PreviousPress.GoBack
    else -> PreviousPress.Nothing
}

private val PREVIOUS_RESTART_WINDOW: Duration = 3.seconds
