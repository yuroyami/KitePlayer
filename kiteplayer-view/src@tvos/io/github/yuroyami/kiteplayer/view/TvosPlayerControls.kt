@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.VideoSize
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCAction
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGRectZero
import platform.Foundation.NSNumber
import platform.Foundation.NSSelectorFromString
import platform.QuartzCore.CALayer
import platform.UIKit.NSTextAlignmentCenter
import platform.UIKit.UIAction
import platform.UIKit.UIActivityIndicatorView
import platform.UIKit.UIActivityIndicatorViewStyleLarge
import platform.UIKit.UIButton
import platform.UIKit.UIButtonTypeSystem
import platform.UIKit.UIColor
import platform.UIKit.UIControlEventPrimaryActionTriggered
import platform.UIKit.UIControlStateNormal
import platform.UIKit.UIFont
import platform.UIKit.UIFontMetrics
import platform.UIKit.UIImage
import platform.UIKit.UIImageSymbolConfiguration
import platform.UIKit.UILabel
import platform.UIKit.UIMenu
import platform.UIKit.UIPress
import platform.UIKit.UIPressTypeLeftArrow
import platform.UIKit.UIPressTypeMenu
import platform.UIKit.UIPressTypePlayPause
import platform.UIKit.UIPressTypeRightArrow
import platform.UIKit.UIPressTypeSelect
import platform.UIKit.UIPressesEvent
import platform.UIKit.UIProgressView
import platform.UIKit.UIProgressViewStyle
import platform.UIKit.UITapGestureRecognizer
import platform.UIKit.UIView
import platform.UIKit.setAccessibilityLabel
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The default controls of a [KitePlayerUIView] on tvOS. A bar at the bottom holds buttons that the
 * focus engine moves between, a progress bar and the times. The remote's Play/Pause button plays
 * or pauses, the select button shows the bar, and left and right seek by
 * [PlayerControlsModel.SeekStep] while the bar is hidden, with the new time shown for a moment.
 *
 * While the bar is hidden this view itself takes the focus, because the presses of the remote go to
 * the view that has it. Once the bar shows, the focus goes to the play button.
 */
