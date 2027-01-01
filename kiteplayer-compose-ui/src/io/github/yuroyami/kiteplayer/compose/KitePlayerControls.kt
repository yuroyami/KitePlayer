@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.recalculateWindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentWithReceiverOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.decodeToImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.yuroyami.kiteplayer.InterstitialPlayback
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.StepDirection
import io.github.yuroyami.kiteplayer.StreamThumbnail
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.internal.viewerMaySeek
import io.github.yuroyami.kiteplayer.view.EDGE_GESTURES
import io.github.yuroyami.kiteplayer.view.MenuEntry
import io.github.yuroyami.kiteplayer.view.NoteTime
import io.github.yuroyami.kiteplayer.view.PictureDrag
import io.github.yuroyami.kiteplayer.view.PicturePinch
import io.github.yuroyami.kiteplayer.view.PlayerControlsCommand
import io.github.yuroyami.kiteplayer.view.PlayerControlsKey
import io.github.yuroyami.kiteplayer.view.PlayerControlsNote
import io.github.yuroyami.kiteplayer.view.PlayerControlsNotePlace
import io.github.yuroyami.kiteplayer.view.PlayerControlsOptions
import io.github.yuroyami.kiteplayer.view.PlayerControlsPanel
import io.github.yuroyami.kiteplayer.view.PlayerControlsPlace
import io.github.yuroyami.kiteplayer.view.PlayerControlsSkipPlace
import io.github.yuroyami.kiteplayer.view.PlayerControlsStandardButton
import io.github.yuroyami.kiteplayer.view.SideButton
import io.github.yuroyami.kiteplayer.view.SkipOffer
import io.github.yuroyami.kiteplayer.view.SkipState
import io.github.yuroyami.kiteplayer.view.SubtitleSwitch
import io.github.yuroyami.kiteplayer.view.TITLE_LEAST_HEIGHT
import io.github.yuroyami.kiteplayer.view.TITLE_LEAST_WIDTH
import io.github.yuroyami.kiteplayer.view.canRun
import io.github.yuroyami.kiteplayer.view.chapterEntries
import io.github.yuroyami.kiteplayer.view.chapterStep
import io.github.yuroyami.kiteplayer.view.countsAsLive
import io.github.yuroyami.kiteplayer.view.hidesPointer
import io.github.yuroyami.kiteplayer.view.nextEntry
import io.github.yuroyami.kiteplayer.view.offersPanel
import io.github.yuroyami.kiteplayer.view.ownButtonOf
import io.github.yuroyami.kiteplayer.view.panelRows
import io.github.yuroyami.kiteplayer.view.pictureDrag
import io.github.yuroyami.kiteplayer.view.pictureScrubShare
import io.github.yuroyami.kiteplayer.view.pictureSizeEntries
import io.github.yuroyami.kiteplayer.view.placeControls
import io.github.yuroyami.kiteplayer.view.readableMarks
import io.github.yuroyami.kiteplayer.view.runsOn
import io.github.yuroyami.kiteplayer.view.shortcutLines
import io.github.yuroyami.kiteplayer.view.shortcutOf
import io.github.yuroyami.kiteplayer.view.sideButtonOf
import io.github.yuroyami.kiteplayer.view.sleepEntries
import io.github.yuroyami.kiteplayer.view.speedEntries
import io.github.yuroyami.kiteplayer.view.speedStep
import io.github.yuroyami.kiteplayer.view.standard
import io.github.yuroyami.kiteplayer.view.stepText
import io.github.yuroyami.kiteplayer.view.subtitleOf
import io.github.yuroyami.kiteplayer.view.tenthOf
import io.github.yuroyami.kiteplayer.view.timeNote
import io.github.yuroyami.kiteplayer.view.titleOf
import io.github.yuroyami.kiteplayer.view.trackEntries
import io.github.yuroyami.kiteplayer.view.volumeNote
import io.github.yuroyami.kiteplayer.view.wheelMove
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Default controls for [player], drawn over its video: play and pause, previous and next for a
 * queue, the seek bar with its buffered ranges and the times, the volume, menus for the audio and
 * subtitle tracks, the quality and the speed, a button to the live edge of a live stream, a mark
 * while the player opens or waits for data, what went wrong with an item that cannot play and a
 * button to try it again where that can help, and full screen and picture-in-picture buttons when
 * [onFullScreen] and [onPictureInPicture] are given. Pass it as the controls of [KitePlayerVideo],
 * `KitePlayerVideo(player) { KitePlayerControls(player) }`, or place it over a video yourself; it
 * fills what it is given.
 *
 * [windowInsets] keeps the controls clear of the system bars, a display cutout and the home
 * indicator, by default the safe drawing insets, which are zero on the desktop, as Material's own
 * bars take them. An inset counts only where the player meets that edge of the window, so a player
 * inside a padded screen gets no extra room, whether the page consumes its insets or not. The scrim still covers the whole area. Pass `WindowInsets(0, 0, 0, 0)`
 * to turn it off.
 *
 * It is made only from the state holders, [rememberTransportState], [rememberSeekBarState],
 * [rememberVolumeState], [rememberTrackMenuState], [rememberQualityMenuState],
 * [rememberSpeedMenuState], [rememberPlaybackStatusState] and [rememberControlsVisibility], so an application that wants its own
 * look builds it from the same parts.
 *
 * - [visibility] decides when the controls show. A tap on the picture shows or hides them, a
 *   mouse that moves shows them, and they hide by themselves while the player plays. Pass your own to show them from elsewhere.
 * - [style] is how they look, and [labels] every word they show or a screen reader says.
 * - The play, previous and next buttons and the seek bar lay out left to right in a right-to-left
 *   layout too, because they stand for time, which does not turn round. Text and the other buttons
 *   follow the layout direction.
 * - Every button keeps its size in a narrow player. The ones with no place, picture in picture and
 *   the speed first, stand in one more menu, and full screen keeps its place longest.
 * - Every control is reached by Tab, the arrow keys and a D-pad. Space plays or pauses from anywhere
 *   inside, and each media key does what it says there. Page Up goes to the next chapter and Page Down back. A key held down does that once. The left and right arrows move the focused seek bar by ten
 *   seconds, and Escape closes a menu. The first key while the controls are hidden only shows them.
 * - While the controls show, subtitles move up above them, and settle back when they hide, unless
 *   the application set the subtitle position itself in between.
 * - On a touch screen, a sideways drag over the picture scrubs, as the seek bar does. The width of
 *   the picture stands for the whole item, or for ten minutes of a longer one.
 *
 * Set [isFullScreen] while your application shows the player full screen, so the button of
 * [onFullScreen] offers the way back.
 *
 * [buttons] are buttons of your own, each with an icon, a name and an action, in the row at the bottom
 * or in one at the top. [hiddenButtons] leaves out buttons of the player, for example the speed for a
 * live channel. [topContent] and [bottomContent] put anything else into the two rows, before your buttons
 * there. Such content takes up to half of the row, or less in a small player, and it does not move into the menu for more, so keep it
 * small.
 *
 * The menu for more also holds a list of the chapters, the ways the picture fills the player and a sleep timer.
 * A pinch of the picture goes from the whole picture to one that fills the player, and then zooms. [options] is
 * what the controls do beyond this, such as how long the sound fades before the sleep timer pauses.
 *
 * A row at the top shows the title of the item and a second line, such as the artist, from the item, from the tags
 * of the file or from its name, and with [onBack] a button that leaves the player. Turn the title off in [options]
 * when your screen has its own.
 *
 * Nothing is drawn while [player] is null.
 */
@Composable
public fun KitePlayerControls(
    player: KitePlayer?,
    modifier: Modifier = Modifier,
    visibility: ControlsVisibility = rememberControlsVisibility(player),
    style: KitePlayerControlsStyle = DefaultControlsStyle,
    labels: KitePlayerControlsLabels = DefaultControlsLabels,
    onFullScreen: (() -> Unit)? = null,
    onPictureInPicture: (() -> Unit)? = null,
    windowInsets: WindowInsets = WindowInsets.safeDrawing,
    isFullScreen: Boolean = false,
    buttons: List<KitePlayerControlsButton> = emptyList(),
    hiddenButtons: Set<PlayerControlsStandardButton> = emptySet(),
    topContent: (@Composable RowScope.() -> Unit)? = null,
    bottomContent: (@Composable RowScope.() -> Unit)? = null,
    options: PlayerControlsOptions = PlayerControlsOptions.Default,
    onBack: (() -> Unit)? = null,
) {
    if (player == null) return
    Controls(
        rememberControlsSource(player), modifier, visibility, style, labels, onFullScreen, onPictureInPicture, windowInsets, isFullScreen,
        ControlsAdditions(buttons.distinctBy { it.id }, hiddenButtons, topContent, bottomContent, onBack), options,
    )
}

/** The controls from before the buttons of the application, kept for compiled callers. */
@Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
@Composable
public fun KitePlayerControls(
    player: KitePlayer?,
    modifier: Modifier = Modifier,
    visibility: ControlsVisibility = rememberControlsVisibility(player),
    style: KitePlayerControlsStyle = DefaultControlsStyle,
    labels: KitePlayerControlsLabels = DefaultControlsLabels,
    onFullScreen: (() -> Unit)? = null,
    onPictureInPicture: (() -> Unit)? = null,
    windowInsets: WindowInsets = WindowInsets.safeDrawing,
    isFullScreen: Boolean = false,
) {
    KitePlayerControls(
        player, modifier, visibility, style, labels, onFullScreen, onPictureInPicture, windowInsets, isFullScreen, buttons = emptyList(),
    )
}

/** The controls from before their full screen state, kept for compiled callers. */
@Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
@Composable
public fun KitePlayerControls(
    player: KitePlayer?,
    modifier: Modifier = Modifier,
    visibility: ControlsVisibility = rememberControlsVisibility(player),
    style: KitePlayerControlsStyle = DefaultControlsStyle,
    labels: KitePlayerControlsLabels = DefaultControlsLabels,
    onFullScreen: (() -> Unit)? = null,
    onPictureInPicture: (() -> Unit)? = null,
    windowInsets: WindowInsets = WindowInsets.safeDrawing,
) {
    KitePlayerControls(player, modifier, visibility, style, labels, onFullScreen, onPictureInPicture, windowInsets, isFullScreen = false)
}

