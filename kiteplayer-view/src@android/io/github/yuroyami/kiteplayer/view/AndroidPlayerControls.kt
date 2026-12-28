@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import io.github.yuroyami.kitecanvas.pixels.toAndroidBitmap
import io.github.yuroyami.kiteplayer.VideoSize
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What the controls do with a key before any button sees it. */
internal sealed interface ControlsKeyAction {
    /** Does [command], from anywhere. */
    data class Run(val command: PlayerControlsCommand) : ControlsKeyAction

    /** Only shows the controls. */
    data object Wake : ControlsKeyAction

    /** Goes on to the button with the focus, and keeps the controls up. */
    data object Use : ControlsKeyAction

    /** No key of the controls, such as a volume key: it goes on, and shows nothing. */
    data object Pass : ControlsKeyAction
}

/**
 * Space and the media keys do what they say from anywhere. While the controls are [hidden], the
 * first arrow, D-pad centre or Enter only shows them, as on a television.
 */
internal fun controlsKeyAction(keyCode: Int, hidden: Boolean): ControlsKeyAction = when (keyCode) {
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> ControlsKeyAction.Run(PlayerControlsCommand.TogglePlay)
    KeyEvent.KEYCODE_MEDIA_PLAY -> ControlsKeyAction.Run(PlayerControlsCommand.Play)
    KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> ControlsKeyAction.Run(PlayerControlsCommand.Pause)
    KeyEvent.KEYCODE_MEDIA_NEXT -> ControlsKeyAction.Run(PlayerControlsCommand.Next)
    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> ControlsKeyAction.Run(PlayerControlsCommand.Previous)
    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> ControlsKeyAction.Run(PlayerControlsCommand.Forward)
    KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> ControlsKeyAction.Run(PlayerControlsCommand.Back)
    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
    -> if (hidden) ControlsKeyAction.Wake else ControlsKeyAction.Use
    KeyEvent.KEYCODE_TAB -> ControlsKeyAction.Use
    else -> ControlsKeyAction.Pass
}

/** The key of the shortcuts that [keyCode] is, or null. */
internal fun shortcutKeyOf(keyCode: Int): PlayerControlsKey? = when (keyCode) {
    in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> PlayerControlsKey.entries[keyCode - KeyEvent.KEYCODE_A]
    in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> PlayerControlsKey.entries[PlayerControlsKey.Digit0.ordinal + keyCode - KeyEvent.KEYCODE_0]
    in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 ->
        PlayerControlsKey.entries[PlayerControlsKey.Digit0.ordinal + keyCode - KeyEvent.KEYCODE_NUMPAD_0]
    KeyEvent.KEYCODE_SPACE -> PlayerControlsKey.Space
    KeyEvent.KEYCODE_PAGE_UP -> PlayerControlsKey.PageUp
    KeyEvent.KEYCODE_PAGE_DOWN -> PlayerControlsKey.PageDown
    KeyEvent.KEYCODE_MOVE_HOME -> PlayerControlsKey.Home
    KeyEvent.KEYCODE_MOVE_END -> PlayerControlsKey.End
    KeyEvent.KEYCODE_COMMA -> PlayerControlsKey.Comma
    KeyEvent.KEYCODE_PERIOD -> PlayerControlsKey.Period
    else -> null
}

/** How far a key moves the focused seek bar, or null for a key the bar does not take. */
internal fun seekBarKeyStep(keyCode: Int): Duration? = when (keyCode) {
    KeyEvent.KEYCODE_DPAD_LEFT -> -PlayerControlsModel.SeekStep
    KeyEvent.KEYCODE_DPAD_RIGHT -> PlayerControlsModel.SeekStep
    else -> null
}

/** The fraction of a bar [width] wide that [x] stands for, between ends inset by [inset]. */
internal fun barFractionAt(x: Float, width: Int, inset: Float): Float {
    val span = width - 2 * inset
    if (span <= 0f) return 0f
    return ((x - inset) / span).coerceIn(0f, 1f)
}

/** What is left of an [inset] of the window for a view that ends [distance] before that edge (#1495). */
internal fun insetInside(inset: Int, distance: Int): Int = (inset - distance.coerceAtLeast(0)).coerceAtLeast(0)

/**
 * The default controls of a [KitePlayerView]: a transparent layer over the picture with a bar at
 * its bottom, made of plain platform views that draw [model]. A tap on the picture shows or hides
 * the bar, and a finger dragged sideways over the picture scrubs.
 */
