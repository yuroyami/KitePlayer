package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.vector.ImageVector
import io.github.yuroyami.kiteplayer.view.PlayerControlsPlace
import io.github.yuroyami.kiteplayer.view.PlayerControlsStandardButton

/**
 * A button of the application in [KitePlayerControls], such as a heart, a share button or a chapter list.
 *
 * To change a button while the player plays, compose the controls with a changed list. In a player too
 * narrow for every button, the ones with no place stand in the menu for more, by the rule that the
 * buttons of the player follow: an own button keeps its place longer than the quality and the speed. It
 * is reached by the focus of a keyboard or a D-pad and by a screen reader, which reads [name].
 *
 * For anything that is not a button with an icon, [KitePlayerControls] takes content of your own.
 */
@Immutable
public class KitePlayerControlsButton(
    /** The application's own name for this button, which no other button of the list has. */
    public val id: String,
    /** What the button is called in a menu and for a screen reader, in the language of the viewer. */
    public val name: String,
    /** The picture on the button, drawn in the colour of [KitePlayerControlsStyle.contentColor]. */
    public val icon: ImageVector,
    /** The row the button stands in. */
    public val place: PlayerControlsPlace = PlayerControlsPlace.Bottom,
    /** Whether the button is on, for one that is on or off, and null for a button that only acts. */
    public val isOn: Boolean? = null,
    /** False for a button that shows and cannot be pressed now. */
    public val isEnabled: Boolean = true,
    /** What a press does. */
    public val onPress: () -> Unit,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KitePlayerControlsButton) return false
        return id == other.id &&
            name == other.name &&
            icon == other.icon &&
            place == other.place &&
            isOn == other.isOn &&
            isEnabled == other.isEnabled &&
            onPress == other.onPress
    }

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
        "KitePlayerControlsButton(id=$id, name=$name, icon=${icon.name}, place=$place, isOn=$isOn, isEnabled=$isEnabled, " +
            "onPress=$onPress)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        id: String = this.id,
        name: String = this.name,
        icon: ImageVector = this.icon,
        place: PlayerControlsPlace = this.place,
        isOn: Boolean? = this.isOn,
        isEnabled: Boolean = this.isEnabled,
        onPress: () -> Unit = this.onPress,
    ): KitePlayerControlsButton = KitePlayerControlsButton(id, name, icon, place, isOn, isEnabled, onPress)
}

/** What an application adds to the controls and leaves out of them. */
internal class ControlsAdditions(
    val buttons: List<KitePlayerControlsButton> = emptyList(),
    val hiddenButtons: Set<PlayerControlsStandardButton> = emptySet(),
    val topContent: (@Composable RowScope.() -> Unit)? = null,
    val bottomContent: (@Composable RowScope.() -> Unit)? = null,
    val onBack: (() -> Unit)? = null,
    /** What the pointer turns into while it hides, which a test without a screen replaces. */
    val hiddenPointer: androidx.compose.ui.input.pointer.PointerIcon = HiddenPointer,
)
