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
    /**
     * Whether a button skips what [io.github.yuroyami.kiteplayer.Chapter.skipType] names, such as an intro, and an ad that
     * may be skipped, also while the controls are hidden. For a film without such chapters, give their times with
     * [KitePlayer.setItemChapters].
     */
    public val showsSkipButton: Boolean = true,
    /** The side of the player the button to skip stands on. */
    public val skipPlace: PlayerControlsSkipPlace = PlayerControlsSkipPlace.End,
    /**
     * How long the credits of an item play before the next item of the queue opens by itself, with the seconds on the
     * button and a second button to stay. Null, the default, waits for a press.
     */
    public val nextCountdown: Duration? = null,
    /** Whether the media keys that reach the player and the button of a headset work while the controls are locked. */
    public val lockKeepsMediaKeys: Boolean = true,
    /**
     * What the panel of the sound offers, in the menu for more. Empty, the default, leaves the panel out. A part that
     * the sound cannot use now does not show, such as the equalizer while a receiver decodes the sound itself.
     */
    public val soundParts: Set<PlayerControlsSoundPart> = emptySet(),
    /**
     * What the panel of the subtitles offers, in the menu for more while a subtitle track is selected. All of it by
     * default. Leave the size and the background out while the player follows the caption look of the system, which
     * stands above them.
     */
    public val subtitleParts: Set<PlayerControlsSubtitlePart> = PlayerControlsSubtitlePart.entries.toSet(),
    /**
     * Whether the menu for more and the key D open the numbers a support person asks for: the formats, the decoder, the
     * dropped pictures, the buffer and the speed of the network. Off by default.
     */
    public val showsStatistics: Boolean = false,
    /** Whether the pointer of a mouse hides together with the controls while the film plays. It comes back when it moves. */
    public val hidesPointer: Boolean = true,
    /** What the wheel of a mouse does over the picture. */
    public val wheel: PlayerControlsWheel = PlayerControlsWheel.Automatic,
) {
    init {
        require(nextCountdown == null || nextCountdown.isFinite() && nextCountdown > Duration.ZERO) { "nextCountdown must be finite and more than zero, was $nextCountdown" }
        require(sleepFade.isFinite() && sleepFade >= Duration.ZERO) { "sleepFade must be finite and not negative, was $sleepFade" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is PlayerControlsOptions && sleepFade == other.sleepFade && showsTitle == other.showsTitle &&
            shortcuts == other.shortcuts && showsSkipButton == other.showsSkipButton && skipPlace == other.skipPlace &&
            nextCountdown == other.nextCountdown && lockKeepsMediaKeys == other.lockKeepsMediaKeys &&
            soundParts == other.soundParts && subtitleParts == other.subtitleParts &&
            showsStatistics == other.showsStatistics && hidesPointer == other.hidesPointer && wheel == other.wheel

    override fun hashCode(): Int {
        var result = sleepFade.hashCode()
        result = 31 * result + showsTitle.hashCode()
        result = 31 * result + shortcuts.hashCode()
        result = 31 * result + showsSkipButton.hashCode()
        result = 31 * result + skipPlace.hashCode()
        result = 31 * result + nextCountdown.hashCode()
        result = 31 * result + lockKeepsMediaKeys.hashCode()
        result = 31 * result + soundParts.hashCode()
        result = 31 * result + subtitleParts.hashCode()
        result = 31 * result + showsStatistics.hashCode()
        result = 31 * result + hidesPointer.hashCode()
        result = 31 * result + wheel.hashCode()
        return result
    }

    override fun toString(): String =
        "PlayerControlsOptions(sleepFade=$sleepFade, showsTitle=$showsTitle, shortcuts=$shortcuts, " +
            "showsSkipButton=$showsSkipButton, skipPlace=$skipPlace, nextCountdown=$nextCountdown, " +
            "lockKeepsMediaKeys=$lockKeepsMediaKeys, soundParts=$soundParts, subtitleParts=$subtitleParts, " +
            "showsStatistics=$showsStatistics, hidesPointer=$hidesPointer, wheel=$wheel)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        sleepFade: Duration = this.sleepFade,
        showsTitle: Boolean = this.showsTitle,
        shortcuts: List<PlayerControlsShortcut> = this.shortcuts,
        showsSkipButton: Boolean = this.showsSkipButton,
        skipPlace: PlayerControlsSkipPlace = this.skipPlace,
        nextCountdown: Duration? = this.nextCountdown,
        lockKeepsMediaKeys: Boolean = this.lockKeepsMediaKeys,
        soundParts: Set<PlayerControlsSoundPart> = this.soundParts,
        subtitleParts: Set<PlayerControlsSubtitlePart> = this.subtitleParts,
        showsStatistics: Boolean = this.showsStatistics,
        hidesPointer: Boolean = this.hidesPointer,
        wheel: PlayerControlsWheel = this.wheel,
    ): PlayerControlsOptions =
        PlayerControlsOptions(
            sleepFade, showsTitle, shortcuts, showsSkipButton, skipPlace, nextCountdown, lockKeepsMediaKeys, soundParts, subtitleParts,
            showsStatistics, hidesPointer, wheel,
        )

    public companion object {
        /** The defaults, one instance for every default parameter. */
        public val Default: PlayerControlsOptions = PlayerControlsOptions()
    }
}

/** The side of the player that the button to skip an intro or an ad stands on, above the bar. */
public enum class PlayerControlsSkipPlace { Start, End }
