package io.github.yuroyami.kiteplayer.view

import kotlin.jvm.JvmOverloads

/** Which row of the default controls a [PlayerControlsButton] stands in. */
public enum class PlayerControlsPlace {
    /** The row at the top of the player, at its end. It shows only while something stands in it. */
    Top,

    /** The row of buttons at the bottom, between the volume and the menus of the player. */
    Bottom,
}

/**
 * The buttons of the default controls that an application can leave out, for example the speed for a
 * live channel. The full screen and the picture in picture buttons show only with an action, so they
 * need no entry here.
 */
public enum class PlayerControlsStandardButton {
    /** The two moves through a queue. */
    PreviousAndNext,

    /** The mute button, and the volume bar where there is one. */
    Volume,

    /** The menu of the audio tracks. */
    Audio,

    /** The menu of the subtitle tracks. */
    Subtitles,

    /** The menu of the qualities. */
    Quality,

    /** The menu of the speeds. */
    Speed,

    /** The menu of the chapters, inside the menu for more. */
    Chapters,

    /**
     * The menu of the ways the picture fills the player, inside the menu for more. Without it a pinch of
     * the picture changes nothing either.
     */
    PictureSize,

    /** The menu of the sleep timer, inside the menu for more. */
    SleepTimer,

    /** The panel of the sound, which shows only with [PlayerControlsOptions.soundParts]. */
    Sound,

    /** The panel of the look and the timing of the subtitles. */
    SubtitleLook,

    /** The numbers of the player, which show only with [PlayerControlsOptions.showsStatistics]. */
    Statistics,

    /** The entry that locks the controls against touches, inside the menu for more. */
    Lock,
}

/**
 * The picture of a [PlayerControlsButton], as an outline on a grid of 24 by 24 units with the origin at
 * the top left. The controls draw it in their own colour and at the sharpness of the screen.
 *
 * [pathData] is what the `d` attribute of a `path` in an SVG file holds, so an icon of an icon set
 * works as it is. With [stroked] the outline is a line two units wide with round ends, and without it
 * the outline is filled. Keep the icon in a value and use it again, as it is read only once then.
 *
 * @throws IllegalArgumentException if [pathData] is not a path.
 */
public class PlayerControlsIcon @JvmOverloads constructor(
    /** The outline, in the language of SVG paths. */
    public val pathData: String,
    /** True for a line along the outline, and false for a filled shape. */
    public val stroked: Boolean = false,
) {
    internal val layers: List<IconLayer> =
        listOf(IconLayer(if (stroked) IconKind.Stroked else IconKind.Filled, parsePathData(pathData)))

    override fun equals(other: Any?): Boolean =
        this === other || other is PlayerControlsIcon && pathData == other.pathData && stroked == other.stroked

    override fun hashCode(): Int = 31 * pathData.hashCode() + stroked.hashCode()

    override fun toString(): String = "PlayerControlsIcon(pathData=$pathData, stroked=$stroked)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(pathData: String = this.pathData, stroked: Boolean = this.stroked): PlayerControlsIcon =
        PlayerControlsIcon(pathData, stroked)
}

/**
 * A button of the application in the default controls of a native view, such as a heart, a share button
 * or a chapter list. A view takes a list of them as its `controlsButtons`.
 *
 * To change a button while the player plays, give the view a new list with a changed [copy] in it. In a
 * player too narrow for every button, the ones with no place stand in the menu for more, by the rule
 * that the buttons of the player follow. A button is reached by the focus of a keyboard or a D-pad and
 * by a screen reader, which reads [name].
 */
public class PlayerControlsButton @JvmOverloads constructor(
    /** The application's own name for this button, which no other button of the list has. */
    public val id: String,
    /** What the button is called in a menu and for a screen reader, in the language of the viewer. */
    public val name: String,
    /** The picture on the button. */
    public val icon: PlayerControlsIcon,
    /** The row the button stands in. */
    public val place: PlayerControlsPlace = PlayerControlsPlace.Bottom,
    /** Whether the button is on, for one that is on or off, and null for a button that only acts. */
    public val isOn: Boolean? = null,
    /** False for a button that shows and cannot be pressed now. */
    public val isEnabled: Boolean = true,
    /** What a press does. It runs on the thread of the view. */
    public val onPress: () -> Unit,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlayerControlsButton) return false
        return looksLike(other) && onPress == other.onPress
    }

    /** True when [other] shows the same, whatever a press on it does. */
    internal fun looksLike(other: PlayerControlsButton): Boolean = id == other.id &&
        name == other.name &&
        icon == other.icon &&
        place == other.place &&
        isOn == other.isOn &&
        isEnabled == other.isEnabled

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + icon.hashCode()
        result = 31 * result + place.hashCode()
        result = 31 * result + isOn.hashCode()
        result = 31 * result + isEnabled.hashCode()
        result = 31 * result + onPress.hashCode()
        return result
    }

    override fun toString(): String =
        "PlayerControlsButton(id=$id, name=$name, icon=$icon, place=$place, isOn=$isOn, isEnabled=$isEnabled, " +
            "onPress=$onPress)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        id: String = this.id,
        name: String = this.name,
        icon: PlayerControlsIcon = this.icon,
        place: PlayerControlsPlace = this.place,
        isOn: Boolean? = this.isOn,
        isEnabled: Boolean = this.isEnabled,
        onPress: () -> Unit = this.onPress,
    ): PlayerControlsButton = PlayerControlsButton(id, name, icon, place, isOn, isEnabled, onPress)
}

/** True when both lists show the same buttons, whatever a press on them does. */
internal fun List<PlayerControlsButton>.lookLike(other: List<PlayerControlsButton>): Boolean =
    size == other.size && indices.all { this[it].looksLike(other[it]) }
