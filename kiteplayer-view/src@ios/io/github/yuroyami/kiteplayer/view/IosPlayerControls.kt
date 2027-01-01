@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.VideoSize
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCAction
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import platform.CoreGraphics.CGLineCap
import platform.CoreGraphics.CGLineJoin
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRect
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGRectZero
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSSelectorFromString
import platform.QuartzCore.CALayer
import platform.QuartzCore.CATransaction
import platform.UIKit.NSTextAlignmentCenter
import platform.UIKit.NSTextAlignmentNatural
import platform.UIKit.UIAccessibilityTraitButton
import platform.UIKit.UIAction
import platform.UIKit.UIActivityIndicatorView
import platform.UIKit.UIActivityIndicatorViewStyleLarge
import platform.UIKit.UIBezierPath
import platform.UIKit.UIButton
import platform.UIKit.UIColor
import platform.UIKit.UIControlEventTouchCancel
import platform.UIKit.UIControlEventTouchDown
import platform.UIKit.UIControlEventTouchUpInside
import platform.UIKit.UIControlEventTouchUpOutside
import platform.UIKit.UIControlEventValueChanged
import platform.UIKit.UIControlStateNormal
import platform.UIKit.UIFont
import platform.UIKit.UIFontMetrics
import platform.UIKit.UIGestureRecognizer
import platform.UIKit.UIGestureRecognizerStateBegan
import platform.UIKit.UIGestureRecognizerStateCancelled
import platform.UIKit.UIGestureRecognizerStateChanged
import platform.UIKit.UIGestureRecognizerStateEnded
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIImage
import platform.UIKit.UIImageRenderingMode
import platform.UIKit.UIKey
import platform.UIKit.UIKeyModifierAlternate
import platform.UIKit.UIKeyModifierCommand
import platform.UIKit.UIKeyModifierControl
import platform.UIKit.UIKeyModifierShift
import platform.UIKit.UIKeyboardHIDUsageKeyboard0
import platform.UIKit.UIKeyboardHIDUsageKeyboard1
import platform.UIKit.UIKeyboardHIDUsageKeyboard9
import platform.UIKit.UIKeyboardHIDUsageKeyboardA
import platform.UIKit.UIKeyboardHIDUsageKeyboardComma
import platform.UIKit.UIKeyboardHIDUsageKeyboardDownArrow
import platform.UIKit.UIKeyboardHIDUsageKeyboardEnd
import platform.UIKit.UIKeyboardHIDUsageKeyboardEscape
import platform.UIKit.UIKeyboardHIDUsageKeyboardHome
import platform.UIKit.UIKeyboardHIDUsageKeyboardLeftArrow
import platform.UIKit.UIKeyboardHIDUsageKeyboardPageDown
import platform.UIKit.UIKeyboardHIDUsageKeyboardPageUp
import platform.UIKit.UIKeyboardHIDUsageKeyboardPeriod
import platform.UIKit.UIKeyboardHIDUsageKeyboardReturnOrEnter
import platform.UIKit.UIKeyboardHIDUsageKeyboardRightArrow
import platform.UIKit.UIKeyboardHIDUsageKeyboardSpacebar
import platform.UIKit.UIKeyboardHIDUsageKeyboardUpArrow
import platform.UIKit.UIKeyboardHIDUsageKeyboardZ
import platform.UIKit.UILabel
import platform.UIKit.UILongPressGestureRecognizer
import platform.UIKit.UIMenu
import platform.UIKit.UIPanGestureRecognizer
import platform.UIKit.UIPasteboard
import platform.UIKit.UIPinchGestureRecognizer
import platform.UIKit.UIPress
import platform.UIKit.UIPressesEvent
import platform.UIKit.UISemanticContentAttributeForceLeftToRight
import platform.UIKit.UISlider
import platform.UIKit.UITapGestureRecognizer
import platform.UIKit.UITextView
import platform.UIKit.UIUserInterfaceLayoutDirection
import platform.UIKit.UIView
import platform.UIKit.setAccessibilityHint
import platform.UIKit.setAccessibilityLabel
import platform.UIKit.setAccessibilityTraits
import platform.UIKit.setAccessibilityValue
import platform.UIKit.setIsAccessibilityElement

/**
 * The default controls of a [KitePlayerUIView]: a layer over the picture with a bar at its bottom,
 * made of UIKit buttons, a slider and menus that show [model]. A tap on the picture shows or hides
 * the bar, and a finger dragged sideways over the picture scrubs.
 */