/** The menus of the controls. [More] holds the buttons that have no place in the row, and [Shortcuts] is the list of the keys. */
internal enum class ControlsMenu(val button: SideButton?, val panel: PlayerControlsPanel? = null) {
    Audio(SideButton.Audio), Subtitles(SideButton.Subtitles), Quality(SideButton.Quality), Speed(SideButton.Speed),
    Chapters(SideButton.Chapters), PictureSize(SideButton.PictureSize), SleepTimer(SideButton.SleepTimer),
    Sound(SideButton.Sound, PlayerControlsPanel.Sound), SubtitleLook(SideButton.SubtitleLook, PlayerControlsPanel.Subtitles),
    Statistics(SideButton.Statistics, PlayerControlsPanel.Statistics), More(null), Shortcuts(null),
}

/** How far the arrow keys move the seek bar. */
internal val SeekStep: Duration = 10.seconds

/** How far the arrow keys move the volume. */
private const val VolumeStep = 0.1f

/** Below this width the volume shows as its button alone, as a phone has volume keys. */
private val WideControls: Dp = 480.dp

/** As high as a button, so a finger finds it (#1377). */
internal val SeekBarHeight: Dp = 48.dp
private val VolumeWidth: Dp = 96.dp
internal val ThumbRadius: Dp = 7.dp
private val PreviewWidth: Dp = 160.dp
internal val MenuShape = RoundedCornerShape(8.dp)
internal val BarGap = Color(0xC0000000)
internal val BarDot = Color(0xFFFFD54F)