internal class TvosControlsOverlayView(
    val model: PlayerControlsModel,
    scope: CoroutineScope,
) : UIView(frame = CGRectZero.readValue()) {

    val picture = UIView(frame = CGRectZero.readValue())
    internal val bar = UIView(frame = CGRectZero.readValue())
    internal val previousButton = button(iconImage(ControlIconShapes.Previous, BUTTON_ICON)) { it.previous() }
    internal val backButton = button(systemIcon("gobackward.10")) { it.stepBy(-PlayerControlsModel.SeekStep) }
    internal val playButton = button(iconImage(ControlIconShapes.Play, BUTTON_ICON)) { it.togglePlay() }
    internal val forwardButton = button(systemIcon("goforward.10")) { it.stepBy(PlayerControlsModel.SeekStep) }
    internal val nextButton = button(iconImage(ControlIconShapes.Next, BUTTON_ICON)) { it.next() }
    internal val progress = UIProgressView(progressViewStyle = UIProgressViewStyle.UIProgressViewStyleDefault)
    internal val timeLabel = UILabel(frame = CGRectZero.readValue()).apply {
        textColor = UIColor.whiteColor
        font = scaledFont()
        adjustsFontForContentSizeCategory = true
    }
    internal val liveButton = textButton { it.goLive() }
    internal val retryButton = textButton { it.retry() }
    /** Skips an intro or an ad, or opens the next item, also while the bar is hidden (#1620). */
    internal val skipButton = textButton { it.skip() }
    internal val skipStopButton = textButton { it.stopCountdown() }
    private val skipButtons = listOf(skipButton, skipStopButton)
    internal val errorLabel = UILabel(frame = CGRectZero.readValue()).apply {
        textColor = UIColor.whiteColor
        font = scaledFont()
        textAlignment = NSTextAlignmentCenter
        numberOfLines = 3
    }
    internal val spinner = UIActivityIndicatorView(activityIndicatorStyle = UIActivityIndicatorViewStyleLarge)

    /** The menus of the audio, the subtitles, the quality and the speed. A button shows one since tvOS 17. */
    internal val menuButtons: Map<SideButton, UIButton> =
        if (!playButton.respondsToSelector(NSSelectorFromString("setShowsMenuAsPrimaryAction:"))) {
            emptyMap()
        } else {
            SideButton.entries.filter { it.menu != null && !it.onlyInMore }.associateWith { side ->
                button(iconImage(side.icon(model.state.value), BUTTON_ICON)) {}.apply { showsMenuAsPrimaryAction = true }
            }
        }

    /** Holds the menus that few viewers need often: the chapters, the picture size and the sleep timer. */
    internal val moreButton: UIButton? =
        if (menuButtons.isEmpty()) null else button(iconImage(ControlIconShapes.More, BUTTON_ICON)) {}.apply { showsMenuAsPrimaryAction = true }
    private var moreShown: List<Pair<PlayerControlsMenu, List<PlayerControlsOption>>> = emptyList()

    /** The sound or the subtitles, above the bar (#1744). */
    internal val panel = ControlsPanelView(model, BUTTON, PANEL_TEXT)
    private var panelButtons: List<SideButton> = emptyList()

    /** The Menu button of the remote closes an open panel. Else it stays the way out of the application. */
    private val menuPress = UITapGestureRecognizer(target = this, action = NSSelectorFromString("closePanel")).apply {
        allowedPressTypes = listOf(NSNumber(integer = UIPressTypeMenu))
        enabled = false
    }

    /** The time that a step reached while the bar is hidden. */
    internal val stepLabel = UILabel(frame = CGRectZero.readValue()).apply {
        textColor = UIColor.whiteColor
        font = scaledFont()
        textAlignment = NSTextAlignmentCenter
        numberOfLines = 2
        backgroundColor = UIColor.blackColor.colorWithAlphaComponent(0.6)
        hidden = true
    }

    /** The strip of the top row, which shows only while a button of the application stands in it (#1772). */
    internal val topBar = UIView(frame = CGRectZero.readValue())

    /** The way back, the title and its second line, in the top row (#1771). */
    internal val leaveButton = button(iconImage(ControlIconShapes.Back, BUTTON_ICON)) { it.goBack() }
    internal val titleLabel = titleLabel()
    internal val subtitleLabel = titleLabel()

    /** The application's buttons, by their id. */
    internal val ownButtons = LinkedHashMap<String, UIButton>()
    private var ownShown: List<PlayerControlsButton> = emptyList()

    /** How many of the application's buttons the bar has room for beside the others and the times. */
    private var ownRoom = Int.MAX_VALUE
    private var stepShown: Job? = null
    private var menusShown: Map<SideButton, List<PlayerControlsOption>> = emptyMap()
    private val buttons = listOf(previousButton, backButton, playButton, forwardButton, nextButton, liveButton)
    private val overlayScope = scope
    private val markLayers = mutableListOf<CALayer>()

    private val watch = scope.launch { model.state.collect { render(it) } }

    init {
        addSubview(picture)
        bar.backgroundColor = UIColor.blackColor.colorWithAlphaComponent(0.6)
        addSubview(bar)
        topBar.backgroundColor = UIColor.blackColor.colorWithAlphaComponent(0.6)
        topBar.hidden = true
        addSubview(topBar)
        listOf(leaveButton, titleLabel, subtitleLabel).forEach(topBar::addSubview)
        buttons.forEach { bar.addSubview(it) }
        menuButtons.values.forEach { bar.addSubview(it) }
        moreButton?.let { bar.addSubview(it) }
        bar.addSubview(progress)
        bar.addSubview(timeLabel)
        spinner.color = UIColor.whiteColor
        spinner.hidesWhenStopped = true
        addSubview(spinner)
        addSubview(errorLabel)
        addSubview(retryButton)
        skipButtons.forEach {
            it.backgroundColor = UIColor.blackColor.colorWithAlphaComponent(0.75)
            it.layer.cornerRadius = 12.0
            addSubview(it)
        }
        addSubview(stepLabel)
        addSubview(panel)
        addGestureRecognizer(menuPress)
        render(model.state.value)
    }

    @ObjCAction
    fun closePanel() = model.closePanel()

    fun close() {
        watch.cancel()
        stepShown?.cancel()
    }

    fun refresh() {
        render(model.state.value)
    }

    private fun render(shown: PlayerControlsSnapshot) {
        val strings = model.strings
        val panelMoved = panel.hidden == (shown.panel != null)
        panel.show(shown)
        menuPress.enabled = shown.panel != null
        val moved = panelMoved || bar.hidden == shown.visible || skipButton.hidden == (shown.skipText != null)
        skipButton.hidden = shown.skipText == null
        skipButton.setTitle(shown.skipText, forState = UIControlStateNormal)
        skipStopButton.hidden = shown.skipStopText == null
        skipStopButton.setTitle(shown.skipStopText, forState = UIControlStateNormal)
        bar.hidden = !shown.visible
        if (shown.visible) stepLabel.hidden = true
        stepLabel.text = shown.chapterText?.let { "${shown.positionText}\n$it" } ?: shown.positionText
        playButton.setImage(iconImage(if (shown.showsPlay) ControlIconShapes.Play else ControlIconShapes.Pause, BUTTON_ICON), forState = UIControlStateNormal)
        playButton.setAccessibilityLabel(if (shown.showsPlay) strings.play else strings.pause)
        previousButton.hidden = !shown.hasQueue
        previousButton.enabled = shown.canGoPrevious
        nextButton.hidden = !shown.hasQueue
        nextButton.enabled = shown.canGoNext
        backButton.hidden = !shown.seekable
        forwardButton.hidden = !shown.seekable
        progress.hidden = shown.seekLength == null
        progress.progress = shown.fraction
        timeLabel.text = shown.timesText
        previousButton.setAccessibilityLabel(strings.previous)
        nextButton.setAccessibilityLabel(strings.next)
        backButton.setAccessibilityLabel(strings.stepBack)
        forwardButton.setAccessibilityLabel(strings.stepForward)
        val wanted = shown.sideButtons()
        menuButtons.forEach { (side, button) ->
            button.hidden = side !in wanted
            button.setAccessibilityLabel(side.label(shown, strings))
            val menu = side.menu ?: return@forEach
            val options = shown.options(menu)
            // An open menu is not replaced on every tick, only when its choices change.
            if (menusShown[side] != options) button.menu = controlsMenu(model, menu, side.label(shown, strings), options)
        }
        menusShown = menuButtons.keys.associateWith { side -> side.menu?.let(shown::options).orEmpty() }
        moreButton?.let { button ->
            val held = wanted.filter { it.onlyInMore }.mapNotNull { it.menu }.map { it to shown.options(it) }
            val panels = wanted.filter { it == SideButton.Sound || it == SideButton.SubtitleLook || it == SideButton.Statistics }
            button.hidden = held.isEmpty() && panels.isEmpty()
            button.setAccessibilityLabel(strings.more)
            if (held != moreShown || panels != panelButtons) {
                val model = model
                button.menu = UIMenu.menuWithTitle(
                    strings.more,
                    children = wanted.filter { it.onlyInMore }.mapNotNull { side ->
                        side.menu?.let { controlsMenu(model, it, side.label(shown, strings), shown.options(it)) }
                    } + panels.map { side ->
                        UIAction.actionWithTitle(side.label(shown, strings), image = null, identifier = null) { _ -> side.act(model) }
                    },
                )
            }
            moreShown = held
            panelButtons = panels
        }
        showOwn(shown.buttons)
        leaveButton.hidden = !shown.canGoBack
        leaveButton.setAccessibilityLabel(strings.back)
        titleLabel.text = shown.title
        titleLabel.hidden = shown.title == null
        subtitleLabel.text = shown.subtitle
        subtitleLabel.hidden = shown.subtitle == null
        topBar.hidden = !shown.visible || !hasTopRow()
        liveButton.hidden = shown.behindLive == null
        liveButton.setTitle(strings.live, forState = UIControlStateNormal)
        spinner.setAccessibilityLabel(strings.loading)
        if (shown.loading) spinner.startAnimating() else spinner.stopAnimating()
        errorLabel.hidden = shown.errorText == null
        errorLabel.text = shown.errorText
        retryButton.hidden = !shown.canRetry
        retryButton.setTitle(strings.retry, forState = UIControlStateNormal)
        setNeedsLayout()
        // The bar came or went, so the view that has the focus may be gone. Outside a window there is no focus,
        // and the request would keep this view until one is given.
        if (moved && window != null) setNeedsFocusUpdate()
    }

    /** Makes, changes and takes away the application's buttons. [layoutSubviews] puts each into its row. */
    private fun showOwn(wanted: List<PlayerControlsButton>) {
        if (wanted.lookLike(ownShown)) return
        val ids = wanted.map { it.id }
        for (id in ownButtons.keys.filterNot { it in ids }) ownButtons.remove(id)?.removeFromSuperview()
        for (now in wanted) {
            val button = ownButtons.getOrPut(now.id) { button(null) { val _ = it.press(now.id) } }
            button.setImage(iconImage(now.icon.layers, BUTTON_ICON), forState = UIControlStateNormal)
            button.setAccessibilityLabel(now.name)
            button.enabled = now.isEnabled
            // VoiceOver says that a selected button is selected.
            button.selected = now.isOn == true
            button.layer.cornerRadius = BUTTON / 2
            button.backgroundColor = if (now.isOn == true) UIColor.whiteColor.colorWithAlphaComponent(0.24) else UIColor.clearColor
        }
        ownShown = wanted
        placeOwn()
    }

    /** Puts the application's buttons into the two rows. One with no place at the bottom stands at the top. */
    private fun placeOwn() {
        val atBottom = ownShown.filter { it.place == PlayerControlsPlace.Bottom }.take(ownRoom).map { it.id }
        for (id in ownShown.map { it.id }) {
            val button = ownButtons.getValue(id)
            val row = if (id in atBottom) bar else topBar
            if (button.superview != row) row.addSubview(button)
        }
        topBar.hidden = bar.hidden || !hasTopRow()
    }

    private fun hasTopRow(): Boolean =
        !leaveButton.hidden || !titleLabel.hidden || ownButtons.values.any { it.superview == topBar }

    override fun canBecomeFocused(): Boolean = bar.hidden && retryButton.hidden && skipButton.hidden

    override fun preferredFocusEnvironments(): List<*> = when {
        !retryButton.hidden -> listOf(retryButton)
        bar.hidden && !skipButton.hidden -> listOf(skipButton)
        bar.hidden -> listOf(this)
        !panel.hidden -> listOf(panel.firstFocus ?: panel)
        else -> listOf(playButton)
    }

    /** One step of an arrow while the bar is hidden. It shows the new time and not the bar. */
    internal fun stepHidden(delta: Duration) {
        if (!model.stepBehindHiddenControls(delta)) return
        stepLabel.hidden = false
        stepShown?.cancel()
        stepShown = overlayScope.launch {
            delay(STEP_SHOWN)
            stepLabel.hidden = true
        }
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        picture.setFrame(bounds)
        bounds.useContents {
            val width = size.width
            val height = size.height
            // A television can cut off the edges of its picture, which the safe area leaves out.
            val left = safeAreaInsets.useContents { left } + MARGIN
            val right = width - safeAreaInsets.useContents { right } - MARGIN
            val barHeight = BUTTON + 2 * MARGIN + safeAreaInsets.useContents { bottom }
            bar.setFrame(CGRectMake(0.0, height - barHeight, width, barHeight))
            // Subtitles stand above the bar while it shows.
            if (width > 0.0 && height > 0.0) model.viewSize = VideoSize((width * contentScaleFactor).toInt(), (height * contentScaleFactor).toInt())
            if (height > 0.0) model.barShare = (barHeight / height).toFloat().coerceIn(0f, 1f)
            var x = left
            val standard = (buttons + menuButtons.values + listOfNotNull(moreButton)).filterNot { it.hidden }
            val taken = standard.sumOf { (if (it === liveButton) LIVE_WIDTH else BUTTON) + MARGIN }
            ownRoom = ((right - TIME_WIDTH - LEAST_PROGRESS - left - taken) / (BUTTON + MARGIN)).toInt().coerceAtLeast(0)
            placeOwn()
            val own = ownShown.map { ownButtons.getValue(it.id) }
            val safeTop = safeAreaInsets.useContents { top }
            topBar.setFrame(CGRectMake(0.0, 0.0, width, safeTop + BUTTON + 2 * MARGIN))
            var topX = right
            for (button in own.filter { it.superview == topBar }.reversed()) {
                topX -= BUTTON
                button.setFrame(CGRectMake(topX, safeTop + MARGIN, BUTTON, BUTTON))
                topX -= MARGIN
            }
            val titleLeft = left + if (leaveButton.hidden) 0.0 else BUTTON + MARGIN
            leaveButton.setFrame(CGRectMake(left, safeTop + MARGIN, BUTTON, BUTTON))
            val titleWidth = (topX - titleLeft).coerceAtLeast(0.0)
            titleLabel.setFrame(CGRectMake(titleLeft, safeTop + MARGIN, titleWidth, if (subtitleLabel.hidden) BUTTON else BUTTON / 2))
            subtitleLabel.setFrame(CGRectMake(titleLeft, safeTop + MARGIN + BUTTON / 2, titleWidth, BUTTON / 2))
            for (button in standard + own.filter { it.superview == bar }) {
                val buttonWidth = if (button === liveButton) LIVE_WIDTH else BUTTON
                button.setFrame(CGRectMake(x, MARGIN, buttonWidth, BUTTON))
                x += buttonWidth + MARGIN
            }
            val timeWidth = TIME_WIDTH
            timeLabel.setFrame(CGRectMake(right - timeWidth, MARGIN, timeWidth, BUTTON))
            val progressWidth = (right - timeWidth - MARGIN - x).coerceAtLeast(0.0)
            progress.setFrame(CGRectMake(x, MARGIN + BUTTON / 2 - 2.0, progressWidth, 4.0))
            layoutMarks(progressWidth)
            spinner.setFrame(CGRectMake(width / 2 - 40, height / 2 - 40, 80.0, 80.0))
            errorLabel.setFrame(CGRectMake(MARGIN, height / 2 - 130, width - 2 * MARGIN, 120.0))
            stepLabel.setFrame(CGRectMake((width - TIME_WIDTH) / 2, height - barHeight - BUTTON, TIME_WIDTH, BUTTON))
            val panelTop = safeAreaInsets.useContents { top } + MARGIN
            val panelHeight = minOf(panel.wantedHeight, height - barHeight - MARGIN - panelTop).coerceAtLeast(0.0)
            panel.setFrame(CGRectMake(right - PANEL_WIDTH, height - barHeight - MARGIN - panelHeight, PANEL_WIDTH, panelHeight))
            var skipX = right
            val skipY = height - barHeight - BUTTON - MARGIN
            val atStart = model.options.skipPlace == PlayerControlsSkipPlace.Start
            if (atStart) skipX = left
            for (button in if (atStart) skipButtons else skipButtons.reversed()) {
                if (button.hidden) continue
                val skipWidth = button.intrinsicContentSize.useContents { this.width } + 2 * MARGIN
                if (!atStart) skipX -= skipWidth
                button.setFrame(CGRectMake(skipX, skipY, skipWidth, BUTTON))
                skipX += if (atStart) skipWidth + MARGIN else -MARGIN
            }
            retryButton.setFrame(CGRectMake((width - RETRY_WIDTH) / 2, height / 2, RETRY_WIDTH, BUTTON))
        }
    }

    /** A gap where a chapter begins and a dot for a marker, on a progress bar of [width] (#1619). */
    private fun layoutMarks(width: Double) {
        val now = model.state.value
        val gaps = if (width > 0.0) readableMarks(now.chapterMarks, (24.0 / width).toFloat()) else emptyList()
        val dots = now.markerDots
        while (markLayers.size < gaps.size + dots.size) markLayers += CALayer().also { it.zPosition = 1.0; progress.layer.addSublayer(it) }
        markLayers.forEachIndexed { index, layer ->
            val dot = index >= gaps.size
            val at = if (dot) dots.getOrNull(index - gaps.size) else gaps[index]
            layer.hidden = at == null
            val side = if (dot) 12.0 else 4.0
            layer.cornerRadius = if (dot) side / 2 else 0.0
            layer.backgroundColor =
                (if (dot) UIColor.yellowColor else UIColor.blackColor.colorWithAlphaComponent(0.75)).CGColor
            layer.frame = CGRectMake((at ?: 0f) * width - side / 2, 2.0 - 6.0, side, 12.0)
        }
    }

    override fun pressesEnded(presses: Set<*>, withEvent: UIPressesEvent?) {
        var handled = false
        for (press in presses) {
            val type = (press as? UIPress)?.type ?: continue
            when (type) {
                UIPressTypePlayPause -> { model.togglePlay(); model.poke(); handled = true }
                UIPressTypeSelect -> if (bar.hidden) { model.poke(); handled = true }
                UIPressTypeLeftArrow -> if (bar.hidden) { stepHidden(-PlayerControlsModel.SeekStep); handled = true }
                UIPressTypeRightArrow -> if (bar.hidden) { stepHidden(PlayerControlsModel.SeekStep); handled = true }
            }
        }
        if (!handled) super.pressesEnded(presses, withEvent)
    }

    /** The text size of the system, up to what the bar has room for (#1377). */
    private fun scaledFont(): UIFont =
        UIFontMetrics.defaultMetrics.scaledFontForFont(UIFont.monospacedDigitSystemFontOfSize(28.0, weight = 0.0), maximumPointSize = 40.0)

    private fun titleLabel(): UILabel = UILabel(frame = CGRectZero.readValue()).apply {
        textColor = UIColor.whiteColor
        font = scaledFont()
        adjustsFontSizeToFitWidth = false
    }

    private fun textButton(onPress: (PlayerControlsModel) -> Unit): UIButton {
        val model = model
        val button = UIButton.buttonWithType(UIButtonTypeSystem)
        button.addAction(UIAction.actionWithHandler { _ -> onPress(model) }, forControlEvents = UIControlEventPrimaryActionTriggered)
        return button
    }

    /** An icon of the system, which has the number of the step in it. */
    private fun systemIcon(name: String): UIImage? =
        UIImage.systemImageNamed(name, withConfiguration = UIImageSymbolConfiguration.configurationWithPointSize(BUTTON_ICON))

    /**
     * [onPress] gets the model, so no block names it. A block in an initializer of this class that reads the
     * property holds this view, and the view is then never freed, as [controlsMenu] says (#1370).
     */
    private fun button(icon: UIImage?, onPress: (PlayerControlsModel) -> Unit): UIButton {
        val model = model
        val button = UIButton(frame = CGRectZero.readValue())
        button.setImage(icon, forState = UIControlStateNormal)
        button.tintColor = UIColor.whiteColor
        button.addAction(UIAction.actionWithHandler { _ -> onPress(model); model.poke() }, forControlEvents = UIControlEventPrimaryActionTriggered)
        return button
    }
}