internal class ControlsOverlayView(
    val model: PlayerControlsModel,
    scope: CoroutineScope,
) : UIView(frame = CGRectZero.readValue()) {

    /** The part over the picture. It takes the taps and the drags, and VoiceOver meets it as the video. */
    val picture = PictureView(model)
    val bar = UIView(frame = CGRectZero.readValue())
    val previousButton = iconButton(ControlIconShapes.Previous) { it.previous() }
    val playButton = iconButton(ControlIconShapes.Play) { it.togglePlay() }
    val nextButton = iconButton(ControlIconShapes.Next) { it.next() }

    /** Go back and forward through the film, where the bar is wide enough (#1621). */
    val stepBackButton = iconButton(ControlIconShapes.StepBack) { model -> model.state.value.stepLength?.let { model.stepBy(-it) } }
    val stepForwardButton = iconButton(ControlIconShapes.StepForward) { model -> model.state.value.stepLength?.let(model::stepBy) }
    val sideButtons: Map<SideButton, UIButton> = SideButton.entries.associateWith { side ->
        val shape = side.icon(model.state.value)
        if (side.menu == null) iconButton(shape) { side.act(it) } else menuButton(shape)
    }
    val moreButton = menuButton(ControlIconShapes.More)

    /** The strip of the top row, which shows only while a button of the application stands in it (#1772). */
    val topBar = UIView(frame = CGRectZero.readValue())

    /** The sound or the subtitles, above the bar (#1744). */
    val panel = ControlsPanelView(model, BUTTON, PANEL_TEXT, ::RowSlider)

    /** The application's buttons that have a place, by their id. */
    val ownButtons = LinkedHashMap<String, UIButton>()

    /** The time of a live stream, which goes back to the live edge when pressed. */
    val liveButton = textButton { it.goLive() }
    val spinner = UIActivityIndicatorView(activityIndicatorStyle = UIActivityIndicatorViewStyleLarge)
    val errorLabel = whiteLabel()
    val retryButton = textButton { it.retry() }

    /** Skips an intro or an ad, or opens the next item, also while the bar is hidden (#1620). */
    val skipButton = textButton { it.skip() }
    val skipStopButton = textButton { it.stopCountdown() }

    /** The lock that opens locked controls after a long press (#1552). VoiceOver finds the way out on the picture. */
    val lockButton = textButton { it.pressLock() }

    /**
     * The seek bar, made when this view first enters a window. A slider made in a process with no
     * application object stops that process at its next screen update, and a unit test is one.
     */
    var seekBar: UISlider? = null
        private set
    val timeLabel = whiteLabel()
    val scrubLabel = whiteLabel()

    /** The list of the keys, which the next key or a tap on it takes away (#1624). */
    val shortcuts = UITextView(frame = CGRectZero.readValue()).apply {
        setEditable(false)
        setSelectable(false)
        hidden = true
        textColor = UIColor.whiteColor
        backgroundColor = UIColor.blackColor.colorWithAlphaComponent(0.85)
        font = UIFontMetrics.defaultMetrics.scaledFontForFont(UIFont.systemFontOfSize(14.0), maximumPointSize = 20.0)
        layer.cornerRadius = 8.0
    }

    /** The row at the top: the way back, the title and its second line (#1771). */
    val backButton = iconButton(ControlIconShapes.Back) { it.goBack() }
    val titleLabel = titleLabel()
    val subtitleLabel = titleLabel()

    private val trackLayer = CALayer()
    private val bufferedLayers = mutableListOf<CALayer>()
    private val markLayers = mutableListOf<CALayer>()
    private var shown: PlayerControlsSnapshot = model.state.value
    private var menusShown: Map<PlayerControlsMenu, List<PlayerControlsOption>> = emptyMap()
    private var playShowsPlay: Boolean? = null
    private val sideIcons = mutableMapOf<SideButton, List<IconLayer>>()
    private var inMore: List<SideButton> = emptyList()
    private var moreShown: List<Pair<SideButton, List<PlayerControlsOption>>>? = null
    private var ownInMoreShown: List<PlayerControlsButton> = emptyList()
    private var ownShown: Map<String, PlayerControlsButton> = emptyMap()
    private var places: ControlsPlaces? = null
    private var titled = false
    private var panFrom = 0f
    private var levelling = false
    private var seekLeft = 0.0
    private var seekWidth = 0.0
    private val watch: Job

    init {
        addSubview(picture)
        addSubview(bar)
        addSubview(topBar)
        addSubview(scrubLabel)
        topBar.backgroundColor = UIColor.blackColor.colorWithAlphaComponent(0.55)
        topBar.hidden = true
        addSubview(shortcuts)
        addSubview(panel)
        listOf(backButton, titleLabel, subtitleLabel).forEach(topBar::addSubview)
        // The arrow points to the start of the line, which is on the right in a right-to-left layout.
        backButton.setImage(iconImage(ControlIconShapes.Back).imageFlippedForRightToLeftLayoutDirection(), forState = UIControlStateNormal)
        bar.backgroundColor = UIColor.blackColor.colorWithAlphaComponent(0.55)
        bar.layer.addSublayer(trackLayer)
        trackLayer.backgroundColor = UIColor.whiteColor.colorWithAlphaComponent(0.24).CGColor
        trackLayer.cornerRadius = TRACK_HEIGHT / 2
        listOf(previousButton, stepBackButton, playButton, stepForwardButton, nextButton, moreButton, liveButton).forEach(bar::addSubview)
        sideButtons.values.forEach(bar::addSubview)
        bar.addSubview(timeLabel)
        spinner.color = UIColor.whiteColor
        spinner.hidesWhenStopped = true
        addSubview(spinner)
        errorLabel.textAlignment = NSTextAlignmentCenter
        errorLabel.numberOfLines = 3
        retryButton.backgroundColor = MenuColor
        retryButton.layer.cornerRadius = 8.0
        addSubview(errorLabel)
        addSubview(retryButton)
        lockButton.setImage(iconImage(ControlIconShapes.Lock), forState = UIControlStateNormal)
        lockButton.tintColor = UIColor.whiteColor
        lockButton.setIsAccessibilityElement(false)
        lockButton.addGestureRecognizer(UILongPressGestureRecognizer(target = this, action = NSSelectorFromString("lockHeld:")))
        for (button in listOf(skipButton, skipStopButton, lockButton)) {
            button.backgroundColor = MenuColor
            button.layer.cornerRadius = 8.0
            addSubview(button)
        }

        scrubLabel.backgroundColor = MenuColor
        scrubLabel.textAlignment = NSTextAlignmentCenter
        scrubLabel.numberOfLines = 2
        scrubLabel.layer.cornerRadius = 8.0
        scrubLabel.clipsToBounds = true
        scrubLabel.hidden = true
        scrubLabel.setIsAccessibilityElement(false)

        picture.setIsAccessibilityElement(true)
        picture.setAccessibilityTraits(UIAccessibilityTraitButton)
        picture.addGestureRecognizer(UITapGestureRecognizer(target = this, action = NSSelectorFromString("pictureTapped:")))
        picture.addGestureRecognizer(UILongPressGestureRecognizer(target = this, action = NSSelectorFromString("pictureHeld:")))
        model.brightness = ScreenBrightness()
        picture.addGestureRecognizer(UIPanGestureRecognizer(target = this, action = NSSelectorFromString("picturePanned:")).apply { maximumNumberOfTouches = 1u })
        picture.addGestureRecognizer(UIPinchGestureRecognizer(target = this, action = NSSelectorFromString("picturePinched:")))

        model.copyText = { UIPasteboard.generalPasteboard.string = it }
        render(shown)
        watch = scope.launch { model.state.collect(::render) }
    }

    override fun didMoveToWindow() {
        super.didMoveToWindow()
        if (window != null && seekBar == null) installSeekBar()
        // The next screen has the brightness from before (#1622).
        if (window == null) model.brightness?.restore()
    }

    private fun installSeekBar() {
        val slider = StepSlider(model)
        slider.minimumTrackTintColor = UIColor.whiteColor
        // The track and the buffered ranges are drawn behind the slider, so its own track is clear.
        slider.maximumTrackTintColor = UIColor.clearColor
        // The bar stands for time, which runs left to right in every language.
        slider.semanticContentAttribute = UISemanticContentAttributeForceLeftToRight
        // The blocks hold the model and find the slider in the action, as [controlsMenu] says (#1370).
        val model = model
        fun act(events: ULong, block: (UISlider) -> Unit) = slider.addAction(
            UIAction.actionWithHandler { action -> (action?.sender as? UISlider)?.let(block) }, forControlEvents = events,
        )
        act(UIControlEventTouchDown) { model.beginScrub(it.value) }
        act(UIControlEventValueChanged) { model.sliderMoved(it.value, it.tracking) }
        act(UIControlEventTouchUpInside or UIControlEventTouchUpOutside) { model.endScrub() }
        act(UIControlEventTouchCancel) { model.cancelScrub() }
        bar.addSubview(slider)
        seekBar = slider
        render(shown)
        setNeedsLayout()
    }

    /** Stops following the model, which the caller closes. */
    fun close() {
        watch.cancel()
    }

    /** Draws the model again, for new words that leave what the model shows as it was. */
    fun refresh() {
        render(model.state.value)
    }

    /**
     * [onPress] gets the model, so no block names it. A block in an initializer of this class that reads the
     * property holds this view, and the view is then never freed, as [controlsMenu] says (#1370).
     */
    private fun iconButton(shape: List<IconLayer>, onPress: (PlayerControlsModel) -> Unit): UIButton {
        val model = model
        val button = UIButton(frame = CGRectZero.readValue())
        button.setImage(iconImage(shape), forState = UIControlStateNormal)
        button.tintColor = UIColor.whiteColor
        button.addAction(UIAction.actionWithHandler { _ -> onPress(model) }, forControlEvents = UIControlEventTouchUpInside)
        return button
    }

    /** A button that shows a menu, which keeps the controls up for as long as it is open. */
    private fun menuButton(shape: List<IconLayer>): UIButton {
        val model = model
        return MenuButton { open -> if (open) model.poke(); model.hold(open) }.apply {
            setImage(iconImage(shape), forState = UIControlStateNormal)
            tintColor = UIColor.whiteColor
            showsMenuAsPrimaryAction = true
        }
    }

    private fun textButton(onPress: (PlayerControlsModel) -> Unit): UIButton {
        val model = model
        val button = UIButton(frame = CGRectZero.readValue())
        button.setTitleColor(UIColor.whiteColor, forState = UIControlStateNormal)
        button.titleLabel?.font = scaledFont()
        button.titleLabel?.adjustsFontForContentSizeCategory = true
        button.addAction(UIAction.actionWithHandler { _ -> onPress(model) }, forControlEvents = UIControlEventTouchUpInside)
        return button
    }

    /** The text size of the system, up to what the bar has room for (#1377). */
    private fun scaledFont(): UIFont =
        UIFontMetrics.defaultMetrics.scaledFontForFont(UIFont.monospacedDigitSystemFontOfSize(14.0, weight = 0.0), maximumPointSize = 22.0)

    /** A line of the title. It ends with dots where it is too long, and VoiceOver reads all of it. */
    private fun titleLabel(): UILabel = UILabel(frame = CGRectZero.readValue()).apply {
        textColor = UIColor.whiteColor
        font = UIFontMetrics.defaultMetrics.scaledFontForFont(UIFont.systemFontOfSize(15.0), maximumPointSize = 20.0)
        textAlignment = NSTextAlignmentNatural
    }

    private fun whiteLabel(): UILabel = UILabel(frame = CGRectZero.readValue()).apply {
        textColor = UIColor.whiteColor
        font = scaledFont()
        adjustsFontForContentSizeCategory = true
    }

    /** A finger came down on the slider at [value]. */
    internal fun seekTouched(value: Float) = model.beginScrub(value)

    /** A slider value that changed under a finger moves the scrub; one VoiceOver changed is a whole seek. */
    internal fun seekMoved(value: Float, tracking: Boolean) = model.sliderMoved(value, tracking)

    /** The finger left the slider. */
    internal fun seekReleased() = model.endScrub()

    /** Whether the bar has a seek bar now. A live item with no window has none. */
    internal val showsSeekBar: Boolean get() = !trackLayer.hidden

    @ObjCAction
    fun pictureTapped(recognizer: UITapGestureRecognizer) {
        val width = picture.bounds.useContents { size.width }
        val x = recognizer.locationInView(picture).useContents { x }
        pictureTapped(if (width > 0.0) (x / width).toFloat() else 0.5f)
    }

    /** A tap at [x] of the width, where the middle only shows or hides the bar. */
    internal fun pictureTapped(x: Float = 0.5f) {
        // The keys of a hardware keyboard come to the player that was touched last, as on the desktop.
        val _ = becomeFirstResponder()
        model.tapPicture(x, (NSProcessInfo.processInfo.systemUptime * 1000).toLong())
    }

    /** The film runs faster while a finger rests on the picture (#1621). */
    @ObjCAction
    fun pictureHeld(recognizer: UILongPressGestureRecognizer) {
        when (recognizer.state) {
            UIGestureRecognizerStateBegan -> { val _ = model.beginHold() }
            UIGestureRecognizerStateEnded, UIGestureRecognizerStateCancelled -> model.endHold()
            else -> Unit
        }
    }

    @ObjCAction
    fun lockHeld(recognizer: UILongPressGestureRecognizer) {
        if (recognizer.state == UIGestureRecognizerStateBegan) model.unlock()
    }

    /** Two fingers change the size of the picture (#1625). */
    @ObjCAction
    fun picturePinched(recognizer: UIPinchGestureRecognizer) {
        if (shown.locked) return
        when (recognizer.state) {
            UIGestureRecognizerStateBegan -> {
                val aspect = bounds.useContents { if (size.height > 0.0) size.width / size.height else 0.0 }
                val _ = model.beginPinch(aspect.toFloat())
                model.movePinch(recognizer.scale.toFloat())
            }
            UIGestureRecognizerStateChanged -> model.movePinch(recognizer.scale.toFloat())
            UIGestureRecognizerStateEnded, UIGestureRecognizerStateCancelled -> model.endPinch()
            else -> Unit
        }
    }

    @ObjCAction
    fun picturePanned(recognizer: UIPanGestureRecognizer) {
        if (shown.locked) return
        val width = picture.bounds.useContents { size.width }
        val height = picture.bounds.useContents { size.height }
        val moved = recognizer.translationInView(picture)
        val dx = moved.useContents { x }
        val dy = moved.useContents { y }
        if (recognizer.state == UIGestureRecognizerStateBegan) {
            levelling = abs(dy) > abs(dx)
            if (levelling) {
                val x = recognizer.locationInView(picture).useContents { x } - dx
                val y = recognizer.locationInView(picture).useContents { y } - dy
                val _ = model.beginLevel(x.toFloat(), y.toFloat(), width.toFloat(), height.toFloat(), EDGE_GESTURES)
            }
        }
        if (levelling) {
            // One that began at an edge changes nothing.
            if (recognizer.state == UIGestureRecognizerStateChanged) model.moveLevel((-dy / height).toFloat())
            if (recognizer.state == UIGestureRecognizerStateEnded || recognizer.state == UIGestureRecognizerStateCancelled) model.endLevel()
            return
        }
        when (recognizer.state) {
            // The picture lets only a sideways drag begin, so the others go on to the application.
            UIGestureRecognizerStateBegan -> {
                panFrom = shown.fraction
                if (width > 0.0) model.beginScrub(model.pictureScrubFraction(panFrom, (dx / width).toFloat()))
            }
            UIGestureRecognizerStateChanged -> if (width > 0.0) model.moveScrub(model.pictureScrubFraction(panFrom, (dx / width).toFloat()))
            UIGestureRecognizerStateEnded -> model.endScrub()
            UIGestureRecognizerStateCancelled -> model.cancelScrub()
            else -> Unit
        }
    }

    override fun canBecomeFirstResponder(): Boolean = true

    /** The keys of a hardware keyboard, the same as in the desktop view (#1377). */
    override fun pressesBegan(presses: Set<*>, withEvent: UIPressesEvent?) {
        val others = presses.filterNot { press -> (press as? UIPress)?.key?.let(::keyPressed) == true }.toSet()
        if (others.isNotEmpty()) super.pressesBegan(others, withEvent)
    }

    private fun keyPressed(key: UIKey): Boolean {
        // A key with Ctrl, Alt or Cmd is a shortcut of the application.
        val shortcut = UIKeyModifierControl or UIKeyModifierAlternate or UIKeyModifierCommand
        return key.modifierFlags and shortcut == 0L && keyPressed(key.keyCode, shift = key.modifierFlags and UIKeyModifierShift != 0L)
    }

    /** Shows the list of the keys and keeps the controls up for it, or takes it away for null. */
    private fun listShortcuts(lines: List<String>?) {
        if (lines == null && shortcuts.hidden) return
        shortcuts.hidden = lines == null
        shortcuts.text = lines.orEmpty().joinToString("\n")
        model.hold(lines != null)
    }

    /** The key of the shortcuts that [code] is, or null. The numbers of the letters and of 1 to 9 follow each other. */
    private fun keyOf(code: Long): PlayerControlsKey? = when (code) {
        in UIKeyboardHIDUsageKeyboardA..UIKeyboardHIDUsageKeyboardZ -> PlayerControlsKey.entries[(code - UIKeyboardHIDUsageKeyboardA).toInt()]
        in UIKeyboardHIDUsageKeyboard1..UIKeyboardHIDUsageKeyboard9 ->
            PlayerControlsKey.entries[PlayerControlsKey.Digit1.ordinal + (code - UIKeyboardHIDUsageKeyboard1).toInt()]
        UIKeyboardHIDUsageKeyboard0 -> PlayerControlsKey.Digit0
        UIKeyboardHIDUsageKeyboardSpacebar -> PlayerControlsKey.Space
        UIKeyboardHIDUsageKeyboardPageUp -> PlayerControlsKey.PageUp
        UIKeyboardHIDUsageKeyboardPageDown -> PlayerControlsKey.PageDown
        UIKeyboardHIDUsageKeyboardHome -> PlayerControlsKey.Home
        UIKeyboardHIDUsageKeyboardEnd -> PlayerControlsKey.End
        UIKeyboardHIDUsageKeyboardComma -> PlayerControlsKey.Comma
        UIKeyboardHIDUsageKeyboardPeriod -> PlayerControlsKey.Period
        else -> null
    }

    /** Does what the key [code] does, and answers false for one the controls do not take. */
    internal fun keyPressed(code: Long, shift: Boolean = false): Boolean {
        if (shown.locked) {
            // UIKit tells of no held key, so Return opens the lock once it shows.
            if (code == UIKeyboardHIDUsageKeyboardReturnOrEnter && shown.lockText != null) model.unlock() else model.poke()
            return true
        }
        if (code == UIKeyboardHIDUsageKeyboardEscape && shown.panel != null) {
            model.closePanel()
            return true
        }
        val arrows = code == UIKeyboardHIDUsageKeyboardLeftArrow || code == UIKeyboardHIDUsageKeyboardRightArrow ||
            code == UIKeyboardHIDUsageKeyboardUpArrow || code == UIKeyboardHIDUsageKeyboardDownArrow
        // The first arrow while the controls are hidden only shows them.
        if (arrows && model.wake()) return true
        when (code) {
            UIKeyboardHIDUsageKeyboardLeftArrow -> model.stepBy(-PlayerControlsModel.SeekStep)
            UIKeyboardHIDUsageKeyboardRightArrow -> model.stepBy(PlayerControlsModel.SeekStep)
            UIKeyboardHIDUsageKeyboardUpArrow -> model.setVolumeLevel(shown.volumeLevel + PlayerControlsModel.VOLUME_STEP)
            UIKeyboardHIDUsageKeyboardDownArrow -> model.setVolumeLevel(shown.volumeLevel - PlayerControlsModel.VOLUME_STEP)
            UIKeyboardHIDUsageKeyboardReturnOrEnter -> if (shown.skipText != null) model.skip() else return false
            else -> {
                listShortcuts(null)
                return model.key(
                    keyOf(code) ?: return false,
                    shift,
                    repeated = false,
                    openMenu = { val _ = openMenu(it) },
                    showShortcuts = ::listShortcuts,
                )
            }
        }
        return true
    }

    /** Opens the menu of [side] as a press on its button does, which a key can do since iOS 17.4. */
    private fun openMenu(side: SideButton): Boolean {
        model.poke()
        val button = if (side in inMore) moreButton else sideButtons.getValue(side)
        if (button.hidden || !button.respondsToSelector(NSSelectorFromString("performPrimaryAction"))) return false
        button.performPrimaryAction()
        return true
    }

    private fun render(now: PlayerControlsSnapshot) {
        val words = model.strings
        val layoutChanged = now.visible != shown.visible || now.seekable != shown.seekable || now.hasQueue != shown.hasQueue ||
            now.sideButtons() != shown.sideButtons() || !now.buttons.lookLike(shown.buttons) || now.timesText.length != shown.timesText.length ||
            (now.behindLive == null) != (shown.behindLive == null) || now.errorText != shown.errorText ||
            now.canRetry != shown.canRetry || now.scrubLines != shown.scrubLines || now.note?.text != shown.note?.text ||
            now.title != shown.title || now.subtitle != shown.subtitle || now.canGoBack != shown.canGoBack ||
            now.skipText != shown.skipText || now.skipStopText != shown.skipStopText ||
            now.lockText != shown.lockText || (now.panel != null && now.rows.size != shown.rows.size)
        shown = now
        panel.show(now)
        bar.hidden = !now.visible
        picture.setAccessibilityHint(if (now.locked) words.unlock else if (now.visible) words.hideControls else words.showControls)

        if (playShowsPlay != now.showsPlay) {
            playShowsPlay = now.showsPlay
            playButton.setImage(iconImage(if (now.showsPlay) ControlIconShapes.Play else ControlIconShapes.Pause), forState = UIControlStateNormal)
        }
        playButton.setAccessibilityLabel(if (now.showsPlay) words.play else words.pause)
        previousButton.hidden = !now.hasQueue
        previousButton.enabled = now.canGoPrevious
        previousButton.setAccessibilityLabel(words.previous)
        for (button in listOf(stepBackButton, stepForwardButton)) button.hidden = !showsSteps
        now.stepLength?.let {
            stepBackButton.setAccessibilityLabel(stepText(-it, words))
            stepForwardButton.setAccessibilityLabel(stepText(it, words))
        }
        nextButton.hidden = !now.hasQueue
        nextButton.enabled = now.canGoNext
        nextButton.setAccessibilityLabel(words.next)
        SideButton.entries.forEach { side ->
            val button = sideButtons.getValue(side)
            val icon = side.icon(now)
            if (sideIcons[side] !== icon) {
                sideIcons[side] = icon
                button.setImage(iconImage(icon), forState = UIControlStateNormal)
            }
            val title = side.label(now, words)
            button.setAccessibilityLabel(title)
            val menu = side.menu ?: return@forEach
            // A menu is rebuilt only when its choices change, so an open one is not replaced on every tick.
            val options = now.options(menu)
            if (menusShown[menu] != options) button.menu = controlsMenu(model, menu, title, options)
        }
        menusShown = PlayerControlsMenu.entries.associateWith { now.options(it) }
        moreButton.setAccessibilityLabel(words.more)
        if (!now.visible) listShortcuts(null)
        backButton.hidden = !now.canGoBack
        backButton.setAccessibilityLabel(words.back)
        titleLabel.text = now.title
        subtitleLabel.text = now.subtitle
        placeSideButtons()

        trackLayer.hidden = !now.seekable
        seekBar?.let { slider ->
            slider.hidden = !now.seekable
            if (!slider.tracking) slider.setValue(now.fraction, animated = false)
            slider.setAccessibilityLabel(words.seekBar)
            slider.setAccessibilityValue(now.seekBarValueText)
        }
        timeLabel.text = now.timesText
        timeLabel.hidden = now.behindLive != null
        liveButton.hidden = now.behindLive == null
        liveButton.setTitle(now.positionText, forState = UIControlStateNormal)
        liveButton.setAccessibilityLabel(words.live)
        liveButton.setAccessibilityValue(now.positionText)
        spinner.setAccessibilityLabel(words.loading)
        if (now.loading) spinner.startAnimating() else spinner.stopAnimating()
        errorLabel.hidden = now.errorText == null
        errorLabel.text = now.errorText
        retryButton.hidden = !now.canRetry
        lockButton.hidden = now.lockText == null
        lockButton.setTitle(now.lockText, forState = UIControlStateNormal)
        skipButton.hidden = now.skipText == null
        skipButton.setTitle(now.skipText, forState = UIControlStateNormal)
        skipStopButton.hidden = now.skipStopText == null
        skipStopButton.setTitle(now.skipStopText, forState = UIControlStateNormal)
        retryButton.setTitle(words.retry, forState = UIControlStateNormal)
        // The place where a scrub lands goes before a line that shows for a moment.
        val over = now.scrubLines ?: now.note?.text
        scrubLabel.hidden = over == null
        over?.let { scrubLabel.text = it }
        layoutBuffered()
        if (layoutChanged) setNeedsLayout()
    }

    /** Shows the side buttons that have a place, and gives the others to the menu of [moreButton] (#1497). */
    private fun placeSideButtons() {
        val wanted = shown.sideButtons()
        val width = bounds.useContents { size.width } - safeAreaInsets.useContents { left + right } - 2 * MARGIN
        val transport = (if (shown.hasQueue) 3 else 1) + if (showsSteps) 2 else 0
        val unmeasured = width <= 0.0
        titled = shown.showsTitleAt(if (unmeasured) Float.MAX_VALUE else bounds.useContents { size.height }.toFloat())
        titleLabel.hidden = !titled
        subtitleLabel.hidden = !titled || shown.subtitle == null
        val topRoom = width - (if (shown.canGoBack) BUTTON else 0.0) - if (titled) TITLE_LEAST_WIDTH.toDouble() else 0.0
        val places = shown.places(
            if (unmeasured) Float.MAX_VALUE else (width - transport * BUTTON).toFloat(),
            if (unmeasured) Float.MAX_VALUE else topRoom.toFloat(),
            BUTTON.toFloat(),
            wanted,
        )
        this.places = places
        showOwn(places)
        val row = places.side
        inMore = row.inMore
        sideButtons.forEach { (side, button) -> button.hidden = side !in row.shown }
        moreButton.hidden = !places.hasMore
        val held = row.inMore.map { side -> side to side.menu?.let(shown::options).orEmpty() }
        val ownHeld = places.inMore.map(shown.buttons::get)
        if (held == moreShown && ownHeld.lookLike(ownInMoreShown)) return
        moreShown = held
        ownInMoreShown = ownHeld
        val model = model
        val words = model.strings
        moreButton.menu = UIMenu.menuWithTitle(
            words.more,
            children = held.map { (side, options) ->
                val title = side.label(shown, words)
                side.menu?.let { controlsMenu(model, it, title, options) }
                    ?: UIAction.actionWithTitle(title, image = null, identifier = null) { _ -> side.act(model) }
            } + ownHeld.map { button -> ownAction(model, button) },
        )
    }

    /** Makes, changes and takes away the application's buttons so that they are the ones of [places]. */
    private fun showOwn(places: ControlsPlaces) {
        val onTop = places.top.map(shown.buttons::get)
        val atBottom = places.bottom.map(shown.buttons::get)
        val wanted = (onTop + atBottom).associateBy { it.id }
        for (id in ownButtons.keys.filterNot { it in wanted }) ownButtons.remove(id)?.removeFromSuperview()
        for ((id, now) in wanted) {
            val made = id !in ownButtons
            val button = ownButtons.getOrPut(id) { iconButton(now.icon.layers) { val _ = it.press(id) } }
            val before = ownShown[id]
            if (made || before == null || !now.looksLike(before)) showOwn(button, now)
            val row = if (now.place == PlayerControlsPlace.Top) topBar else bar
            if (button.superview != row) row.addSubview(button)
        }
        ownShown = wanted
        topBar.hidden = !shown.visible || onTop.isEmpty() && !shown.canGoBack && !titled
    }

    private fun showOwn(button: UIButton, now: PlayerControlsButton) {
        button.setImage(iconImage(now.icon.layers), forState = UIControlStateNormal)
        button.setAccessibilityLabel(now.name)
        button.enabled = now.isEnabled
        // VoiceOver says that a selected button is selected.
        button.selected = now.isOn == true
        button.layer.cornerRadius = BUTTON / 2
        button.backgroundColor = if (now.isOn == true) UIColor.whiteColor.colorWithAlphaComponent(0.24) else UIColor.clearColor
    }

    /** Whether the bar is wide enough for the buttons that step through the film. */
    private val showsSteps: Boolean get() = shown.stepLength != null && bounds.useContents { size.width } >= WIDE

    override fun layoutSubviews() {
        super.layoutSubviews()
        val width = bounds.useContents { size.width }
        val height = bounds.useContents { size.height }
        val safeBottom = safeAreaInsets.useContents { bottom }
        val safeLeft = safeAreaInsets.useContents { left }
        val safeRight = safeAreaInsets.useContents { right }
        val seekHeight = if (shown.seekable || shown.behindLive != null) SEEK_HEIGHT else TIME_HEIGHT
        val barHeight = MARGIN + seekHeight + BUTTON + safeBottom
        val barTop = (height - barHeight).coerceAtLeast(0.0)
        picture.setFrame(CGRectMake(0.0, 0.0, width, if (shown.visible) barTop else height))
        bar.setFrame(CGRectMake(0.0, barTop, width, barHeight))
        seekLeft = safeLeft + MARGIN
        // The times stand beside the seek bar, so the row of buttons has its whole width for them.
        val times = if (shown.behindLive != null) liveButton else timeLabel
        val timesWidth = (times.intrinsicContentSize.useContents { this.width } + MARGIN).coerceAtLeast(if (shown.behindLive != null) BUTTON else 0.0)
        val rowEnd = width - safeRight - MARGIN
        seekWidth = (rowEnd - timesWidth - MARGIN - seekLeft).coerceAtLeast(0.0)
        times.setFrame(CGRectMake((rowEnd - timesWidth).coerceAtLeast(seekLeft), MARGIN / 2, timesWidth, seekHeight))
        seekBar?.setFrame(CGRectMake(seekLeft, MARGIN / 2, seekWidth, SEEK_HEIGHT))

        val rowTop = MARGIN / 2 + seekHeight
        for (button in listOf(stepBackButton, stepForwardButton)) button.hidden = !showsSteps
        // Play, previous and next keep this order in a right-to-left layout too: they stand for time.
        var left = safeLeft + MARGIN
        listOf(previousButton, stepBackButton, playButton, stepForwardButton, nextButton).filterNot { it.hidden }.forEach { button ->
            button.setFrame(CGRectMake(left, rowTop, BUTTON, BUTTON))
            left += BUTTON
        }
        var right = width - safeRight - MARGIN
        placeSideButtons()
        val own = places
        val ownAtBottom = own?.bottom.orEmpty().mapNotNull { ownButtons[shown.buttons[it].id] }.reversed()
        val sides = SideButton.entries.reversed().filterNot { it == SideButton.Mute || it.onlyInMore }.map(sideButtons::getValue)
        (listOf(moreButton) + sides + ownAtBottom + sideButtons.getValue(SideButton.Mute)).filterNot { it.hidden }.forEach { button ->
            right -= BUTTON
            button.setFrame(CGRectMake(right, rowTop, BUTTON, BUTTON))
        }
        val safeTop = safeAreaInsets.useContents { top }
        topBar.setFrame(CGRectMake(0.0, 0.0, width, safeTop + BUTTON + MARGIN))
        var topRight = width - safeRight - MARGIN
        own?.top.orEmpty().mapNotNull { ownButtons[shown.buttons[it].id] }.reversed().forEach { button ->
            topRight -= BUTTON
            button.setFrame(CGRectMake(topRight, safeTop + MARGIN / 2, BUTTON, BUTTON))
        }
        val fromRight = effectiveUserInterfaceLayoutDirection == UIUserInterfaceLayoutDirection.UIUserInterfaceLayoutDirectionRightToLeft
        val backWidth = if (shown.canGoBack) BUTTON else 0.0
        // In a right-to-left layout the way back and the title change sides with the buttons of the application.
        val ownWidth = own?.top.orEmpty().size * BUTTON
        val rowLeft = safeLeft + MARGIN
        val rowRight = width - safeRight - MARGIN
        if (fromRight) {
            own?.top.orEmpty().mapNotNull { ownButtons[shown.buttons[it].id] }.forEachIndexed { at, button ->
                button.setFrame(CGRectMake(rowLeft + (own?.top.orEmpty().size - 1 - at) * BUTTON, safeTop + MARGIN / 2, BUTTON, BUTTON))
            }
        }
        val listWidth = minOf(360.0, rowRight - rowLeft).coerceAtLeast(0.0)
        val listTop = safeTop + MARGIN + BUTTON
        shortcuts.setFrame(CGRectMake((width - listWidth) / 2, listTop, listWidth, (height - listTop - BUTTON).coerceAtLeast(0.0)))
        val panelTop = safeTop + MARGIN
        val panelWidth = minOf(PANEL_WIDTH, rowRight - rowLeft).coerceAtLeast(0.0)
        val panelHeight = minOf(panel.wantedHeight, barTop - MARGIN - panelTop).coerceAtLeast(0.0)
        panel.setFrame(CGRectMake(if (fromRight) rowLeft else rowRight - panelWidth, barTop - MARGIN - panelHeight, panelWidth, panelHeight))
        backButton.setFrame(CGRectMake(if (fromRight) rowRight - BUTTON else rowLeft, safeTop + MARGIN / 2, BUTTON, BUTTON))
        val titleLeft = rowLeft + MARGIN + if (fromRight) ownWidth else backWidth
        val titleWidth = (rowRight - rowLeft - backWidth - ownWidth - 2 * MARGIN).coerceAtLeast(0.0)
        val lineHeight = if (shown.subtitle == null) BUTTON else BUTTON / 2
        titleLabel.setFrame(CGRectMake(titleLeft, safeTop + MARGIN / 2, titleWidth, lineHeight))
        subtitleLabel.setFrame(CGRectMake(titleLeft, safeTop + MARGIN / 2 + BUTTON / 2, titleWidth, BUTTON / 2))
        val middle = (if (shown.visible) barTop else height) / 2
        spinner.setFrame(CGRectMake(width / 2 - 24, middle - 24, 48.0, 48.0))
        errorLabel.setFrame(CGRectMake(MARGIN, middle - ERROR_HEIGHT, (width - 2 * MARGIN).coerceAtLeast(0.0), ERROR_HEIGHT))
        val retryWidth = retryButton.intrinsicContentSize.useContents { this.width } + 3 * MARGIN
        retryButton.setFrame(CGRectMake((width - retryWidth) / 2, middle + MARGIN, retryWidth, BUTTON))
        val lockWidth = lockButton.intrinsicContentSize.useContents { this.width } + 3 * MARGIN
        lockButton.setFrame(CGRectMake(if (fromRight) rowRight - lockWidth else rowLeft, (height - BUTTON) / 2, lockWidth, BUTTON))
        // The leading side is on the right in a right-to-left layout.
        val skipsOnLeft = (model.options.skipPlace == PlayerControlsSkipPlace.Start) != fromRight
        val skipTop = (if (shown.visible) barTop else height - safeBottom) - MARGIN - BUTTON
        var skipX = if (skipsOnLeft) rowLeft else rowRight
        for (button in if (skipsOnLeft) listOf(skipButton, skipStopButton) else listOf(skipStopButton, skipButton)) {
            if (button.hidden) continue
            val skipWidth = button.intrinsicContentSize.useContents { this.width } + 3 * MARGIN
            if (!skipsOnLeft) skipX -= skipWidth
            button.setFrame(CGRectMake(skipX, skipTop, skipWidth, BUTTON))
            skipX += if (skipsOnLeft) skipWidth + MARGIN else -MARGIN
        }
        // The name of a chapter stands under the time, and takes what it needs (#1619).
        val named = shown.scrubText != null && shown.chapterText != null
        val labelWidth = if (!named && shown.note == null) SCRUB_LABEL_WIDTH else
            (scrubLabel.intrinsicContentSize.useContents { this.width } + 2 * MARGIN).coerceIn(SCRUB_LABEL_WIDTH, maxOf(SCRUB_LABEL_WIDTH, width - 2 * MARGIN))
        val labelHeight = if (named) 2 * SCRUB_LABEL_HEIGHT else SCRUB_LABEL_HEIGHT
        val labelLeft = when (shown.note?.place?.takeIf { shown.scrubText == null }) {
            PlayerControlsNotePlace.Left -> safeLeft + BUTTON
            PlayerControlsNotePlace.Right -> width - safeRight - BUTTON - labelWidth
            else -> (width - labelWidth) / 2
        }
        scrubLabel.setFrame(CGRectMake(labelLeft, (barTop - labelHeight) / 2, labelWidth, labelHeight))
        layoutBuffered()
        // Subtitles stand above the bar while it shows.
        if (width > 0.0 && height > 0.0) model.viewSize = VideoSize((width * contentScaleFactor).toInt(), (height * contentScaleFactor).toInt())
        if (height > 0.0) model.barShare = (barHeight / height).toFloat().coerceIn(0f, 1f)
    }

    /** Places the track and one layer for each buffered range behind the slider's own track. */
    private fun layoutBuffered() {
        // The slider says where its own track runs. Before there is one the track fills the seek bar.
        val track = seekBar?.let { it.trackRectForBounds(it.bounds) }
        val left = seekLeft + (track?.useContents { origin.x } ?: 0.0)
        val span = track?.useContents { size.width } ?: seekWidth
        val y = MARGIN / 2 + (track?.useContents { origin.y + size.height / 2 } ?: (SEEK_HEIGHT / 2)) - TRACK_HEIGHT / 2
        val ranges = if (shown.seekable) shown.buffered else emptyList()
        // Without this every tick would slide the ranges into place.
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        trackLayer.frame = CGRectMake(left, y, span, TRACK_HEIGHT)
        while (bufferedLayers.size < ranges.size) {
            val layer = CALayer()
            layer.backgroundColor = UIColor.whiteColor.colorWithAlphaComponent(0.5).CGColor
            layer.cornerRadius = TRACK_HEIGHT / 2
            bar.layer.insertSublayer(layer, above = trackLayer)
            bufferedLayers += layer
        }
        bufferedLayers.forEachIndexed { index, layer ->
            val range = ranges.getOrNull(index)
            layer.hidden = range == null
            if (range != null) layer.frame = CGRectMake(left + range.start * span, y, (range.endInclusive - range.start) * span, TRACK_HEIGHT)
        }
        // A gap where a chapter begins and a dot for a marker, above the slider and never over its thumb (#1619).
        val gaps = if (shown.seekable && span > 0.0) readableMarks(shown.chapterMarks, (12.0 / span).toFloat()) else emptyList()
        val dots = if (shown.seekable) shown.markerDots else emptyList()
        while (markLayers.size < gaps.size + dots.size) {
            val layer = CALayer()
            layer.zPosition = 1.0
            bar.layer.addSublayer(layer)
            markLayers += layer
        }
        markLayers.forEachIndexed { index, layer ->
            val dot = index >= gaps.size
            val at = if (dot) dots.getOrNull(index - gaps.size) else gaps[index]
            val x = left + (at ?: 0f) * span
            layer.hidden = at == null || abs(x - left - shown.fraction * span) < THUMB_REACH
            val side = if (dot) 6.0 else 2.0
            layer.cornerRadius = if (dot) side / 2 else 0.0
            layer.backgroundColor = (if (dot) DotColor else UIColor.blackColor.colorWithAlphaComponent(0.75)).CGColor
            layer.frame = CGRectMake(x - side / 2, y + TRACK_HEIGHT / 2 - 3.0, side, 6.0)
        }
        CATransaction.commit()
    }

    /** Where each buffered range is drawn, for a test. */
    internal fun bufferedFrames(): List<CValue<CGRect>> = bufferedLayers.filterNot { it.hidden }.map { it.frame }
}