@Composable
internal fun Controls(
    source: ControlsSource,
    modifier: Modifier,
    visibility: ControlsVisibility,
    style: KitePlayerControlsStyle,
    labels: KitePlayerControlsLabels,
    onFullScreen: (() -> Unit)?,
    onPictureInPicture: (() -> Unit)?,
    windowInsets: WindowInsets = WindowInsets(0, 0, 0, 0),
    isFullScreen: Boolean = false,
    additions: ControlsAdditions = ControlsAdditions(),
    options: PlayerControlsOptions = PlayerControlsOptions.Default,
) {
    val transport = rememberTransportState(source)
    val seekBar = rememberSeekBarState(source)
    val volume = rememberVolumeState(source)
    val audio = rememberTrackMenuState(source, TrackKind.Audio, labels)
    val subtitles = rememberTrackMenuState(source, TrackKind.Subtitle, labels)
    val quality = rememberQualityMenuState(source, labels)
    val speed = rememberSpeedMenuState(source, DefaultSpeeds, labels)
    val status = rememberPlaybackStatusState(source)

    var openMenu by remember { mutableStateOf<ControlsMenu?>(null) }
    var menuByKey by remember { mutableStateOf(false) }
    var returnFocusTo by remember { mutableStateOf<ControlsMenu?>(null) }
    val menuButtons = remember { ControlsMenu.entries.associateWith { FocusRequester() } }
    val pictureFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    var focusPlay by remember { mutableStateOf(false) }
    var focusInside by remember { mutableStateOf(false) }
    var skipFocused by remember { mutableStateOf(false) }
    var focusInOwnContent by remember { mutableStateOf(false) }
    var inMore by remember { mutableStateOf(emptyList<SideButton>()) }
    var moreShown by remember { mutableStateOf(false) }
    var topContentWidth by remember { mutableIntStateOf(0) }
    var bottomContentWidth by remember { mutableIntStateOf(0) }
    // Where the bar stands, in the coordinates of the controls.
    var area by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var height by remember { mutableIntStateOf(0) }
    var barTop by remember { mutableIntStateOf(0) }
    var topRowEnd by remember { mutableIntStateOf(0) }
    var barHeight by remember { mutableIntStateOf(0) }
    val keys = remember { ControlsKeys() }
    val pinches = PlayerControlsStandardButton.PictureSize !in additions.hiddenButtons
    val focusManager = LocalFocusManager.current
    val density = LocalDensity.current

    // Whether each menu's button is shown. A menu's focus requester is attached only while its
    // button is, so focus may return only to a shown one: asking a requester that is not attached
    // for focus throws, and a menu outlived its button when its tracks went away (#934).
    fun buttonShown(menu: ControlsMenu): Boolean = when (menu) {
        ControlsMenu.Audio -> audio.options.size > 1
        ControlsMenu.Subtitles -> subtitles.options.isNotEmpty()
        ControlsMenu.Quality -> quality.options.size > 2
        ControlsMenu.Speed -> speed.options.isNotEmpty()
        ControlsMenu.Chapters -> viewerMaySeek(source.snapshot) && source.snapshot.chapters.size > 1
        ControlsMenu.PictureSize -> source.snapshot.videoSize != null
        ControlsMenu.SleepTimer -> source.snapshot.media != null
        ControlsMenu.Sound, ControlsMenu.SubtitleLook, ControlsMenu.Statistics -> offersPanel(menu.panel!!, source.snapshot, options)
        ControlsMenu.More -> moreShown
        ControlsMenu.Shortcuts -> true
    } && menu.button?.standard !in additions.hiddenButtons

    fun shows(button: SideButton): Boolean = when (button) {
        SideButton.Mute -> PlayerControlsStandardButton.Volume !in additions.hiddenButtons
        SideButton.PictureInPicture -> onPictureInPicture != null
        SideButton.FullScreen -> onFullScreen != null
        SideButton.Lock -> source.snapshot.media != null && PlayerControlsStandardButton.Lock !in additions.hiddenButtons
        else -> buttonShown(ControlsMenu.entries.first { it.button == button })
    }

    fun label(button: SideButton): String = when (button) {
        SideButton.Mute -> if (volume.muted) labels.unmute else labels.mute
        SideButton.Audio -> labels.audio
        SideButton.Subtitles -> labels.subtitles
        SideButton.Quality -> labels.quality
        SideButton.Speed -> labels.speed
        SideButton.Chapters -> labels.chapters
        SideButton.PictureSize -> labels.pictureSize
        SideButton.SleepTimer -> labels.sleepTimer
        SideButton.Lock -> labels.lock
        SideButton.Sound -> labels.sound
        SideButton.SubtitleLook -> labels.subtitleLook
        SideButton.Statistics -> labels.statistics
        SideButton.PictureInPicture -> labels.pictureInPicture
        SideButton.FullScreen -> if (isFullScreen) labels.exitFullScreen else labels.fullScreen
    }

    // What a press on a button does, in the row or in the menu of the others.
    fun press(button: SideButton, byKey: Boolean) {
        when (button) {
            SideButton.Mute -> volume.toggleMute()
            SideButton.PictureInPicture -> onPictureInPicture?.invoke()
            SideButton.FullScreen -> onFullScreen?.invoke()
            SideButton.Lock -> visibility.lock()
            else -> {
                val menu = ControlsMenu.entries.first { it.button == button }
                menuByKey = byKey
                openMenu = if (openMenu == menu) null else menu
            }
        }
    }

    fun closeMenu() {
        val closing = openMenu ?: return
        openMenu = null
        if (closing == ControlsMenu.Shortcuts) {
            if (menuByKey) focusPlay = true
            return
        }
        val from = if (closing.button in inMore) ControlsMenu.More else closing
        if (menuByKey && buttonShown(from)) returnFocusTo = from
    }

    // A menu whose button went away closes with it.
    val openMenuShown = openMenu?.let(::buttonShown) ?: true
    LaunchedEffect(openMenuShown) {
        if (!openMenuShown) openMenu = null
    }

    // A scrub or an open menu holds the controls up; the timeout starts again when it lets go.
    // A failed item keeps them up too, with the button that tries it again.
    val held = seekBar.scrubbing || openMenu != null || status.error != null
    LaunchedEffect(status.error) { if (status.error != null) visibility.show() }
    SideEffect {
        visibility.held = held
        visibility.onTouch = source.target::viewerActed
    }
    LaunchedEffect(visibility.visible) {
        if (visibility.visible) return@LaunchedEffect
        openMenu = null
        // Focus left with the controls, and the picture keeps the keys working.
        if (focusInside) {
            focusInside = false
            pictureFocus.requestFocus()
        }
    }
    LaunchedEffect(returnFocusTo) {
        val menu = returnFocusTo ?: return@LaunchedEffect
        returnFocusTo = null
        if (buttonShown(menu)) menuButtons.getValue(menu).requestFocus()
    }

    val lift = remember(source) { SubtitleLift() }
    // How much of the output the bar covers, which the engine keeps subtitles above (#648).
    // It covers everything from its top edge down, wherever the insets put that (#935, #1495).
    val wantedLift = if (visibility.visible && height > 0 && barHeight > 0) {
        ((height - barTop).toFloat() / height).coerceIn(0f, 1f)
    } else {
        null
    }
    LaunchedEffect(lift, wantedLift) {
        if (wantedLift != null) lift.raise(source, wantedLift) else lift.settle(source)
    }
    DisposableEffect(lift) { onDispose { lift.settle(source) } }

    val skips = remember(source) { SkipState() }
    var skipText by remember(source) { mutableStateOf<String?>(null) }
    var skipCounts by remember(source) { mutableStateOf(false) }
    val skipWords by rememberUpdatedState(labels)
    val skipOptions by rememberUpdatedState(options)
    fun showSkip() {
        skipText = skips.text(skipWords.strings)
        skipCounts = skips.secondsLeft != null
    }
    LaunchedEffect(source) {
        snapshotFlow { SkipInputs(source.snapshot, source.progress, source.interstitial, skipOptions, skipWords) }.collect { now ->
            if (skips.update(now.player, now.progress.position, now.ad, now.options, now.progress)) source.launch("nextByItself", byViewer = false) { nextByItself() }
            showSkip()
        }
    }
    fun skip() {
        when (val offer = skips.offer) {
            null -> Unit
            SkipOffer.Ad -> source.launch("skipInterstitial") { skipInterstitial() }
            SkipOffer.StillWatching -> source.send("reportViewerAct") {}
            SkipOffer.NextItem -> {
                skips.stop()
                source.launch("next") { next() }
            }
            is SkipOffer.Section -> source.send("requestSeek") { requestSeek(offer.end, SeekMode.KeyframeThenRefine) }
        }
        showSkip()
    }

    val subtitleSwitch = remember(source) { SubtitleSwitch() }
    val pictureStep = remember(source) { arrayOfNulls<Job>(1) }
    fun choose(entry: MenuEntry?) = entry?.let { menuOption(it).apply(source) }
    fun jumpTo(fraction: Float) {
        seekBar.startScrub(fraction)
        seekBar.endScrub()
    }
    fun stepPicture(direction: StepDirection) {
        // The first press only stops the film, and a step waits for the one before it.
        if (source.snapshot.playRequested) return transport.pause()
        if (pictureStep[0]?.isActive == true) return
        pictureStep[0] = source.launch("stepFrame") { stepFrame(direction) }
    }

    fun run(command: PlayerControlsCommand, key: PlayerControlsKey? = null) {
        val words = labels.strings
        val player = source.snapshot
        when (command) {
            PlayerControlsCommand.TogglePlay -> transport.togglePlay()
            PlayerControlsCommand.Play -> transport.play()
            PlayerControlsCommand.Pause -> transport.pause()
            PlayerControlsCommand.Next -> transport.next()
            PlayerControlsCommand.Previous -> transport.previous()
            PlayerControlsCommand.Forward -> seekBar.stepBy(SeekStep)
            PlayerControlsCommand.Back -> seekBar.stepBy(-SeekStep)
            PlayerControlsCommand.NextChapter, PlayerControlsCommand.PreviousChapter -> {
                val to = chapterStep(player, source.target.position(), if (command == PlayerControlsCommand.NextChapter) 1 else -1) ?: return
                source.send("requestSeek") { requestSeek(to, SeekMode.KeyframeThenRefine) }
            }
            PlayerControlsCommand.ToStart -> jumpTo(0f)
            PlayerControlsCommand.ToEnd -> jumpTo(1f)
            PlayerControlsCommand.ToTenth -> key?.let { jumpTo(tenthOf(it)) }
            PlayerControlsCommand.NextPicture -> stepPicture(StepDirection.Forward)
            PlayerControlsCommand.PreviousPicture -> stepPicture(StepDirection.Backward)
            PlayerControlsCommand.Faster -> choose(speedStep(speedEntries(player, DefaultSpeeds, words), player, 1))
            PlayerControlsCommand.Slower -> choose(speedStep(speedEntries(player, DefaultSpeeds, words), player, -1))
            PlayerControlsCommand.ToggleSubtitles -> choose(subtitleSwitch.press(trackEntries(player, TrackKind.Subtitle, words)))
            PlayerControlsCommand.NextSubtitles -> choose(nextEntry(trackEntries(player, TrackKind.Subtitle, words)))
            PlayerControlsCommand.NextAudio -> choose(nextEntry(trackEntries(player, TrackKind.Audio, words)))
            PlayerControlsCommand.GoLive -> seekBar.goLive()
            PlayerControlsCommand.Retry -> status.retry()
            PlayerControlsCommand.Skip -> skip()
            PlayerControlsCommand.ToggleMute, PlayerControlsCommand.FullScreen, PlayerControlsCommand.PictureInPicture,
            PlayerControlsCommand.AudioMenu, PlayerControlsCommand.SubtitleMenu, PlayerControlsCommand.QualityMenu, PlayerControlsCommand.SpeedMenu,
            PlayerControlsCommand.Statistics,
            -> sideButtonOf(command)?.let { press(it, byKey = true) }
            PlayerControlsCommand.ShowShortcuts -> {
                menuByKey = true
                openMenu = if (openMenu == ControlsMenu.Shortcuts) null else ControlsMenu.Shortcuts
            }
        }
    }

    fun can(command: PlayerControlsCommand): Boolean {
        val queue = source.snapshot.queue.size > 1 && PlayerControlsStandardButton.PreviousAndNext !in additions.hiddenButtons
        return canRun(command, source.snapshot, seekBar.seekable, seekBar.behindLive != null, queue, skipText != null, source.progress, ::shows)
    }

    /** Does what the list of the shortcuts has for [event], and answers whether the key was taken (#1624). */
    fun shortcut(event: KeyEvent, repeated: Boolean): Boolean {
        val key = ShortcutKeys[event.key] ?: return false
        if (event.type != KeyEventType.KeyDown) return keys.release(event.key)
        val own = ownButtonOf(key, event.isShiftPressed)?.let(additions.buttons::getOrNull)
        val shortcut = shortcutOf(options.shortcuts, key, event.isShiftPressed, ::can)
        val command = shortcut?.command
        if (own?.isEnabled != true && shortcut == null) return false
        keys.take(event.key)
        if (repeated && (command == null || !runsOn(command))) return true
        if (command != PlayerControlsCommand.Skip) visibility.show()
        when {
            own != null -> own.onPress()
            command != null -> run(command, key)
            else -> shortcut?.onPress?.invoke()
        }
        return true
    }

    val screenReader = rememberScreenReaderCheck()
    // A tap or a click on the lock. Under a screen reader, whose user found the way out by its name, it unlocks.
    fun pressLock() {
        if (screenReader()) visibility.unlock() else visibility.show()
    }
    // The key that unlocked the controls or asked before leaving, whose repeats and release do nothing more.
    var lockKey by remember { mutableStateOf<Key?>(null) }

    /** A key while the controls are locked (#1552): only a media key does its work, and a held Enter or space unlocks. */
    fun lockedKey(event: KeyEvent, repeated: Boolean): Boolean {
        val down = event.type == KeyEventType.KeyDown
        val command = CommandKeys[event.key]
        when {
            event.key == Key.Back -> {
                if (!down || visibility.asksToLeave) return false
                lockKey = event.key
                visibility.showLock(leaving = true)
            }
            command != null -> if (down && options.lockKeepsMediaKeys && (!repeated || runsOn(command))) run(command)
            // Such as the volume keys of a phone, which belong to the system.
            event.key !in WakeKeys && event.key != Key.Tab && event.key != Key.Escape && event.key !in ShortcutKeys -> return false
            down && !repeated -> visibility.show()
            down && (event.key in PressKeys || event.key == Key.Spacebar) -> {
                lockKey = event.key
                visibility.unlock()
                focusPlay = true
            }
        }
        return true
    }
    val wheel by rememberUpdatedState { notches: Float, overSeekBar: Boolean ->
        val span = seekBar.span
        val move = if (visibility.locked || openMenu != null) null else
            wheelMove(options.wheel, notches, overSeekBar, WheelScrollsPage, source.snapshot, seekBar.seekable)
        val step = move?.step
        if (move != null) {
            if (step != null && span != null) {
                visibility.note(timeNote(source.target.position(), step, span, labels.strings))
                seekBar.stepBy(step)
            } else {
                move.level?.let(volume::setLevel)
                visibility.note(volumeNote(move.level ?: 1f, labels.strings))
            }
            if (visibility.visible) visibility.show()
        }
        move != null
    }
    LaunchedEffect(visibility, visibility.notes) {
        delay(NoteTime)
        if (!visibility.noteStays) visibility.note(null)
    }

    val brightness = rememberPictureBrightness()
    DisposableEffect(brightness) { onDispose { brightness?.restore() } }
    val touch = remember(source) { PictureTouch(source, seekBar, visibility) }
    SideEffect {
        touch.options = options
        touch.words = labels.strings
        touch.brightness = brightness
    }

    if (visibility.locked && !visibility.asksToLeave) BackCloses { visibility.showLock(leaving = true) }

    Box(
        modifier
            .onGloballyPositioned { area = it }
            .onSizeChanged { height = it.height }
            .pointerInput(visibility) { onMouseMove(visibility::show) }
            .pointerInput(Unit) { onWheel { wheel(it, false) } }
            .pointerHides(hidesPointer(options, source.snapshot, controlsShow = visibility.visible || visibility.lockShown), additions.hiddenPointer)
            .onFocusChanged { if (!it.hasFocus) keys.forget() }
            .onPreviewKeyEvent { event ->
                val repeated = keys.isRepeat(event)
                // A key with Ctrl, Alt or Cmd is a shortcut of the application (#1377).
                if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return@onPreviewKeyEvent false
                if (event.key == lockKey) {
                    if (event.type == KeyEventType.KeyUp) lockKey = null
                    return@onPreviewKeyEvent true
                }
                if (visibility.locked) return@onPreviewKeyEvent lockedKey(event, repeated)
                val command = CommandKeys[event.key]
                if (command != null) {
                    // A held key runs on through the film, and does nothing else twice.
                    if (event.type == KeyEventType.KeyDown && (!repeated || runsOn(command))) {
                        visibility.show()
                        run(command)
                    }
                    return@onPreviewKeyEvent true
                }
                // The application's own content in a row can hold a text field, which needs every letter.
                if (!focusInOwnContent && shortcut(event, repeated)) return@onPreviewKeyEvent true
                if (event.type != KeyEventType.KeyDown || (event.key !in WakeKeys && event.key != Key.Tab)) return@onPreviewKeyEvent false
                val wasHidden = !visibility.visible
                // The key that presses a button presses the only one that shows (#1620), or the one with the focus.
                if (wasHidden && skipText != null && event.key in PressKeys) {
                    if (skipFocused) return@onPreviewKeyEvent false
                    if (!repeated) skip()
                    return@onPreviewKeyEvent true
                }
                visibility.show()
                // The first press only brings the controls up, as on a television, and focuses play.
                if (wasHidden && event.key in WakeKeys) {
                    focusPlay = true
                    return@onPreviewKeyEvent true
                }
                false
            }
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                // A menu that a finger opened has no focus of its own to hear them.
                if (openMenu != null && (event.key == Key.Escape || event.key == Key.Back)) {
                    closeMenu()
                    return@onKeyEvent true
                }
                moveFocus(event, focusManager::moveFocus)
            },
    ) {
        Box(
            Modifier
                .matchParentSize()
                .then(if (pinches && !visibility.locked) Modifier.pointerInput(source) { picturePinch(source) } else Modifier)
                .then(if (visibility.locked) Modifier else Modifier.pointerInput(touch) { pictureScrub(seekBar, visibility, touch) })
                .pointerInput(touch) { touch.watchDowns(this) }
                .then(if (visibility.locked) Modifier else Modifier.pointerInput(touch) { touch.hold(this) })
                .focusRequester(pictureFocus)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Button) {
                    pictureFocus.requestFocus()
                    if (visibility.locked) pressLock() else if (openMenu != null) closeMenu() else touch.tapped()
                }
                .semantics { contentDescription = if (visibility.locked) labels.unlock else if (visibility.visible) labels.hideControls else labels.showControls },
        )
        // The mark of a wait shows without the controls too, in the middle of the picture (#1375).
        if (status.loading && !visibility.visible) LoadingMark(style, labels, Modifier.align(Alignment.Center))
        if (visibility.visible) {
            BoxWithConstraints(
                Modifier
                    .matchParentSize()
                    .background(style.scrimColor)
                    .drawBehind {
                        if (style.scrimColor != DefaultScrim) return@drawBehind
                        val fade = BottomScrimFade.toPx()
                        if (topRowEnd > 0) {
                            drawRect(
                                Brush.verticalGradient(listOf(BottomScrim, Color.Transparent), startY = topRowEnd.toFloat(), endY = topRowEnd + fade),
                                size = Size(size.width, minOf(size.height, topRowEnd + fade)),
                            )
                        }
                        val top = barTop - fade
                        drawRect(
                            Brush.verticalGradient(listOf(Color.Transparent, BottomScrim), startY = top, endY = barTop.toFloat()),
                            topLeft = Offset(0f, maxOf(0f, top)),
                            size = Size(size.width, size.height - maxOf(0f, top)),
                        )
                    }
                    // The scrim covers everything; the controls keep clear of the system bars,
                    // cutouts and the home indicator of an edge-to-edge screen (#935), as far as the
                    // player reaches into them (#1495).
                    .recalculateWindowInsets()
                    .windowInsetsPadding(windowInsets)
                    .onFocusChanged { if (visibility.visible) focusInside = it.hasFocus },
            ) {
                val wide = maxWidth >= WideControls
                val tallest = maxHeight
                val textHeight = with(LocalDensity.current) { (style.textSize * 1.4f).toDp() }
                // Too low for a play button above the bar, so it goes into the row of buttons (#1493).
                val own = additions.buttons
                // Moved and not made again when the mute button leaves the row, so it keeps its state.
                val bottomNow by rememberUpdatedState(additions.bottomContent)
                val movable = remember { movableContentWithReceiverOf<RowScope> { 
                    Row(Modifier.onFocusChanged { focusInOwnContent = it.hasFocus }, verticalAlignment = Alignment.CenterVertically) { bottomNow?.invoke(this) }
                } }
                val bottomContent = movable.takeIf { additions.bottomContent != null }
                val buttonsOnTop = additions.topContent != null || additions.onBack != null || own.any { it.place == PlayerControlsPlace.Top }
                val title = if (options.showsTitle && (buttonsOnTop || tallest >= TITLE_LEAST_HEIGHT.dp)) titleOf(source.snapshot) else null
                val hasTopRow = buttonsOnTop || title != null
                SideEffect { if (!hasTopRow) topRowEnd = 0 }
                val topRowHeight = if (hasTopRow) style.buttonSize + 4.dp else 0.dp
                val joined = tallest < SeekBarHeight + textHeight + style.buttonSize + style.playButtonSize + 4.dp + topRowHeight
                val queue = source.snapshot.queue.size > 1 && PlayerControlsStandardButton.PreviousAndNext !in additions.hiddenButtons
                val transportCount = if (!joined) 0 else if (queue) 3 else 1
                val shownSide = SideButton.entries.filter(::shows)
                val volumeBar = wide && SideButton.Mute in shownSide
                fun roomBeside(content: Int) = maxWidth - 16.dp - with(density) { content.toDp() }
                val room = roomBeside(if (additions.bottomContent != null) bottomContentWidth else 0) -
                    style.buttonSize * transportCount - if (volumeBar) VolumeWidth else 0.dp
                val topRoom = roomBeside(if (additions.topContent != null) topContentWidth else 0) -
                    (if (additions.onBack != null) style.buttonSize else 0.dp) - if (title != null) TITLE_LEAST_WIDTH.dp else 0.dp
                val places = placeControls(shownSide, own.map { it.place }, room.value, topRoom.value, style.buttonSize.value)
                val row = places.side
                SideEffect {
                    inMore = row.inMore
                    moreShown = places.hasMore
                }
                if (hasTopRow) {
                    Row(
                        Modifier
                            .align(Alignment.TopStart)
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .padding(top = 4.dp)
                            .onGloballyPositioned { row ->
                                area?.takeIf { it.isAttached }?.let { topRowEnd = it.localPositionOf(row, Offset.Zero).y.roundToInt() + row.size.height }
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        additions.onBack?.let { ControlButton(ControlIcons.Back, labels.back, style, visibility, it) }
                        if (title != null) {
                            ItemTitle(title, subtitleOf(source.snapshot), style, Modifier.weight(1f).padding(horizontal = 8.dp))
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                        OwnContent(additions.topContent, this@BoxWithConstraints.maxWidth / 2, Modifier.onFocusChanged { focusInOwnContent = it.hasFocus }) {
                            topContentWidth = it
                        }
                        places.top.forEach { OwnButton(own[it], style, visibility) }
                    }
                }
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        // In the middle of the picture while that is clear of the bar, else in the middle above it.
                        val place = Alignment { size, space, _ ->
                            val free = (space.height - size.height).coerceAtLeast(0)
                            val least = with(density) { topRowHeight.roundToPx() }.coerceAtMost(free)
                            IntOffset((space.width - size.width) / 2, ((space.height + barHeight - size.height) / 2).coerceIn(least, free))
                        }
                        val error = status.error
                        when {
                            error != null -> FailedItem(queue, transport, status, error, visibility, style, labels, Modifier.align(Alignment.Center))
                            joined -> if (status.loading) LoadingMark(style, labels, Modifier.align(Alignment.Center))
                            else -> CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                // The steps leave out in a player too narrow for all of them (#1621).
                                val others = if (queue) 4 else 2
                                val roomForSteps = this@BoxWithConstraints.maxWidth >= style.playButtonSize + (style.buttonSize + TransportGap) * others + 16.dp
                                val length = options.stepLength.takeIf { options.showsStepButtons && seekBar.seekable && roomForSteps }
                                TransportRow(queue, transport, status.loading, visibility, style, labels, playFocus, Modifier.align(place), length, seekBar::stepBy)
                            }
                        }
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .padding(bottom = 4.dp)
                            .onGloballyPositioned { bar ->
                                barHeight = bar.size.height
                                area?.takeIf { it.isAttached }?.let { barTop = it.localPositionOf(bar, Offset.Zero).y.roundToInt() }
                            },
                    ) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (seekBar.seekable) SeekBar(seekBar, visibility, style, labels, Modifier.weight(1f).pointerInput(Unit) { onWheel { wheel(it, true) } }) else Spacer(Modifier.weight(1f))
                                LiveButton(seekBar, visibility, style, labels)
                            }
                            if (seekBar.behindLive == null) TimeRow(seekBar, style, labels)
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (joined) {
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Row { TransportButtons(queue, transport, visibility, style, labels, playFocus, style.buttonSize, style.iconSize) }
                                }
                            }
                            // The mute button and the volume stand on the left, and the others on the right.
                            // The transport buttons and the menu for more keep their room in a small player.
                            val most = minOf(this@BoxWithConstraints.maxWidth / 2, roomBeside(0) - style.buttonSize * (transportCount + 1)).coerceAtLeast(0.dp)
                            val ownAtBottom = places.bottom.map { own[it] }
                            if (row.shown.firstOrNull() != SideButton.Mute) {
                                OwnPart(bottomContent, ownAtBottom, most, style, visibility) { bottomContentWidth = it }
                            }
                            for (button in row.shown) {
                                val icon = when (button) {
                                    SideButton.Mute -> if (volume.muted) ControlIcons.Muted else ControlIcons.Volume
                                    SideButton.Audio -> ControlIcons.Audio
                                    SideButton.Subtitles -> ControlIcons.Subtitles
                                    SideButton.Quality -> ControlIcons.Quality
                                    SideButton.Speed -> ControlIcons.Speed
                                    SideButton.PictureInPicture -> ControlIcons.PictureInPicture
                                    SideButton.FullScreen -> if (isFullScreen) ControlIcons.ExitFullScreen else ControlIcons.FullScreen
                                    SideButton.Chapters, SideButton.PictureSize, SideButton.SleepTimer, SideButton.Sound, SideButton.SubtitleLook, SideButton.Statistics -> ControlIcons.More
                                    SideButton.Lock -> ControlIcons.Lock
                                }
                                val menu = ControlsMenu.entries.firstOrNull { it.button == button }
                                SideControl(icon, label(button), menu?.let(menuButtons::getValue), style, visibility) { press(button, it) }
                                if (button == SideButton.Mute) {
                                    if (wide) VolumeSlider(volume, visibility, style, labels)
                                    OwnPart(bottomContent, ownAtBottom, most, style, visibility) { bottomContentWidth = it }
                                }
                            }
                            if (places.hasMore) {
                                SideControl(ControlIcons.More, labels.more, menuButtons.getValue(ControlsMenu.More), style, visibility) {
                                    menuByKey = it
                                    openMenu = if (openMenu == null) ControlsMenu.More else null
                                }
                            }
                        }
                    }
                }
                val barDp = with(LocalDensity.current) { barHeight.toDp() }
                if (seekBar.scrubbing) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        ScrubPreview(
                            seekBar,
                            style,
                            labels,
                            Modifier.align(Alignment.BottomCenter).padding(horizontal = 8.dp).padding(bottom = barDp + 4.dp),
                        )
                    }
                }
                openMenu?.let { menu ->
                    val words = labels.strings
                    val entries = when (menu) {
                        ControlsMenu.Audio -> audio.options
                        ControlsMenu.Subtitles -> subtitles.options
                        ControlsMenu.Quality -> quality.options
                        ControlsMenu.Speed -> speed.options
                        ControlsMenu.Chapters -> chapterEntries(source.snapshot, source.progress.position, words).map { menuOption(it) }
                        ControlsMenu.PictureSize -> pictureSizeEntries(source.snapshot, words).map { menuOption(it) }
                        ControlsMenu.SleepTimer -> sleepEntries(source.snapshot, source.progress, words).map { menuOption(it, options.sleepFade) }
                        ControlsMenu.Shortcuts, ControlsMenu.More, ControlsMenu.Sound, ControlsMenu.SubtitleLook, ControlsMenu.Statistics -> null
                    }
                    val lines = if (menu == ControlsMenu.Shortcuts) {
                        shortcutLines(options.shortcuts, words, ::can).map { MenuLine(it, it, selected = null) { closeMenu() } }
                    } else entries?.map { option -> MenuLine(option.key, option.label, option.selected) { option.apply(source); closeMenu() } }
                        ?: row.inMore.map { button ->
                            MenuLine(button.name, label(button), selected = null) {
                                // A menu opens in place of this one, and the others act and close it.
                                val byKey = menuByKey
                                if (ControlsMenu.entries.none { it.button == button }) closeMenu()
                                press(button, byKey)
                            }
                        } + places.inMore.map { own[it] }.map { button ->
                            MenuLine("own ${button.id}", button.name, button.isOn, isSwitch = true, enabled = button.isEnabled) {
                                closeMenu()
                                button.onPress()
                            }
                        }
                    // Over a low bar a menu covers it, as there is no room for one above it.
                    val above = tallest - barDp - 16.dp
                    val overBar = above < MenuRoom
                    val place = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 8.dp, bottom = if (overBar) 4.dp else barDp + 4.dp)
                        .heightIn(max = if (overBar) tallest - 8.dp else above)
                    val panel = menu.panel
                    val reading = if (panel == PlayerControlsPanel.Statistics) rememberReading(source) { area?.takeIf { it.isAttached }?.size } else null
                    val copy = rememberTextCopy()
                    key(menu) { if (panel != null) SettingsPanel(
                        label(menu.button!!),
                        panelRows(panel, source.snapshot, options, words, reading),
                        style,
                        labels,
                        focusFirst = menuByKey,
                        onPress = { source.pressRow(panel, it, options, words, reading, copy) },
                        onStep = { row, step -> source.setRow(panel, row, step, options, words) },
                        onClose = ::closeMenu,
                        modifier = place,
                    ) else MenuPanel(
                        if (menu == ControlsMenu.Shortcuts) labels.shortcuts else menu.button?.let(::label) ?: labels.more,
                        lines,
                        style,
                        focusFirst = menuByKey,
                        onClose = ::closeMenu,
                        modifier = place,
                    ) }
                    BackCloses(::closeMenu)
                }
                LaunchedEffect(focusPlay) {
                    if (!focusPlay) return@LaunchedEffect
                    focusPlay = false
                    playFocus.requestFocus()
                }
            }
        }
        visibility.note?.let { note ->
            val place = when (note.place) {
                PlayerControlsNotePlace.Middle -> Alignment.TopCenter
                PlayerControlsNotePlace.Left -> AbsoluteAlignment.CenterLeft
                PlayerControlsNotePlace.Right -> AbsoluteAlignment.CenterRight
            }
            val space = if (note.place == PlayerControlsNotePlace.Middle) Modifier.padding(top = 64.dp) else Modifier.padding(horizontal = 48.dp)
            NoteMark(note, style, Modifier.align(place).recalculateWindowInsets().windowInsetsPadding(windowInsets).then(space))
        }
        if (visibility.locked) {
            if (visibility.lockShown) {
                LockMark(
                    if (visibility.asksToLeave) labels.lockLeave else labels.lockHint, style, ::pressLock, visibility::unlock,
                    Modifier.align(Alignment.CenterStart).recalculateWindowInsets().windowInsetsPadding(windowInsets).padding(8.dp),
                )
            }
        } else skipText?.let { text ->
            val aboveBar = if (visibility.visible && barTop > 0) with(density) { (height - barTop).toDp() } + 8.dp else 0.dp
            Row(
                Modifier
                    .align(if (options.skipPlace == PlayerControlsSkipPlace.Start) Alignment.BottomStart else Alignment.BottomEnd)
                    .then(if (aboveBar > 0.dp) Modifier.padding(bottom = aboveBar) else Modifier.recalculateWindowInsets().windowInsetsPadding(windowInsets).padding(bottom = 16.dp))
                    .padding(horizontal = 16.dp)
                    .onFocusChanged { skipFocused = it.hasFocus },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SkipButton(text, style, ::skip)
                if (skipCounts) SkipButton(labels.stayHere, style) { skips.stop(); showSkip() }
            }
        }
    }
}