internal actual fun playerControlsOverlay(model: PlayerControlsModel, scope: CoroutineScope): PlayerControlsOverlay =
    TvosControlsOverlayView(model, scope).let { controls ->
        object : PlayerControlsOverlay {
            override val view: UIView get() = controls
            override val model: PlayerControlsModel get() = controls.model
            override val picture: UIView get() = controls.picture
            override fun close() = controls.close()
            override fun refresh() = controls.refresh()
        }
    }

/** tvOS has no external display of its own: the television is the screen. */
internal actual fun showsOnExternalDisplay(player: KitePlayer?): Boolean = false

internal actual fun listenForExternalDisplays(listener: () -> Unit): AutoCloseable = AutoCloseable {}

private const val MARGIN = 16.0
private const val BUTTON = 66.0
private const val BUTTON_ICON = 40.0
private const val PANEL_WIDTH = 720.0
private const val PANEL_TEXT = 28.0
private const val TIME_WIDTH = 340.0

/** The least length of the progress bar that the application's buttons leave it. */
private const val LEAST_PROGRESS = 240.0
private const val LIVE_WIDTH = 160.0
private const val RETRY_WIDTH = 320.0

/** How long the time of a step stays on the picture. */
private val STEP_SHOWN: Duration = 1500.milliseconds
