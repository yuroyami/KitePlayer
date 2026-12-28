@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class, kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.internal.viewerTopSpeed
import kotlin.math.abs
import kotlin.math.cbrt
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
    /** Where that bar has a mark, which stands for full volume when the player can go above it, or null for none. */
    public val mark: Float? = null,
    /** Where the line stands. */
    public val place: PlayerControlsNotePlace = PlayerControlsNotePlace.Middle,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is PlayerControlsNote && text == other.text && level == other.level && mark == other.mark && place == other.place

    override fun hashCode(): Int = 31 * (31 * (31 * text.hashCode() + level.hashCode()) + mark.hashCode()) + place.hashCode()

    override fun toString(): String = "PlayerControlsNote(text=$text, level=$level, mark=$mark, place=$place)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        text: String = this.text,
        level: Float? = this.level,
        mark: Float? = this.mark,
        place: PlayerControlsNotePlace = this.place,
    ): PlayerControlsNote = PlayerControlsNote(text, level, mark, place)
}

/** Where a [PlayerControlsNote] stands. The sides are the ones a finger touched, the same in every language. */
public enum class PlayerControlsNotePlace {
    /** At the top, in the middle. */
    Middle,
    Left,
    Right,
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

/** How soon a second tap makes the first one a double tap. */
private const val DOUBLE_TAP_MILLIS = 300L

/** How soon one more tap adds a step to a double tap. */
private const val MORE_TAPS_MILLIS = 700L

/** How long a finger rests before the film runs faster. */
@KitePlayerInternalApi
@HiddenFromObjC
public const val HOLD_MILLIS: Long = 500L

/**
 * Tells a tap that shows the controls from the taps that skip (#1621). The first tap acts at once, so nobody waits
 * for the controls, and the second one takes that back.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public class PictureTaps {
    private var side = 0
    private var count = 0
    private var lastAt = 0L

    /** Whether the controls showed before the first of these taps. */
    public var shownBefore: Boolean = false
        private set

    /**
     * How many steps the taps up to this one make, less than zero to the left, or zero for a tap that shows or hides
     * the controls. The tap is at [x], as a share of the width, and at [millis]. [shown] is whether the controls show.
     */
    public fun tap(x: Float, millis: Long, shown: Boolean): Int {
        val at = if (x < 1 / 3f) -1 else if (x > 2 / 3f) 1 else 0
        val follows = at != 0 && at == side && millis - lastAt <= if (count > 1) MORE_TAPS_MILLIS else DOUBLE_TAP_MILLIS
        side = at
        lastAt = millis
        count = if (follows) count + 1 else 1
        if (count == 1) shownBefore = shown
        return at * (count - 1)
    }
}

/** The line for [steps] taps of [length] each. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun stepNote(steps: Int, length: Duration, words: PlayerControlsStrings): PlayerControlsNote = PlayerControlsNote(
    (if (steps < 0) "-" else "+") + words.time(length * abs(steps)),
    place = if (steps < 0) PlayerControlsNotePlace.Left else PlayerControlsNotePlace.Right,
)

/** What a button that goes [by] is called. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun stepText(by: Duration, words: PlayerControlsStrings): String = when {
    by == PlayerControlsModel.SeekStep -> words.stepForward
    by == -PlayerControlsModel.SeekStep -> words.stepBack
    by < Duration.ZERO -> words.stepBackBy(-by)
    else -> words.stepForwardBy(by)
}

/** The film runs faster while a finger rests on the picture (#1621). */
@KitePlayerInternalApi
@HiddenFromObjC
public class PictureHold {
    private var from: Double? = null

    /** Starts, and answers false where there is nothing to run through or the film is as fast already. */
    public fun begin(speed: Double?, player: PlayerSnapshot, setSpeed: (Double) -> Unit): Boolean {
        if (speed == null || from != null || player.status != PlaybackStatus.Playing || player.duration == null || player.speed >= speed ||
            speed > viewerTopSpeed(player)
        ) return false
        from = player.speed
        setSpeed(speed)
        return true
    }

    /** Ends it at the speed from before. False when none ran. */
    public fun end(setSpeed: (Double) -> Unit): Boolean {
        setSpeed(from ?: return false)
        from = null
        return true
    }
}

/** The brightness of the screen or of the window around the player, which the platform's view gives. */
@KitePlayerInternalApi
@HiddenFromObjC
public interface PictureBrightness {
    /** From 0 to 1. */
    public var level: Float

    /** Gives back the brightness from before the first change. */
    public fun restore()
}

/** How near an edge, in dp or points, a finger belongs to the gestures of the system. */
@KitePlayerInternalApi
@HiddenFromObjC
public const val EDGE_GESTURES: Float = 32f

/**
 * A finger that goes up or down over the picture: on the left half it changes the brightness, and on the right half the
 * volume (#1622). The height of the picture stands for all of a level.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public class PictureLevels private constructor(
    private val brightness: PictureBrightness?,
    private val from: Float,
    private val ceiling: Float,
) {
    private val top = cbrt(ceiling)

    /** The finger is [up] of the height above the place it came down at. Answers the line for the new level. */
    public fun move(up: Float, words: PlayerControlsStrings, setVolume: (Float) -> Unit): PlayerControlsNote {
        if (brightness != null) {
            val level = (from + up).coerceIn(0f, 1f)
            brightness.level = level
            return PlayerControlsNote("${words.brightness}: ${words.volumeLevel(level)}", level)
        }
        val level = (from + up).coerceIn(0f, top)
        setVolume(if (level >= top) ceiling else level * level * level)
        return volumeNote(level, words).copy(level = level / top, mark = (1f / top).takeIf { top > 1f })
    }

    public companion object {
        /**
         * Starts at [x] and [y] of a picture of [width] by [height], or answers null for a finger that came down within
         * [edge] of a side, and on the left of a platform without [brightness].
         */
        public fun begin(
            x: Float, y: Float, width: Float, height: Float, edge: Float, volume: Float, ceiling: Float, brightness: PictureBrightness?,
        ): PictureLevels? = when {
            x < edge || y < edge || x > width - edge || y > height - edge -> null
            x > width / 2 -> PictureLevels(null, cbrt(volume), ceiling.coerceAtLeast(1f))
            brightness == null -> null
            else -> PictureLevels(brightness, brightness.level, 1f)
        }
    }
}