/** The line that shows for a moment, with a bar under it for the volume (#1699). */
@Composable
private fun NoteMark(note: PlayerControlsNote, style: KitePlayerControlsStyle, modifier: Modifier) {
    Column(
        modifier.clearAndSetSemantics {}.background(style.menuColor, MenuShape).padding(horizontal = 12.dp, vertical = 8.dp).widthIn(min = 96.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicText(note.text, style = TextStyle(color = style.contentColor, fontSize = style.textSize))
        note.level?.let { level ->
            Spacer(Modifier.height(6.dp))
            Box(
                Modifier.width(96.dp).height(3.dp).drawBehind {
                    drawRect(style.trackColor)
                    drawRect(style.accentColor, size = Size(size.width * level, size.height))
                    note.mark?.let { drawRect(style.contentColor, Offset(size.width * it, -2.dp.toPx()), Size(1.dp.toPx(), size.height + 4.dp.toPx())) }
                },
            )
        }
    }
}

/** How far above the bar the darker bottom of the default veil begins. */
private val BottomScrimFade: Dp = 56.dp

/** The least height a menu above the bar is worth having. */
private val MenuRoom: Dp = 144.dp

/** The keys of a remote and a keyboard that press the button with the focus. */
private val PressKeys = setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)

/** The keys whose first press, while the controls are hidden, only shows them. */
private val WakeKeys = setOf(
    Key.DirectionLeft,
    Key.DirectionRight,
    Key.DirectionUp,
    Key.DirectionDown,
    Key.DirectionCenter,
    Key.Enter,
    Key.NumPadEnter,
)

