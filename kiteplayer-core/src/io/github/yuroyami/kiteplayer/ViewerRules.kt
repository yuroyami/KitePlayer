package io.github.yuroyami.kiteplayer

/**
 * What the viewer may do with a [MediaItem], such as a safety course that must be watched in full (#1810).
 *
 * The rules hold for whatever a viewer presses: the default controls and their keys, the lock screen, a headset, a car,
 * the media keys of a desktop and the window of picture in picture. A call that the app makes itself, such as
 * [KitePlayer.seek], always works.
 */
public class ViewerRules(
    /** Where the viewer may jump to in the item. */
    public val seeking: ViewerSeeking = ViewerSeeking.Anywhere,
    /**
     * False to let the viewer choose no speed above normal. A faster speed that the viewer chose in an item
     * before goes back to normal when this one begins. One that the app set stays.
     */
    public val fasterSpeed: Boolean = true,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is ViewerRules && seeking == other.seeking && fasterSpeed == other.fasterSpeed

    override fun hashCode(): Int = 31 * seeking.hashCode() + fasterSpeed.hashCode()

    override fun toString(): String = "ViewerRules(seeking=$seeking, fasterSpeed=$fasterSpeed)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(seeking: ViewerSeeking = this.seeking, fasterSpeed: Boolean = this.fasterSpeed): ViewerRules =
        ViewerRules(seeking, fasterSpeed)
}

/** Where a viewer may jump to in an item. See [ViewerRules.seeking]. */
public enum class ViewerSeeking {
    /** Anywhere. */
    Anywhere,

    /**
     * Back, and forward again up to [Progress.furthest]. A jump past it lands there. The next item of the queue opens
     * once this one was seen to its end. An item that states no length has no such end, so the next one opens at any time.
     */
    UpToFurthest,

    /** Nowhere. The other items of the queue open once this one was seen to its end. */
    Nowhere,
}