private const val MARGIN = 8.0
private const val BUTTON = 44.0

/** Below this width the buttons that step through the film leave their room to the others. */
private const val WIDE = 480.0

/** As high as a finger needs (#1377). */
private const val SEEK_HEIGHT = 48.0
private const val PANEL_WIDTH = 340.0
private const val PANEL_TEXT = 15.0
private const val TIME_HEIGHT = 28.0
private const val ERROR_HEIGHT = 72.0
private const val TRACK_HEIGHT = 4.0
private const val SCRUB_LABEL_WIDTH = 96.0
private const val SCRUB_LABEL_HEIGHT = 36.0

/** How near the thumb a mark on the seek bar hides. */
private const val THUMB_REACH = 16.0

private val DotColor: UIColor get() = UIColor.colorWithRed(1.0, green = 0.835, blue = 0.31, alpha = 1.0)

private val MenuColor: UIColor get() = UIColor.colorWithRed(0.125, green = 0.129, blue = 0.141, alpha = 0.94)

/**
 * The part over the picture. Only a sideways drag begins its recognizer: one that has begun keeps
 * the touch, and a page that scrolls would stand still under an upward one (#1373).
 */
internal class PictureView(private val model: PlayerControlsModel) : UIView(frame = CGRectZero.readValue()) {
    override fun gestureRecognizerShouldBegin(gestureRecognizer: UIGestureRecognizer): Boolean {
        val pan = gestureRecognizer as? UIPanGestureRecognizer ?: return super.gestureRecognizerShouldBegin(gestureRecognizer)
        // Whether a drag up or down changes a level (#1622).
        val levels = model.options.dragsLevels && !model.state.value.locked
        return when (pan.velocityInView(this).useContents { pictureDrag(x.toFloat(), y.toFloat(), slop = 0f, levels) }) {
            PictureDrag.Scrubs, PictureDrag.Levels -> true
            PictureDrag.Undecided, PictureDrag.NotOurs -> false
        }
    }
}