/** The keys of the shortcuts, as Compose names them. */
private val ShortcutKeys: Map<Key, PlayerControlsKey> = listOf(
    Key.A, Key.B, Key.C, Key.D, Key.E, Key.F, Key.G, Key.H, Key.I, Key.J, Key.K, Key.L, Key.M,
    Key.N, Key.O, Key.P, Key.Q, Key.R, Key.S, Key.T, Key.U, Key.V, Key.W, Key.X, Key.Y, Key.Z,
    Key.Zero, Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine,
    Key.Spacebar, Key.PageUp, Key.PageDown, Key.MoveHome, Key.MoveEnd, Key.Comma, Key.Period,
).zip(PlayerControlsKey.entries).toMap() + listOf(
    Key.NumPad0, Key.NumPad1, Key.NumPad2, Key.NumPad3, Key.NumPad4, Key.NumPad5, Key.NumPad6, Key.NumPad7, Key.NumPad8, Key.NumPad9,
).zip(PlayerControlsKey.entries.drop(PlayerControlsKey.Digit0.ordinal))

/** The media keys, which do what they say wherever the focus is. */
private val CommandKeys: Map<Key, PlayerControlsCommand> = mapOf(
    Key.MediaPlayPause to PlayerControlsCommand.TogglePlay,
    Key.HeadsetHook to PlayerControlsCommand.TogglePlay,
    Key.MediaPlay to PlayerControlsCommand.Play,
    Key.MediaPause to PlayerControlsCommand.Pause,
    Key.MediaStop to PlayerControlsCommand.Pause,
    Key.MediaNext to PlayerControlsCommand.Next,
    Key.MediaPrevious to PlayerControlsCommand.Previous,
    Key.MediaFastForward to PlayerControlsCommand.Forward,
    Key.MediaSkipForward to PlayerControlsCommand.Forward,
    Key.MediaRewind to PlayerControlsCommand.Back,
    Key.MediaSkipBackward to PlayerControlsCommand.Back,
)

/** Which keys are held down, so a held one counts as one press (#1377). */
private class ControlsKeys {
    private val down = mutableSetOf<Key>()

    /** Notes [event], and answers whether it presses a key that was down already. */
    fun isRepeat(event: KeyEvent): Boolean {
        if (event.type == KeyEventType.KeyUp) down -= event.key
        return event.type == KeyEventType.KeyDown && !down.add(event.key)
    }

    private val taken = mutableSetOf<Key>()

    /** [key] did something, so its release is not for the control with the focus. */
    fun take(key: Key) {
        taken += key
    }

    /** Whether the release of [key] belongs to a press that did something. */
    fun release(key: Key): Boolean = taken.remove(key)

    /** A key let go of elsewhere is up. */
    fun forget() {
        down.clear()
        taken.clear()
    }
}

/** Moves focus for an arrow key no control took, the same on every platform. */
internal fun moveFocus(event: KeyEvent, move: (FocusDirection) -> Boolean): Boolean {
    val direction = when (event.key) {
        Key.DirectionLeft -> FocusDirection.Left
        Key.DirectionRight -> FocusDirection.Right
        Key.DirectionUp -> FocusDirection.Up
        Key.DirectionDown -> FocusDirection.Down
        else -> return false
    }
    return move(direction)
}

