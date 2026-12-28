package io.github.yuroyami.kiteplayer.view

/** A key of a keyboard that the default controls can listen to. [label] is what stands on it. */
public enum class PlayerControlsKey(public val label: String) {
    A("A"), B("B"), C("C"), D("D"), E("E"), F("F"), G("G"), H("H"), I("I"),
    J("J"), K("K"), L("L"), M("M"), N("N"), O("O"), P("P"), Q("Q"), R("R"),
    S("S"), T("T"), U("U"), V("V"), W("W"), X("X"), Y("Y"), Z("Z"),
    Digit0("0"), Digit1("1"), Digit2("2"), Digit3("3"), Digit4("4"),
    Digit5("5"), Digit6("6"), Digit7("7"), Digit8("8"), Digit9("9"),
    Space("Space"), PageUp("Page Up"), PageDown("Page Down"), Home("Home"), End("End"), Comma(","), Period(".");

    /** The number on the key, or null for another key. */
    internal val digit: Int? get() = if (this in Digit0..Digit9) ordinal - Digit0.ordinal else null
}

/** What a key asks of the default controls. */
public enum class PlayerControlsCommand {
    /** Plays while the player is paused, and pauses otherwise. */
    TogglePlay,
    Play,
    Pause,

    /** Opens the next item of the queue. */
    Next,

    /** Starts the item again, or near its start opens the one before. */
    Previous,

    /** Moves ahead by [PlayerControlsModel.SeekStep]. A key held down runs on. */
    Forward,

    /** Moves back by [PlayerControlsModel.SeekStep]. A key held down runs on. */
    Back,
    NextChapter,
    PreviousChapter,

    /** Goes to the start of the item. */
    ToStart,

    /** Goes to the end of the item, or of what a live stream has. */
    ToEnd,

    /** Goes to as many tenths of the item as the number on the key says, so 3 goes to 30 percent. */
    ToTenth,

    /** Shows the picture after this one. A player that plays is paused first. */
    NextPicture,

    /** Shows the picture before this one. A player that plays is paused first. */
    PreviousPicture,

    /** Takes the next higher speed of the speed menu. */
    Faster,

    /** Takes the next lower speed of the speed menu. */
    Slower,
    ToggleMute,

    /** Takes the subtitles away, and brings back the track that showed last. */
    ToggleSubtitles,

    /** Shows the next subtitle track, and after the last one none. */
    NextSubtitles,

    /** Plays the next audio track, and after the last one the first. */
    NextAudio,
    AudioMenu,
    SubtitleMenu,
    QualityMenu,
    SpeedMenu,

    /** Goes to the live edge of a live stream. */
    GoLive,

    /** Opens an item that failed again. */
    Retry,
    FullScreen,
    PictureInPicture,

    /** Presses the button that skips an intro or an ad, or opens the next item. */
    Skip,

    /** Shows the numbers of the player, or takes them away. See [PlayerControlsOptions.showsStatistics]. */
    Statistics,

    /** Shows the list of the keys that do something now. */
    ShowShortcuts,
}

/**
 * One key of the default controls and what it does, in the list of [PlayerControlsOptions.shortcuts].
 *
 * A key may stand in the list more than once. The first entry that can do something now is the one used, so L
 * goes to the live edge of a live stream and moves ahead in a film. A key with nothing to do is left to the
 * application, and so is every key with Ctrl, Alt or Cmd. The keys work while the player has the focus, so they do
 * nothing while the viewer types somewhere else.
 */