@SuppressLint("ViewConstructor")
internal class ControlsOverlay(
    context: Context,
    val model: PlayerControlsModel,
    scope: CoroutineScope,
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Int = (value * density).roundToInt()

    private val previous = ControlIconButton(context).apply { setOnClickListener { model.previous() } }
    private val play = ControlIconButton(context).apply { setOnClickListener { model.togglePlay() } }
    private val stepBack = ControlIconButton(context).apply { setOnClickListener { shown.stepLength?.let { model.stepBy(-it) } } }
    private val stepForward = ControlIconButton(context).apply { setOnClickListener { shown.stepLength?.let(model::stepBy) } }
    private val next = ControlIconButton(context).apply { setOnClickListener { model.next() } }
    private val sideButtons = SideButton.entries.associateWith { side ->
        ControlIconButton(context).apply {
            setOnClickListener { side.menu?.let { openMenu(it, this) } ?: side.act(model) }
        }
    }
    private val more = ControlIconButton(context).apply { setOnClickListener { openMore(this) } }

    /** The application's buttons that have a place, by their id (#1772). */
    private val ownButtons = LinkedHashMap<String, ControlIconButton>()
    private val ownRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val topRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val back = ControlIconButton(context).apply { setOnClickListener { model.goBack() } }
    private val title = titleText(16f)
    private val subtitle = titleText(14f)
    private val topBar = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(SCRIM_COLOR)
        setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
        // A tap between two buttons does not hide the controls, as in the bar at the bottom.
        isClickable = true
        isFocusable = false
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val seekBar = ControlsSeekBar(context, model)
    private val time = whiteText()
    private val live = whiteText().apply { asButton { model.goLive() } }
    private val loading = ProgressBar(context).apply {
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    private val errorText = whiteText().apply {
        maxLines = 3
        gravity = Gravity.CENTER
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val retry = whiteText().apply {
        setBackgroundColor(MENU_COLOR)
        asButton { model.retry() }
    }
    /** Skips an intro or an ad, or opens the next item, also while the bar is hidden (#1620). */
    private val skip = whiteText().apply {
        setBackgroundColor(MENU_COLOR)
        asButton { model.skip() }
    }
    private val stopCountdown = whiteText().apply {
        setBackgroundColor(MENU_COLOR)
        asButton { model.stopCountdown() }
    }
    private val skips = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    /** The lock that opens locked controls after a long press (#1552). A screen reader finds the way out on the layer. */
    private val lockIcon = ControlIconButton(context).apply {
        icon = ControlIconShapes.Lock
        isClickable = false
        isFocusable = false
    }
    private val lockText = whiteText()
    private val lock = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(MENU_COLOR)
        setPadding(0, 0, dp(12f), 0)
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        setOnClickListener { model.pressLock() }
        setOnLongClickListener { model.unlock(); true }
        isFocusable = false
    }

    /** The key that unlocked the controls or asked before leaving, whose repeats and release do nothing more. */
    private var lockKey = KeyEvent.KEYCODE_UNKNOWN
    private var backAsks: Any? = null
    private val error = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(16f), 0, dp(16f), 0)
        visibility = GONE
    }
    private val scrubTarget = whiteText().apply {
        setBackgroundColor(MENU_COLOR)
        setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
        maxLines = 2
        gravity = Gravity.CENTER
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** What shows for a moment, such as the volume that the wheel of a mouse sets (#1699). */
    private val note = whiteText().apply {
        setBackgroundColor(MENU_COLOR)
        setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val bar = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(SCRIM_COLOR)
        setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
        // The bar takes its own touches, so a tap between two buttons does not hide it.
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** The sound or the subtitles, over the picture and above the bar (#1744). */
    private val panel = ControlsPanel(context, model)
    private var shown: PlayerControlsSnapshot = model.state.value
    private val systemInsets = Rect()
    private val place = IntArray(2)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var scrubFrom = 0f
    private var scrubbing = false
    private var pinchFrom = 0f

    /** Where a finger that is about to click came down, and null for a mouse, a key or a screen reader. */
    private var tappedAt: Float? = null
    private var levelling = false
    private var holds = false
    private val hold = Runnable {
        if (!scrubbing && !levelling && !notOurs && model.beginHold()) {
            holds = true
            notOurs = true
            parent?.requestDisallowInterceptTouchEvent(true)
        }
    }

    /** True once the finger went up or down, or left another one behind, so the touch is neither a scrub nor a tap. */
    private var notOurs = false
    private var inMore: List<SideButton> = emptyList()
    private var ownInMore: List<PlayerControlsButton> = emptyList()

    private val watch: Job

    init {
        // Play, previous and next stand for time, which does not turn round in a right-to-left layout.
        val transport = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = LAYOUT_DIRECTION_LTR
            addView(previous, square())
            addView(stepBack, square())
            addView(play, square())
            addView(stepForward, square())
            addView(next, square())
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(transport, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
            addView(sideButtons.getValue(SideButton.Mute), square())
            addView(ownRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            sideButtons.forEach { (side, button) -> if (side != SideButton.Mute) addView(button, square()) }
            addView(more, square())
        }
        // The times stand beside the seek bar, so the row of buttons has its whole width for them (#1497).
        val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
        val seekRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = LAYOUT_DIRECTION_LTR
            gravity = Gravity.CENTER_VERTICAL
            addView(seekBar, LinearLayout.LayoutParams(0, dp(SEEK_DP), 1f))
            addView(time, LinearLayout.LayoutParams(wrap, wrap).apply { marginStart = dp(8f) })
            addView(live, LinearLayout.LayoutParams(wrap, dp(BUTTON_DP)).apply { marginStart = dp(8f) })
        }
        bar.addView(seekRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap))
        bar.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(bar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        val titles = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8f), 0, dp(8f), 0)
            addView(title, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap))
            addView(subtitle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap))
        }
        topBar.addView(back, square())
        topBar.addView(titles, LinearLayout.LayoutParams(0, wrap, 1f))
        topBar.addView(topRow, LinearLayout.LayoutParams(wrap, wrap))
        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        addView(scrubTarget, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        addView(note, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(72f) })
        addView(loading, LayoutParams(dp(48f), dp(48f), Gravity.CENTER))
        error.addView(errorText, LinearLayout.LayoutParams(wrap, wrap))
        error.addView(retry, LinearLayout.LayoutParams(wrap, dp(BUTTON_DP)).apply { topMargin = dp(8f) })
        skips.addView(skip, LinearLayout.LayoutParams(wrap, dp(BUTTON_DP)))
        skips.addView(stopCountdown, LinearLayout.LayoutParams(wrap, dp(BUTTON_DP)).apply { marginStart = dp(8f) })
        addView(skips, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
        lock.addView(lockIcon, square())
        lock.addView(lockText, LinearLayout.LayoutParams(wrap, wrap))
        addView(lock, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.START))
        addView(error, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        addView(panel, LayoutParams(dp(320f), LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))

        model.copyText = { text ->
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText(null, text))
        }
        // The layer itself is the picture's button: it holds the focus while the bar is hidden.
        isClickable = true
        isFocusable = true
        setOnClickListener {
            val at = tappedAt
            tappedAt = null
            if (at != null && width > 0) model.tapPicture(at / width, SystemClock.uptimeMillis()) else model.toggleVisible()
        }
        model.brightness = WindowBrightness(context)
        render(shown)
        watch = scope.launch { model.state.collect(::render) }
    }

    /**
     * The bar keeps clear of the system bars, a display cutout and the gesture area of an
     * edge-to-edge screen, while the layer still covers the whole picture (#935). Insets an
     * ancestor consumed never reach this view, and the others count only for the part of them that
     * this view reaches into, so a player inside padded content gets no extra room (#1495).
     */
    @Suppress("DEPRECATION")
    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val left: Int
        val top: Int
        val right: Int
        val bottom: Int
        if (Build.VERSION.SDK_INT >= 30) {
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            left = safe.left
            top = safe.top
            right = safe.right
            bottom = safe.bottom
        } else {
            // The pre-30 form, which API 26 to 29 have.
            left = insets.systemWindowInsetLeft
            top = insets.systemWindowInsetTop
            right = insets.systemWindowInsetRight
            bottom = insets.systemWindowInsetBottom
        }
        systemInsets.set(left, top, right, bottom)
        placeBar()
        return insets
    }

    /** Gives both rows the margins that keep them clear of [systemInsets], as far as this view meets them. */
    private fun placeBar() {
        val window = rootView
        var left = systemInsets.left
        var top = systemInsets.top
        var right = systemInsets.right
        var bottom = systemInsets.bottom
        if (width > 0 && height > 0 && window.width > 0 && window.height > 0) {
            getLocationInWindow(place)
            left = insetInside(left, place[0])
            top = insetInside(top, place[1])
            right = insetInside(right, window.width - (place[0] + width))
            bottom = insetInside(bottom, window.height - (place[1] + height))
        }
        val params = bar.layoutParams as? LayoutParams
        if (params != null && (params.leftMargin != left || params.rightMargin != right || params.bottomMargin != bottom)) {
            params.setMargins(left, 0, right, bottom)
            bar.layoutParams = params
        }
        val topParams = topBar.layoutParams as? LayoutParams
        if (topParams != null && (topParams.leftMargin != left || topParams.rightMargin != right || topParams.topMargin != top)) {
            topParams.setMargins(left, top, right, 0)
            topBar.layoutParams = topParams
        }
        val lockParams = lock.layoutParams as? LayoutParams
        if (lockParams != null && (lockParams.leftMargin != left + dp(8f) || lockParams.rightMargin != right + dp(8f))) {
            lockParams.setMargins(left + dp(8f), 0, right + dp(8f), 0)
            lock.layoutParams = lockParams
        }
    }

    /** Asks for the insets, which Android gives to a view added to a window only when something asks (#1366). */
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestApplyInsets()
        followBack()
    }

    override fun onDetachedFromWindow() {
        stopAskingBack()
        removeCallbacks(hold)
        endTouch()
        // The next screen has the brightness from before (#1622).
        model.brightness?.restore()
        super.onDetachedFromWindow()
    }

    /**
     * Takes the way back for as long as it is only to ask (#1552). Android 13 and later give it to a callback of the
     * window, in an application that asks for that in its manifest. Elsewhere it arrives as a key.
     */
    private fun followBack() {
        if (Build.VERSION.SDK_INT < 33) return
        val asks = isAttachedToWindow && (!model.leavesOnBack || shown.panel != null)
        if (!asks) return stopAskingBack()
        if (backAsks != null) return
        val dispatcher = findOnBackInvokedDispatcher() ?: return
        val callback = OnBackInvokedCallback { if (shown.panel != null) model.closePanel() else { val _ = model.askBeforeLeaving() } }
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
        backAsks = callback
    }

    private fun stopAskingBack() {
        if (Build.VERSION.SDK_INT < 33) return
        (backAsks as? OnBackInvokedCallback)?.let { findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(it) }
        backAsks = null
    }

    /** Stops following the model, which the caller closes. */
    fun close() {
        watch.cancel()
    }

    /** Draws the model again, for new words that leave what the model shows as it was. */
    fun refresh() {
        render(model.state.value)
    }

    private fun whiteText(): TextView = TextView(context).apply {
        setTextColor(CONTENT_COLOR)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        maxLines = 1
        // Times read left to right in every language.
        textDirection = TEXT_DIRECTION_LTR
    }

    /** A line of the title, which ends with dots where it is too long. TalkBack reads all of it. */
    private fun titleText(size: Float): TextView = TextView(context).apply {
        setTextColor(CONTENT_COLOR)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        textAlignment = TEXT_ALIGNMENT_VIEW_START
    }

    private fun TextView.asButton(onPress: () -> Unit) {
        gravity = Gravity.CENTER
        setPadding(dp(12f), 0, dp(12f), 0)
        minWidth = dp(BUTTON_DP)
        isClickable = true
        isFocusable = true
        setOnClickListener { onPress() }
        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Button"
            }
        }
        // The same ring that an icon has with the focus of a D-pad.
        onFocusChangeListener = OnFocusChangeListener { _, focused ->
            foreground = if (focused) GradientDrawable().apply {
                cornerRadius = BUTTON_DP / 2 * density
                setStroke(dp(2f), FOCUS_COLOR)
            } else null
        }
    }

    private fun square(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(dp(BUTTON_DP), dp(BUTTON_DP))

    private fun render(now: PlayerControlsSnapshot) {
        val words = model.strings
        val wasVisible = shown.visible
        val pointerChanged = shown.hidesPointer != now.hidesPointer
        shown = now
        // Asks for the pointer again, which rests and sends no event.
        if (pointerChanged) pointerIcon = if (now.hidesPointer) PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL) else null
        contentDescription = if (now.locked) words.unlock else if (now.visible) words.hideControls else words.showControls
        lock.visibility = if (now.lockText != null) VISIBLE else GONE
        lockText.showText(now.lockText)
        followBack()
        if (!now.visible && wasVisible && (bar.hasFocus() || topBar.hasFocus() || panel.hasFocus())) requestFocus()
        // The focus of an open panel goes back to where it was opened.
        if (now.visible && now.panel == null && panel.hasFocus()) more.requestFocus()
        panel.show(now)
        bar.visibility = if (now.visible) VISIBLE else GONE

        previous.show(now.hasQueue, ControlIconShapes.Previous, words.previous, now.canGoPrevious)
        play.show(true, if (now.showsPlay) ControlIconShapes.Play else ControlIconShapes.Pause, if (now.showsPlay) words.play else words.pause)
        next.show(now.hasQueue, ControlIconShapes.Next, words.next, now.canGoNext)
        showSideButtons(now)
        live.showText(now.positionText.takeIf { now.behindLive != null })
        live.contentDescription = words.live
        loading.visibility = if (now.loading) VISIBLE else GONE
        loading.contentDescription = words.loading
        error.visibility = if (now.errorText != null) VISIBLE else GONE
        errorText.showText(now.errorText)
        retry.showText(words.retry.takeIf { now.canRetry })

        seekBar.visibility = if (now.seekable) VISIBLE else GONE
        seekBar.show(now, words.seekBar)
        time.showText(now.timesText.takeIf { now.behindLive == null })
        scrubTarget.showText(now.scrubLines)
        note.showText(now.note?.text)
        val place = when (now.note?.place) {
            PlayerControlsNotePlace.Left -> Gravity.CENTER_VERTICAL or Gravity.LEFT
            PlayerControlsNotePlace.Right -> Gravity.CENTER_VERTICAL or Gravity.RIGHT
            else -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
        }
        (note.layoutParams as? LayoutParams)?.takeIf { now.note != null && it.gravity != place }?.let {
            it.gravity = place
            it.setMargins(dp(48f), if (now.note?.place == PlayerControlsNotePlace.Middle) dp(72f) else 0, dp(48f), 0)
            note.layoutParams = it
        }
        skip.showText(now.skipText)
        stopCountdown.showText(now.skipStopText)
        placeSkips()
        placePanel()
    }

    /** Puts the open panel above the bar, no higher than the picture has room for. */
    private fun placePanel() {
        val params = panel.layoutParams as? LayoutParams ?: return
        val margins = bar.layoutParams as? LayoutParams ?: return
        val below = dp(8f) + if (bar.height > 0) height - bar.top else 0
        val above = dp(8f) + systemInsets.top
        val side = dp(8f) + if (layoutDirection == LAYOUT_DIRECTION_RTL) margins.leftMargin else margins.rightMargin
        if (params.bottomMargin == below && params.topMargin == above && params.marginEnd == side) return
        params.setMargins(0, above, 0, below)
        params.marginStart = dp(8f)
        params.marginEnd = side
        panel.layoutParams = params
    }

    /** Puts the buttons that skip something above the bar, or above the edge while it is hidden. */
    private fun placeSkips() {
        val side = if (model.options.skipPlace == PlayerControlsSkipPlace.Start) Gravity.START else Gravity.END
        val inset = (bar.layoutParams as? LayoutParams)?.bottomMargin ?: 0
        val above = dp(16f) + if (shown.visible && bar.height > 0) height - bar.top else inset
        val params = skips.layoutParams as? LayoutParams ?: return
        if (params.gravity == (Gravity.BOTTOM or side) && params.bottomMargin == above) return
        params.gravity = Gravity.BOTTOM or side
        params.setMargins(dp(16f), 0, dp(16f), above)
        skips.layoutParams = params
    }

    private fun TextView.showText(now: String?) {
        visibility = if (now != null) VISIBLE else GONE
        if (now != null && text.toString() != now) text = now
    }

    /** Shows the side buttons that have a place, and the menu that holds the others (#1497). */
    private fun showSideButtons(now: PlayerControlsSnapshot) {
        val length = now.stepLength.takeIf { width >= dp(WIDE_DP) }
        stepBack.show(length != null, ControlIconShapes.StepBack, length?.let { stepText(-it, model.strings) }.orEmpty())
        stepForward.show(length != null, ControlIconShapes.StepForward, length?.let { stepText(it, model.strings) }.orEmpty())
        val transport = (if (now.hasQueue) 3 else 1) + if (length != null) 2 else 0
        val margins = (bar.layoutParams as? LayoutParams)?.let { it.leftMargin + it.rightMargin } ?: 0
        val room = width - margins - bar.paddingLeft - bar.paddingRight - transport * dp(BUTTON_DP)
        // Before the first layout every button shows, and the layout asks again.
        val titled = now.showsTitleAt(if (height == 0) Float.MAX_VALUE else height / density)
        val topRoom = width - margins - topBar.paddingLeft - topBar.paddingRight -
            (if (now.canGoBack) dp(BUTTON_DP) else 0) - if (titled) dp(TITLE_LEAST_WIDTH) else 0
        val places = if (width == 0) {
            now.places(Float.MAX_VALUE, Float.MAX_VALUE, dp(BUTTON_DP).toFloat())
        } else {
            now.places(room.toFloat(), topRoom.toFloat(), dp(BUTTON_DP).toFloat())
        }
        val row = places.side
        inMore = row.inMore
        ownInMore = places.inMore.map(now.buttons::get)
        val onTop = places.top.map(now.buttons::get)
        val atBottom = places.bottom.map(now.buttons::get)
        ownButtons.keys.retainAll((onTop + atBottom).map { it.id }.toSet())
        showOwn(topRow, onTop)
        back.show(now.canGoBack, ControlIconShapes.Back, model.strings.back)
        // The arrow points to the start of the line, which is on the right in a right-to-left layout.
        back.scaleX = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1f else 1f
        title.showText(now.title.takeIf { titled })
        subtitle.showText(now.subtitle.takeIf { titled })
        showOwn(ownRow, atBottom)
        topBar.visibility = if (now.visible && (onTop.isNotEmpty() || now.canGoBack || titled)) VISIBLE else GONE
        sideButtons.forEach { (side, button) -> button.show(side in row.shown, side.icon(now), side.label(now, model.strings)) }
        more.show(places.hasMore, ControlIconShapes.More, model.strings.more)
    }

    /** Puts [buttons] into [row]. A button that stays keeps its view, and with it the focus. */
    private fun showOwn(row: LinearLayout, buttons: List<PlayerControlsButton>) {
        val views = buttons.map { button ->
            ownButtons.getOrPut(button.id) {
                ControlIconButton(context).apply { setOnClickListener { val _ = model.press(button.id) } }
            }.apply {
                show(true, button.icon.layers, button.name, button.isEnabled)
                isOn = button.isOn
            }
        }
        if (views.size == row.childCount && views.indices.all { views[it] === row.getChildAt(it) }) return
        // A view that leaves its row loses the focus, so only what changed place does.
        for (i in row.childCount - 1 downTo 0) if (row.getChildAt(i) !in views) row.removeViewAt(i)
        views.forEachIndexed { i, view ->
            if (row.getChildAt(i) === view) return@forEachIndexed
            (view.parent as? ViewGroup)?.removeView(view)
            row.addView(view, i, square())
        }
    }

    private fun openMenu(menu: PlayerControlsMenu, anchor: View) {
        val popup = PopupMenu(context, anchor)
        addChoices(popup.menu, menu)
        show(popup)
    }

    private fun openMore(anchor: View) {
        val popup = PopupMenu(context, anchor)
        for (side in inMore) {
            val label = side.label(shown, model.strings)
            val menu = side.menu
            if (menu != null) {
                addChoices(popup.menu.addSubMenu(label), menu)
            } else {
                popup.menu.add(label).setOnMenuItemClickListener { side.act(model); true }
            }
        }
        for (button in ownInMore) {
            popup.menu.add(button.name).apply {
                isCheckable = button.isOn != null
                isChecked = button.isOn == true
                isEnabled = button.isEnabled
                setOnMenuItemClickListener { model.press(button); true }
            }
        }
        show(popup)
    }

    private fun addChoices(into: Menu, menu: PlayerControlsMenu) {
        for (option in shown.options(menu)) {
            into.add(MENU_GROUP, Menu.NONE, Menu.NONE, option.label).apply {
                isCheckable = true
                isChecked = option.selected
                // The option itself, not its place: the list can change while the menu is open (#1374).
                setOnMenuItemClickListener { model.select(menu, option); true }
            }
        }
        into.setGroupCheckable(MENU_GROUP, true, true)
    }

    private fun show(popup: PopupMenu) {
        // An open menu keeps the controls up; the timeout starts again when it closes.
        popup.setOnDismissListener { model.hold(false) }
        model.hold(true)
        popup.show()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // Subtitles stand above the bar while it shows, wherever its margin puts it (#1366).
        if (width > 0 && height > 0) model.viewSize = VideoSize(width, height)
        if (bar.visibility == VISIBLE && height > 0) model.barShare = (height - bar.top).toFloat() / height
        // A new size or place can change what the insets take and what has a place. Asked for after
        // this layout, because a layout asked for inside one can be lost.
        if (changed) post {
            placeBar()
            showSideButtons(shown)
            placeSkips()
        }
    }

    /** The wheel of a mouse, over the seek bar or over the rest (#1699). */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_SCROLL) return super.onGenericMotionEvent(event)
        seekBar.getLocationInWindow(place)
        val barLeft = place[0]
        val barTop = place[1]
        getLocationInWindow(place)
        val x = event.x + place[0] - barLeft
        val y = event.y + place[1] - barTop
        val overSeekBar = seekBar.isShown && x >= 0 && x < seekBar.width && y >= 0 && y < seekBar.height
        return model.wheel(event.getAxisValue(MotionEvent.AXIS_VSCROLL), overSeekBar) || super.onGenericMotionEvent(event)
    }

    /** The pointer of a mouse hides with the controls, and a move brings both back (#1698). */
    override fun onInterceptHoverEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_HOVER_MOVE && shown.hidesPointer) model.poke()
        return super.onInterceptHoverEvent(event)
    }

    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon? =
        if (shown.hidesPointer) PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL) else super.onResolvePointerIcon(event, pointerIndex)

    /** Each step of a screen reader from one control to the next counts as a use of them (#1367). */
    override fun onRequestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED && shown.visible) model.poke()
        return super.onRequestSendAccessibilityEvent(child, event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && shown.visible) model.poke()
        return super.dispatchTouchEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (shown.locked) {
            if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointer = event.getPointerId(0)
                downX = event.x
                downY = event.y
                scrubFrom = shown.fraction
                scrubbing = false
                levelling = false
                notOurs = false
                if (event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) postDelayed(hold, HOLD_MILLIS)
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (event.pointerCount == 2 && height > 0) {
                removeCallbacks(hold)
                if (levelling) model.endLevel()
                levelling = false
                // Two fingers change the size of the picture (#1625), and end a scrub that one began.
                pinchFrom = spread(event)
                if (pinchFrom > 0f && model.beginPinch(width.toFloat() / height)) {
                    if (scrubbing) model.cancelScrub()
                    scrubbing = false
                    notOurs = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                } else {
                    pinchFrom = 0f
                }
            }
            MotionEvent.ACTION_MOVE -> if (pinchFrom > 0f && event.pointerCount >= 2) {
                model.movePinch(spread(event) / pinchFrom)
            } else {
                // The finger that began it, whatever the others do.
                val index = event.findPointerIndex(pointer)
                // A finger scrubs; a mouse drag does not, and a tap still shows or hides.
                if (index >= 0 && scrubbing) {
                    model.moveScrub(pictureFraction(event.getX(index)))
                } else if (index >= 0 && levelling) {
                    model.moveLevel((downY - event.getY(index)) / height)
                } else if (index >= 0 && !notOurs && event.getToolType(index) == MotionEvent.TOOL_TYPE_FINGER) {
                    val x = event.getX(index)
                    when (pictureDrag(x - downX, event.getY(index) - downY, touchSlop.toFloat(), model.options.dragsLevels)) {
                        PictureDrag.Undecided -> return true
                        PictureDrag.NotOurs -> notOurs = true
                        PictureDrag.Levels -> if (model.beginLevel(downX, downY, width.toFloat(), height.toFloat(), EDGE_GESTURES * density)) {
                            levelling = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                        } else {
                            notOurs = true
                        }
                        PictureDrag.Scrubs -> if (shown.seekable && width > 0) {
                            scrubbing = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                            model.beginScrub(pictureFraction(x))
                        }
                    }
                    removeCallbacks(hold)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                pinchFrom = 0f
                model.endPinch()
                if (event.getPointerId(event.actionIndex) == pointer) {
                    if (scrubbing) model.endScrub()
                    endTouch()
                    notOurs = true
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(hold)
                if (scrubbing) {
                    model.endScrub()
                } else if (!notOurs && !levelling) {
                    if (event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) tappedAt = event.x
                    performClick()
                }
                endTouch()
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(hold)
                if (scrubbing) model.cancelScrub()
                endTouch()
            }
        }
        return true
    }

    /** Ends what a finger holds on for: a faster film or a level. */
    private fun endTouch() {
        scrubbing = false
        if (levelling) model.endLevel()
        levelling = false
        if (holds) model.endHold()
        holds = false
    }

    /** How far apart the first two fingers of [event] are. */
    private fun spread(event: MotionEvent): Float = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))

    private fun pictureFraction(x: Float): Float = model.pictureScrubFraction(scrubFrom, (x - downX) / width)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == lockKey) {
            if (event.action == KeyEvent.ACTION_UP) lockKey = KeyEvent.KEYCODE_UNKNOWN
            return true
        }
        if (shown.locked) return lockedKey(event)
        if (shown.panel != null) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) model.closePanel()
                return true
            }
            // The arrows and the middle key belong to the rows.
            if (panel.hasFocus() && super.dispatchKeyEvent(event)) return true
        }
        // With the focus on the layer itself the bar is as far away as when it is hidden.
        when (val action = controlsKeyAction(event.keyCode, hidden = !shown.visible || isFocused)) {
            is ControlsKeyAction.Run -> {
                // A held key runs on through the film, and does nothing else twice.
                val steps = action.command == PlayerControlsCommand.Forward || action.command == PlayerControlsCommand.Back
                if (event.action == KeyEvent.ACTION_DOWN && (event.repeatCount == 0 || steps)) model.run(action.command)
                return true
            }
            ControlsKeyAction.Wake -> {
                val presses = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER ||
                    event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                // The key that presses a button presses the only one that shows (#1620).
                if (presses && !shown.visible && shown.skipText != null) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        if (stopCountdown.isFocused) model.stopCountdown() else model.skip()
                    }
                    return true
                }
                if (event.action == KeyEvent.ACTION_DOWN) {
                    model.wake()
                    render(model.state.value)
                    play.requestFocus()
                }
                return true
            }
            ControlsKeyAction.Use -> if (event.action == KeyEvent.ACTION_DOWN) model.poke()
            ControlsKeyAction.Pass -> if (letter(event)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** A key while the controls are locked (#1552): only a media key does its work, and a held middle key unlocks. */
    private fun lockedKey(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        val action = controlsKeyAction(event.keyCode, hidden = true)
        when {
            event.keyCode == KeyEvent.KEYCODE_BACK -> {
                if (!down || event.repeatCount > 0 || !model.askBeforeLeaving()) return super.dispatchKeyEvent(event)
                lockKey = event.keyCode
            }
            action is ControlsKeyAction.Run -> if (down && model.options.lockKeepsMediaKeys) {
                val steps = action.command == PlayerControlsCommand.Forward || action.command == PlayerControlsCommand.Back
                if (event.repeatCount == 0 || steps) model.run(action.command)
            }
            action == ControlsKeyAction.Pass && shortcutKeyOf(event.keyCode) == null -> return super.dispatchKeyEvent(event)
            down && event.repeatCount == 0 -> model.poke()
            down && (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) -> {
                lockKey = event.keyCode
                model.unlock()
            }
        }
        return true
    }

    /** Does what the list of the shortcuts has for the key of [event]. */
    private fun letter(event: KeyEvent): Boolean {
        val key = shortcutKeyOf(event.keyCode) ?: return false
        // A key with Ctrl, Alt or Meta is a shortcut of the application (#1377).
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false
        if (event.action != KeyEvent.ACTION_DOWN) return event.keyCode in takenKeys && takenKeys.remove(event.keyCode)
        val taken = model.key(
            key,
            shift = event.isShiftPressed,
            repeated = event.repeatCount > 0,
            openMenu = { side -> side.menu?.let { menu -> openMenu(menu, sideButtons.getValue(side).takeIf { it.isShown } ?: play) } },
            showShortcuts = { lines ->
                val popup = PopupMenu(context, play)
                lines.forEach { popup.menu.add(it).isEnabled = false }
                show(popup)
            },
        )
        if (taken) takenKeys += event.keyCode
        return taken
    }

    /** The keys that are down and did something, whose release is not for the button with the focus. */
    private val takenKeys = mutableSetOf<Int>()

    private companion object {
        const val CONTENT_COLOR = 0xFFFFFFFF.toInt()
        const val SCRIM_COLOR = 0x8C000000.toInt()
        const val MENU_COLOR = 0xF0202124.toInt()
        const val FOCUS_COLOR = 0xFF8AB4F8.toInt()
        const val MENU_GROUP = 1
        const val BUTTON_DP = 48f

        /** As high as a button, so a finger finds it (#1377). */
        const val SEEK_DP = 48f

        /** Below this width the buttons that step through the film leave their room to the others. */
        const val WIDE_DP = 480f
    }
}

/**
 * One button of the controls: an icon drawn from its outline, never mirrored, with a ring while it
 * has the keyboard or D-pad focus. A screen reader meets it as a button by its content description.
 */
internal class ControlIconButton(context: Context) : View(context) {

    var icon: List<IconLayer> = emptyList()
        set(value) {
            if (field === value) return
            field = value
            invalidate()
        }

    /** Whether the button is on, for one that is on or off, and null for one that only acts. */
    var isOn: Boolean? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
            sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        }

    private val density = resources.displayMetrics.density
    private val onPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ON_COLOR }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = FOCUS_COLOR
    }

    init {
        isClickable = true
        isFocusable = true
    }

    /** Shows or leaves out the button, with [shape] as its icon and [label] as its name. */
    fun show(visible: Boolean, shape: List<IconLayer>, label: String, enabled: Boolean = true) {
        visibility = if (visible) VISIBLE else GONE
        icon = shape
        if (contentDescription != label) contentDescription = label
        if (isEnabled != enabled) {
            isEnabled = enabled
            invalidate()
        }
    }

    override fun getAccessibilityClassName(): CharSequence = if (isOn != null) "android.widget.ToggleButton" else "android.widget.Button"

    @Suppress("DEPRECATION")
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isCheckable = isOn != null
        info.isChecked = isOn == true
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (isOn == true) canvas.drawCircle(width / 2f, height / 2f, minOf(width, height) / 2f - 2 * density, onPaint)
        if (isFocused) {
            focusPaint.strokeWidth = 2 * density
            canvas.drawCircle(width / 2f, height / 2f, minOf(width, height) / 2f - 2 * density, focusPaint)
        }
        if (icon.isEmpty()) return
        val side = (ICON_DP * density).roundToInt().coerceAtLeast(1)
        val color = if (!isEnabled) DISABLED_COLOR else if (isPressed) PRESSED_COLOR else CONTENT_COLOR
        // Whole pixel offsets keep the drawn icon sharp.
        canvas.drawBitmap(bitmaps.get(icon, side, color), ((width - side) / 2).toFloat(), ((height - side) / 2).toFloat(), null)
    }

    private companion object {
        const val ICON_DP = 24f
        const val CONTENT_COLOR = 0xFFFFFFFF.toInt()
        const val PRESSED_COLOR = 0xB3FFFFFF.toInt()
        const val DISABLED_COLOR = 0x61FFFFFF
        const val ON_COLOR = 0x3DFFFFFF
        const val FOCUS_COLOR = 0xFF8AB4F8.toInt()

        /** The drawn icons as bitmaps, shared by every button on the main thread. */
        val bitmaps = ControlIconCache { it.toAndroidBitmap() }
    }
}

