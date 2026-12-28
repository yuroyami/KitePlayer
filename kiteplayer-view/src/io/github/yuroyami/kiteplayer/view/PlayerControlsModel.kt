@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.InterstitialPlayback
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PauseReason
import io.github.yuroyami.kiteplayer.PlaybackStats
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.SleepTimer
import io.github.yuroyami.kiteplayer.StepDirection
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.internal.ViewerPresses
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/** The menus of the default controls. */
public enum class PlayerControlsMenu { Audio, Subtitles, Quality, Speed, Chapters, PictureSize, SleepTimer }

/** One entry of a menu: what it is called, and whether it is the one in use. */
public class PlayerControlsOption(
    /** The words for this option, from [PlayerControlsStrings]. */
    public val label: String,
    /** True for the option the player uses now. */
    public val selected: Boolean,
    /**
     * What the option stands for: the track, the quality or the speed. It stays the same while the
     * list around it changes, and [PlayerControlsModel.select] finds the option by it.
     */
    public val key: String = "",
) {
    /** The constructor from before [key], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        label: String,
        selected: Boolean,
    ) : this(
        label, selected, key = "",
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlayerControlsOption) return false
        return label == other.label &&
            selected == other.selected &&
            key == other.key
    }

    override fun hashCode(): Int {
        var result = label.hashCode()
        result = 31 * result + selected.hashCode()
        result = 31 * result + key.hashCode()
        return result
    }

    override fun toString(): String =
        "PlayerControlsOption(label=$label, selected=$selected, key=$key)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        label: String = this.label,
        selected: Boolean = this.selected,
        key: String = this.key,
    ): PlayerControlsOption = PlayerControlsOption(
        label = label,
        selected = selected,
        key = key,
    )

    /** The copy from before [key], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        label: String = this.label,
        selected: Boolean = this.selected,
    ): PlayerControlsOption = PlayerControlsOption(
        label, selected, key = this.key,
    )
}

/**
 * Everything the default controls show at one moment, with nothing about how to draw it. A native
 * view draws its controls from this and from nothing else.
 *
 * [fraction] and [buffered] are parts of the duration, from 0 to 1. [volumeLevel] is the slider's
 * value, which follows hearing: the player's volume is the level cubed.
 */
public class PlayerControlsSnapshot(
    /** True while the controls show. */
    public val visible: Boolean = true,
    /** True when the play button offers play, and false when it offers pause. */
    public val showsPlay: Boolean = true,
    /** True when a queue with more than one item is open and its buttons are not left out, so previous and next have a place. */
    public val hasQueue: Boolean = false,
    /** True when the previous button does something: it goes back, or starts the item again. */
    public val canGoPrevious: Boolean = false,
    public val canGoNext: Boolean = false,
    public val position: Duration = Duration.ZERO,
    /** How long the item is, or null when it is live or not measured. */
    public val duration: Duration? = null,
    /** True when the player can seek and the item has a duration, so the seek bar has a place. */
    public val seekable: Boolean = false,
    /** Where a running scrub would land, or null when no scrub runs. */
    public val scrubTarget: Duration? = null,
    /** Where the seek bar's thumb stands: the scrub target while a scrub runs, else the position. */
    public val fraction: Float = 0f,
    /** The buffered parts of the item, each as a range of fractions. */
    public val buffered: List<ClosedFloatingPointRange<Float>> = emptyList(),
    /** [position] as text. */
    public val positionText: String = "0:00",
    /** [duration] as text, or null without one. */
    public val durationText: String? = null,
    /** [scrubTarget] as text, or null when no scrub runs. */
    public val scrubText: String? = null,
    /** What a screen reader says the seek bar stands at, in whole seconds. */
    public val seekBarValueText: String = "0:00",
    /** The volume slider's value, from 0, silence, to 1, the volume at unity. */
    public val volumeLevel: Float = 1f,
    public val muted: Boolean = false,
    /** What a screen reader says the volume stands at. */
    public val volumeText: String = "",
    public val audioTracks: List<PlayerControlsOption> = emptyList(),
    /** The subtitle tracks, after an off option. Empty when the item has none. */
    public val subtitleTracks: List<PlayerControlsOption> = emptyList(),
    /** The qualities, after an automatic option. Empty when the stream has no variants. */
    public val qualities: List<PlayerControlsOption> = emptyList(),
    public val speeds: List<PlayerControlsOption> = emptyList(),
    /** True when the application gave a full screen action. */
    public val canFullScreen: Boolean = false,
    /** True when the application gave a picture in picture action. */
    public val canPictureInPicture: Boolean = false,
    /**
     * How far the picture, or a scrub, is behind the live edge of a live stream with a window, or
     * null for every other item. The seek bar then stands for the window, and its right end is
     * live.
     */
    public val behindLive: Duration? = null,
    /** The length the seek bar stands for: the duration, or the window of a live stream. */
    public val seekLength: Duration? = null,
    /** True while the player opens or waits for data, once that lasts for half a second. */
    public val loading: Boolean = false,
    /**
     * What to say of an item that failed, or null. [PlayerControlsModel.retry] opens it again.
     */
    public val errorText: String? = null,
    /** True when a failed item may play when it is opened again, so the button to try again has a place. */
    public val canRetry: Boolean = false,
    /**
     * True while the application shows the player full screen, as
     * [PlayerControlsModel.isFullScreen] says.
     */
    public val fullScreen: Boolean = false,
    /** The buttons of the application, as [PlayerControlsModel.buttons] says. */
    public val buttons: List<PlayerControlsButton> = emptyList(),
    /** The buttons the application left out, as [PlayerControlsModel.hiddenButtons] says. */
    public val hiddenButtons: Set<PlayerControlsStandardButton> = emptySet(),
    /** The choices of the menus that stand inside the menu for more. [options] reads them too. */
    public val moreChoices: Map<PlayerControlsMenu, List<PlayerControlsOption>> = emptyMap(),
    /** The title of the chapter at the scrub target, or at the position while no scrub runs. Null for none. */
    public val chapterText: String? = null,
    /** Where chapters begin on the seek bar, as fractions, without the one at its start. */
    public val chapterMarks: List<Float> = emptyList(),
    /** The fractions of the seek bar with a dot, for the markers that ask for one. */
    public val markerDots: List<Float> = emptyList(),
    /**
     * What the row at the top calls the item: its title, the title tag of the file, or the file name. Null with
     * nothing open, and with [PlayerControlsOptions.showsTitle] off.
     */
    public val title: String? = null,
    /** The second line of that row, such as the artist or the episode, or null. */
    public val subtitle: String? = null,
    /** True when a button leaves the player, because [PlayerControlsModel.onBack] is set. */
    public val canGoBack: Boolean = false,
    /**
     * What the button that skips something says now, such as `Skip intro`, or null for no such button. It shows
     * whether the controls do or not, and a press is [PlayerControlsModel.skip].
     */
    public val skipText: String? = null,
    /** What the button beside it says that stops the countdown to the next item, or null while nothing counts. */
    public val skipStopText: String? = null,
    /**
     * True while the controls are locked against touches. [visible] is false then, and a touch shows [lockText]
     * and nothing else. See [PlayerControlsModel.lock].
     */
    public val locked: Boolean = false,
    /** What stands beside the lock for a moment after a touch, or null while no lock shows. */
    public val lockText: String? = null,
    /** True when the menu for more offers to lock the controls. */
    public val canLock: Boolean = false,
    /** The panels that have something to offer now, for the menu for more. */
    public val panels: Set<PlayerControlsPanel> = emptySet(),
    /** The panel that is open, or null. See [PlayerControlsModel.openPanel]. */
    public val panel: PlayerControlsPanel? = null,
    /** The rows of the open panel, with the values the player has now. */
    public val rows: List<PlayerControlsRow> = emptyList(),
    /** A line to show over the picture for a moment, whether the controls show or not, or null. */
    public val note: PlayerControlsNote? = null,
    /** True while the pointer of a mouse is to hide over the picture. A [PlayerControlsModel.poke] brings it back. */
    public val hidesPointer: Boolean = false,
    /** How far the buttons beside play go back and forward, or null while they have no place. See [PlayerControlsModel.stepBy]. */
    public val stepLength: Duration? = null,
) {
    /** The constructor from before [behindLive], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        visible: Boolean = true,
        showsPlay: Boolean = true,
        hasQueue: Boolean = false,
        canGoPrevious: Boolean = false,
        canGoNext: Boolean = false,
        position: Duration = Duration.ZERO,
        duration: Duration? = null,
        seekable: Boolean = false,
        scrubTarget: Duration? = null,
        fraction: Float = 0f,
        buffered: List<ClosedFloatingPointRange<Float>> = emptyList(),
        positionText: String = "0:00",
        durationText: String? = null,
        scrubText: String? = null,
        seekBarValueText: String = "0:00",
        volumeLevel: Float = 1f,
        muted: Boolean = false,
        volumeText: String = "",
        audioTracks: List<PlayerControlsOption> = emptyList(),
        subtitleTracks: List<PlayerControlsOption> = emptyList(),
        qualities: List<PlayerControlsOption> = emptyList(),
        speeds: List<PlayerControlsOption> = emptyList(),
        canFullScreen: Boolean = false,
        canPictureInPicture: Boolean = false,
    ) : this(
        visible, showsPlay, hasQueue, canGoPrevious, canGoNext, position, duration, seekable,
        scrubTarget, fraction, buffered, positionText, durationText, scrubText, seekBarValueText,
        volumeLevel, muted, volumeText, audioTracks, subtitleTracks, qualities, speeds,
        canFullScreen, canPictureInPicture, behindLive = null,
    )

    /** The choices of [menu], in the order a menu shows them. */
    public fun options(menu: PlayerControlsMenu): List<PlayerControlsOption> = when (menu) {
        PlayerControlsMenu.Audio -> audioTracks
        PlayerControlsMenu.Subtitles -> subtitleTracks
        PlayerControlsMenu.Quality -> qualities
        PlayerControlsMenu.Speed -> speeds
        else -> moreChoices[menu].orEmpty()
    }

    /** True when [menu] leaves something to choose and its button is not left out, so it has a place. */
    public fun offers(menu: PlayerControlsMenu): Boolean = when (menu) {
        PlayerControlsMenu.Audio -> audioTracks.size > 1 && PlayerControlsStandardButton.Audio !in hiddenButtons
        PlayerControlsMenu.Subtitles -> subtitleTracks.isNotEmpty() && PlayerControlsStandardButton.Subtitles !in hiddenButtons
        // The automatic option and one variant leave nothing to choose.
        PlayerControlsMenu.Quality -> qualities.size > 2 && PlayerControlsStandardButton.Quality !in hiddenButtons
        PlayerControlsMenu.Speed -> speeds.isNotEmpty() && PlayerControlsStandardButton.Speed !in hiddenButtons
        PlayerControlsMenu.Chapters -> options(menu).size > 1 && PlayerControlsStandardButton.Chapters !in hiddenButtons
        PlayerControlsMenu.PictureSize -> options(menu).isNotEmpty() && PlayerControlsStandardButton.PictureSize !in hiddenButtons
        PlayerControlsMenu.SleepTimer -> options(menu).isNotEmpty() && PlayerControlsStandardButton.SleepTimer !in hiddenButtons
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlayerControlsSnapshot) return false
        return visible == other.visible &&
            showsPlay == other.showsPlay &&
            hasQueue == other.hasQueue &&
            canGoPrevious == other.canGoPrevious &&
            canGoNext == other.canGoNext &&
            position == other.position &&
            duration == other.duration &&
            seekable == other.seekable &&
            scrubTarget == other.scrubTarget &&
            fraction.compareTo(other.fraction) == 0 &&
            buffered == other.buffered &&
            positionText == other.positionText &&
            durationText == other.durationText &&
            scrubText == other.scrubText &&
            seekBarValueText == other.seekBarValueText &&
            volumeLevel.compareTo(other.volumeLevel) == 0 &&
            muted == other.muted &&
            volumeText == other.volumeText &&
            audioTracks == other.audioTracks &&
            subtitleTracks == other.subtitleTracks &&
            qualities == other.qualities &&
            speeds == other.speeds &&
            canFullScreen == other.canFullScreen &&
            canPictureInPicture == other.canPictureInPicture &&
            behindLive == other.behindLive &&
            seekLength == other.seekLength &&
            loading == other.loading &&
            errorText == other.errorText &&
            canRetry == other.canRetry &&
            fullScreen == other.fullScreen &&
            buttons == other.buttons &&
            hiddenButtons == other.hiddenButtons &&
            moreChoices == other.moreChoices &&
            chapterText == other.chapterText &&
            chapterMarks == other.chapterMarks &&
            markerDots == other.markerDots &&
            title == other.title &&
            subtitle == other.subtitle &&
            canGoBack == other.canGoBack &&
            skipText == other.skipText &&
            skipStopText == other.skipStopText &&
            locked == other.locked &&
            lockText == other.lockText &&
            canLock == other.canLock &&
            panels == other.panels &&
            panel == other.panel &&
            rows == other.rows &&
            note == other.note &&
            hidesPointer == other.hidesPointer &&
            stepLength == other.stepLength
    }

    override fun hashCode(): Int {
        var result = visible.hashCode()
        result = 31 * result + showsPlay.hashCode()
        result = 31 * result + hasQueue.hashCode()
        result = 31 * result + canGoPrevious.hashCode()
        result = 31 * result + canGoNext.hashCode()
        result = 31 * result + position.hashCode()
        result = 31 * result + duration.hashCode()
        result = 31 * result + seekable.hashCode()
        result = 31 * result + scrubTarget.hashCode()
        result = 31 * result + fraction.hashCode()
        result = 31 * result + buffered.hashCode()
        result = 31 * result + positionText.hashCode()
        result = 31 * result + durationText.hashCode()
        result = 31 * result + scrubText.hashCode()
        result = 31 * result + seekBarValueText.hashCode()
        result = 31 * result + volumeLevel.hashCode()
        result = 31 * result + muted.hashCode()
        result = 31 * result + volumeText.hashCode()
        result = 31 * result + audioTracks.hashCode()
        result = 31 * result + subtitleTracks.hashCode()
        result = 31 * result + qualities.hashCode()
        result = 31 * result + speeds.hashCode()
        result = 31 * result + canFullScreen.hashCode()
        result = 31 * result + canPictureInPicture.hashCode()
        result = 31 * result + behindLive.hashCode()
        result = 31 * result + seekLength.hashCode()
        result = 31 * result + loading.hashCode()
        result = 31 * result + errorText.hashCode()
        result = 31 * result + canRetry.hashCode()
        result = 31 * result + fullScreen.hashCode()
        result = 31 * result + buttons.hashCode()
        result = 31 * result + hiddenButtons.hashCode()
        result = 31 * result + moreChoices.hashCode()
        result = 31 * result + chapterText.hashCode()
        result = 31 * result + chapterMarks.hashCode()
        result = 31 * result + markerDots.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + subtitle.hashCode()
        result = 31 * result + canGoBack.hashCode()
        result = 31 * result + skipText.hashCode()
        result = 31 * result + skipStopText.hashCode()
        result = 31 * result + locked.hashCode()
        result = 31 * result + lockText.hashCode()
        result = 31 * result + canLock.hashCode()
        result = 31 * result + panels.hashCode()
        result = 31 * result + panel.hashCode()
        result = 31 * result + rows.hashCode()
        result = 31 * result + note.hashCode()
        result = 31 * result + hidesPointer.hashCode()
        result = 31 * result + stepLength.hashCode()
        return result
    }

    override fun toString(): String =
        "PlayerControlsSnapshot(visible=$visible, showsPlay=$showsPlay, hasQueue=$hasQueue, " +
            "canGoPrevious=$canGoPrevious, canGoNext=$canGoNext, position=$position, " +
            "duration=$duration, seekable=$seekable, scrubTarget=$scrubTarget, fraction=$fraction, " +
            "buffered=$buffered, positionText=$positionText, durationText=$durationText, " +
            "scrubText=$scrubText, seekBarValueText=$seekBarValueText, volumeLevel=$volumeLevel, " +
            "muted=$muted, volumeText=$volumeText, audioTracks=$audioTracks, " +
            "subtitleTracks=$subtitleTracks, qualities=$qualities, speeds=$speeds, " +
            "canFullScreen=$canFullScreen, canPictureInPicture=$canPictureInPicture, " +
            "behindLive=$behindLive, seekLength=$seekLength, loading=$loading, " +
            "errorText=$errorText, canRetry=$canRetry, fullScreen=$fullScreen, buttons=$buttons, " +
            "hiddenButtons=$hiddenButtons, moreChoices=$moreChoices, chapterText=$chapterText, " +
            "chapterMarks=$chapterMarks, markerDots=$markerDots, title=$title, subtitle=$subtitle, canGoBack=$canGoBack, " +
            "skipText=$skipText, skipStopText=$skipStopText, " +
            "locked=$locked, lockText=$lockText, canLock=$canLock, panels=$panels, panel=$panel, rows=$rows, " +
            "note=$note, hidesPointer=$hidesPointer, stepLength=$stepLength)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        visible: Boolean = this.visible,
        showsPlay: Boolean = this.showsPlay,
        hasQueue: Boolean = this.hasQueue,
        canGoPrevious: Boolean = this.canGoPrevious,
        canGoNext: Boolean = this.canGoNext,
        position: Duration = this.position,
        duration: Duration? = this.duration,
        seekable: Boolean = this.seekable,
        scrubTarget: Duration? = this.scrubTarget,
        fraction: Float = this.fraction,
        buffered: List<ClosedFloatingPointRange<Float>> = this.buffered,
        positionText: String = this.positionText,
        durationText: String? = this.durationText,
        scrubText: String? = this.scrubText,
        seekBarValueText: String = this.seekBarValueText,
        volumeLevel: Float = this.volumeLevel,
        muted: Boolean = this.muted,
        volumeText: String = this.volumeText,
        audioTracks: List<PlayerControlsOption> = this.audioTracks,
        subtitleTracks: List<PlayerControlsOption> = this.subtitleTracks,
        qualities: List<PlayerControlsOption> = this.qualities,
        speeds: List<PlayerControlsOption> = this.speeds,
        canFullScreen: Boolean = this.canFullScreen,
        canPictureInPicture: Boolean = this.canPictureInPicture,
        behindLive: Duration? = this.behindLive,
        seekLength: Duration? = this.seekLength,
        loading: Boolean = this.loading,
        errorText: String? = this.errorText,
        canRetry: Boolean = this.canRetry,
        fullScreen: Boolean = this.fullScreen,
        buttons: List<PlayerControlsButton> = this.buttons,
        hiddenButtons: Set<PlayerControlsStandardButton> = this.hiddenButtons,
        moreChoices: Map<PlayerControlsMenu, List<PlayerControlsOption>> = this.moreChoices,
        chapterText: String? = this.chapterText,
        chapterMarks: List<Float> = this.chapterMarks,
        markerDots: List<Float> = this.markerDots,
        title: String? = this.title,
        subtitle: String? = this.subtitle,
        canGoBack: Boolean = this.canGoBack,
        skipText: String? = this.skipText,
        skipStopText: String? = this.skipStopText,
        locked: Boolean = this.locked,
        lockText: String? = this.lockText,
        canLock: Boolean = this.canLock,
        panels: Set<PlayerControlsPanel> = this.panels,
        panel: PlayerControlsPanel? = this.panel,
        rows: List<PlayerControlsRow> = this.rows,
        note: PlayerControlsNote? = this.note,
        hidesPointer: Boolean = this.hidesPointer,
        stepLength: Duration? = this.stepLength,
    ): PlayerControlsSnapshot = PlayerControlsSnapshot(
        visible = visible,
        showsPlay = showsPlay,
        hasQueue = hasQueue,
        canGoPrevious = canGoPrevious,
        canGoNext = canGoNext,
        position = position,
        duration = duration,
        seekable = seekable,
        scrubTarget = scrubTarget,
        fraction = fraction,
        buffered = buffered,
        positionText = positionText,
        durationText = durationText,
        scrubText = scrubText,
        seekBarValueText = seekBarValueText,
        volumeLevel = volumeLevel,
        muted = muted,
        volumeText = volumeText,
        audioTracks = audioTracks,
        subtitleTracks = subtitleTracks,
        qualities = qualities,
        speeds = speeds,
        canFullScreen = canFullScreen,
        canPictureInPicture = canPictureInPicture,
        behindLive = behindLive,
        seekLength = seekLength,
        loading = loading,
        errorText = errorText,
        canRetry = canRetry,
        fullScreen = fullScreen,
        buttons = buttons,
        hiddenButtons = hiddenButtons,
        moreChoices = moreChoices,
        chapterText = chapterText,
        chapterMarks = chapterMarks,
        markerDots = markerDots,
        title = title,
        subtitle = subtitle,
        canGoBack = canGoBack,
        skipText = skipText,
        skipStopText = skipStopText,
        locked = locked,
        lockText = lockText,
        canLock = canLock,
        panels = panels,
        panel = panel,
        rows = rows,
        note = note,
        hidesPointer = hidesPointer,
        stepLength = stepLength,
    )

    /** The copy from before [behindLive], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        visible: Boolean = this.visible,
        showsPlay: Boolean = this.showsPlay,
        hasQueue: Boolean = this.hasQueue,
        canGoPrevious: Boolean = this.canGoPrevious,
        canGoNext: Boolean = this.canGoNext,
        position: Duration = this.position,
        duration: Duration? = this.duration,
        seekable: Boolean = this.seekable,
        scrubTarget: Duration? = this.scrubTarget,
        fraction: Float = this.fraction,
        buffered: List<ClosedFloatingPointRange<Float>> = this.buffered,
        positionText: String = this.positionText,
        durationText: String? = this.durationText,
        scrubText: String? = this.scrubText,
        seekBarValueText: String = this.seekBarValueText,
        volumeLevel: Float = this.volumeLevel,
        muted: Boolean = this.muted,
        volumeText: String = this.volumeText,
        audioTracks: List<PlayerControlsOption> = this.audioTracks,
        subtitleTracks: List<PlayerControlsOption> = this.subtitleTracks,
        qualities: List<PlayerControlsOption> = this.qualities,
        speeds: List<PlayerControlsOption> = this.speeds,
        canFullScreen: Boolean = this.canFullScreen,
        canPictureInPicture: Boolean = this.canPictureInPicture,
    ): PlayerControlsSnapshot = PlayerControlsSnapshot(
        visible, showsPlay, hasQueue, canGoPrevious, canGoNext, position, duration, seekable,
        scrubTarget, fraction, buffered, positionText, durationText, scrubText, seekBarValueText,
        volumeLevel, muted, volumeText, audioTracks, subtitleTracks, qualities, speeds,
        canFullScreen, canPictureInPicture, behindLive = this.behindLive,
    )
}

/** The side buttons that have something to do, for [placeSideButtons]. */
internal fun PlayerControlsSnapshot.sideButtons(): List<SideButton> = SideButton.entries.filter { button ->
    when (button) {
        SideButton.Mute -> PlayerControlsStandardButton.Volume !in hiddenButtons
        SideButton.PictureInPicture -> canPictureInPicture
        SideButton.FullScreen -> canFullScreen
        SideButton.Lock -> canLock
        SideButton.Sound -> PlayerControlsPanel.Sound in panels
        SideButton.SubtitleLook -> PlayerControlsPanel.Subtitles in panels
        SideButton.Statistics -> PlayerControlsPanel.Statistics in panels
        else -> offers(button.menu!!)
    }
}