/** A slider value that moved under a finger moves the scrub; one VoiceOver changed is a whole seek. */
private fun PlayerControlsModel.sliderMoved(value: Float, tracking: Boolean) {
    if (tracking) {
        moveScrub(value)
    } else {
        beginScrub(value)
        endScrub()
    }
}

/** The slider of one row of a panel (#1744). */
internal class RowSlider(private val model: PlayerControlsModel, row: PlayerControlsRow) : PanelSlider {
    private val slider = StepRowSlider(model, row.key).apply {
        minimumTrackTintColor = UIColor.whiteColor
        maximumTrackTintColor = UIColor.whiteColor.colorWithAlphaComponent(0.24)
        semanticContentAttribute = UISemanticContentAttributeForceLeftToRight
        val model = model
        val key = row.key
        addAction(
            UIAction.actionWithHandler { action -> (action?.sender as? UISlider)?.let { model.setRow(key, it.value.roundToInt()) } },
            forControlEvents = UIControlEventValueChanged,
        )
    }
    override val view: UIView get() = slider

    override fun show(row: PlayerControlsRow) {
        slider.maximumValue = row.lastStep.toFloat()
        // Under a finger it stands where the finger is, between two steps.
        if (!slider.tracking) slider.value = row.step.toFloat()
        slider.setAccessibilityLabel(row.label)
        slider.setAccessibilityValue(row.value)
    }
}