/**
 * The seek bar of the controls: the played part, the buffered ranges and a thumb, drawn left to
 * right in every layout direction. A press seeks and a drag scrubs. With the focus, the left and
 * right keys move ten seconds. A screen reader meets it as a seek bar with a range in seconds.
 */
@SuppressLint("ViewConstructor")
internal class ControlsSeekBar(context: Context, private val model: PlayerControlsModel) : View(context) {

    private var shown: PlayerControlsSnapshot = model.state.value
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val thumbRadius = 7 * density
    private var pressedDown = false

    init {
        isFocusable = true
        layoutDirection = LAYOUT_DIRECTION_LTR
    }

    /** Draws [now], and tells a screen reader its name and where it stands. */
    fun show(now: PlayerControlsSnapshot, label: String) {
        val before = shown
        shown = now
        // stateDescription is API 30. Below it the name carries the value too.
        if (Build.VERSION.SDK_INT >= 30) {
            if (contentDescription != label) contentDescription = label
            if (stateDescription != now.seekBarValueText) stateDescription = now.seekBarValueText
        } else {
            val spoken = "$label, ${now.seekBarValueText}"
            if (contentDescription != spoken) contentDescription = spoken
        }
        if (
            before.fraction != now.fraction || before.buffered != now.buffered || before.scrubTarget != now.scrubTarget ||
            before.chapterMarks != now.chapterMarks || before.markerDots != now.markerDots
        ) invalidate()
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.SeekBar"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val total = shown.seekLength?.toDouble(DurationUnit.SECONDS)?.toFloat() ?: return
        val at = (total * shown.fraction).toInt().toFloat()
        @Suppress("DEPRECATION")
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, 0f, total, at)
        if (!shown.seekable) return
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> model.stepBy(PlayerControlsModel.SeekStep)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> model.stepBy(-PlayerControlsModel.SeekStep)
            android.R.id.accessibilityActionSetProgress -> {
                val total = shown.seekLength?.toDouble(DurationUnit.SECONDS)?.toFloat()
                val wanted = arguments?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, Float.NaN) ?: Float.NaN
                if (total == null || total <= 0f || !wanted.isFinite() || !shown.seekable) return false
                model.beginScrub(wanted / total)
                model.endScrub()
            }
            else -> return super.performAccessibilityAction(action, arguments)
        }
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val step = seekBarKeyStep(keyCode) ?: return super.onKeyDown(keyCode, event)
        model.stepBy(step)
        return true
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!shown.seekable) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressedDown = true
                parent?.requestDisallowInterceptTouchEvent(true)
                model.beginScrub(barFractionAt(event.x, width, thumbRadius))
            }
            MotionEvent.ACTION_MOVE -> if (pressedDown) model.moveScrub(barFractionAt(event.x, width, thumbRadius))
            MotionEvent.ACTION_UP -> {
                if (pressedDown) model.endScrub()
                pressedDown = false
            }
            MotionEvent.ACTION_CANCEL -> {
                if (pressedDown) model.cancelScrub()
                pressedDown = false
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val y = height / 2f
        val start = thumbRadius
        val span = width - 2 * thumbRadius
        if (span <= 0f) return
        fun at(part: Float) = start + part.coerceIn(0f, 1f) * span
        if (isFocused) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * density
            paint.color = FOCUS_COLOR
            val ring = thumbRadius + 3 * density
            canvas.drawRoundRect(density, y - ring, width - density, y + ring, ring, ring, paint)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 4 * density
        paint.color = TRACK_COLOR
        canvas.drawLine(at(0f), y, at(1f), y, paint)
        paint.color = BUFFERED_COLOR
        shown.buffered.forEach { canvas.drawLine(at(it.start), y, at(it.endInclusive), y, paint) }
        paint.color = CONTENT_COLOR
        canvas.drawLine(at(0f), y, at(shown.fraction), y, paint)
        paint.style = Paint.Style.FILL
        // A gap where a chapter begins, and a dot for a marker (#1619).
        paint.color = GAP_COLOR
        for (mark in readableMarks(shown.chapterMarks, 12 * density / span)) {
            canvas.drawRect(at(mark) - density, y - 3 * density, at(mark) + density, y + 3 * density, paint)
        }
        paint.color = DOT_COLOR
        shown.markerDots.forEach { canvas.drawCircle(at(it), y, 3 * density, paint) }
        paint.color = CONTENT_COLOR
        val grown = shown.scrubTarget != null || isFocused
        canvas.drawCircle(at(shown.fraction), y, if (grown) thumbRadius else thumbRadius * 0.75f, paint)
    }

    private companion object {
        const val CONTENT_COLOR = 0xFFFFFFFF.toInt()
        const val BUFFERED_COLOR = 0x80FFFFFF.toInt()
        const val TRACK_COLOR = 0x3DFFFFFF
        const val GAP_COLOR = 0xC0000000.toInt()
        const val DOT_COLOR = 0xFFFFD54F.toInt()
        const val FOCUS_COLOR = 0xFF8AB4F8.toInt()
    }
}