/** Where each button goes in rows with [room] and [topRoom], each button [size] wide. */
internal fun PlayerControlsSnapshot.places(room: Float, topRoom: Float, size: Float, side: List<SideButton> = sideButtons()): ControlsPlaces =
    placeControls(side, buttons.map { it.place }, room, topRoom, size)

/** The menu that this button opens, or null for one that acts at once. */
internal val SideButton.menu: PlayerControlsMenu?
    get() = when (this) {
        SideButton.Audio -> PlayerControlsMenu.Audio
        SideButton.Subtitles -> PlayerControlsMenu.Subtitles
        SideButton.Quality -> PlayerControlsMenu.Quality
        SideButton.Speed -> PlayerControlsMenu.Speed
        SideButton.Chapters -> PlayerControlsMenu.Chapters
        SideButton.PictureSize -> PlayerControlsMenu.PictureSize
        SideButton.SleepTimer -> PlayerControlsMenu.SleepTimer
        else -> null
    }

/** What this button is called while the controls show [now]. */
internal fun SideButton.label(now: PlayerControlsSnapshot, words: PlayerControlsStrings): String = when (this) {
    SideButton.Mute -> if (now.muted) words.unmute else words.mute
    SideButton.Audio -> words.audio
    SideButton.Subtitles -> words.subtitles
    SideButton.Quality -> words.quality
    SideButton.Speed -> words.speed
    SideButton.Chapters -> words.chapters
    SideButton.PictureSize -> words.pictureSize
    SideButton.SleepTimer -> words.sleepTimer
    SideButton.Lock -> words.lock
    SideButton.Sound -> words.sound
    SideButton.SubtitleLook -> words.subtitleLook
    SideButton.Statistics -> words.statistics
    SideButton.PictureInPicture -> words.pictureInPicture
    SideButton.FullScreen -> if (now.fullScreen) words.exitFullScreen else words.fullScreen
}