/** A slider that VoiceOver moves one step of the panel at a time. */
internal class StepRowSlider(private val model: PlayerControlsModel, private val key: String) : UISlider(frame = CGRectZero.readValue()) {
    @ObjCAction
    fun accessibilityIncrement() = model.moveRow(key, 1)

    @ObjCAction
    fun accessibilityDecrement() = model.moveRow(key, -1)
}

/** The slider of the seek bar, whose step under VoiceOver is that of an arrow key and not a tenth of the film (#1499). */
internal class StepSlider(private val model: PlayerControlsModel) : UISlider(frame = CGRectZero.readValue()) {
    @ObjCAction
    fun accessibilityIncrement() = model.stepBy(PlayerControlsModel.SeekStep)

    @ObjCAction
    fun accessibilityDecrement() = model.stepBy(-PlayerControlsModel.SeekStep)
}

internal actual fun playerControlsOverlay(model: PlayerControlsModel, scope: CoroutineScope): PlayerControlsOverlay =
    ControlsOverlayView(model, scope).let { controls ->
        object : PlayerControlsOverlay {
            override val view: UIView get() = controls
            override val model: PlayerControlsModel get() = controls.model
            override val picture: UIView get() = controls.picture
            override fun close() = controls.close()
            override fun refresh() = controls.refresh()
        }
    }
