@file:OptIn(ExperimentalForeignApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGRectZero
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
import platform.UIKit.UILabel
import platform.UIKit.UIPress
import platform.UIKit.UIPressTypeLeftArrow
import platform.UIKit.UIPressTypePlayPause
import platform.UIKit.UIPressTypeRightArrow
import platform.UIKit.UIPressTypeSelect
import platform.UIKit.UIPressesEvent
import platform.UIKit.UIProgressView
import platform.UIKit.UIProgressViewStyle
import platform.UIKit.UIView
import platform.UIKit.adjustsFontForContentSizeCategory
import platform.UIKit.setAccessibilityLabel

/**
 * The default controls of a [KitePlayerUIView] on tvOS. A bar at the bottom holds buttons that the
 * focus engine moves between, a progress bar and the times. The remote's Play/Pause button plays
 * or pauses, the select button shows the bar, and left and right seek by
 * [PlayerControlsModel.SeekStep] while the bar is hidden.
 */
internal class TvosControlsOverlayView(
    val model: PlayerControlsModel,
    scope: CoroutineScope,
) : UIView(frame = CGRectZero.readValue()) {

    val picture = UIView(frame = CGRectZero.readValue())
    internal val bar = UIView(frame = CGRectZero.readValue())
    internal val previousButton = button(ControlIconShapes.Previous) { model.previous() }
    internal val backButton = button(ControlIconShapes.Previous) { model.stepBy(-PlayerControlsModel.SeekStep) }
    internal val playButton = button(ControlIconShapes.Play) { model.togglePlay() }
    internal val forwardButton = button(ControlIconShapes.Next) { model.stepBy(PlayerControlsModel.SeekStep) }
    internal val nextButton = button(ControlIconShapes.Next) { model.next() }
    internal val progress = UIProgressView(progressViewStyle = UIProgressViewStyle.UIProgressViewStyleDefault)
    internal val timeLabel = UILabel(frame = CGRectZero.readValue()).apply {
        textColor = UIColor.whiteColor
        font = scaledFont()
        adjustsFontForContentSizeCategory = true
    }
    internal val liveButton = textButton { model.goLive() }
    internal val retryButton = textButton { model.retry() }
    internal val errorLabel = UILabel(frame = CGRectZero.readValue()).apply {
        textColor = UIColor.whiteColor
        font = scaledFont()
        textAlignment = NSTextAlignmentCenter
        numberOfLines = 3
    }
    internal val spinner = UIActivityIndicatorView(activityIndicatorStyle = UIActivityIndicatorViewStyleLarge)
    private val buttons = listOf(previousButton, backButton, playButton, forwardButton, nextButton, liveButton)

    private val watch = scope.launch { model.state.collect { render(it) } }

    init {
        addSubview(picture)
        bar.backgroundColor = UIColor.blackColor.colorWithAlphaComponent(0.6)
        addSubview(bar)
        buttons.forEach { bar.addSubview(it) }
        bar.addSubview(progress)
        bar.addSubview(timeLabel)
        spinner.color = UIColor.whiteColor
        spinner.hidesWhenStopped = true
        addSubview(spinner)
        addSubview(errorLabel)
        addSubview(retryButton)
        render(model.state.value)
    }

    fun close() {
        watch.cancel()
    }

    fun refresh() {
        render(model.state.value)
    }

    private fun render(shown: PlayerControlsSnapshot) {
        val strings = model.strings
        bar.hidden = !shown.visible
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
        liveButton.hidden = shown.behindLive == null
        liveButton.setTitle(strings.live, forState = UIControlStateNormal)
        spinner.setAccessibilityLabel(strings.loading)
        if (shown.loading) spinner.startAnimating() else spinner.stopAnimating()
        errorLabel.hidden = shown.errorText == null
        errorLabel.text = shown.errorText
        retryButton.hidden = shown.errorText == null
        retryButton.setTitle(strings.retry, forState = UIControlStateNormal)
        setNeedsLayout()
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        picture.setFrame(bounds)
        bounds.useContents {
            val width = size.width
            val height = size.height
            val barHeight = BUTTON + 2 * MARGIN
            bar.setFrame(CGRectMake(0.0, height - barHeight, width, barHeight))
            var x = MARGIN
            for (button in buttons) {
                if (button.hidden) continue
                val buttonWidth = if (button === liveButton) LIVE_WIDTH else BUTTON
                button.setFrame(CGRectMake(x, MARGIN, buttonWidth, BUTTON))
                x += buttonWidth + MARGIN
            }
            val timeWidth = TIME_WIDTH
            timeLabel.setFrame(CGRectMake(width - timeWidth - MARGIN, MARGIN, timeWidth, BUTTON))
            val progressWidth = (width - timeWidth - 2 * MARGIN - x).coerceAtLeast(0.0)
            progress.setFrame(CGRectMake(x, MARGIN + BUTTON / 2 - 2.0, progressWidth, 4.0))
            spinner.setFrame(CGRectMake(width / 2 - 40, height / 2 - 40, 80.0, 80.0))
            errorLabel.setFrame(CGRectMake(MARGIN, height / 2 - 130, width - 2 * MARGIN, 120.0))
            retryButton.setFrame(CGRectMake((width - RETRY_WIDTH) / 2, height / 2, RETRY_WIDTH, BUTTON))
        }
    }

    override fun pressesEnded(presses: Set<*>, withEvent: UIPressesEvent?) {
        var handled = false
        for (press in presses) {
            val type = (press as? UIPress)?.type ?: continue
            when (type) {
                UIPressTypePlayPause -> { model.togglePlay(); model.poke(); handled = true }
                UIPressTypeSelect -> if (bar.hidden) { model.poke(); handled = true }
                UIPressTypeLeftArrow -> if (bar.hidden) { model.stepBy(-PlayerControlsModel.SeekStep); handled = true }
                UIPressTypeRightArrow -> if (bar.hidden) { model.stepBy(PlayerControlsModel.SeekStep); handled = true }
            }
        }
        if (!handled) super.pressesEnded(presses, withEvent)
    }

    /** The text size of the system, up to what the bar has room for (#1377). */
    private fun scaledFont(): UIFont =
        UIFontMetrics.defaultMetrics.scaledFontForFont(UIFont.monospacedDigitSystemFontOfSize(28.0, weight = 0.0), maximumPointSize = 40.0)

    private fun textButton(onPress: () -> Unit): UIButton {
        val button = UIButton.buttonWithType(UIButtonTypeSystem)
        button.addAction(UIAction.actionWithHandler { _ -> onPress() }, forControlEvents = UIControlEventPrimaryActionTriggered)
        return button
    }

    private fun button(shape: List<IconLayer>, onPress: () -> Unit): UIButton {
        val button = UIButton(frame = CGRectZero.readValue())
        button.setImage(iconImage(shape, BUTTON_ICON), forState = UIControlStateNormal)
        button.tintColor = UIColor.whiteColor
        button.addAction(UIAction.actionWithHandler { _ -> onPress(); model.poke() }, forControlEvents = UIControlEventPrimaryActionTriggered)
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
private const val TIME_WIDTH = 340.0
private const val LIVE_WIDTH = 160.0
private const val RETRY_WIDTH = 320.0