/** The icon of this button while the controls show [now]. */
internal fun SideButton.icon(now: PlayerControlsSnapshot): List<IconLayer> = when (this) {
    SideButton.Mute -> if (now.muted) ControlIconShapes.Muted else ControlIconShapes.Volume
    SideButton.Audio -> ControlIconShapes.Audio
    SideButton.Subtitles -> ControlIconShapes.Subtitles
    SideButton.Quality -> ControlIconShapes.Quality
    SideButton.Speed -> ControlIconShapes.Speed
    SideButton.PictureInPicture -> ControlIconShapes.PictureInPicture
    SideButton.FullScreen -> if (now.fullScreen) ControlIconShapes.ExitFullScreen else ControlIconShapes.FullScreen
    // Their menus stand inside the menu for more, which has the one icon.
    SideButton.Chapters, SideButton.PictureSize, SideButton.SleepTimer, SideButton.Sound, SideButton.SubtitleLook, SideButton.Statistics -> ControlIconShapes.More
    SideButton.Lock -> ControlIconShapes.Lock
}

/** Does what a press on this button does, for one that opens no menu. */
internal fun SideButton.act(model: PlayerControlsModel) {
    when (this) {
        SideButton.Mute -> model.toggleMute()
        SideButton.PictureInPicture -> model.enterPictureInPicture()
        SideButton.FullScreen -> model.toggleFullScreen()
        SideButton.Lock -> model.lock()
        SideButton.Sound -> model.openPanel(PlayerControlsPanel.Sound)
        SideButton.SubtitleLook -> model.openPanel(PlayerControlsPanel.Subtitles)
        SideButton.Statistics -> model.openPanel(PlayerControlsPanel.Statistics)
        else -> Unit
    }
}