public class PlayerControlsShortcut private constructor(
    /** The key. */
    public val key: PlayerControlsKey,
    /** Whether Shift is held too. A key without Shift does not hear one with it. */
    public val shift: Boolean,
    /** What the key does, or null for one that calls [onPress]. */
    public val command: PlayerControlsCommand?,
    /** What the list of the keys calls an action of the application, or null for a command of the player. */
    public val name: String?,
    /** The action of the application, or null for a command of the player. */
    public val onPress: (() -> Unit)?,
) {
    /** A key that does a [command] of the player. */
    public constructor(key: PlayerControlsKey, command: PlayerControlsCommand, shift: Boolean = false) :
        this(key, shift, command, name = null, onPress = null)

    /** A key that calls [onPress], which the list of the keys calls [name]. */
    public constructor(key: PlayerControlsKey, name: String, shift: Boolean = false, onPress: () -> Unit) :
        this(key, shift, command = null, name = name, onPress = onPress)

    override fun equals(other: Any?): Boolean =
        this === other || other is PlayerControlsShortcut &&
            key == other.key && shift == other.shift && command == other.command && name == other.name && onPress == other.onPress

    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + shift.hashCode()
        result = 31 * result + command.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + onPress.hashCode()
        return result
    }

    override fun toString(): String =
        "PlayerControlsShortcut(key=$key, shift=$shift, command=$command, name=$name, onPress=$onPress)"

    public companion object {
        /**
         * The keys the controls have by themselves. Space and K play or pause, J and L move back and ahead, the
         * numbers go to a tenth of the film, Home and End to its ends, and Page Up and Page Down to another chapter.
         * M mutes, F is full screen, P is picture in picture, N and B open the next and the previous item, and V
         * turns the subtitles on or off. A, C, Q and S open the menus of the audio, the subtitles, the quality and the
         * speed, and Shift with A or C takes the next track. The comma and the full stop go one picture back and
         * ahead, and with Shift they change the speed. L goes to the edge of a live stream, R tries a failed item
         * again, I skips an intro or an ad, D shows the statistics and H shows this list. Take some out or add your own with `Default + PlayerControlsShortcut(...)`.
         */
        public val Default: List<PlayerControlsShortcut> = listOf(
            PlayerControlsShortcut(PlayerControlsKey.Space, PlayerControlsCommand.TogglePlay),
            PlayerControlsShortcut(PlayerControlsKey.K, PlayerControlsCommand.TogglePlay),
            PlayerControlsShortcut(PlayerControlsKey.J, PlayerControlsCommand.Back),
            PlayerControlsShortcut(PlayerControlsKey.L, PlayerControlsCommand.GoLive),
            PlayerControlsShortcut(PlayerControlsKey.L, PlayerControlsCommand.Forward),
            PlayerControlsShortcut(PlayerControlsKey.N, PlayerControlsCommand.Next),
            PlayerControlsShortcut(PlayerControlsKey.B, PlayerControlsCommand.Previous),
            PlayerControlsShortcut(PlayerControlsKey.PageUp, PlayerControlsCommand.NextChapter),
            PlayerControlsShortcut(PlayerControlsKey.PageDown, PlayerControlsCommand.PreviousChapter),
            PlayerControlsShortcut(PlayerControlsKey.Home, PlayerControlsCommand.ToStart),
            PlayerControlsShortcut(PlayerControlsKey.End, PlayerControlsCommand.ToEnd),
        ) + (PlayerControlsKey.Digit0..PlayerControlsKey.Digit9).let { digits ->
            PlayerControlsKey.entries.filter { it in digits }.map { PlayerControlsShortcut(it, PlayerControlsCommand.ToTenth) }
        } + listOf(
            PlayerControlsShortcut(PlayerControlsKey.Period, PlayerControlsCommand.NextPicture),
            PlayerControlsShortcut(PlayerControlsKey.Comma, PlayerControlsCommand.PreviousPicture),
            PlayerControlsShortcut(PlayerControlsKey.Period, PlayerControlsCommand.Faster, shift = true),
            PlayerControlsShortcut(PlayerControlsKey.Comma, PlayerControlsCommand.Slower, shift = true),
            PlayerControlsShortcut(PlayerControlsKey.S, PlayerControlsCommand.SpeedMenu),
            PlayerControlsShortcut(PlayerControlsKey.M, PlayerControlsCommand.ToggleMute),
            PlayerControlsShortcut(PlayerControlsKey.V, PlayerControlsCommand.ToggleSubtitles),
            PlayerControlsShortcut(PlayerControlsKey.C, PlayerControlsCommand.SubtitleMenu),
            PlayerControlsShortcut(PlayerControlsKey.C, PlayerControlsCommand.NextSubtitles, shift = true),
            PlayerControlsShortcut(PlayerControlsKey.A, PlayerControlsCommand.AudioMenu),
            PlayerControlsShortcut(PlayerControlsKey.A, PlayerControlsCommand.NextAudio, shift = true),
            PlayerControlsShortcut(PlayerControlsKey.Q, PlayerControlsCommand.QualityMenu),
            PlayerControlsShortcut(PlayerControlsKey.F, PlayerControlsCommand.FullScreen),
            PlayerControlsShortcut(PlayerControlsKey.P, PlayerControlsCommand.PictureInPicture),
            PlayerControlsShortcut(PlayerControlsKey.R, PlayerControlsCommand.Retry),
            PlayerControlsShortcut(PlayerControlsKey.I, PlayerControlsCommand.Skip),
            PlayerControlsShortcut(PlayerControlsKey.D, PlayerControlsCommand.Statistics),
            PlayerControlsShortcut(PlayerControlsKey.H, PlayerControlsCommand.ShowShortcuts),
        )
    }
}
