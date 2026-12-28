package io.github.yuroyami.kiteplayer

import kotlin.jvm.JvmStatic
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Asks whether somebody still watches, and pauses when nobody answers (#1790). See [PlayerConfig.viewerCheck].
 *
 * The count starts again with each act of a viewer: a press, a key or a touch on the ready made controls, a press on
 * the lock screen, a headset, a car or a media key, [KitePlayer.pause] with [PauseReason.Viewer] or
 * [PauseReason.Remote], and [KitePlayer.reportViewerAct]. The app's own commands do not count. Only time in which the
 * player plays counts.
 *
 * At the limit [PlayerSnapshot.asksViewer] is true for [wait], and the ready made controls show a button with the
 * question. After that the player pauses with [PauseReason.NoViewer]. A later play starts a new count.
 *
 * @property after how long the player plays without an act before it asks, or null for no limit in time.
 * @property items how many items play to their end without an act before it asks, or null for no limit in items.
 * @property wait how long it plays on and waits for an answer. Zero pauses at the limit, with no question.
 * @property atItemEnd whether the pause waits for the end of the item. An item with no known end pauses at once.
 *
 * @throws IllegalArgumentException when both limits are null, when one is not positive, or when [wait] is negative or
 *   not finite.
 */
public class ViewerCheck @Throws(IllegalArgumentException::class) constructor(
    public val after: Duration? = null,
    public val items: Int? = null,
    public val wait: Duration = 1.minutes,
    public val atItemEnd: Boolean = false,
) {
    init {
        require(after != null || items != null) { "a check needs a limit, in time or in items" }
        require(after == null || after > Duration.ZERO && after.isFinite()) { "after must be positive and finite, was $after" }
        require(items == null || items > 0) { "items must be positive, was $items" }
        require(!wait.isNegative() && wait.isFinite()) { "wait must be zero or a finite positive duration, was $wait" }
    }

    /** [after] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val afterMillis: Long? get() = after?.inWholeMilliseconds

    /** [wait] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val waitMillis: Long get() = wait.inWholeMilliseconds

    override fun equals(other: Any?): Boolean = this === other || other is ViewerCheck &&
        after == other.after && items == other.items && wait == other.wait && atItemEnd == other.atItemEnd

    override fun hashCode(): Int =
        31 * (31 * (31 * after.hashCode() + items.hashCode()) + wait.hashCode()) + atItemEnd.hashCode()

    override fun toString(): String = "ViewerCheck(after=$after, items=$items, wait=$wait, atItemEnd=$atItemEnd)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        after: Duration? = this.after,
        items: Int? = this.items,
        wait: Duration = this.wait,
        atItemEnd: Boolean = this.atItemEnd,
    ): ViewerCheck = ViewerCheck(after, items, wait, atItemEnd)

    public companion object {
        /** A check with its times in milliseconds. For Java, which cannot make a [Duration]. */
        @JvmStatic
        @Throws(IllegalArgumentException::class)
        public fun ofMillis(afterMillis: Long?, items: Int?, waitMillis: Long, atItemEnd: Boolean): ViewerCheck =
            ViewerCheck(afterMillis?.milliseconds, items, waitMillis.milliseconds, atItemEnd)
    }
}