/** What the open panel is called. */
internal fun PlayerControlsPanel.title(words: PlayerControlsStrings): String = when (this) {
    PlayerControlsPanel.Sound -> words.sound
    PlayerControlsPanel.Subtitles -> words.subtitleLook
    PlayerControlsPanel.Statistics -> words.statistics
}

/** The times as one line: `1:23 / 4:56`, or how far a live stream is behind. */
internal val PlayerControlsSnapshot.timesText: String get() = durationText?.let { "$positionText / $it" } ?: positionText

/** The time a scrub would land on, with the title of its chapter under it, or null while no scrub runs. */
internal val PlayerControlsSnapshot.scrubLines: String? get() = scrubText?.let { time -> chapterText?.let { "$time\n$it" } ?: time }

/** The player as the controls use it, so the model can be tested against a script. */
internal interface ControlsPlayer {
    val state: StateFlow<PlayerSnapshot>
    val progress: StateFlow<Progress>
    val stats: StateFlow<PlaybackStats>
    val interstitial: StateFlow<InterstitialPlayback?>
    val volumeCeiling: Float
    fun position(): Duration
    fun play()
    fun pause()
    fun requestSeek(to: Duration, mode: SeekMode)
    fun setSpeed(value: Double)
    fun setVolume(value: Float)
    fun setMuted(value: Boolean)
    fun setSubtitlePosition(value: Float)

    /** Keeps subtitles above the controls, which cover [bottom] of the output, or none for 0 (#648). */
    fun setControlsInset(bottom: Float)
    fun setSleepTimer(timer: SleepTimer?, fade: Duration)
    fun setVideoScale(mode: VideoScale)
    fun setVideoTransform(value: VideoTransform)

    /** Makes a change of a panel that the player takes at once. */
    fun make(change: PanelChange)
    suspend fun alignSubtitle()
    suspend fun seekToLiveEdge()
    suspend fun stepFrame(direction: StepDirection)
    suspend fun skipInterstitial()
    suspend fun next()

    /** [next] at the end of the countdown, which no viewer pressed. */
    suspend fun nextByItself() = next()

    /** The viewer touched, pressed or turned something (#1790). */
    fun viewerActed() = Unit
    suspend fun previous()
    suspend fun selectTrack(kind: TrackKind, track: TrackId?)
    suspend fun selectSecondarySubtitle(track: TrackId?)
    suspend fun selectVariant(index: Int?)
}

private class RealPlayer(private val player: KitePlayer) : ControlsPlayer {
    private val presses = ViewerPresses(player)
    override val state: StateFlow<PlayerSnapshot> get() = player.state
    override val progress: StateFlow<Progress> get() = player.progress
    override val stats: StateFlow<PlaybackStats> get() = player.stats
    override val interstitial: StateFlow<InterstitialPlayback?> get() = player.interstitial
    override val volumeCeiling: Float get() = player.volumeCeiling
    override fun position(): Duration = player.position()
    override fun play() = player.play()
    override fun pause() = player.pause(PauseReason.Viewer)
    override fun requestSeek(to: Duration, mode: SeekMode) = presses.requestSeek(to, mode)
    override fun setSpeed(value: Double) = presses.setSpeed(value)
    override fun setVolume(value: Float) = player.setVolume(value)
    override fun setMuted(value: Boolean) = player.setMuted(value)
    override fun setSubtitlePosition(value: Float) = player.setSubtitlePosition(value)

    override fun setControlsInset(bottom: Float) = player.setControlsInset(bottom)
    override fun setSleepTimer(timer: SleepTimer?, fade: Duration) = player.setSleepTimer(timer, fade)
    override fun setVideoScale(mode: VideoScale) = player.setVideoScale(mode)
    override fun setVideoTransform(value: VideoTransform) = player.setVideoTransform(value)
    override fun make(change: PanelChange) = player.make(change)
    override suspend fun alignSubtitle() = player.alignSubtitle()
    override suspend fun seekToLiveEdge() = presses.seekToLiveEdge()
    override suspend fun stepFrame(direction: StepDirection) = presses.stepFrame(direction)
    override suspend fun skipInterstitial() {
        val _ = player.skipInterstitial()
    }
    override suspend fun next() = presses.next()
    override suspend fun nextByItself() = presses.nextByItself()
    override fun viewerActed() = player.reportViewerAct()
    override suspend fun previous() = presses.previousOrRestart()
    override suspend fun selectTrack(kind: TrackKind, track: TrackId?) {
        player.selectTrack(kind, track)
    }
    override suspend fun selectSecondarySubtitle(track: TrackId?) {
        player.selectSecondarySubtitle(track)
    }
    override suspend fun selectVariant(index: Int?) = player.selectVariant(index)
}

/**
 * The default controls of a native view, without the drawing: what they show, as [state], and what
 * a press does, as the functions below. `KitePlayerView`, `KitePlayerUIView` and `KitePlayerAwtView`
 * each draw one of these with their own toolkit, and an application with a toolkit of its own can
 * do the same.
 *
 * It does what `KitePlayerControls` of `kiteplayer-compose-ui` does:
 * - The controls hide [hideAfter] after the last [poke], and only while the player plays. A scrub
 *   and a [hold] keep them up.
 * - A scrub starts with [beginScrub], moves with [moveScrub] and ends with [endScrub] or
 *   [cancelScrub]. Each step asks the player to seek with [SeekMode.KeyframeThenRefine], which
 *   shows the nearest picture at once and settles on the exact one a moment later.
 * - While the controls show, subtitles move up above the part of the view given as [barShare], and
 *   settle back when they hide, unless the application moved them itself in between.
 * - A command the player refuses is logged through `KiteLog` and otherwise ignored.
 *
 * Use every member from one thread, the one [scope] runs on. [close] stops it; the scope and the
 * player stay the caller's.
 */
