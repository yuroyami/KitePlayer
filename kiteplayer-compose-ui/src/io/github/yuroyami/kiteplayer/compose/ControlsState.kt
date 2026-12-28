@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalAccessibilityManager
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.StreamThumbnail
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.view.DefaultControlsSpeeds
import io.github.yuroyami.kiteplayer.view.LoadingDelay
import io.github.yuroyami.kiteplayer.view.MenuChoice
import io.github.yuroyami.kiteplayer.view.MenuEntry
import io.github.yuroyami.kiteplayer.view.PanelChange
import io.github.yuroyami.kiteplayer.view.PanelReading
import io.github.yuroyami.kiteplayer.view.PlayerControlsNote
import io.github.yuroyami.kiteplayer.view.PlayerControlsOptions
import io.github.yuroyami.kiteplayer.view.PlayerControlsPanel
import io.github.yuroyami.kiteplayer.view.PlayerControlsRow
import io.github.yuroyami.kiteplayer.view.PlayerControlsStrings
import io.github.yuroyami.kiteplayer.view.SeekScrub
import io.github.yuroyami.kiteplayer.view.SeekSpan
import io.github.yuroyami.kiteplayer.view.behindLiveOf
import io.github.yuroyami.kiteplayer.view.bufferedFractions
import io.github.yuroyami.kiteplayer.view.chapterMarks
import io.github.yuroyami.kiteplayer.view.chapterTitleAt
import io.github.yuroyami.kiteplayer.view.countsAsLive
import io.github.yuroyami.kiteplayer.view.framingFor
import io.github.yuroyami.kiteplayer.view.isWaiting
import io.github.yuroyami.kiteplayer.view.markerDots
import io.github.yuroyami.kiteplayer.view.panelRows
import io.github.yuroyami.kiteplayer.view.panelText
import io.github.yuroyami.kiteplayer.view.pressChanges
import io.github.yuroyami.kiteplayer.view.qualityEntries
import io.github.yuroyami.kiteplayer.view.canGoNext
import io.github.yuroyami.kiteplayer.view.canGoPrevious
import io.github.yuroyami.kiteplayer.view.retryHelps
import io.github.yuroyami.kiteplayer.view.showsPlay
import io.github.yuroyami.kiteplayer.view.slideChanges
import io.github.yuroyami.kiteplayer.view.speedEntries
import io.github.yuroyami.kiteplayer.view.trackEntries
import io.github.yuroyami.kiteplayer.view.volumeLevelOf
import io.github.yuroyami.kiteplayer.view.volumeOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Play and pause, and the moves through a queue, for a play button and its neighbours.
 *
 * Made by [rememberTransportState]. It reads the player's state and calls its own commands, so a
 * play button drawn from it shows what the player does, whichever control asked.
 */
@Stable
public class TransportState internal constructor(private val source: ControlsSource) {

    /**
     * True unless the player was asked to play, so the button offers play. A player that buffers
     * after a play shows pause, which answers the listener's own request, an ended player shows
     * play, which starts the item again, and so does one whose item failed, which opens it again.
     */
    public val showsPlay: Boolean get() = showsPlay(source.snapshot)

    /** True when the previous button does something: the item can start again, or the queue has one before it. */
    public val canGoPrevious: Boolean get() = canGoPrevious(source.snapshot, source.progress)

    /** True when the queue has an item after this one, counting a queue that repeats as round. */
    public val canGoNext: Boolean get() = canGoNext(source.snapshot, source.progress)

    /** Plays when [showsPlay], and pauses otherwise. */
    public fun togglePlay() {
        if (showsPlay) play() else pause()
    }

    internal fun play() = source.send("play") { play() }

    internal fun pause() = source.send("pause") { pause() }

    /** Starts the item again, or near its start opens the one before, as [KitePlayer.previousOrRestart][io.github.yuroyami.kiteplayer.KitePlayer.previousOrRestart] does. */
    public fun previous() {
        source.launch("previous") { previous() }
    }

    /** Opens the next item of the queue, keeping the play or pause intent. */
    public fun next() {
        source.launch("next") { next() }
    }
}