/** What the application puts into a row, as wide as it asks up to [most]. [onWidth] learns its width in pixels. */
@Composable
private fun OwnContent(content: (@Composable RowScope.() -> Unit)?, most: Dp, modifier: Modifier = Modifier, onWidth: (Int) -> Unit) {
    if (content == null) return
    Row(modifier.widthIn(max = most).onSizeChanged { onWidth(it.width) }, verticalAlignment = Alignment.CenterVertically, content = content)
}

/** The free middle of the bottom row, and after it what the application puts there (#1772). */
@Composable
private fun RowScope.OwnPart(
    content: (@Composable RowScope.() -> Unit)?,
    buttons: List<KitePlayerControlsButton>,
    most: Dp,
    style: KitePlayerControlsStyle,
    visibility: ControlsVisibility,
    onWidth: (Int) -> Unit,
) {
    Spacer(Modifier.weight(1f))
    OwnContent(content, most, onWidth = onWidth)
    buttons.forEach { OwnButton(it, style, visibility) }
}

/** The title of the item and its second line. Each ends with dots where it is too long, and a screen reader reads all of it. */
@Composable
private fun ItemTitle(title: String, subtitle: String?, style: KitePlayerControlsStyle, modifier: Modifier) {
    val text = TextStyle(color = style.contentColor, fontSize = style.textSize)
    Column(modifier) {
        BasicText(title, style = text.copy(fontSize = style.textSize * 1.15f), overflow = TextOverflow.Ellipsis, maxLines = 1)
        subtitle?.let { BasicText(it, style = text, overflow = TextOverflow.Ellipsis, maxLines = 1) }
    }
}

/** What decides about the button to skip, read together so one change of any of them is one look. */
private class SkipInputs(
    val player: PlayerSnapshot,
    val progress: Progress,
    val ad: InterstitialPlayback?,
    val options: PlayerControlsOptions,
    val words: KitePlayerControlsLabels,
)

/** The lock that a touch on locked controls shows (#1552). A screen reader finds the way out on the picture. */
@Composable
private fun LockMark(text: String, style: KitePlayerControlsStyle, onPress: () -> Unit, onHold: () -> Unit, modifier: Modifier) {
    val press by rememberUpdatedState(onPress)
    val hold by rememberUpdatedState(onHold)
    Row(
        modifier
            .background(style.menuColor, MenuShape)
            .pointerInput(Unit) { detectTapGestures(onLongPress = { hold() }, onTap = { press() }) }
            .clearAndSetSemantics {}
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Image(ControlIcons.Lock, contentDescription = null, Modifier.size(style.iconSize), colorFilter = ColorFilter.tint(style.contentColor))
        BasicText(text, style = TextStyle(color = style.contentColor, fontSize = style.textSize))
    }
}

/** A button with a text that shows without the controls too, so a press does not bring them up (#1620). */
@Composable
private fun SkipButton(text: String, style: KitePlayerControlsStyle, onPress: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Box(
        Modifier
            .heightIn(min = 48.dp)
            .background(style.menuColor, MenuShape)
            .border(2.dp, if (focused) style.focusColor else Color.Transparent, MenuShape)
            .clip(MenuShape)
            .clickable(interaction, LocalIndication.current, role = Role.Button, onClick = onPress)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(text, style = TextStyle(color = style.contentColor, fontSize = style.textSize), maxLines = 1)
    }
}

/** A button of the application in one of the rows (#1772). */
@Composable
private fun OwnButton(button: KitePlayerControlsButton, style: KitePlayerControlsStyle, visibility: ControlsVisibility) = key(button.id) {
    ControlButton(button.icon, button.name, style, visibility, button.onPress, enabled = button.isEnabled, isOn = button.isOn)
}

@Composable
private fun TransportRow(
    queue: Boolean,
    transport: TransportState,
    loading: Boolean,
    visibility: ControlsVisibility,
    style: KitePlayerControlsStyle,
    labels: KitePlayerControlsLabels,
    playFocus: FocusRequester,
    modifier: Modifier,
    stepLength: Duration?,
    onStep: (Duration) -> Unit,
) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(TransportGap), verticalAlignment = Alignment.CenterVertically) {
        TransportButtons(queue, transport, visibility, style, labels, playFocus, style.playButtonSize, style.iconSize * 1.5f, loading, stepLength, onStep)
    }
}

/** The space between the buttons in the middle of the picture. */
private val TransportGap: Dp = 24.dp

/** Play and pause between the moves through a queue, with the mark of a wait round the play button. */
@Composable
private fun TransportButtons(
    queue: Boolean,
    transport: TransportState,
    visibility: ControlsVisibility,
    style: KitePlayerControlsStyle,
    labels: KitePlayerControlsLabels,
    playFocus: FocusRequester,
    playSize: Dp,
    playIconSize: Dp,
    loading: Boolean = false,
    stepLength: Duration? = null,
    onStep: (Duration) -> Unit = {},
) {
    if (queue) {
        ControlButton(ControlIcons.Previous, labels.previous, style, visibility, transport::previous, enabled = transport.canGoPrevious)
    }
    if (stepLength != null) ControlButton(ControlIcons.StepBack, stepText(-stepLength, labels.strings), style, visibility, { onStep(-stepLength) })
    Box(contentAlignment = Alignment.Center) {
        ControlButton(
            icon = if (transport.showsPlay) ControlIcons.Play else ControlIcons.Pause,
            label = if (transport.showsPlay) labels.play else labels.pause,
            style = style,
            visibility = visibility,
            onClick = transport::togglePlay,
            size = playSize,
            iconSize = playIconSize,
            modifier = Modifier.focusRequester(playFocus),
        )
        if (loading) LoadingMark(style, labels, Modifier, playSize)
    }
    if (stepLength != null) ControlButton(ControlIcons.StepForward, stepText(stepLength, labels.strings), style, visibility, { onStep(stepLength) })
    if (queue) {
        ControlButton(ControlIcons.Next, labels.next, style, visibility, transport::next, enabled = transport.canGoNext)
    }
}

/** An open ring that turns while the player opens or waits for data (#1375). It takes no presses. */
@Composable
private fun LoadingMark(style: KitePlayerControlsStyle, labels: KitePlayerControlsLabels, modifier: Modifier, size: Dp = style.playButtonSize) {
    val turned by rememberInfiniteTransition().animateFloat(0f, 360f, infiniteRepeatable(tween(durationMillis = 1000, easing = LinearEasing)))
    Canvas(
        modifier.size(size).semantics {
            contentDescription = labels.loading
            progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
        },
    ) {
        val stroke = 3.dp.toPx()
        drawArc(
            style.contentColor,
            startAngle = turned,
            sweepAngle = 270f,
            useCenter = false,
            topLeft = Offset(stroke / 2, stroke / 2),
            size = Size(this.size.width - stroke, this.size.height - stroke),
            style = Stroke(stroke, cap = StrokeCap.Round),
        )
    }
}

/** What went wrong with an item that cannot play, and the buttons that try it again or leave it (#1375). */
@Composable
private fun FailedItem(
    queue: Boolean,
    transport: TransportState,
    status: PlaybackStatusState,
    error: PlaybackError,
    visibility: ControlsVisibility,
    style: KitePlayerControlsStyle,
    labels: KitePlayerControlsLabels,
    modifier: Modifier,
) {
    val text = TextStyle(color = style.contentColor, fontSize = style.textSize, textAlign = TextAlign.Center)
    Column(modifier.padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        BasicText(
            labels.failed(error),
            Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite },
            style = text,
            overflow = TextOverflow.Ellipsis,
            maxLines = 3,
        )
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (queue) ControlButton(ControlIcons.Previous, labels.previous, style, visibility, transport::previous, enabled = transport.canGoPrevious)
                if (status.canRetry) TextButton(labels.retry, labels.retry, null, style, visibility, status::retry, Modifier.background(style.menuColor, CircleShape))
                if (queue) ControlButton(ControlIcons.Next, labels.next, style, visibility, transport::next, enabled = transport.canGoNext)
            }
        }
    }
}

/** A button of words, as high as the others, that a screen reader calls [label] and says stands at [state]. */
@Composable
private fun TextButton(
    text: String,
    label: String,
    state: String?,
    style: KitePlayerControlsStyle,
    visibility: ControlsVisibility,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Box(
        modifier
            .sizeIn(minWidth = style.buttonSize, minHeight = style.buttonSize)
            .border(2.dp, if (focused) style.focusColor else Color.Transparent, CircleShape)
            .clip(CircleShape)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, role = Role.Button) {
                visibility.show()
                onClick()
            }
            .clearAndSetSemantics {
                contentDescription = label
                role = Role.Button
                if (state != null) stateDescription = state
                onClick { visibility.show(); onClick(); true }
            }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(text, style = TextStyle(color = style.contentColor, fontSize = style.textSize))
    }
}

/** How far a live stream is behind its live edge, which goes there when pressed (#1371). */
@Composable
private fun LiveButton(seekBar: SeekBarState, visibility: ControlsVisibility, style: KitePlayerControlsStyle, labels: KitePlayerControlsLabels) {
    val behind = seekBar.behindLive ?: return
    val text = if (seekBar.isLive) labels.live else labels.behindLive(behind)
    TextButton(text, labels.live, text, style, visibility, seekBar::goLive)
}

