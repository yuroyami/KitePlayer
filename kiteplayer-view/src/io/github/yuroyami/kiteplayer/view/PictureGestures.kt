@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class, kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What the wheel of a mouse does over the picture (#1699). Over the seek bar it always moves the position, unless it is [Off]. */
public enum class PlayerControlsWheel {
    /** The volume, and nothing in a browser, where the wheel scrolls the page. */
    Automatic,

    /** Changes the volume. */
    Volume,

    /** Moves ahead and back. */
    Seek,

    /** Nothing, also over the seek bar, so the wheel goes to what stands around the player. */
    Off,
}

/**
 * A line that the controls show over the picture for a moment, also while they are hidden, such as the volume
 * that the wheel of a mouse sets.
 */
public class PlayerControlsNote(
    public val text: String,
    /** The part of a small bar that is filled, from 0 to 1, or null for no bar. */
    public val level: Float? = null,
) {
    override fun equals(other: Any?): Boolean = this === other || other is PlayerControlsNote && text == other.text && level == other.level

    override fun hashCode(): Int = 31 * text.hashCode() + level.hashCode()

    override fun toString(): String = "PlayerControlsNote(text=$text, level=$level)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(text: String = this.text, level: Float? = this.level): PlayerControlsNote = PlayerControlsNote(text, level)
}

/** How long a [PlayerControlsNote] shows. */
@KitePlayerInternalApi
@HiddenFromObjC
public val NoteTime: Duration = 1.seconds

/** How far one notch of the wheel moves the slider of the volume. */
private const val WHEEL_VOLUME = 0.05f

/** How far one notch of the wheel moves the position. */
private val WheelSeek: Duration = 5.seconds

/** What the wheel is to do: a new [level] of the volume, or a [step] through the film. */
@KitePlayerInternalApi
@HiddenFromObjC
public class WheelMove(public val level: Float? = null, public val step: Duration? = null)

/**
 * What a wheel that turned [notches] up does, or null when it is not for the player. A trackpad sends small
 * parts of a notch, and each part moves its share. A [player] louder than unity is only made quieter.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun wheelMove(
    wheel: PlayerControlsWheel, notches: Float, overSeekBar: Boolean, inBrowser: Boolean, player: PlayerSnapshot, seekable: Boolean,
): WheelMove? {
    val job = if (wheel == PlayerControlsWheel.Automatic) (if (inBrowser) PlayerControlsWheel.Off else PlayerControlsWheel.Volume) else wheel
    return when {
        job == PlayerControlsWheel.Off || !notches.isFinite() || notches == 0f || player.media == null -> null
        overSeekBar || job == PlayerControlsWheel.Seek -> if (seekable) WheelMove(step = WheelSeek * notches.toDouble()) else null
        player.volume > 1f && notches > 0f -> WheelMove(level = null)
        else -> WheelMove(level = (volumeLevelOf(player.volume) + WHEEL_VOLUME * notches).coerceIn(0f, 1f))
    }
}

/** The line for the volume at [level] of the slider. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun volumeNote(level: Float, words: PlayerControlsStrings): PlayerControlsNote =
    PlayerControlsNote("${words.volume}: ${words.volumeLevel(level)}", level)

/** The line for a jump that lands [by] from [from], kept inside [span]. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun timeNote(from: Duration, by: Duration, span: SeekSpan, words: PlayerControlsStrings): PlayerControlsNote {
    val to = (from + by).coerceIn(span.start, span.end)
    return PlayerControlsNote(if (!span.live) words.time(to) else if (countsAsLive(span.end - to)) words.live else words.behindLive(span.end - to))
}

/** Whether the pointer of the mouse hides with the controls (#1698): while the film plays and nothing shows over it. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun hidesPointer(options: PlayerControlsOptions, player: PlayerSnapshot, controlsShow: Boolean): Boolean =
    options.hidesPointer && !controlsShow && player.playRequested && player.status != PlaybackStatus.Failed && player.status != PlaybackStatus.Ended