/**
 * A seek bar: where the player is, how much of the item is buffered, and a scrub that moves it.
 *
 * Made by [rememberSeekBarState]. [fraction] and the buffered ranges are parts of the duration, from
 * 0 to 1. A scrub starts with [startScrub], moves with [scrubTo] and ends with [endScrub] or
 * [cancelScrub]. While it lasts, the bar shows the scrub target instead of the position, and each
 * step asks the player to seek there with [SeekMode.KeyframeThenRefine], which shows the nearest
 * picture at once and settles on the exact one a moment later. The player merges requests that come
 * faster than it can serve them, and refines the last one, so the end of a scrub asks for nothing
 * more. A cancelled scrub goes back to where it started. A scrub ends by itself when the player
 * goes to another item, and one that has a next item in the queue stops a second short of its end.
 *
 * A live stream with a window has a seek bar too, whose parts are parts of the window. Its right end
 * is the live edge: see [behindLive] and [goLive].
 */
@Stable
public class SeekBarState internal constructor(
    private val source: ControlsSource,
    private val previews: CoroutineScope,
) {
    private var previewJob: Job? = null
    private val scrub = SeekScrub(
        snapshot = { source.snapshot },
        progress = { source.progress },
        position = { source.target.position() },
        seek = { to -> source.send("requestSeek") { requestSeek(to, SeekMode.KeyframeThenRefine) } },
        seekToLive = ::goLive,
        changed = { target ->
            scrubTarget = target
            if (target == null) dropPreview() else fetchPreview()
        },
    )

    /** Where the scrub would land, or null when no scrub is running. */
    public var scrubTarget: Duration? by mutableStateOf(null)
        private set

    /**
     * The seek bar picture for [scrubTarget], or null when there is no scrub or the item has no
     * pictures. See [KitePlayer.thumbnailAt].
     */
    public var preview: StreamThumbnail? by mutableStateOf(null)
        private set

    /** Where the player is. */
    public val position: Duration get() = source.progress.position

    /** How long the item is, or null when it is live or not measured. */
    public val duration: Duration? get() = source.snapshot.duration?.takeIf { it > Duration.ZERO }

    /** True when the player can seek and the item has a duration, or a live window, to place a target in. */
    public val seekable: Boolean get() = scrub.seekable

    /** How far the picture is behind the live edge, or null when the item has no live window. */
    public val behindLive: Duration? get() = behindLiveOf(source.snapshot, source.progress)

    /** True when a stream with a live window plays at its live edge, a few segments behind included. */
    public val isLive: Boolean get() = behindLive?.let(::countsAsLive) ?: false

    /** Goes to the live edge of a stream with a live window. */
    public fun goLive() {
        source.launch("seekToLiveEdge") { seekToLiveEdge() }
    }

    /** What the bar stands for: the item, or the live window. */
    internal val span: SeekSpan? get() = scrub.span

    /** True while a scrub runs. */
    public val scrubbing: Boolean get() = scrubTarget != null

    /** Where the bar's thumb stands: the scrub target while a scrub runs, else the position. */
    public val fraction: Float get() = scrub.span?.fractionOf(scrubTarget ?: position) ?: 0f

    /**
     * The buffered parts of the item, each as a range of [fraction]s. When the player reports no
     * ranges, as for HLS or with the byte cache off, this is one range from the position to as far
     * ahead as the demuxer has read.
     */
    public val buffered: List<ClosedFloatingPointRange<Float>>
        get() = bufferedFractions(source.progress, scrub.span)

    /** The title of the chapter at the scrub target, or at the position while no scrub runs. Null for none. */
    public val chapterTitle: String? get() = chapterTitleAt(source.snapshot, scrubTarget ?: position)

    /** Where chapters begin on the bar, as [fraction]s, without the one at its start. */
    public val chapterMarks: List<Float> get() = chapterMarks(source.snapshot, scrub.span)

    /** The [fraction]s of the markers that ask for a dot, with `Marker.showsOnSeekBar`. */
    public val markerDots: List<Float> get() = markerDots(source.snapshot, scrub.span)

    /** Starts a scrub at [fraction] of the bar. Ignored when the item cannot seek. */
    public fun startScrub(fraction: Float) {
        scrub.begin(fraction)
    }

    /** Moves a running scrub to [fraction] of the bar. Ignored when no scrub runs. */
    public fun scrubTo(fraction: Float) {
        scrub.move(fraction)
    }

    /** Ends a scrub where it stands. The player is already on its way there. */
    public fun endScrub() {
        scrub.end()
    }

    /** Ends a scrub and returns the player to where it was when the scrub started. */
    public fun cancelScrub() {
        scrub.cancel()
    }

    /** Jumps [delta] from the position, or from the scrub target while a scrub runs. */
    public fun stepBy(delta: Duration) {
        step(delta)
    }

    /** [stepBy], answering false when the step moved nothing because it stood at an end already. */
    internal fun step(delta: Duration): Boolean = scrub.step(delta)

    /** Ends a scrub whose item the player left (#1494). */
    internal fun itemChanged() {
        scrub.endIfItemChanged()
    }

    private fun dropPreview() {
        previewJob?.cancel()
        previewJob = null
        preview = null
    }

    private fun StreamThumbnail.standsFor(at: Duration): Boolean = at >= start && at < end

    /**
     * Asks for the picture of the scrub target, one call at a time (#1365). A step made while a call
     * runs only moves the target: when the call ends, its picture shows if it still fits, else the
     * newest target is asked for. Cancelling the call at every step started its download again each
     * time, so a slow network showed nothing until the finger rested.
     */
    private fun fetchPreview() {
        val snapshot = source.snapshot
        // Asking costs nothing when the item has no pictures, but a coroutine per drag step is still waste.
        if (snapshot.tracks.thumbnails == null && snapshot.media?.thumbnails == null) return
        if (previewJob?.isActive == true) return
        previewJob = previews.launch {
            var asked: Duration? = null
            while (true) {
                val at = scrubTarget ?: return@launch
                if (at == asked || preview?.standsFor(at) == true) return@launch
                asked = at
                // The picture of another place goes, but not for an answer that comes at once, so
                // the preview does not blink from one tile to the next.
                val fade = launch {
                    delay(PREVIEW_GRACE)
                    if (scrubTarget?.let { preview?.standsFor(it) } == false) preview = null
                }
                val picture = try {
                    source.target.thumbnailAt(at)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                fade.cancel()
                val now = scrubTarget ?: return@launch
                preview = picture?.takeIf { now == at || it.standsFor(now) }
            }
        }
    }

    private companion object {
        /** How long the picture of the last place may stand while the next one is read. */
        val PREVIEW_GRACE = 100.milliseconds
    }
}

/** One entry of a [TrackMenuState]: what it is called, and whether it is the one in use. */
@Stable
public class TrackMenuOption internal constructor(
    /** The words for this option, from [KitePlayerControlsLabels]. */
    public val label: String,
    /** True for the option the player uses now. */
    public val selected: Boolean,
    internal val key: String,
    internal val apply: (ControlsSource) -> Unit,
) {
    override fun toString(): String = "TrackMenuOption($label${if (selected) ", selected" else ""})"
}

/**
 * A menu of choices: the audio or subtitle tracks, the qualities, or the speeds.
 *
 * Made by [rememberTrackMenuState], [rememberQualityMenuState] and [rememberSpeedMenuState]. Every
 * choice is listed, each with its own name, so a listener picks one rather than cycling through
 * them one press at a time.
 */
@Stable
public class TrackMenuState internal constructor(
    private val source: ControlsSource,
    private val build: (ControlsSource) -> List<TrackMenuOption>,
) {
    /** The choices, in the order a menu shows them. */
    public val options: List<TrackMenuOption> get() = build(source)

    /** Asks the player for [option]. */
    public fun select(option: TrackMenuOption) {
        option.apply(source)
    }
}

/**
 * The volume, as a slider shows it.
 *
 * Made by [rememberVolumeState]. [level] follows hearing rather than amplitude, as mpv's volume
 * does: the player's volume is the level cubed, so half the slider is an eighth of the amplitude,
 * about 18 dB down, and the slider's middle sounds like the middle. A volume above 1, which only a
 * raised volume ceiling allows, shows as a full slider and is left alone until the slider moves.
 */
@Stable
public class VolumeState internal constructor(private val source: ControlsSource) {

    /** From 0, silence, to 1, the volume at unity. */
    public val level: Float get() = volumeLevelOf(source.snapshot.volume)

    /** True while the player is muted. */
    public val muted: Boolean get() = source.snapshot.muted

    /** Sets the volume to [level] cubed. Moving the slider above 0 also takes the mute off. */
    public fun setLevel(level: Float) {
        source.send("setVolume") { setVolume(volumeOf(level)) }
        if (level > 0f && muted) source.send("setMuted") { setMuted(false) }
    }

    /** Mutes, or takes the mute off. The volume stays where it is. */
    public fun toggleMute() {
        val next = !muted
        source.send("setMuted") { setMuted(next) }
    }
}

/**
 * Whether the player keeps the viewer waiting, or its item failed.
 *
 * Made by [rememberPlaybackStatusState], for the mark over the picture that says so.
 */
@Stable
public class PlaybackStatusState internal constructor(private val source: ControlsSource) {

    /** True once the player has been opening an item or waiting for data for half a second. */
    public var loading: Boolean by mutableStateOf(false)
        internal set

    /** Why the item cannot play, or null while it can. */
    public val error: PlaybackError? get() = source.snapshot.let { player -> player.error?.takeIf { player.status == PlaybackStatus.Failed } }

    /** True when the item of [error] may play when it is opened again. False while there is no error. */
    public val canRetry: Boolean get() = error?.let(::retryHelps) ?: false

    /** Opens the failed item again, where it stopped, and plays it. */
    public fun retry() {
        source.send("play") { play() }
    }

    internal val waiting: Boolean get() = isWaiting(source.snapshot)
}

/**
 * Whether the controls show, and when they hide by themselves.
 *
 * Made by [rememberControlsVisibility]. The controls hide after its timeout only while the player
 * plays. [show] starts the timeout again, so every press, key and scrub keeps them up, and a tap
 * on the picture and the timeout hide them the same way, through [hide].
 */
@Stable
public class ControlsVisibility internal constructor(visible: Boolean = true) {

    /** True while the controls show. */
    public var visible: Boolean by mutableStateOf(visible)
        private set

    /** Bumped by every [show], so the timeout starts again. */
    internal var interactions: Int by mutableIntStateOf(0)
        private set

    /**
     * True while the controls are locked against touches (#1552). [visible] is false then, and a touch or [show]
     * shows a small lock that opens them after a long press.
     */
    public var locked: Boolean by mutableStateOf(false)
        private set

    /** True for a moment after a touch while the controls are locked. */
    internal var lockShown: Boolean by mutableStateOf(false)
        private set

    /** True while the text beside the lock says that the next way back leaves. */
    internal var asksToLeave: Boolean by mutableStateOf(false)
        private set

    /** True while something holds the controls up, such as a scrub or an open menu. */
    internal var held: Boolean by mutableStateOf(false)

    /** What shows over the picture for a moment (#1699). A new one starts its time again. */
    internal var note: PlayerControlsNote? by mutableStateOf(null)
        private set
    internal var notes: Int by mutableIntStateOf(0)
        private set

    /** True for a note that stays until another takes its place, as the one of a held finger does. */
    internal var noteStays: Boolean = false
        private set

    internal fun note(now: PlayerControlsNote?, stays: Boolean = false) {
        note = now
        noteStays = stays
        if (now != null) notes++
    }

    /** Hears of each touch, because one that only shows the controls counts as an act of the viewer too (#1790). */
    internal var onTouch: () -> Unit = {}

    /** Shows the controls and starts the timeout again. */
    public fun show() {
        onTouch()
        if (locked) showLock(leaving = false) else visible = true
        interactions++
    }

    /** Hides the controls. */
    public fun hide() {
        visible = false
    }

    /**
     * Locks the controls against touches, as their button does: they hide, and touches, drags and keys only show a
     * small lock. The media keys go on working, unless [PlayerControlsOptions.lockKeepsMediaKeys] is false. On Android
     * the first way back only asks, and the second leaves. Elsewhere read [locked] before you leave the player.
     */
    public fun lock() {
        visible = false
        locked = true
        show()
    }

    /** Opens locked controls again and shows them. */
    public fun unlock() {
        if (!locked) return
        locked = false
        hideLock()
        show()
    }

    internal fun showLock(leaving: Boolean) {
        lockShown = true
        asksToLeave = leaving
    }

    internal fun hideLock() {
        lockShown = false
        asksToLeave = false
    }

    /** Hides the controls when they show, and shows them otherwise. */
    public fun toggle() {
        onTouch()
        if (visible) hide() else show()
    }
}

/** The speeds [rememberSpeedMenuState] offers unless it is given others. */
internal val DefaultSpeeds: List<Double> get() = DefaultControlsSpeeds

/** Play, pause, previous and next for [player]. */
@Composable
public fun rememberTransportState(player: KitePlayer): TransportState =
    rememberTransportState(rememberControlsSource(player))

@Composable
internal fun rememberTransportState(source: ControlsSource): TransportState = remember(source) { TransportState(source) }

/** The seek bar of [player]. */
@Composable
public fun rememberSeekBarState(player: KitePlayer): SeekBarState = rememberSeekBarState(rememberControlsSource(player))

@Composable
internal fun rememberSeekBarState(source: ControlsSource): SeekBarState {
    val previews = rememberCoroutineScope()
    val state = remember(source, previews) { SeekBarState(source, previews) }
    LaunchedEffect(state, source.snapshot.media, source.snapshot.queueIndex) { state.itemChanged() }
    return state
}

/** Whether [player] keeps the viewer waiting, and why its item failed. */
@Composable
public fun rememberPlaybackStatusState(player: KitePlayer): PlaybackStatusState = rememberPlaybackStatusState(rememberControlsSource(player))

@Composable
internal fun rememberPlaybackStatusState(source: ControlsSource): PlaybackStatusState {
    val state = remember(source) { PlaybackStatusState(source) }
    LaunchedEffect(state, state.waiting) {
        if (state.waiting) delay(LoadingDelay)
        state.loading = state.waiting
    }
    return state
}

/**
 * A menu of [player]'s tracks of [kind], audio or subtitles. Subtitles have an off option first.
 * Each track is named by [KitePlayerControlsLabels.trackName] from [labels].
 *
 * @throws IllegalArgumentException for [TrackKind.Video], which is not a menu the controls offer.
 */
@Composable
public fun rememberTrackMenuState(
    player: KitePlayer,
    kind: TrackKind,
    labels: KitePlayerControlsLabels = DefaultControlsLabels,
): TrackMenuState = rememberTrackMenuState(rememberControlsSource(player), kind, labels)

@Composable
internal fun rememberTrackMenuState(source: ControlsSource, kind: TrackKind, labels: KitePlayerControlsLabels): TrackMenuState {
    require(kind != TrackKind.Video) { "the controls offer menus for audio and subtitles, not video" }
    return remember(source, kind, labels) { TrackMenuState(source) { trackOptions(it, kind, labels) } }
}

/** A menu of [player]'s qualities: an automatic option first, then each variant of the stream. */
@Composable
public fun rememberQualityMenuState(
    player: KitePlayer,
    labels: KitePlayerControlsLabels = DefaultControlsLabels,
): TrackMenuState = rememberQualityMenuState(rememberControlsSource(player), labels)

@Composable
internal fun rememberQualityMenuState(source: ControlsSource, labels: KitePlayerControlsLabels): TrackMenuState =
    remember(source, labels) { TrackMenuState(source) { qualityOptions(it, labels) } }

/**
 * A menu of speeds for [player], from [speeds], each within the player's own speed range. The
 * default offers half speed to double speed.
 */
@Composable
public fun rememberSpeedMenuState(
    player: KitePlayer,
    speeds: List<Double> = DefaultSpeeds,
    labels: KitePlayerControlsLabels = DefaultControlsLabels,
): TrackMenuState = rememberSpeedMenuState(rememberControlsSource(player), speeds, labels)

@Composable
internal fun rememberSpeedMenuState(source: ControlsSource, speeds: List<Double>, labels: KitePlayerControlsLabels): TrackMenuState =
    remember(source, speeds, labels) { TrackMenuState(source) { speedOptions(it, speeds, labels) } }

/** The volume and the mute of [player]. */
@Composable
public fun rememberVolumeState(player: KitePlayer): VolumeState = rememberVolumeState(rememberControlsSource(player))

@Composable
internal fun rememberVolumeState(source: ControlsSource): VolumeState = remember(source) { VolumeState(source) }

/**
 * Whether the controls of [player] show. They hide [timeout] after the last interaction, and only
 * while the player plays; a paused player keeps them up. A screen reader or another accessibility
 * service can ask for longer, the time to take action the user set, and then gets it (#653), and
 * under TalkBack and VoiceOver the controls stay, because their user cannot see them go (#1367).
 */
@Composable
public fun rememberControlsVisibility(player: KitePlayer?, timeout: Duration = 3.seconds): ControlsVisibility {
    val visibility = remember { ControlsVisibility() }
    val playing = player?.state?.collectAsState()?.value?.playRequested ?: false
    ControlsTimeout(visibility, playing, timeout)
    return visibility
}

@Composable
internal fun ControlsTimeout(visibility: ControlsVisibility, playing: Boolean, timeout: Duration) {
    // The time the user needs, as the platform's accessibility settings give it: under a screen
    // reader the controls hid while it was still reading them out, and the focused one left the tree.
    val accessibility = LocalAccessibilityManager.current
    val wait = accessibility?.calculateRecommendedTimeoutMillis(
        timeout.inWholeMilliseconds,
        containsIcons = true,
        containsText = false,
        containsControls = true,
    )?.milliseconds ?: timeout
    val screenReader = rememberScreenReaderCheck()
    LaunchedEffect(visibility, visibility.visible, visibility.interactions, visibility.held, playing, wait) {
        if (visibility.visible && playing && !visibility.held) {
            // Asked again after each wait, for a screen reader that starts or stops meanwhile.
            do delay(wait) while (screenReader())
            visibility.hide()
        }
    }
    LaunchedEffect(visibility, visibility.lockShown, visibility.asksToLeave, visibility.interactions, wait) {
        if (visibility.lockShown) {
            do delay(wait) while (screenReader())
            visibility.hideLock()
        }
    }
}

/** A press on the row [key] of [panel], from the values the player has now. */
internal fun ControlsSource.pressRow(panel: PlayerControlsPanel, key: String, options: PlayerControlsOptions, words: PlayerControlsStrings, reading: PanelReading?, copy: (String) -> Unit) {
    val rows = panelRows(panel, snapshot, options, words, reading)
    val row = rows.firstOrNull { it.key == key } ?: return
    change(pressChanges(panel, row, snapshot, options)) { copy(panelText(rows)) }
}

/** A slider [key] of [panel] that goes to where [step] puts it from its place now. */
internal fun ControlsSource.setRow(panel: PlayerControlsPanel, key: String, step: (PlayerControlsRow) -> Int, options: PlayerControlsOptions, words: PlayerControlsStrings) {
    val row = panelRows(panel, snapshot, options, words).firstOrNull { it.key == key } ?: return
    change(slideChanges(row, step(row), snapshot))
}

private fun ControlsSource.change(changes: List<PanelChange>, copy: () -> Unit = {}) {
    for (change in changes) when (change) {
        PanelChange.AlignSubtitle -> launch("alignSubtitle") { alignSubtitle() }
        PanelChange.CopyText -> copy()
        is PanelChange.SecondSubtitle -> launch("selectSecondarySubtitle") { selectSecondarySubtitle(change.track) }
        else -> send("a change of a panel") { make(change) }
    }
}

internal fun trackOptions(source: ControlsSource, kind: TrackKind, labels: KitePlayerControlsLabels): List<TrackMenuOption> =
    trackEntries(source.snapshot, kind, labels.strings).map { menuOption(it) }

internal fun qualityOptions(source: ControlsSource, labels: KitePlayerControlsLabels): List<TrackMenuOption> =
    qualityEntries(source.snapshot, labels.strings).map { menuOption(it) }

internal fun speedOptions(source: ControlsSource, speeds: List<Double>, labels: KitePlayerControlsLabels): List<TrackMenuOption> =
    speedEntries(source.snapshot, speeds, labels.strings).map { menuOption(it) }

internal fun menuOption(entry: MenuEntry, sleepFade: Duration = KitePlayer.DEFAULT_SLEEP_FADE) = TrackMenuOption(entry.label, entry.selected, entry.key) { source ->
    when (val choice = entry.choice) {
        is MenuChoice.Track -> {
            val endsSecond = choice.endsSecondSubtitle(source.snapshot)
            source.launch("selectTrack") {
                if (endsSecond) selectSecondarySubtitle(null)
                selectTrack(choice.kind, choice.id)
            }
        }
        is MenuChoice.Variant -> source.launch("selectVariant") { selectVariant(choice.index) }
        is MenuChoice.Speed -> source.send("setSpeed") { setSpeed(choice.speed) }
        is MenuChoice.ChapterAt -> source.send("requestSeek") { requestSeek(choice.start, SeekMode.KeyframeThenRefine) }
        is MenuChoice.PictureSize -> {
            val framing = framingFor(choice, source.snapshot.videoTransform)
            source.send("setVideoScale") { setVideoScale(choice.scale) }
            source.send("setVideoTransform") { setVideoTransform(framing) }
        }
        is MenuChoice.Sleep -> source.send("setSleepTimer") { setSleepTimer(choice.timer, sleepFade) }
        MenuChoice.Keep -> Unit
    }
}