@Composable
private fun ControlButton(
    icon: ImageVector,
    label: String,
    style: KitePlayerControlsStyle,
    visibility: ControlsVisibility,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: Dp = style.buttonSize,
    iconSize: Dp = style.iconSize,
    interaction: MutableInteractionSource = remember { MutableInteractionSource() },
    isOn: Boolean? = null,
) {
    val focused by interaction.collectIsFocusedAsState()
    Box(
        modifier
            .size(size)
            .border(2.dp, if (focused) style.focusColor else Color.Transparent, CircleShape)
            .clip(CircleShape)
            .background(if (isOn == true) style.contentColor.copy(alpha = 0.24f) else Color.Transparent)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, enabled = enabled, role = Role.Button) {
                visibility.show()
                onClick()
            }
            .semantics {
                contentDescription = label
                if (isOn != null) toggleableState = ToggleableState(isOn)
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            icon,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            colorFilter = ColorFilter.tint(if (enabled) style.contentColor else style.disabledColor),
        )
    }
}

/** A button beside the transport. [onPress] learns whether a key pressed it, so a menu takes focus only then. */
@Composable
private fun SideControl(
    icon: ImageVector,
    label: String,
    focus: FocusRequester?,
    style: KitePlayerControlsStyle,
    visibility: ControlsVisibility,
    onPress: (byKey: Boolean) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    ControlButton(
        icon,
        label,
        style,
        visibility,
        onClick = { onPress(focused) },
        modifier = if (focus != null) Modifier.focusRequester(focus) else Modifier,
        interaction = interaction,
    )
}

@Composable
private fun SeekBar(
    state: SeekBarState,
    visibility: ControlsVisibility,
    style: KitePlayerControlsStyle,
    labels: KitePlayerControlsLabels,
    modifier: Modifier,
) {
    if (state.span == null) return
    val fraction = state.fraction
    val buffered = state.buffered
    val chapterMarks = state.chapterMarks
    val dots = state.markerDots
    SeekableBar(state, visibility::show, labels, modifier.height(SeekBarHeight), ThumbRadius) { focused ->
        val radius = ThumbRadius.toPx()
        val y = size.height / 2
        val thickness = style.seekBarThickness.toPx()
        val span = size.width - 2 * radius
        fun at(part: Float) = Offset(radius + part * span, y)
        if (focused) drawFocusRing(style, y - radius, 2 * radius)
        drawLine(style.trackColor, at(0f), at(1f), thickness, StrokeCap.Round)
        buffered.forEach { drawLine(style.bufferedColor, at(it.start), at(it.endInclusive), thickness, StrokeCap.Round) }
        drawLine(style.accentColor, at(0f), at(fraction), thickness, StrokeCap.Round)
        // A gap where a chapter begins, and a dot for a marker (#1619).
        if (span > 0f) for (mark in readableMarks(chapterMarks, 12.dp.toPx() / span)) {
            drawRect(BarGap, at(mark) - Offset(1.dp.toPx(), thickness), Size(2.dp.toPx(), 2 * thickness))
        }
        dots.forEach { drawCircle(BarDot, 3.dp.toPx(), at(it)) }
        drawCircle(style.accentColor, if (state.scrubbing || focused) radius else radius * 0.75f, at(fraction))
    }
}

/** The ring round a bar that has the focus, 3 dp outside the part that starts at [top] and is [height] high. */
internal fun DrawScope.drawFocusRing(style: KitePlayerControlsStyle, top: Float, height: Float) {
    val out = 3.dp.toPx()
    drawRoundRect(
        style.focusColor,
        topLeft = Offset(0f, top - out),
        size = Size(size.width, height + 2 * out),
        cornerRadius = CornerRadius(height / 2 + out),
        style = Stroke(2.dp.toPx()),
    )
}

/**
 * What every seek bar does whatever it looks like: a tap, a drag, the arrow keys and a screen reader, each of which tells
 * [used]. The bar goes from [inset] to [inset] before the end, and [draw] is told whether it has the focus. Nothing shows
 * while [state] has nothing to seek in.
 */
@Composable
internal fun SeekableBar(
    state: SeekBarState,
    used: () -> Unit,
    labels: KitePlayerControlsLabels,
    modifier: Modifier,
    inset: Dp,
    draw: DrawScope.(focused: Boolean) -> Unit,
) {
    val bar = state.span ?: return
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val currentUsed by rememberUpdatedState(used)
    val shown = state.scrubTarget ?: state.position
    // Whole seconds, so a screen reader is not handed a new value on every tick.
    val total = bar.length.inWholeSeconds.coerceAtLeast(1).toFloat()
    val spokenAt = (shown - bar.start).inWholeSeconds.seconds
    val description = when {
        !bar.live -> labels.positionOf(spokenAt, bar.length).let { text -> state.chapterTitle?.let { "$text, $it" } ?: text }
        countsAsLive(bar.end - shown) -> labels.live
        else -> labels.behindLive(bar.end - shown)
    }
    // A screen reader moves the bar by one of these, which an arrow key does too (#1499).
    val steps = ((bar.length / SeekStep).toInt() - 1).coerceAtLeast(0)
    Canvas(
        modifier
            .semantics {
                contentDescription = labels.seekBar
                stateDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(spokenAt.toDouble(DurationUnit.SECONDS).toFloat().coerceIn(0f, total), 0f..total, steps)
                setProgress { seconds ->
                    if (!state.seekable || !seconds.isFinite()) return@setProgress false
                    state.startScrub(seconds / total)
                    state.endScrub()
                    currentUsed()
                    true
                }
            }
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val step = when (event.key) {
                    Key.DirectionLeft -> -SeekStep
                    Key.DirectionRight -> SeekStep
                    else -> return@onKeyEvent false
                }
                // At either end the key is left to focus, as the volume slider leaves it (#666).
                state.step(step)
            }
            .focusable(interactionSource = interaction)
            .pointerInput(state) { barScrub(state, { currentUsed() }, inset.toPx()) },
    ) { draw(focused) }
}

@Composable
private fun TimeRow(state: SeekBarState, style: KitePlayerControlsStyle, labels: KitePlayerControlsLabels) {
    val text = TextStyle(color = style.contentColor, fontSize = style.textSize)
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        BasicText(labels.time(state.position), style = text)
        Spacer(Modifier.weight(1f))
        state.duration?.let { BasicText(labels.time(it), style = text) }
    }
}

@Composable
private fun VolumeSlider(
    state: VolumeState,
    visibility: ControlsVisibility,
    style: KitePlayerControlsStyle,
    labels: KitePlayerControlsLabels,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val level = state.level
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Canvas(
            Modifier
                .width(VolumeWidth)
                .height(style.buttonSize)
                .semantics {
                    contentDescription = labels.volume
                    stateDescription = labels.volumeLevel(level)
                    progressBarRangeInfo = ProgressBarRangeInfo(level, 0f..1f, steps = 9)
                    setProgress { wanted ->
                        if (!wanted.isFinite()) return@setProgress false
                        state.setLevel(wanted)
                        visibility.show()
                        true
                    }
                }
                .onKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    val step = when (event.key) {
                        Key.DirectionLeft -> -VolumeStep
                        Key.DirectionRight -> VolumeStep
                        else -> return@onKeyEvent false
                    }
                    // A key that moves nothing is left to focus, or the mute button is out of a
                    // D-pad's reach past an empty or full slider (#666).
                    val next = (level + step).coerceIn(0f, 1f)
                    if (next == level) return@onKeyEvent false
                    state.setLevel(next)
                    true
                }
                .focusable(interactionSource = interaction)
                .pointerInput(state, visibility) {
                    val radius = ThumbRadius.toPx()
                    fun levelAt(x: Float) = ((x - radius) / (size.width - 2 * radius)).coerceIn(0f, 1f)
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        state.setLevel(levelAt(down.position.x))
                        visibility.show()
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            if (change.positionChange() != Offset.Zero) {
                                state.setLevel(levelAt(change.position.x))
                                change.consume()
                            }
                        }
                        visibility.show()
                    }
                },
        ) {
            val radius = ThumbRadius.toPx()
            val y = size.height / 2
            val thickness = style.seekBarThickness.toPx()
            val start = Offset(radius, y)
            val end = Offset(size.width - radius, y)
            val at = Offset(radius + level * (size.width - 2 * radius), y)
            val fill = if (state.muted) style.disabledColor else style.accentColor
            if (focused) drawCircle(style.focusColor, radius + 3.dp.toPx(), at, style = Stroke(2.dp.toPx()))
            drawLine(style.trackColor, start, end, thickness, StrokeCap.Round)
            drawLine(fill, start, at, thickness, StrokeCap.Round)
            drawCircle(fill, radius * 0.75f, at)
        }
    }
}

/**
 * A line of a menu: a choice, selected or not, or a button that has no place in the row, for which that is
 * null. With [isSwitch] it is a button that is on or off, and not one of several choices.
 */
private class MenuLine(
    val key: String,
    val label: String,
    val selected: Boolean?,
    val isSwitch: Boolean = false,
    val enabled: Boolean = true,
    val onPick: () -> Unit,
)

@Composable
private fun MenuPanel(
    title: String,
    lines: List<MenuLine>,
    style: KitePlayerControlsStyle,
    focusFirst: Boolean,
    onClose: () -> Unit,
    modifier: Modifier,
) {
    val first = remember { FocusRequester() }
    val firstIndex = lines.indexOfFirst { it.selected == true && !it.isSwitch }.coerceAtLeast(0)
    val text = TextStyle(color = style.contentColor, fontSize = style.textSize)
    Column(
        modifier
            .widthIn(min = 160.dp, max = 320.dp)
            .clip(MenuShape)
            .background(style.menuColor)
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && (event.key == Key.Escape || event.key == Key.Back)) {
                    onClose()
                    true
                } else {
                    false
                }
            }
            // A long list opens at the choice in use, below the one before it.
            .verticalScroll(rememberScrollState(with(LocalDensity.current) { (48.dp * (firstIndex - 1)).roundToPx() }.coerceAtLeast(0)))
            .padding(vertical = 8.dp),
    ) {
        BasicText(
            title,
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
            style = text.copy(color = style.contentColor.copy(alpha = 0.7f)),
        )
        lines.forEachIndexed { index, line -> key(line.key) {
            val interaction = remember { MutableInteractionSource() }
            val focused by interaction.collectIsFocusedAsState()
            val press = when {
                line.selected == null -> Modifier.clickable(interaction, LocalIndication.current, line.enabled, role = Role.Button, onClick = line.onPick)
                line.isSwitch -> Modifier.toggleable(line.selected, interaction, LocalIndication.current, line.enabled, Role.Switch) { line.onPick() }
                else -> Modifier.selectable(line.selected, interaction, LocalIndication.current, role = Role.RadioButton, onClick = line.onPick)
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .then(if (index == firstIndex) Modifier.focusRequester(first) else Modifier)
                    .border(2.dp, if (focused) style.focusColor else Color.Transparent)
                    .then(press)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Canvas(Modifier.size(16.dp)) {
                    if (line.selected != true) return@Canvas
                    val w = size.width
                    val stroke = 2.dp.toPx()
                    drawLine(style.accentColor, Offset(w * 0.15f, w * 0.55f), Offset(w * 0.4f, w * 0.8f), stroke, StrokeCap.Round)
                    drawLine(style.accentColor, Offset(w * 0.4f, w * 0.8f), Offset(w * 0.85f, w * 0.25f), stroke, StrokeCap.Round)
                }
                BasicText(line.label, Modifier.padding(start = 12.dp), style = if (line.enabled) text else text.copy(color = style.disabledColor))
            }
        } }
    }
    LaunchedEffect(title, focusFirst) {
        if (focusFirst && lines.isNotEmpty()) first.requestFocus()
    }
}

