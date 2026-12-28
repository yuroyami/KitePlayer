package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayer
import kotlin.time.Duration

/**
 * What the default controls do beyond their buttons and their words. The Compose controls and the native
 * views take the same one.
 */
public class PlayerControlsOptions(
    /**
     * How long the sound takes to fade out before the sleep timer of the controls pauses, or zero for no fade.
     * Ten seconds by default. See [KitePlayer.setSleepTimer].
     */
    public val sleepFade: Duration = KitePlayer.DEFAULT_SLEEP_FADE,
    /**
     * Whether a row at the top shows the title of the item and a second line, such as the artist. Turn it off when
     * your application draws its own title. In a low player the title shows only when the row is there for a button.
     */
    public val showsTitle: Boolean = true,
    /**
     * The keys of a keyboard and what each does. An empty list turns them off. The arrows, Enter, the media keys and
     * Shift with a number, which presses a button of your own, stay as they are.
     */
    public val shortcuts: List<PlayerControlsShortcut> = PlayerControlsShortcut.Default,
) {
    init {
        require(sleepFade.isFinite() && sleepFade >= Duration.ZERO) { "sleepFade must be finite and not negative, was $sleepFade" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is PlayerControlsOptions && sleepFade == other.sleepFade && showsTitle == other.showsTitle &&
            shortcuts == other.shortcuts

    override fun hashCode(): Int = 31 * (31 * sleepFade.hashCode() + showsTitle.hashCode()) + shortcuts.hashCode()

    override fun toString(): String = "PlayerControlsOptions(sleepFade=$sleepFade, showsTitle=$showsTitle, shortcuts=$shortcuts)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        sleepFade: Duration = this.sleepFade,
        showsTitle: Boolean = this.showsTitle,
        shortcuts: List<PlayerControlsShortcut> = this.shortcuts,
    ): PlayerControlsOptions = PlayerControlsOptions(sleepFade = sleepFade, showsTitle = showsTitle, shortcuts = shortcuts)

    public companion object {
        /** The defaults, one instance for every default parameter. */
        public val Default: PlayerControlsOptions = PlayerControlsOptions()
    }
}