public class PlayerControlsModel internal constructor(
    private val target: ControlsPlayer,
    private val scope: CoroutineScope,
    strings: PlayerControlsStrings,
    private val hideAfter: Duration,
    private val speeds: List<Double>,
    /**
     * Runs the commands that wait for the player, such as a move to the next item. It is not
     * [scope] on purpose: the player stops an open whose caller was cancelled.
     */
    private val commands: CoroutineScope,
) {
    /**
     * Controls for [player], collected on [scope], with the words of [strings]. They hide
     * [hideAfter] after the last interaction.
     */
    public constructor(
        player: KitePlayer,
        scope: CoroutineScope,
        strings: PlayerControlsStrings = PlayerControlsStrings.Default,
        hideAfter: Duration = 3.seconds,
    ) : this(RealPlayer(player), scope, strings, hideAfter, DefaultControlsSpeeds, CoroutineScope(SupervisorJob() + Dispatchers.Default))

    /**
     * How long the platform recommends the controls stay up, given [hideAfter] (#653). Android's
     * view answers with the accessibility manager's recommended timeout for controls, which honours
     * a user's longer time to take action. Read at every start of the timeout, so a change of the
     * setting reaches the next one. The default keeps [hideAfter].
     */
    internal var recommendedHideAfter: (Duration) -> Duration = { it }

    /** Whether a screen reader runs now, which keeps the controls up. A view answers for its platform. */
    internal var screenReaderRuns: () -> Boolean = { false }

    private val skips = SkipState()
    private var locked = false
    private var lockShown = false
    private var asksToLeave = false
    private var lockJob: Job? = null
    private var unlockJob: Job? = null
    private var visible = true
    private var held = false
    private var hideJob: Job? = null
    private var playRequested = target.state.value.playRequested
    private var failed = target.state.value.status == PlaybackStatus.Failed
    private val scrub = SeekScrub(
        snapshot = { target.state.value },
        progress = { target.progress.value },
        position = { target.position() },
        seek = { to -> send("requestSeek") { requestSeek(to, SeekMode.KeyframeThenRefine) } },
        seekToLive = { launch("seekToLiveEdge") { seekToLiveEdge() } },
    )
    private var loading = false
    private var loadingJob: Job? = null
    private val lift = SubtitleLift(target)
    private var menusOf: PlayerSnapshot? = null
    private var menusAtChapter = -1
    private var menusWithSleepLeft: Int? = null
    private var pinch: PicturePinch? = null
    private var entries: Map<PlayerControlsMenu, List<MenuEntry>> = emptyMap()
    private var choices: Map<PlayerControlsMenu, List<PlayerControlsOption>> = emptyMap()
    private var moreChoices: Map<PlayerControlsMenu, List<PlayerControlsOption>> = emptyMap()
    private var panel: PlayerControlsPanel? = null
        set(value) {
            if (field == value) return
            field = value
            followStatistics()
        }

    /** What the panel of the statistics shows, or null while it is closed. */
    private var reading: PanelReading? = null
    private var readingJob: Job? = null

    /** The size of the view in pixels, which the statistics show. */
    internal var viewSize: VideoSize? = null

    /** Puts text where the viewer can paste it, or null where the platform has no such place. */
    internal var copyText: ((String) -> Unit)? = null
    private var closed = false
    private var note: PlayerControlsNote? = null
    private var noteJob: Job? = null

    /** Every word the controls show or a screen reader says. Assigning rebuilds [state]. */
    public var strings: PlayerControlsStrings = strings
        set(value) {
            field = value
            menusOf = null
            publish()
        }

    /** What the full screen button does, or null for no such button. */
    public var onFullScreen: (() -> Unit)? = null
        set(value) {
            field = value
            publish()
        }

    /** What the back button at the top does, or null for no such button. */
    public var onBack: (() -> Unit)? = null
        set(value) {
            field = value
            publish()
        }

    /** What the picture in picture button does, or null for no such button. */
    public var onPictureInPicture: (() -> Unit)? = null
        set(value) {
            field = value
            publish()
        }

    /**
     * The part of the view's height that the controls cover at its bottom, from 0 to 1. While the
     * controls show, subtitles stand above it. 0, the default, moves nothing.
     */
    public var barShare: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            applyLift()
        }

    /** True while the application shows the player full screen, so the button offers the way back. */
    public var isFullScreen: Boolean = false
        set(value) {
            field = value
            publish()
        }

    /**
     * The buttons of the application, in the order they stand in. Assign a new list to change one while
     * the player plays. Of two buttons with the same [PlayerControlsButton.id] the first one shows.
     */
    public var buttons: List<PlayerControlsButton> = emptyList()
        set(value) {
            field = value.distinctBy { it.id }
            publish()
        }

    /** The buttons of the player to leave out, for example the speed for a live channel. */
    public var hiddenButtons: Set<PlayerControlsStandardButton> = emptySet()
        set(value) {
            field = value.toSet()
            publish()
        }

    /** What the controls do beyond their buttons and their words. */
    public var options: PlayerControlsOptions = PlayerControlsOptions.Default
        set(value) {
            field = value
            followSkips()
            publish()
        }

    private val snapshots = MutableStateFlow(build())

    /** What the controls show now. */
    public val state: StateFlow<PlayerControlsSnapshot> = snapshots.asStateFlow()

    private val watch: Job = scope.launch {
        launch {
            target.state.collect { snapshot ->
                scrub.endIfItemChanged()
                watchLoading(snapshot)
                val failedNow = snapshot.status == PlaybackStatus.Failed
                if (failedNow && !failed) {
                    failed = true
                    show()
                } else if (snapshot.playRequested != playRequested || failedNow != failed) {
                    failed = failedNow
                    playRequested = snapshot.playRequested
                    rearm()
                }
                followSkips()
                publish()
                // Its sound or its subtitles are gone, so an open panel has nothing left to change.
                if (panel != null && this@PlayerControlsModel.state.value.panel == null) closePanel()
            }
        }
        launch { merge(target.progress, target.interstitial).collect { followSkips(); publish() } }
    }

    init {
        rearm()
    }

    /** Plays when the button offers play, and pauses otherwise. On a failed item it is [retry]. */
    public fun togglePlay() {
        poke()
        if (showsPlay(target.state.value)) send("play") { play() } else send("pause") { pause() }
    }

    /** Plays, whatever the button offers. */
    public fun play() {
        poke()
        send("play") { play() }
    }

    /** Pauses, whatever the button offers. */
    public fun pause() {
        poke()
        send("pause") { pause() }
    }

    /** Opens an item that failed again, at the position it reached. */
    public fun retry() {
        if (target.state.value.status == PlaybackStatus.Failed) play()
    }

    /** Goes to the live edge of a live stream. */
    public fun goLive() {
        poke()
        launch("seekToLiveEdge") { seekToLiveEdge() }
    }

    /** Starts the item again, or near its start opens the one before, as [KitePlayer.previousOrRestart] does. */
    public fun previous() {
        poke()
        launch("previous") { previous() }
    }

    /** Opens the next item of the queue, keeping the play or pause intent. */
    public fun next() {
        poke()
        launch("next") { next() }
    }

    /**
     * Starts a scrub at [fraction] of the seek bar. Ignored when the item cannot seek. A scrub belongs
     * to the item it starts on, and ends when the player opens another one.
     */
    public fun beginScrub(fraction: Float) {
        if (!scrub.seekable) return
        scrub.begin(fraction)
        poke()
    }

    /** Moves a running scrub to [fraction] of the seek bar. Ignored when no scrub runs. */
    public fun moveScrub(fraction: Float) {
        if (!scrub.running) return
        scrub.move(fraction)
        publish()
    }

    /** Ends a scrub where it stands. The player is already on its way there. */
    public fun endScrub() {
        scrub.end()
        poke()
    }

    /** Ends a scrub and returns the player to where it was when the scrub started. */
    public fun cancelScrub() {
        if (!scrub.running) return
        scrub.cancel()
        poke()
    }

    /** Jumps [delta] from the position, or from the scrub target while a scrub runs. */
    public fun stepBy(delta: Duration) {
        if (!scrub.seekable) return
        scrub.step(delta)
        poke()
    }

    /**
     * [stepBy] that leaves hidden controls hidden, so the next press of an arrow is a step too and
     * not a move of the focus (#1369). False when nothing can seek.
     */
    internal fun stepBehindHiddenControls(delta: Duration): Boolean {
        if (!scrub.seekable) return false
        scrub.step(delta)
        publish()
        return true
    }

    /**
     * Where a sideways drag over the picture puts a scrub that started at fraction [from], after the
     * finger moved [dragShare] of the picture's width. The width stands for the whole item, or for
     * ten minutes of a longer one.
     */
    public fun pictureScrubFraction(from: Float, dragShare: Float): Float =
        from + dragShare * (scrub.span?.let(::pictureScrubShare) ?: return from)

    /** Sets the volume to [level] cubed. Moving the slider above 0 also takes the mute off. */
    public fun setVolumeLevel(level: Float) {
        setLevel(level)
        poke()
    }

    private fun setLevel(level: Float) {
        val wanted = level.coerceIn(0f, 1f)
        send("setVolume") { setVolume(volumeOf(wanted)) }
        if (wanted > 0f && target.state.value.muted) send("setMuted") { setMuted(false) }
    }

    /**
     * The wheel of a mouse turned [notches] up, over the seek bar or over the rest, and a trackpad gives parts of a
     * notch. False when [PlayerControlsOptions.wheel] leaves the wheel to what stands around the player.
     */
    internal fun wheel(notches: Float, overSeekBar: Boolean): Boolean {
        if (closed || locked) return false
        val move = wheelMove(options.wheel, notches, overSeekBar, inBrowser = false, target.state.value, scrub.seekable) ?: return false
        val step = move.step
        val span = scrub.span
        if (step != null && span != null) {
            note(timeNote(target.position(), step, span, strings))
            scrub.step(step)
        } else {
            move.level?.let(::setLevel)
            note(volumeNote(move.level ?: 1f, strings))
        }
        if (visible) poke()
        return true
    }

    private val taps = PictureTaps()
    private val holding = PictureHold()
    private var levels: PictureLevels? = null

    /** Changes the brightness for a drag over the picture, on a platform where the view can. */
    internal var brightness: PictureBrightness? = null

    /** A finger tapped the picture at [x], as a share of its width, and at [millis] (#1621). */
    internal fun tapPicture(x: Float, millis: Long) {
        if (locked) return pressLock()
        val steps = if (options.doubleTapSteps && scrub.seekable) taps.tap(x, millis, visible) else 0
        if (steps == 0) return toggleVisible()
        if (abs(steps) == 1 && taps.shownBefore != visible) if (taps.shownBefore) poke() else hide()
        scrub.step(if (steps < 0) -options.stepLength else options.stepLength)
        if (visible) poke()
        note(stepNote(steps, options.stepLength, strings))
    }

    /** A finger rests on the picture. False when that does nothing, and [endHold] ends it. */
    internal fun beginHold(): Boolean {
        val speed = options.holdSpeed
        if (closed || locked || !holding.begin(speed, target.state.value, ::setHoldSpeed)) return false
        note(PlayerControlsNote(strings.speedName(speed!!)), stays = true)
        return true
    }

    internal fun endHold() {
        if (!holding.end(::setHoldSpeed)) return
        noteJob?.cancel()
        note = null
        publish()
    }

    private fun setHoldSpeed(speed: Double) = send("setSpeed") { setSpeed(speed) }

    /** Whether a finger that goes up or down from [x] and [y] changes a level (#1622). All of it is in pixels or points. */
    internal fun beginLevel(x: Float, y: Float, width: Float, height: Float, edge: Float): Boolean {
        if (closed || locked || !options.dragsLevels) return false
        levels = PictureLevels.begin(x, y, width, height, edge, target.state.value.volume, target.volumeCeiling, brightness)
        return levels != null
    }

    /** The finger is [up] of the height above the place it came down at. */
    internal fun moveLevel(up: Float) {
        val now = levels?.move(up, strings) { value ->
            send("setVolume") { setVolume(value) }
            if (value > 0f && up > 0f && target.state.value.muted) send("setMuted") { setMuted(false) }
        } ?: return
        note(now)
    }

    internal fun endLevel() {
        levels = null
    }

    private fun note(now: PlayerControlsNote, stays: Boolean = false) {
        note = now
        noteJob?.cancel()
        if (stays) return publish()
        noteJob = scope.launch {
            delay(NoteTime)
            note = null
            publish()
        }
        publish()
    }

    /** Mutes, or takes the mute off. The volume stays where it is. */
    public fun toggleMute() {
        val next = !target.state.value.muted
        send("setMuted") { setMuted(next) }
        poke()
    }

    /**
     * Asks the player for option [index] of [menu], as [PlayerControlsSnapshot.options] lists them now.
     * A menu that stays open while the list can change passes the option itself.
     */
    public fun select(menu: PlayerControlsMenu, index: Int) {
        poke()
        entries[menu]?.getOrNull(index)?.let(::choose)
    }

    /**
     * Asks the player for [option] of [menu]. It is found by its [PlayerControlsOption.key], so the
     * option a viewer pressed is the one used however the list changed under an open menu, and one that
     * is gone does nothing.
     */
    public fun select(menu: PlayerControlsMenu, option: PlayerControlsOption) {
        poke()
        entries[menu]?.firstOrNull { it.key == option.key }?.let(::choose)
    }

    private fun choose(entry: MenuEntry) {
        when (val choice = entry.choice) {
            is MenuChoice.Track -> {
                val endsSecond = choice.endsSecondSubtitle(target.state.value)
                launch("selectTrack") {
                    if (endsSecond) selectSecondarySubtitle(null)
                    selectTrack(choice.kind, choice.id)
                }
            }
            is MenuChoice.Variant -> launch("selectVariant") { selectVariant(choice.index) }
            is MenuChoice.Speed -> send("setSpeed") { setSpeed(choice.speed) }
            is MenuChoice.ChapterAt -> send("requestSeek") { requestSeek(choice.start, SeekMode.KeyframeThenRefine) }
            is MenuChoice.PictureSize -> {
                setScale(choice.scale)
                setFraming(framingFor(choice, target.state.value.videoTransform))
            }
            is MenuChoice.Sleep -> send("setSleepTimer") { setSleepTimer(choice.timer, options.sleepFade) }
            MenuChoice.Keep -> Unit
        }
    }

    /**
     * Opens [panel] and shows the controls, which stay up until [closePanel]. Nothing for a panel that
     * [PlayerControlsSnapshot.panels] does not list.
     */
    public fun openPanel(panel: PlayerControlsPanel) {
        if (closed || locked || panel !in state.value.panels) return
        this.panel = panel
        poke()
    }

    /** Closes the open panel, and starts the timeout of the controls again. */
    public fun closePanel() {
        if (panel == null) return
        panel = null
        rearm()
        publish()
    }

    /** Reads the statistics once a second while their panel is open, and nothing else at any other time. */
    private fun followStatistics() {
        readingJob?.cancel()
        reading = null
        if (panel != PlayerControlsPanel.Statistics) return
        reading = PanelReading.first(target.stats.value, target.progress.value, viewSize, copies = copyText != null)
        readingJob = scope.launch {
            while (true) {
                delay(1.seconds)
                reading = reading?.next(target.stats.value, target.progress.value, viewSize)
                publish()
            }
        }
    }

    /** Presses the row [key] of the open panel: turns a switch, makes a choice or does what a button says. */
    public fun pressRow(key: String) {
        val open = panel ?: return
        val row = rowOf(key) ?: return
        change(pressChanges(open, row, target.state.value, options))
    }

    /** Moves the slider [key] of the open panel to [step], from 0 to its last one. */
    public fun setRow(key: String, step: Int) {
        val row = rowOf(key) ?: return
        change(slideChanges(row, step, target.state.value))
    }

    /** Moves the slider [key] of the open panel on [by] steps, as an arrow key or a button beside it does. */
    public fun moveRow(key: String, by: Int) {
        val row = rowOf(key) ?: return
        setRow(key, row.step + by)
    }

    /** The row as the player stands now, which is newer than what shows while two presses follow each other. */
    private fun rowOf(key: String): PlayerControlsRow? =
        panel?.let { open -> panelRows(open, target.state.value, options, strings, reading).firstOrNull { it.key == key } }

    private fun change(changes: List<PanelChange>) {
        for (change in changes) when (change) {
            PanelChange.AlignSubtitle -> launch("alignSubtitle") { alignSubtitle() }
            PanelChange.CopyText -> copyText?.invoke(panelText(state.value.rows))
            is PanelChange.SecondSubtitle -> launch("selectSecondarySubtitle") { selectSecondarySubtitle(change.track) }
            else -> send("a change of a panel") { make(change) }
        }
        poke()
    }

    private fun stepChapter(by: Int) {
        val to = chapterStep(target.state.value, target.position(), by) ?: return
        send("requestSeek") { requestSeek(to, SeekMode.KeyframeThenRefine) }
    }

    private fun setFraming(framing: VideoTransform) = send("setVideoTransform") { setVideoTransform(framing) }

    private fun setScale(scale: VideoScale) = send("setVideoScale") { setVideoScale(scale) }

    /**
     * A second finger came down on the picture of a player with the width over height [playerAspect]. False
     * when a pinch changes nothing, because there is no picture or the application left the menu of the
     * picture size out.
     */
    internal fun beginPinch(playerAspect: Float): Boolean {
        pinch = if (PlayerControlsStandardButton.PictureSize in hiddenButtons) null else PicturePinch.begin(target.state.value, playerAspect)
        return pinch != null
    }

    /** The fingers of a pinch are [factor] times as far apart as when it began. */
    internal fun movePinch(factor: Float) {
        pinch?.move(factor, ::setScale, ::setFraming)
    }

    /** The fingers of a pinch are gone. */
    internal fun endPinch() {
        pinch = null
    }

    /** Does what [command] says, for one that opens nothing. [key] is the one that asked, for its number. */
    internal fun run(command: PlayerControlsCommand, key: PlayerControlsKey? = null) {
        val words = strings
        val player = target.state.value
        when (command) {
            PlayerControlsCommand.TogglePlay -> togglePlay()
            PlayerControlsCommand.Play -> play()
            PlayerControlsCommand.Pause -> pause()
            PlayerControlsCommand.Next -> next()
            PlayerControlsCommand.Previous -> previous()
            PlayerControlsCommand.Forward -> stepBy(SeekStep)
            PlayerControlsCommand.Back -> stepBy(-SeekStep)
            PlayerControlsCommand.NextChapter -> stepChapter(1)
            PlayerControlsCommand.PreviousChapter -> stepChapter(-1)
            PlayerControlsCommand.ToStart -> jumpTo(0f)
            PlayerControlsCommand.ToEnd -> jumpTo(1f)
            PlayerControlsCommand.ToTenth -> key?.let { jumpTo(tenthOf(it)) }
            PlayerControlsCommand.NextPicture -> stepPicture(StepDirection.Forward)
            PlayerControlsCommand.PreviousPicture -> stepPicture(StepDirection.Backward)
            PlayerControlsCommand.Faster -> speedStep(speedEntries(player, speeds, words), player, 1)?.let(::choose)
            PlayerControlsCommand.Slower -> speedStep(speedEntries(player, speeds, words), player, -1)?.let(::choose)
            PlayerControlsCommand.ToggleMute -> toggleMute()
            PlayerControlsCommand.ToggleSubtitles -> subtitleSwitch.press(trackEntries(player, TrackKind.Subtitle, words))?.let(::choose)
            PlayerControlsCommand.NextSubtitles -> nextEntry(trackEntries(player, TrackKind.Subtitle, words))?.let(::choose)
            PlayerControlsCommand.NextAudio -> nextEntry(trackEntries(player, TrackKind.Audio, words))?.let(::choose)
            PlayerControlsCommand.GoLive -> goLive()
            PlayerControlsCommand.Retry -> retry()
            PlayerControlsCommand.Skip -> skip()
            PlayerControlsCommand.FullScreen -> toggleFullScreen()
            PlayerControlsCommand.PictureInPicture -> enterPictureInPicture()
            PlayerControlsCommand.Statistics ->
                if (panel == PlayerControlsPanel.Statistics) closePanel() else openPanel(PlayerControlsPanel.Statistics)
            PlayerControlsCommand.AudioMenu, PlayerControlsCommand.SubtitleMenu, PlayerControlsCommand.QualityMenu,
            PlayerControlsCommand.SpeedMenu, PlayerControlsCommand.ShowShortcuts,
            -> Unit
        }
    }

    private val subtitleSwitch = SubtitleSwitch()
    private var pictureStep: Job? = null

    private fun jumpTo(fraction: Float) {
        beginScrub(fraction)
        endScrub()
    }

    private fun stepPicture(direction: StepDirection) {
        // The first press only stops the film, and a step waits for the one before it.
        if (target.state.value.playRequested) return pause()
        if (pictureStep?.isActive == true) return
        pictureStep = launch("stepFrame") { stepFrame(direction) }
    }

    private fun can(command: PlayerControlsCommand): Boolean {
        val now = state.value
        val sides = now.sideButtons()
        return canRun(command, target.state.value, now.seekable, now.behindLive != null, now.hasQueue, now.skipText != null, target.progress.value) { it in sides }
    }

    /**
     * A press of [key] on a keyboard, with or without [shift]. True when it did something, and false for a key
     * that is left to the application. [repeated] is a key held down, which goes on only through the film. The view
     * opens the menu of a button in [openMenu], and the list of the keys in [showShortcuts].
     */
    internal fun key(
        key: PlayerControlsKey,
        shift: Boolean,
        repeated: Boolean,
        openMenu: (SideButton) -> Unit,
        showShortcuts: (List<String>) -> Unit,
    ): Boolean {
        if (locked) {
            if (!repeated) poke()
            return true
        }
        val own = ownButtonOf(key, shift)?.let(buttons::getOrNull)
        val shortcut = shortcutOf(options.shortcuts, key, shift, ::can)
        val command = shortcut?.command
        return when {
            own != null -> repeated || press(own.id)
            shortcut == null -> false
            repeated && (command == null || !runsOn(command)) -> true
            else -> {
                if (command != PlayerControlsCommand.Skip) poke()
                when (command) {
                    null -> shortcut.onPress?.invoke()
                    PlayerControlsCommand.AudioMenu, PlayerControlsCommand.SubtitleMenu, PlayerControlsCommand.QualityMenu, PlayerControlsCommand.SpeedMenu ->
                        sideButtonOf(command)?.let(openMenu)
                    PlayerControlsCommand.ShowShortcuts -> showShortcuts(shortcutLines(options.shortcuts, strings, ::can))
                    else -> run(command, key)
                }
                true
            }
        }
    }

    /**
     * Does what a press on [button] of [buttons] does. The button is found by its id, so the action is the
     * one it has now, and one that is gone or cannot be pressed does nothing.
     */
    public fun press(button: PlayerControlsButton) {
        press(button.id)
    }

    /** [press] by the id of the button, and false when there is no such button to press. */
    internal fun press(id: String): Boolean {
        poke()
        val button = buttons.firstOrNull { it.id == id && it.isEnabled } ?: return false
        button.onPress()
        return true
    }

    private fun followSkips() {
        if (closed) return
        if (skips.update(target.state.value, target.progress.value.position, target.interstitial.value, options, target.progress.value)) {
            val _ = launch("nextByItself", byViewer = false) { nextByItself() }
        }
    }

    /**
     * Does what the button of [PlayerControlsSnapshot.skipText] says: goes to the end of the intro, ends the ad or opens
     * the next item. Hidden controls stay hidden.
     */
    public fun skip() {
        when (val offer = skips.offer) {
            null -> Unit
            SkipOffer.Ad -> launch("skipInterstitial") { skipInterstitial() }
            SkipOffer.StillWatching -> send("reportViewerAct") {}
            SkipOffer.NextItem -> {
                skips.stop()
                launch("next") { next() }
            }
            is SkipOffer.Section -> send("requestSeek") { requestSeek(offer.end, SeekMode.KeyframeThenRefine) }
        }
        publish()
    }

    /** Stops the countdown to the next item, as the button of [PlayerControlsSnapshot.skipStopText] does. */
    public fun stopCountdown() {
        skips.stop()
        publish()
    }

    /** Calls [onBack]. */
    public fun goBack() {
        poke()
        onBack?.invoke()
    }

    /** Calls [onFullScreen]. */
    public fun toggleFullScreen() {
        poke()
        onFullScreen?.invoke()
    }

    /** Calls [onPictureInPicture]. */
    public fun enterPictureInPicture() {
        poke()
        onPictureInPicture?.invoke()
    }

    /** Shows the controls and starts the timeout again. Call it for every touch, key and pointer move. */
    public fun poke() {
        target.viewerActed()
        show()
    }

    private fun show() {
        if (locked) return showLock(leaving = false)
        visible = true
        rearm()
        applyLift()
        publish()
    }

    /**
     * [poke], and true when the controls were hidden. The first key press while they are hidden
     * only shows them, as on a television, so a view that gets true does nothing more with the key.
     */
    public fun wake(): Boolean {
        val wasHidden = !visible
        poke()
        return wasHidden
    }

    /** Hides the controls. */
    public fun hide() {
        visible = false
        panel = null
        rearm()
        applyLift()
        publish()
    }

    /** Hides the controls when they show, and shows them otherwise, as a tap on the picture does. */
    public fun toggleVisible() {
        target.viewerActed()
        if (locked) pressLock() else if (visible) hide() else poke()
    }

    /**
     * Locks the controls against touches, as their button does: they hide, and touches, drags and keys only show a
     * small lock, which opens them again after a long press. The media keys go on working, unless
     * [PlayerControlsOptions.lockKeepsMediaKeys] is false. The calls of this model go on working too.
     *
     * On Android the first way back while they are locked only asks, and the second leaves. An iOS application that
     * leaves the player by a swipe reads [PlayerControlsSnapshot.locked] for that. The tvOS view has no lock.
     */
    public fun lock() {
        if (closed || locked) return
        cancelScrub()
        endPinch()
        endHold()
        endLevel()
        locked = true
        held = false
        panel = null
        visible = false
        rearm()
        applyLift()
        showLock(leaving = false)
    }

    /** Opens locked controls again and shows them. */
    public fun unlock() {
        if (!locked) return
        locked = false
        lockShown = false
        asksToLeave = false
        lockJob?.cancel()
        unlockJob?.cancel()
        poke()
    }

    private fun showLock(leaving: Boolean) {
        if (closed) return
        lockShown = true
        asksToLeave = leaving
        lockJob?.cancel()
        lockJob = scope.launch {
            // Under a screen reader the text stays, as the controls do.
            do delay(recommendedHideAfter(hideAfter)) while (screenReaderRuns())
            lockShown = false
            asksToLeave = false
            publish()
        }
        publish()
    }

    /** A tap or a click while the controls are locked. Under a screen reader, whose user found the way out by its name, it unlocks. */
    internal fun pressLock() {
        if (screenReaderRuns()) unlock() else poke()
    }

    /** Follows a finger or a button that goes [down] on the lock: held long enough, it unlocks. */
    internal fun holdLock(down: Boolean) {
        unlockJob?.cancel()
        unlockJob = null
        poke()
        if (down) unlockJob = scope.launch {
            delay(UNLOCK_HOLD)
            unlock()
        }
    }

    /** True while the next way back leaves the film, because the last one asked. */
    internal val leavesOnBack: Boolean get() = !locked || asksToLeave

    /** The way back while the controls are locked. True when it only asked, and false when it is to leave. */
    internal fun askBeforeLeaving(): Boolean {
        if (leavesOnBack) return false
        showLock(leaving = true)
        return true
    }

    /** True keeps the controls up, for as long as a menu is open. False starts the timeout again. */
    public fun hold(held: Boolean) {
        this.held = held && !locked
        rearm()
    }

    /** Stops following the player and puts subtitles back. Every later call does nothing useful. */
    public fun close() {
        if (closed) return
        endHold()
        brightness?.restore()
        closed = true
        watch.cancel()
        hideJob?.cancel()
        hideJob = null
        loadingJob?.cancel()
        lockJob?.cancel()
        readingJob?.cancel()
        unlockJob?.cancel()
        noteJob?.cancel()
        lift.settle()
    }

    private fun rearm() {
        hideJob?.cancel()
        hideJob = null
        if (closed || !visible || held || panel != null || scrub.running || !playRequested || failed) return
        hideJob = scope.launch {
            delay(recommendedHideAfter(hideAfter))
            hideJob = null
            // Under a screen reader the controls stay: hiding them takes away what it reads (#1367).
            if (screenReaderRuns()) rearm() else hide()
        }
    }

    /** Shows the loading mark once a wait has lasted [LoadingDelay], so a short one flashes nothing. */
    private fun watchLoading(player: PlayerSnapshot) {
        if (!isWaiting(player)) {
            loadingJob?.cancel()
            loadingJob = null
            loading = false
        } else if (loadingJob == null) {
            loadingJob = scope.launch {
                delay(LoadingDelay)
                loading = true
                publish()
            }
        }
    }

    private fun applyLift() {
        if (closed) return
        if (visible && barShare > 0f) lift.raise(barShare.coerceIn(0f, 1f)) else lift.settle()
    }

    private fun publish() {
        if (!closed) snapshots.value = build()
    }

    private fun send(name: String, command: ControlsPlayer.() -> Unit) {
        target.viewerActed()
        try {
            target.command()
        } catch (refused: IllegalStateException) {
            refusedCommand(name, refused)
        } catch (refused: IllegalArgumentException) {
            refusedCommand(name, refused)
        }
    }

    private fun launch(name: String, byViewer: Boolean = true, command: suspend ControlsPlayer.() -> Unit): Job {
        if (byViewer) target.viewerActed()
        return commands.launch {
            try {
                target.command()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (refused: Exception) {
                refusedCommand(name, refused)
            }
        }
    }

    private fun refusedCommand(name: String, error: Exception) {
        KiteLog.log(LOG_TAG, "the player refused $name from the controls: ${error.message}")
    }

    private fun build(): PlayerControlsSnapshot {
        val player = target.state.value
        val progress = target.progress.value
        val words = strings
        val total = player.duration?.takeIf { it > Duration.ZERO }
        val span = scrub.span
        val shown = scrub.target ?: progress.position
        val chapter = chapterIndexAt(player, progress.position)
        val sleepLeft = sleepMinutesLeft(progress)
        if (menusOf !== player || menusAtChapter != chapter || menusWithSleepLeft != sleepLeft) {
            menusOf = player
            menusAtChapter = chapter
            menusWithSleepLeft = sleepLeft
            entries = mapOf(
                PlayerControlsMenu.Audio to trackEntries(player, TrackKind.Audio, words),
                PlayerControlsMenu.Subtitles to trackEntries(player, TrackKind.Subtitle, words),
                PlayerControlsMenu.Quality to qualityEntries(player, words),
                PlayerControlsMenu.Speed to speedEntries(player, speeds, words),
                PlayerControlsMenu.Chapters to chapterEntries(player, progress.position, words),
                PlayerControlsMenu.PictureSize to pictureSizeEntries(player, words),
                PlayerControlsMenu.SleepTimer to sleepEntries(player, progress, words),
            )
            choices = entries.mapValues { (_, list) -> list.map { PlayerControlsOption(it.label, it.selected, it.key) } }
            moreChoices = choices.filterKeys { it >= PlayerControlsMenu.Chapters }
        }
        val panels = PlayerControlsPanel.entries.filterTo(mutableSetOf()) { panel ->
            val button = when (panel) {
                PlayerControlsPanel.Sound -> PlayerControlsStandardButton.Sound
                PlayerControlsPanel.Subtitles -> PlayerControlsStandardButton.SubtitleLook
                PlayerControlsPanel.Statistics -> PlayerControlsStandardButton.Statistics
            }
            button !in hiddenButtons && offersPanel(panel, player, options)
        }
        val open = panel?.takeIf { it in panels }
        val behind = span?.takeIf { it.live }?.let { (it.end - shown).coerceAtLeast(Duration.ZERO) }
        val behindText = behind?.let { if (countsAsLive(it)) words.live else words.behindLive(it) }
        val title = chapterTitleAt(player, shown)
        val named = titleOf(player).takeIf { options.showsTitle }
        val level = volumeLevelOf(player.volume)
        val failure = player.error?.takeIf { player.status == PlaybackStatus.Failed }
        return PlayerControlsSnapshot(
            visible = visible,
            showsPlay = showsPlay(player),
            hasQueue = player.queue.size > 1 && PlayerControlsStandardButton.PreviousAndNext !in hiddenButtons,
            canGoPrevious = canGoPrevious(player, progress),
            canGoNext = canGoNext(player, progress),
            position = progress.position,
            duration = total,
            seekable = scrub.seekable,
            scrubTarget = scrub.target,
            fraction = span?.fractionOf(shown) ?: 0f,
            buffered = bufferedFractions(progress, span),
            positionText = behindText ?: words.time(progress.position),
            durationText = total?.let(words.time),
            scrubText = scrub.target?.let { behindText ?: words.time(it) },
            // Whole seconds, so a screen reader is not handed a new value on every tick.
            seekBarValueText = behind?.let { if (countsAsLive(it)) words.live else words.behindLive(it.inWholeSeconds.seconds) }
                ?: words.positionOf(shown.inWholeSeconds.seconds, total).let { text -> title?.let { "$text, $it" } ?: text },
            volumeLevel = level,
            muted = player.muted,
            volumeText = words.volumeLevel(level),
            audioTracks = choices.getValue(PlayerControlsMenu.Audio),
            subtitleTracks = choices.getValue(PlayerControlsMenu.Subtitles),
            qualities = choices.getValue(PlayerControlsMenu.Quality),
            speeds = choices.getValue(PlayerControlsMenu.Speed),
            canFullScreen = onFullScreen != null,
            canPictureInPicture = onPictureInPicture != null,
            behindLive = behind,
            seekLength = span?.length,
            loading = loading,
            errorText = failure?.let(words.failed),
            canRetry = !locked && failure?.let(::retryHelps) ?: false,
            fullScreen = isFullScreen,
            buttons = buttons,
            hiddenButtons = hiddenButtons,
            moreChoices = moreChoices,
            chapterText = title,
            chapterMarks = chapterMarks(player, span),
            markerDots = markerDots(player, span),
            title = named,
            subtitle = subtitleOf(player).takeIf { named != null },
            canGoBack = onBack != null,
            skipText = skips.text(words).takeIf { !locked },
            skipStopText = words.stayHere.takeIf { !locked && skips.secondsLeft != null },
            locked = locked,
            lockText = if (!lockShown) null else if (asksToLeave) words.lockLeave else words.lockHint,
            canLock = player.media != null && PlayerControlsStandardButton.Lock !in hiddenButtons,
            panels = panels,
            panel = open,
            rows = open?.let { panelRows(it, player, options, words, reading) }.orEmpty(),
            note = note,
            hidesPointer = hidesPointer(options, player, controlsShow = visible || lockShown),
            stepLength = options.stepLength.takeIf { options.showsStepButtons && scrub.seekable },
        )
    }

    public companion object {
        /** How far an arrow key moves the seek bar. */
        public val SeekStep: Duration = 10.seconds

        /** How far an arrow key moves the volume slider. */
        public const val VOLUME_STEP: Float = 0.1f
    }
}

private const val LOG_TAG = "KitePlayerControls"

/** How long a press on the lock takes to open locked controls. */
private val UNLOCK_HOLD: Duration = 600.milliseconds

/**
 * Keeps subtitles above the controls while they show (#648): it tells the engine how much of the
 * output they cover, apart from the application's own safe area. It used to move the subtitle
 * position, the user's own setting, which a memento then saved.
 */
private class SubtitleLift(private val target: ControlsPlayer) {
    private var shown: Float? = null

    /** Keeps subtitles above controls that cover [bottom] of the output. */
    fun raise(bottom: Float) {
        if (shown == bottom) return
        shown = bottom
        send(bottom)
    }

    /** Lets subtitles use the output down to the application's own safe area again. */
    fun settle() {
        if (shown == null) return
        shown = null
        send(0f)
    }

    private fun send(bottom: Float) {
        try {
            target.setControlsInset(bottom)
        } catch (_: IllegalStateException) {
            // A closed player has no subtitles to move.
        } catch (_: IllegalArgumentException) {
        }
    }
}