@Composable
private fun ScrubPreview(
    state: SeekBarState,
    style: KitePlayerControlsStyle,
    labels: KitePlayerControlsLabels,
    modifier: Modifier,
) {
    val target = state.scrubTarget ?: return
    val picture = state.preview
    // The picture and its decoded sheet change together, so a tile is never cut out of another sheet (#1365).
    var shown by remember { mutableStateOf<ShownPreview?>(null) }
    LaunchedEffect(picture) {
        val held = shown
        shown = when {
            picture == null -> null
            held != null && held.picture.image === picture.image -> ShownPreview(picture, held.image)
            else -> {
                shown = null
                withContext(Dispatchers.Default) { decodePreview(picture.image) }?.let { ShownPreview(picture, it) }
            }
        }
    }
    val radius = with(LocalDensity.current) { ThumbRadius.toPx() }
    AtFraction(state.fraction, radius, modifier) {
        Column(
            Modifier.clip(MenuShape).background(style.menuColor).padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            shown?.let { PreviewPicture(it.image, it.picture) }
            BasicText(
                labels.time(target),
                Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                style = TextStyle(color = style.contentColor, fontSize = style.textSize),
            )
            state.chapterTitle?.let { title ->
                BasicText(
                    title,
                    Modifier.widthIn(max = PreviewWidth).padding(horizontal = 6.dp).padding(bottom = 2.dp),
                    style = TextStyle(color = style.contentColor, fontSize = style.textSize, textAlign = TextAlign.Center),
                    overflow = TextOverflow.Ellipsis,
                    maxLines = 2,
                )
            }
        }
    }
}

/** A seek bar picture with the sheet it is cut from, decoded. */
private class ShownPreview(val picture: StreamThumbnail, val image: ImageBitmap)

@Composable
private fun PreviewPicture(image: ImageBitmap, picture: StreamThumbnail) {
    val region = if (picture.isWholeImage) IntSize(image.width, image.height) else IntSize(picture.width, picture.height)
    if (region.width <= 0 || region.height <= 0) return
    val offset = if (picture.isWholeImage) IntOffset.Zero else IntOffset(picture.x, picture.y)
    // A region that runs off the image draws nothing rather than throwing.
    if (offset.x + region.width > image.width || offset.y + region.height > image.height) return
    Canvas(Modifier.width(PreviewWidth).height(PreviewWidth * (region.height.toFloat() / region.width))) {
        drawImage(image, srcOffset = offset, srcSize = region, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))
    }
}

/** The picture in [bytes], or null for one that cannot be read or would be too large to draw, see [fitsInMemory]. */
internal fun decodePreview(bytes: ByteArray): ImageBitmap? = try {
    if (fitsInMemory(bytes)) bytes.decodeToImageBitmap() else null
} catch (_: Throwable) {
    // A decoder that runs out of memory throws an Error, and a missing picture must not end the app.
    null
}

/** Places its one child centred over [fraction] of a bar inset by [inset], kept inside the width. */
@Composable
private fun AtFraction(fraction: Float, inset: Float, modifier: Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { measurables, constraints ->
        val placeable = measurables.first().measure(constraints.copy(minWidth = 0, minHeight = 0))
        val width = constraints.maxWidth
        val centre = inset + fraction * (width - 2 * inset)
        val x = (centre - placeable.width / 2f).roundToInt().coerceIn(0, (width - placeable.width).coerceAtLeast(0))
        layout(width, placeable.height) { placeable.place(x, 0) }
    }
}

/** A press, a drag and a release on the seek bar. A press is a seek; a drag is a scrub. */
private suspend fun PointerInputScope.barScrub(state: SeekBarState, used: () -> Unit, inset: Float) {
    fun fractionAt(x: Float) = ((x - inset) / (size.width - 2 * inset)).coerceIn(0f, 1f)
    awaitEachGesture {
        val down = awaitFirstDown()
        if (!state.seekable) return@awaitEachGesture
        down.consume()
        state.startScrub(fractionAt(down.position.x))
        used()
        var lifted = false
        try {
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    lifted = true
                    change.consume()
                    break
                }
                if (change.positionChange() != Offset.Zero) {
                    state.scrubTo(fractionAt(change.position.x))
                    change.consume()
                }
            }
        } finally {
            if (lifted) state.endScrub() else state.cancelScrub()
            used()
        }
    }
}

/**
 * Two fingers over the picture change its size (#1625). It looks before every other gesture, and takes the
 * fingers from them once there are two, which ends a scrub that the first one began.
 */
private suspend fun PointerInputScope.picturePinch(source: ControlsSource) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        var pinch: PicturePinch? = null
        var from = 0f
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val fingers = event.changes.filter { it.pressed && it.type == PointerType.Touch }
            if (event.changes.none { it.pressed }) {
                if (pinch != null) event.changes.forEach { it.consume() }
                break
            }
            if (fingers.size >= 2) {
                val apart = (fingers[0].position - fingers[1].position).getDistance()
                if (pinch == null) {
                    if (apart <= 0f || size.height <= 0) continue
                    pinch = PicturePinch.begin(source.snapshot, size.width.toFloat() / size.height) ?: continue
                    from = apart
                }
                pinch.move(
                    apart / from,
                    setScale = { scale -> source.send("setVideoScale") { setVideoScale(scale) } },
                    setFraming = { framing -> source.send("setVideoTransform") { setVideoTransform(framing) } },
                )
            }
            if (pinch != null) event.changes.forEach { it.consume() }
        }
    }
}

/** A sideways drag of a finger over the picture scrubs. A mouse drag does not, and a tap still toggles. */
private suspend fun PointerInputScope.pictureScrub(state: SeekBarState, visibility: ControlsVisibility, touch: PictureTouch) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (down.type != PointerType.Touch) return@awaitEachGesture
        val from = state.fraction
        val (way, drag) = awaitPictureDrag(down, touch.options.dragsLevels) ?: return@awaitEachGesture
        if (way == PictureDrag.Levels) {
            val levels = touch.beginLevel(down.position, size.width.toFloat(), size.height.toFloat(), EDGE_GESTURES.dp.toPx()) ?: return@awaitEachGesture
            drag.consume()
            touch.moveLevel(levels, (down.position.y - drag.position.y) / size.height)
            verticalDrag(drag.id) { change ->
                touch.moveLevel(levels, (down.position.y - change.position.y) / size.height)
                change.consume()
            }
            return@awaitEachGesture
        }
        drag.consume()
        val bar = state.span
        if (!state.seekable || bar == null || size.width <= 0) return@awaitEachGesture
        val span = pictureScrubShare(bar)
        fun fractionAt(x: Float) = from + (x - down.position.x) / size.width * span
        state.startScrub(fractionAt(drag.position.x))
        visibility.show()
        var lifted = false
        try {
            lifted = horizontalDrag(drag.id) { change ->
                state.scrubTo(fractionAt(change.position.x))
                change.consume()
            }
        } finally {
            if (lifted) state.endScrub() else state.cancelScrub()
            visibility.show()
        }
    }
}

/**
 * Which way the finger of [down] turned out to go, with the move that told it, or null when it lets go or goes up or
 * down. That is for whoever holds the player, such as a page that scrolls (#1373), unless it changes [levels].
 */
private suspend fun AwaitPointerEventScope.awaitPictureDrag(down: PointerInputChange, levels: Boolean): Pair<PictureDrag, PointerInputChange>? {
    while (true) {
        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return null
        if (!change.pressed || change.isConsumed) return null
        val moved = change.position - down.position
        when (val way = pictureDrag(moved.x, moved.y, viewConfiguration.touchSlop, levels)) {
            PictureDrag.Undecided -> Unit
            PictureDrag.NotOurs -> return null
            PictureDrag.Scrubs, PictureDrag.Levels -> return way to change
        }
    }
}

/**
 * Keeps subtitles above the control bar while it shows (#648). It tells the engine how much of the
 * output the bar covers, which the engine keeps text above, apart from the application's own safe
 * area. It used to move the subtitle position, the user's own setting, so a memento taken while
 * the controls showed, which is every pause, saved the lift and a restore kept it for good.
 */
internal class SubtitleLift {
    private var shown: Float? = null

    /** Keeps subtitles above a bar that covers [bottom] of the output. */
    fun raise(source: ControlsSource, bottom: Float) {
        if (shown == bottom) return
        shown = bottom
        source.send("setControlsInset", byViewer = false) { setControlsInset(bottom) }
    }

    /** Lets subtitles use the output down to the application's own safe area again. */
    fun settle(source: ControlsSource) {
        if (shown == null) return
        shown = null
        source.send("setControlsInset", byViewer = false) { setControlsInset(0f) }
    }
}
