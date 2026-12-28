@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kitecanvas.pixels.asBufferedImage
import io.github.yuroyami.kiteplayer.VideoSize
import java.awt.BasicStroke
import java.awt.CheckboxMenuItem
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.Menu
import java.awt.MenuItem
import java.awt.Point
import java.awt.PopupMenu
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.FocusListener
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelListener
import java.awt.geom.Arc2D
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Rectangle2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.util.Locale
import javax.accessibility.Accessible
import javax.accessibility.AccessibleAction
import javax.accessibility.AccessibleComponent
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.accessibility.AccessibleState
import javax.accessibility.AccessibleStateSet
import javax.accessibility.AccessibleValue
import javax.swing.SwingUtilities
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Draws the controls of a [KitePlayerAwtView] over one frame. It runs on the thread that paints
 * the frame, so it reads only what is safe from any thread and never waits.
 */
public fun interface AwtControlsPainter {
    /** Draws into a canvas of [width] by [height], in the canvas's own coordinates. */
    public fun paint(graphics: Graphics2D, width: Int, height: Int)
}

/**
 * A renderer of [KitePlayerAwtView] that can draw the view's controls into each frame it paints.
 *
 * Nothing a toolkit draws shows above a native canvas, and the renderer repaints the whole canvas
 * for every picture, so controls over the picture have to be part of the frame. A renderer that is
 * not one of these still plays; the view then draws its controls only while no picture is painted.
 */
public interface AwtControlsCanvas {
    /** What to draw over every frame, after the picture and the subtitles, or null for nothing. */
    public fun setControlsPainter(painter: AwtControlsPainter?)

    /** Paints the frame on screen again, because the controls changed. Called on the event thread. */
    public fun repaintControls()
}

/** The parts of the desktop controls a pointer can press. */
internal enum class AwtControl {
    Previous, Play, Next, Volume, Seek, Live, Retry, Mute, Audio, Subtitles, Quality, Speed, PictureInPicture, FullScreen,
    Chapters, PictureSize, SleepTimer, Sound, SubtitleLook, Statistics, More, Back,

    /** Go back and forward through the film, in a wide canvas (#1621). */
    StepBack, StepForward,

    /** Skips an intro or an ad, and stops the countdown to the next item. Both show without the bar too. */
    Skip, StopCountdown,

    /** The lock that opens locked controls, which only a long press does (#1552). */
    Unlock,

    /** The title of the item, which takes no press and is there for a screen reader. */
    Title;

    /** The side button this is, or null for another part. */
    val side: SideButton? get() = SideButton.entries.firstOrNull { it.name == name }
}

/** Where each part of the desktop controls goes in a canvas, in the canvas's own coordinates. */
internal class AwtControlsLayout(
    val parts: Map<AwtControl, Rectangle>,
    /** The top of the darkened strip the controls stand on. */
    val barTop: Int,
    val height: Int,
    /** Where the times start, and the baseline they stand on. */
    val timeX: Int,
    val timeBaseline: Int,
    /** The buttons the menu behind [AwtControl.More] holds, because the canvas is too narrow for them. */
    val inMore: List<SideButton> = emptyList(),
    /** The buttons of the application that have a place, by their id, the top row first. */
    val own: Map<String, Rectangle> = emptyMap(),
    /** The buttons of the application that the menu behind [AwtControl.More] holds. */
    val ownInMore: List<PlayerControlsButton> = emptyList(),
    /** The bottom of the darkened strip of the top row, or 0 while nothing stands there. */
    val topRowEnd: Int = 0,
) {
    fun hit(x: Int, y: Int): AwtControl? = parts.entries.firstOrNull { it.value.contains(x, y) }?.key

    /** The id of the application's button at a point, or null. */
    fun hitOwn(x: Int, y: Int): String? = own.entries.firstOrNull { it.value.contains(x, y) }?.key

    /** The part of the height the controls cover, which subtitles stay above. */
    val barShare: Float get() = if (height <= 0) 0f else ((height - barTop).toFloat() / height).coerceIn(0f, 1f)

    /** The fraction of the bar [control] that [x] stands for, between its inset ends. */
    fun fractionAt(control: AwtControl, x: Int): Float {
        val bar = parts[control] ?: return 0f
        val span = bar.width - 2 * THUMB_RADIUS
        if (span <= 0) return 0f
        return ((x - bar.x - THUMB_RADIUS).toFloat() / span).coerceIn(0f, 1f)
    }

    internal companion object {
        const val MARGIN = 8
        const val BUTTON = 36
        const val ICON = 20
        const val SEEK_HEIGHT = 24
        const val THUMB_RADIUS = 6
        const val VOLUME_WIDTH = 96
        const val RETRY_WIDTH = 120

        /** Below this width the volume shows as its button alone. */
        const val WIDE = 480

        /** Wide enough for the times at the size [AwtPlayerControls] writes them. */
        private const val LETTER_WIDTH = 8

        /**
         * One row of buttons along the bottom, the seek bar above it. Play, previous and next, the
         * volume and the times stand on the left, and the menus, picture in picture and full
         * screen on the right. A narrow canvas has no volume bar and its times beside the seek bar.
         * A part with nothing to do is left out, and one with no place goes behind [AwtControl.More].
         * An item that failed has its button to try again in the middle.
         */
        fun of(width: Int, height: Int, shown: PlayerControlsSnapshot, skipAtStart: Boolean = false): AwtControlsLayout {
            val parts = LinkedHashMap<AwtControl, Rectangle>()
            if (shown.locked) {
                if (shown.errorText != null) {
                    parts[AwtControl.Retry] = Rectangle((width - RETRY_WIDTH) / 2, height / 2 - BUTTON, RETRY_WIDTH, BUTTON)
                }
                val textWidth = (shown.lockText?.length ?: 0) * LETTER_WIDTH + MARGIN
                parts[AwtControl.Unlock] = Rectangle(MARGIN, (height - BUTTON) / 2, BUTTON + textWidth, BUTTON)
                return AwtControlsLayout(parts, height, height, MARGIN, height)
            }
            if (shown.errorText != null) {
                parts[AwtControl.Retry] = Rectangle((width - RETRY_WIDTH) / 2, height / 2 - BUTTON, RETRY_WIDTH, BUTTON)
            }
            val rowTop = height - MARGIN - BUTTON
            val wide = width >= WIDE
            var left = MARGIN
            fun onLeft(control: AwtControl, partWidth: Int = BUTTON) {
                parts[control] = Rectangle(left, rowTop, partWidth, BUTTON)
                left += partWidth
            }
            if (shown.hasQueue) onLeft(AwtControl.Previous)
            val steps = wide && shown.stepLength != null
            if (steps) onLeft(AwtControl.StepBack)
            onLeft(AwtControl.Play)
            if (steps) onLeft(AwtControl.StepForward)
            if (shown.hasQueue) onLeft(AwtControl.Next)
            val sideButtons = shown.sideButtons()
            if (wide && SideButton.Mute in sideButtons) {
                onLeft(AwtControl.Mute)
                onLeft(AwtControl.Volume, VOLUME_WIDTH)
            }

            val timesWidth = shown.timesText.length * LETTER_WIDTH + MARGIN
            val besideSeek = !wide && shown.seekable
            val timeX = if (besideSeek) width - MARGIN - timesWidth else left + MARGIN
            var top = rowTop
            if (shown.seekable) {
                top -= SEEK_HEIGHT
                val end = if (besideSeek) timeX - MARGIN else width - MARGIN
                parts[AwtControl.Seek] = Rectangle(MARGIN, top, (end - MARGIN).coerceAtLeast(0), SEEK_HEIGHT)
            }
            // The time of a live stream is the button that goes back to its edge.
            val timeTop = if (besideSeek) top else rowTop
            if (shown.behindLive != null) {
                parts[AwtControl.Live] = Rectangle(timeX, timeTop, timesWidth, if (besideSeek) SEEK_HEIGHT else BUTTON)
            }

            val start = left + if (wide) MARGIN + timesWidth else 0
            val wanted = sideButtons.filterNot { wide && it == SideButton.Mute }
            val titled = shown.showsTitleAt(height.toFloat())
            val topRoom = width - 2 * MARGIN - (if (shown.canGoBack) BUTTON else 0) - if (titled) TITLE_LEAST_WIDTH.toInt() else 0
            val places = shown.places((width - MARGIN - start).toFloat(), topRoom.toFloat(), BUTTON.toFloat(), wanted)
            val row = places.side
            val own = LinkedHashMap<String, Rectangle>()
            places.top.forEachIndexed { at, button ->
                own[shown.buttons[button].id] = Rectangle(width - MARGIN - (places.top.size - at) * BUTTON, MARGIN, BUTTON, BUTTON)
            }
            if (shown.canGoBack) parts[AwtControl.Back] = Rectangle(MARGIN, MARGIN, BUTTON, BUTTON)
            if (titled) {
                val from = MARGIN + (if (shown.canGoBack) BUTTON else 0) + MARGIN
                parts[AwtControl.Title] = Rectangle(from, MARGIN, (width - MARGIN - places.top.size * BUTTON - MARGIN - from).coerceAtLeast(0), BUTTON)
            }
            val hasTopRow = places.top.isNotEmpty() || shown.canGoBack || titled
            val onRight = row.shown.map { AwtControl.valueOf(it.name) } + listOfNotNull(AwtControl.More.takeIf { places.hasMore })
            var x = width - MARGIN - (places.bottom.size + onRight.size) * BUTTON
            for (button in places.bottom) {
                own[shown.buttons[button].id] = Rectangle(x, rowTop, BUTTON, BUTTON)
                x += BUTTON
            }
            for (control in onRight) {
                parts[control] = Rectangle(x, rowTop, BUTTON, BUTTON)
                x += BUTTON
            }
            val skips = listOfNotNull(shown.skipText?.let { AwtControl.Skip to it }, shown.skipStopText?.let { AwtControl.StopCountdown to it })
            val skipY = ((if (shown.visible) top - MARGIN else height) - MARGIN - BUTTON).coerceAtLeast(0)
            var skipX = if (skipAtStart) MARGIN else width - MARGIN - skips.sumOf { (_, text) -> text.length * LETTER_WIDTH + 3 * MARGIN } + MARGIN
            for ((control, text) in skips) {
                val textWidth = text.length * LETTER_WIDTH + 2 * MARGIN
                parts[control] = Rectangle(skipX, skipY, textWidth, BUTTON)
                skipX += textWidth + MARGIN
            }
            val baseline = timeTop + (if (besideSeek) SEEK_HEIGHT else BUTTON) / 2 + 5
            return AwtControlsLayout(
                parts, top - MARGIN, height, timeX, baseline, row.inMore,
                own, places.inMore.map(shown.buttons::get), if (!hasTopRow) 0 else BUTTON + 2 * MARGIN,
            )
        }
    }
}

/**
 * The default controls of a [KitePlayerAwtView]: it draws [model] with Java2D and turns the mouse
 * and the keys of [view] into the model's actions. [repaint] asks for the frame to be painted
 * again. Every member except [paint] belongs to the event thread.
 */
internal class AwtPlayerControls(
    private val view: Component,
    val model: PlayerControlsModel,
    scope: CoroutineScope,
    private val repaint: () -> Unit,
) : AwtControlsPainter {

    /** What [paint] draws. Written on the event thread and read on the painting thread. */
    @Volatile
    private var shown: PlayerControlsSnapshot = model.state.value

    /** False while the picture shows somewhere else, such as a floating window, so nothing is drawn. */
    @Volatile
    var paintsHere: Boolean = true

    /** Opens a menu at a point of the view. A test replaces it, because a headless JVM has no menus. */
    var openMenu: (PlayerControlsMenu, x: Int, y: Int) -> Unit = ::showMenu

    /** Opens the menu of the buttons with no place. A test replaces it too. */
    var openMore: (List<SideButton>, x: Int, y: Int) -> Unit = ::showMore

    /** Shows the list of the keys. A test replaces it too. */
    var openShortcuts: (List<String>) -> Unit = ::showShortcuts

    /** Shows the panel that is open, or takes it away for null. A test replaces it too. */
    var showPanel: (PlayerControlsSnapshot?) -> Unit = ::showWindow

    private var panelWindow: AwtPanelWindow? = null
    private var pressed: AwtControl? = null
    private var pressedOwn: String? = null
    private var pressedOnPicture = false
    private var popup: PopupMenu? = null
    private var turning: Job? = null

    private val mouse = object : MouseAdapter() {
        // Only the left button presses, so a context menu of the application does not pause the film (#1377).
        override fun mousePressed(event: MouseEvent) {
            if (event.button == MouseEvent.BUTTON1) press(event.x, event.y)
        }
        override fun mouseDragged(event: MouseEvent) = drag(event.x)
        override fun mouseReleased(event: MouseEvent) {
            if (event.button == MouseEvent.BUTTON1) release(event.x, event.y)
        }
        override fun mouseMoved(event: MouseEvent) {
            // A pointer that moves shows the controls and keeps the ones it is aiming at (#1496). At most four
            // times a second: each poke builds a snapshot and restarts the hide timer, and a mouse
            // reports a move for every pixel it crosses (#942).
            if (movePokes.due(System.nanoTime())) model.poke()
        }
    }

    /** Where the view's own pointer waits while it is hidden, and null while it shows. */
    private var shownCursor: Cursor? = null

    private val wheel = MouseWheelListener { event ->
        val bar = layout().parts[AwtControl.Seek]
        val overSeekBar = shown.visible && bar != null && bar.contains(event.x, event.y)
        // A listener keeps the wheel from the window around the view, which gets what is not used here (#1699).
        if (model.wheel(-event.preciseWheelRotation.toFloat(), overSeekBar)) event.consume()
        else view.parent?.let { it.dispatchEvent(SwingUtilities.convertMouseEvent(view, event, it)) }
    }

    private fun showPointer(shows: Boolean) {
        if (shows == (shownCursor == null)) return
        if (shows) {
            view.cursor = shownCursor
            shownCursor = null
        } else {
            shownCursor = view.cursor
            view.cursor = HiddenCursor
        }
    }

    private val movePokes = MovePokes()
    private val heldKeys = HeldKeys()

    private val keys = object : KeyAdapter() {
        override fun keyPressed(event: KeyEvent) {
            // A key with Ctrl, Alt or Cmd is a shortcut of the application (#1377).
            if (event.isControlDown || event.isAltDown || event.isMetaDown) return
            if (key(event.keyCode, repeated = heldKeys.pressed(event.keyCode, event.`when`), shift = event.isShiftDown)) event.consume()
        }

        override fun keyReleased(event: KeyEvent) = heldKeys.released(event.keyCode, event.`when`)
    }

    private val watch: Job = scope.launch {
        model.state.collect { next ->
            val before = shown
            shown = next
            model.barShare = layout().barShare
            if (view.width > 0 && view.height > 0) {
                val scale = view.graphicsConfiguration?.defaultTransform
                model.viewSize = VideoSize((view.width * (scale?.scaleX ?: 1.0)).toInt(), (view.height * (scale?.scaleY ?: 1.0)).toInt())
            }
            showPointer(!next.hidesPointer || !paintsHere)
            if (before.note != next.note || before.visible || next.visible || before.loading || next.loading || before.errorText != next.errorText) repaint()
            if (next.loading && !before.loading) turnLoadingMark(scope)
            if (next.panel != null || before.panel != null) showPanel(next.takeIf { it.panel != null })
        }
    }

    /** Paints the turning mark ten times a second for as long as the player waits. */
    private fun turnLoadingMark(scope: CoroutineScope) {
        turning?.cancel()
        turning = scope.launch {
            while (shown.loading) {
                delay(100)
                repaint()
            }
        }
    }

    init {
        if (!GraphicsEnvironment.isHeadless()) {
            // Another program can hold the clipboard, which throws, and then nothing is copied.
            model.copyText = { text -> runCatching { view.toolkit.systemClipboard.setContents(StringSelection(text), null) } }
        }
        view.addMouseListener(mouse)
        view.addMouseMotionListener(mouse)
        view.addMouseWheelListener(wheel)
        view.addKeyListener(keys)
        view.isFocusable = true
    }

    /** Takes the listeners off the view and stops the model. */
    fun close() {
        watch.cancel()
        turning?.cancel()
        view.removeMouseListener(mouse)
        view.removeMouseMotionListener(mouse)
        view.removeMouseWheelListener(wheel)
        showPointer(true)
        view.removeKeyListener(keys)
        popup?.let(view::remove)
        popup = null
        showPanel(null)
        model.close()
    }

    fun layout(): AwtControlsLayout = AwtControlsLayout.of(view.width, view.height, shown, skipAtStart)

    /** What a screen reader calls [control]. */
    fun name(control: AwtControl): String {
        val words = model.strings
        return when (control) {
            AwtControl.Previous -> words.previous
            AwtControl.Play -> if (shown.showsPlay) words.play else words.pause
            AwtControl.Next -> words.next
            AwtControl.StepBack -> shown.stepLength?.let { stepText(-it, words) }.orEmpty()
            AwtControl.StepForward -> shown.stepLength?.let { stepText(it, words) }.orEmpty()
            AwtControl.Volume -> words.volume
            AwtControl.Seek -> words.seekBar
            AwtControl.Live -> words.live
            // Without a button the place still tells a screen reader what went wrong.
            AwtControl.Retry -> if (shown.canRetry) words.retry else shown.errorText.orEmpty()
            AwtControl.More -> words.more
            AwtControl.Back -> words.back
            AwtControl.Unlock -> words.unlock
            AwtControl.Skip -> shown.skipText.orEmpty()
            AwtControl.StopCountdown -> shown.skipStopText.orEmpty()
            AwtControl.Title -> listOfNotNull(shown.title, shown.subtitle).joinToString(", ")
            else -> control.side?.label(shown, words).orEmpty()
        }
    }

    /** What a screen reader says [control] stands at, for the two bars. */
    fun valueText(control: AwtControl): String? = when (control) {
        AwtControl.Seek -> shown.seekBarValueText
        AwtControl.Volume -> shown.volumeText
        AwtControl.Live -> shown.positionText
        AwtControl.Retry -> shown.errorText?.takeIf { shown.canRetry }
        else -> null
    }

    /** The bar's value from 0 to 1, for the two bars. */
    fun value(control: AwtControl): Float? = when (control) {
        AwtControl.Seek -> shown.fraction
        AwtControl.Volume -> shown.volumeLevel
        else -> null
    }

    /** How many units a screen reader counts the bar in: seconds of the seek bar, and tenths of the volume. */
    fun units(control: AwtControl): Int =
        if (control == AwtControl.Seek) (shown.seekLength?.inWholeSeconds?.toInt() ?: 0).coerceAtLeast(1) else 10

    /** Moves a bar one step, as an arrow key does. */
    fun step(control: AwtControl, forward: Boolean) {
        when (control) {
            AwtControl.Seek -> model.stepBy(if (forward) PlayerControlsModel.SeekStep else -PlayerControlsModel.SeekStep)
            AwtControl.Volume -> model.setVolumeLevel(shown.volumeLevel + if (forward) PlayerControlsModel.VOLUME_STEP else -PlayerControlsModel.VOLUME_STEP)
            else -> Unit
        }
    }

    fun enabled(control: AwtControl): Boolean = enabled(control, shown)

    /** The parts a screen reader can reach now, in reading order: while the controls are hidden only the button to try again. */
    fun reachable(): List<AwtControl> {
        return layout().parts.entries.filter { takesPresses(it.key) }.sortedWith(compareBy({ it.value.y }, { it.value.x })).map { it.key }
    }

    /** The ids of the application's buttons that a screen reader can reach now, the top row first. */
    fun reachableOwn(): List<String> = if (shown.visible) layout().own.keys.toList() else emptyList()

    /** The application's button [id] as it is now, or null once it is gone. */
    fun ownButton(id: String): PlayerControlsButton? = shown.buttons.firstOrNull { it.id == id }

    /** Hidden controls take no press; the button of a failed item and those that skip something always show. */
    private fun takesPresses(control: AwtControl): Boolean =
        shown.visible || control == AwtControl.Retry || control == AwtControl.Skip || control == AwtControl.StopCountdown ||
            control == AwtControl.Unlock

    /** Does what a press and a release on [control] do. Also what a screen reader's action does. */
    fun activate(control: AwtControl) {
        if (!enabled(control)) return
        val at = layout().parts.let { it[control] ?: it[AwtControl.More] }
        when (control) {
            AwtControl.Previous -> model.previous()
            AwtControl.Play -> model.togglePlay()
            AwtControl.Next -> model.next()
            AwtControl.StepBack -> shown.stepLength?.let { model.stepBy(-it) }
            AwtControl.StepForward -> shown.stepLength?.let(model::stepBy)
            AwtControl.Live -> model.goLive()
            AwtControl.Retry -> model.retry()
            AwtControl.More -> {
                model.poke()
                openMore(layout().inMore, at?.x ?: 0, at?.y ?: 0)
            }
            AwtControl.Back -> model.goBack()
            AwtControl.Unlock -> model.unlock()
            AwtControl.Skip -> model.skip()
            AwtControl.StopCountdown -> model.stopCountdown()
            AwtControl.Seek, AwtControl.Volume, AwtControl.Title -> Unit
            else -> control.side?.let { side -> side.menu?.let { open(it, at) } ?: side.act(model) }
        }
    }

    /** Sets a bar to [fraction] of its length, as a screen reader's value change does. */
    fun setValue(control: AwtControl, fraction: Float) {
        when (control) {
            AwtControl.Seek -> {
                model.beginScrub(fraction)
                model.endScrub()
            }
            AwtControl.Volume -> model.setVolumeLevel(fraction)
            else -> Unit
        }
    }

    private fun open(menu: PlayerControlsMenu, at: Rectangle?) {
        model.poke()
        openMenu(menu, at?.x ?: 0, at?.y ?: 0)
    }

    private fun showMenu(menu: PlayerControlsMenu, x: Int, y: Int) {
        if (GraphicsEnvironment.isHeadless()) return
        val choices = PopupMenu(menuName(menu))
        addChoices(choices, menu)
        show(choices, x, y)
    }

    /** The menu of the buttons with no place: a menu inside it for each one that opens a menu. */
    private fun showMore(buttons: List<SideButton>, x: Int, y: Int) {
        if (GraphicsEnvironment.isHeadless()) return
        val choices = PopupMenu(model.strings.more)
        for (button in buttons) {
            val menu = button.menu
            val label = button.label(shown, model.strings)
            choices.add(if (menu != null) Menu(label).also { addChoices(it, menu) } else MenuItem(label).apply { addActionListener { button.act(model) } })
        }
        for (button in layout().ownInMore) {
            val isOn = button.isOn
            val item = if (isOn != null) {
                CheckboxMenuItem(button.name, isOn).apply { addItemListener { model.press(button) } }
            } else {
                MenuItem(button.name).apply { addActionListener { model.press(button) } }
            }
            choices.add(item.apply { isEnabled = button.isEnabled })
        }
        show(choices, x, y)
    }

    private fun menuName(menu: PlayerControlsMenu) = name(AwtControl.valueOf(menu.name))

    private fun addChoices(into: Menu, menu: PlayerControlsMenu) {
        for (option in shown.options(menu)) {
            into.add(CheckboxMenuItem(option.label, option.selected).apply { addItemListener { model.select(menu, option) } })
        }
    }

    private fun showWindow(now: PlayerControlsSnapshot?) {
        if (now == null) {
            panelWindow?.close()
            panelWindow = null
        } else if (!GraphicsEnvironment.isHeadless() && view.isShowing) {
            (panelWindow ?: AwtPanelWindow(view, model).also { panelWindow = it }).show(now)
        }
    }

    private fun show(choices: PopupMenu, x: Int, y: Int) {
        popup?.let(view::remove)
        popup = choices
        view.add(choices)
        choices.show(view, x, y)
    }

    fun press(x: Int, y: Int) {
        view.requestFocusInWindow()
        val layout = layout()
        if (shown.locked) {
            // The lock takes a press only once it shows, and the first press anywhere shows it.
            pressed = AwtControl.Unlock
            if (shown.lockText != null && layout.hit(x, y) == AwtControl.Unlock) model.holdLock(true) else model.poke()
            return
        }
        pressedOwn = layout.hitOwn(x, y)?.takeIf { shown.visible }
        // In a very low player the top row lies over the seek bar, and one press goes to one of them.
        val hit = if (pressedOwn != null) null else layout.hit(x, y)?.takeIf(::takesPresses)
        pressed = hit
        val onBar = shown.visible && (y >= layout.barTop || y < layout.topRowEnd)
        pressedOnPicture = hit == null && pressedOwn == null && !onBar
        when (hit) {
            AwtControl.Seek -> model.beginScrub(layout.fractionAt(AwtControl.Seek, x))
            AwtControl.Volume -> model.setVolumeLevel(layout.fractionAt(AwtControl.Volume, x))
            // These work without the controls and leave them hidden.
            AwtControl.Skip, AwtControl.StopCountdown -> Unit
            null -> if (!pressedOnPicture) model.poke()
            else -> model.poke()
        }
    }

    fun drag(x: Int) {
        when (pressed) {
            AwtControl.Seek -> model.moveScrub(layout().fractionAt(AwtControl.Seek, x))
            AwtControl.Volume -> model.setVolumeLevel(layout().fractionAt(AwtControl.Volume, x))
            else -> Unit
        }
    }

    fun release(x: Int, y: Int) {
        val was = pressed
        val own = pressedOwn
        pressed = null
        pressedOwn = null
        when {
            was == AwtControl.Unlock -> if (shown.locked) model.holdLock(false)
            own != null -> if (layout().hitOwn(x, y) == own) model.press(own)
            was == AwtControl.Seek -> model.endScrub()
            was == AwtControl.Volume -> model.poke()
            was != null -> if (layout().hit(x, y) == was) activate(was)
            // A click on the picture shows or hides the controls, as a tap does on a phone.
            pressedOnPicture -> model.toggleVisible()
        }
        pressedOnPicture = false
    }

    /**
     * Handles one key press, and answers true when the key was used. A key held down moves the seek
     * bar and the volume on, and does nothing more to what it switches.
     */
    fun key(code: Int, repeated: Boolean = false, shift: Boolean = false): Boolean {
        if (shown.locked) {
            // The keyboard's long press on the lock.
            if (repeated && (code == KeyEvent.VK_ENTER || code == KeyEvent.VK_SPACE)) model.unlock() else if (!repeated) model.poke()
            return true
        }
        if (code !in StepKeys) return letter(code, repeated, shift)
        // The first arrow while the controls are hidden only shows them.
        if (model.wake()) return true
        when (code) {
            KeyEvent.VK_LEFT -> model.stepBy(-PlayerControlsModel.SeekStep)
            KeyEvent.VK_RIGHT -> model.stepBy(PlayerControlsModel.SeekStep)
            KeyEvent.VK_UP -> model.setVolumeLevel(shown.volumeLevel + PlayerControlsModel.VOLUME_STEP)
            else -> model.setVolumeLevel(shown.volumeLevel - PlayerControlsModel.VOLUME_STEP)
        }
        return true
    }

    private fun letter(code: Int, repeated: Boolean, shift: Boolean): Boolean {
        if (code == KeyEvent.VK_ENTER) {
            if (repeated) return false
            if (shown.skipText != null) model.skip() else return model.wake()
            return true
        }
        return model.key(keyOf(code) ?: return false, shift, repeated, openMenu = { activate(AwtControl.valueOf(it.name)) }, showShortcuts = { openShortcuts(it) })
    }

    /** Lists the keys in a menu that no entry of can be pressed. */
    private fun showShortcuts(lines: List<String>) {
        if (GraphicsEnvironment.isHeadless()) return
        val list = PopupMenu(model.strings.shortcuts)
        lines.forEach { list.add(MenuItem(it).apply { isEnabled = false }) }
        show(list, AwtControlsLayout.MARGIN, AwtControlsLayout.MARGIN)
    }

    override fun paint(graphics: Graphics2D, width: Int, height: Int) {
        val now = shown
        if (!paintsHere || width <= 0 || height <= 0 || (!now.visible && !now.loading && now.errorText == null && now.skipText == null && now.lockText == null && now.note == null)) return
        val layout = AwtControlsLayout.of(width, height, now, skipAtStart)
        val g = graphics
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
        g.font = TextFont
        if (now.loading) paintLoading(g, width, height)
        now.note?.let { paintNote(g, it, width, layout.topRowEnd) }
        now.errorText?.let { paintError(g, it, layout.parts.getValue(AwtControl.Retry), width, now.canRetry) }
        if (!now.visible) {
            paintSkips(g, layout, now)
            now.lockText?.let { paintLock(g, layout.parts.getValue(AwtControl.Unlock), it) }
            return
        }
        g.color = Scrim
        g.fillRect(0, layout.barTop, width, height - layout.barTop)
        if (layout.topRowEnd > 0) g.fillRect(0, 0, width, layout.topRowEnd)
        for (button in now.buttons) {
            val at = layout.own[button.id] ?: continue
            if (button.isOn == true) {
                g.color = Track
                g.fill(Ellipse2D.Float(at.x + 2f, at.y + 2f, at.width - 4f, at.height - 4f))
            }
            paintIcon(g, button.icon.layers, at, if (button.isEnabled) Content else Disabled)
        }

        for ((control, at) in layout.parts) {
            when (control) {
                AwtControl.Seek -> {
                    paintBar(g, at, now.fraction, now.buffered, Content, thumb = if (now.scrubTarget != null) 1f else 0.75f)
                    paintMarks(g, at, now)
                }
                AwtControl.Volume -> paintBar(g, at, now.volumeLevel, emptyList(), if (now.muted) Disabled else Content, thumb = 0.75f)
                AwtControl.Retry, AwtControl.Live, AwtControl.Skip, AwtControl.StopCountdown, AwtControl.Unlock -> Unit
                AwtControl.Title -> paintTitle(g, at, now)
                else -> paintIcon(g, iconOf(control, now), at, if (enabled(control, now)) Content else Disabled)
            }
        }

        g.color = Content
        val timesEnd = layout.timeX + g.fontMetrics.stringWidth(now.timesText)
        val free = (layout.parts.values + layout.own.values).none { it.y <= layout.timeBaseline && it.y + it.height > layout.timeBaseline && it.x > layout.timeX && it.x < timesEnd }
        if (free && timesEnd <= width) g.drawString(now.timesText, layout.timeX, layout.timeBaseline)

        paintSkips(g, layout, now)
        val target = now.scrubText?.let { time -> now.chapterText?.let { "$time  $it" } ?: time }
        val bar = layout.parts[AwtControl.Seek]
        if (target != null && bar != null) paintScrubTarget(g, target, bar, now.fraction, width)
    }

    private fun enabled(control: AwtControl, now: PlayerControlsSnapshot): Boolean = when (control) {
        AwtControl.Previous -> now.canGoPrevious
        AwtControl.Next -> now.canGoNext
        AwtControl.Retry -> now.canRetry
        else -> true
    }

    /** The title and its second line, each cut with dots where it is too long. */
    private fun paintTitle(g: Graphics2D, at: Rectangle, now: PlayerControlsSnapshot) {
        val lines = listOfNotNull(now.title, now.subtitle)
        val metrics = g.fontMetrics
        var y = at.y + (at.height - lines.size * metrics.height) / 2 + metrics.ascent
        g.color = Content
        for (line in lines) {
            g.drawString(cut(line, at.width, metrics::stringWidth), at.x, y)
            y += metrics.height
        }
    }

    /** An open ring that turns once a second. */
    private fun paintLoading(g: Graphics2D, width: Int, height: Int) {
        val turned = System.nanoTime() / 1_000_000 % 1000 * 0.36f
        g.stroke = BasicStroke(3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.color = Content
        g.draw(Arc2D.Float(width / 2f - 18, height / 2f - 18, 36f, 36f, -turned, 270f, Arc2D.OPEN))
    }

    /** What went wrong, above the button that tries again where that can help. */
    private fun paintError(g: Graphics2D, text: String, button: Rectangle, width: Int, canRetry: Boolean) {
        val metrics = g.fontMetrics
        if (canRetry) paintTextButton(g, button, model.strings.retry)
        g.color = Content
        g.drawString(text, ((width - metrics.stringWidth(text)) / 2).coerceAtLeast(0), button.y - 12)
    }

    /** The button that skips something, and the one that stays, which show without the bar too (#1620). */
    private fun paintSkips(g: Graphics2D, layout: AwtControlsLayout, now: PlayerControlsSnapshot) {
        now.skipText?.let { paintTextButton(g, layout.parts.getValue(AwtControl.Skip), it) }
        now.skipStopText?.let { paintTextButton(g, layout.parts.getValue(AwtControl.StopCountdown), it) }
    }

    /** The line that shows for a moment, with a bar under it for the volume (#1699). */
    private fun paintNote(g: Graphics2D, note: PlayerControlsNote, width: Int, top: Int) {
        val boxWidth = maxOf(g.fontMetrics.stringWidth(note.text) + 3 * AwtControlsLayout.MARGIN, 120)
        val box = Rectangle((width - boxWidth) / 2, top + 2 * AwtControlsLayout.MARGIN, boxWidth, AwtControlsLayout.BUTTON)
        paintTextButton(g, box, note.text)
        val level = note.level ?: return
        val full = boxWidth - 2 * AwtControlsLayout.MARGIN
        g.fillRect(box.x + AwtControlsLayout.MARGIN, box.y + box.height - 6, (full * level).toInt(), 3)
        note.mark?.let { g.fillRect(box.x + AwtControlsLayout.MARGIN + (full * it).toInt(), box.y + box.height - 8, 1, 7) }
    }

    private fun paintLock(g: Graphics2D, at: Rectangle, text: String) {
        paintTextButton(g, at, "")
        paintIcon(g, ControlIconShapes.Lock, Rectangle(at.x, at.y, AwtControlsLayout.BUTTON, at.height), Content)
        g.color = Content
        g.drawString(text, at.x + AwtControlsLayout.BUTTON, at.centerY.toInt() + 5)
    }

    private val skipAtStart: Boolean get() = model.options.skipPlace == PlayerControlsSkipPlace.Start

    private fun paintTextButton(g: Graphics2D, button: Rectangle, label: String) {
        val metrics = g.fontMetrics
        g.color = MenuColor
        g.fill(RoundRectangle2D.Float(button.x.toFloat(), button.y.toFloat(), button.width.toFloat(), button.height.toFloat(), 8f, 8f))
        g.color = Content
        g.drawString(label, button.x + (button.width - metrics.stringWidth(label)) / 2, button.centerY.toInt() + 5)
    }

    private fun paintBar(
        g: Graphics2D,
        at: Rectangle,
        fraction: Float,
        buffered: List<ClosedFloatingPointRange<Float>>,
        fill: Color,
        thumb: Float,
    ) {
        val radius = AwtControlsLayout.THUMB_RADIUS.toFloat()
        val y = at.y + at.height / 2f
        val start = at.x + radius
        val span = at.width - 2 * radius
        if (span <= 0f) return
        g.stroke = BasicStroke(4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.color = Track
        g.draw(Line2D.Float(start, y, start + span, y))
        g.color = Buffered
        buffered.forEach { g.draw(Line2D.Float(start + it.start * span, y, start + it.endInclusive * span, y)) }
        g.color = fill
        val x = start + fraction.coerceIn(0f, 1f) * span
        g.draw(Line2D.Float(start, y, x, y))
        val r = radius * thumb
        g.fill(Ellipse2D.Float(x - r, y - r, 2 * r, 2 * r))
    }

    private fun paintIcon(g: Graphics2D, icon: List<IconLayer>, at: Rectangle, color: Color) {
        if (icon.isEmpty()) return
        val size = AwtControlsLayout.ICON
        // The icon is drawn at the device pixels of a scaled screen, so it stays sharp there.
        val scale = g.transform.scaleX.coerceAtLeast(1.0)
        val image = IconImages.get(icon, (size * scale).roundToInt(), color.rgb)
        g.drawImage(image, at.x + (at.width - size) / 2, at.y + (at.height - size) / 2, size, size, null)
    }

    /** A gap where a chapter begins, and a dot for a marker (#1619). */
    private fun paintMarks(g: Graphics2D, at: Rectangle, now: PlayerControlsSnapshot) {
        val span = at.width - 2 * AwtControlsLayout.THUMB_RADIUS
        if (span <= 0) return
        val y = at.y + at.height / 2f
        fun x(part: Float) = at.x + AwtControlsLayout.THUMB_RADIUS + part * span
        val thumb = x(now.fraction)
        g.color = Gap
        for (mark in readableMarks(now.chapterMarks, 12f / span)) {
            if (abs(x(mark) - thumb) > AwtControlsLayout.THUMB_RADIUS) g.fill(Rectangle2D.Float(x(mark) - 1, y - 3, 2f, 6f))
        }
        g.color = Dot
        now.markerDots.forEach { g.fill(Ellipse2D.Float(x(it) - 3, y - 3, 6f, 6f)) }
    }

    /** The scrub's target time in a small box above the thumb, kept inside the canvas. */
    private fun paintScrubTarget(g: Graphics2D, text: String, bar: Rectangle, fraction: Float, width: Int) {
        val metrics = g.fontMetrics
        val boxWidth = metrics.stringWidth(text) + 16
        val boxHeight = metrics.height + 8
        val radius = AwtControlsLayout.THUMB_RADIUS
        val centre = bar.x + radius + fraction * (bar.width - 2 * radius)
        val x = (centre - boxWidth / 2f).toInt().coerceIn(0, (width - boxWidth).coerceAtLeast(0))
        val y = bar.y - boxHeight - 4
        g.color = MenuColor
        g.fill(RoundRectangle2D.Float(x.toFloat(), y.toFloat(), boxWidth.toFloat(), boxHeight.toFloat(), 8f, 8f))
        g.color = Content
        g.drawString(text, x + 8, y + 4 + metrics.ascent)
    }

    private companion object {
        val Content: Color = Color.WHITE
        val Disabled = Color(255, 255, 255, 97)
        val Buffered = Color(255, 255, 255, 128)
        val Track = Color(255, 255, 255, 61)
        val Gap = Color(0, 0, 0, 192)
        val Dot = Color(0xFF, 0xD5, 0x4F)
        val Scrim = Color(0, 0, 0, 140)
        val MenuColor = Color(0x20, 0x21, 0x24, 0xF0)
        val TextFont = Font(Font.SANS_SERIF, Font.PLAIN, 13)
        /** The drawn icons as images, shared by every control on the event thread. */
        val IconImages = ControlIconCache { it.asBufferedImage() }
        /** The keys that keep on moving something while they are held down. */
        val StepKeys = setOf(KeyEvent.VK_LEFT, KeyEvent.VK_RIGHT, KeyEvent.VK_UP, KeyEvent.VK_DOWN)

        /** The key of the shortcuts that [code] is, or null. */
        fun keyOf(code: Int): PlayerControlsKey? = when (code) {
            in KeyEvent.VK_A..KeyEvent.VK_Z -> PlayerControlsKey.entries[code - KeyEvent.VK_A]
            in KeyEvent.VK_0..KeyEvent.VK_9 -> PlayerControlsKey.entries[PlayerControlsKey.Digit0.ordinal + code - KeyEvent.VK_0]
            in KeyEvent.VK_NUMPAD0..KeyEvent.VK_NUMPAD9 -> PlayerControlsKey.entries[PlayerControlsKey.Digit0.ordinal + code - KeyEvent.VK_NUMPAD0]
            KeyEvent.VK_SPACE -> PlayerControlsKey.Space
            KeyEvent.VK_PAGE_UP -> PlayerControlsKey.PageUp
            KeyEvent.VK_PAGE_DOWN -> PlayerControlsKey.PageDown
            KeyEvent.VK_HOME -> PlayerControlsKey.Home
            KeyEvent.VK_END -> PlayerControlsKey.End
            KeyEvent.VK_COMMA -> PlayerControlsKey.Comma
            KeyEvent.VK_PERIOD -> PlayerControlsKey.Period
            else -> null
        }

        fun iconOf(control: AwtControl, now: PlayerControlsSnapshot): List<IconLayer> = when (control) {
            AwtControl.Previous -> ControlIconShapes.Previous
            AwtControl.Play -> if (now.showsPlay) ControlIconShapes.Play else ControlIconShapes.Pause
            AwtControl.Next -> ControlIconShapes.Next
            AwtControl.StepBack -> ControlIconShapes.StepBack
            AwtControl.StepForward -> ControlIconShapes.StepForward
            AwtControl.More -> ControlIconShapes.More
            AwtControl.Back -> ControlIconShapes.Back
            AwtControl.Unlock -> ControlIconShapes.Lock
            else -> control.side?.icon(now) ?: emptyList()
        }
    }
}

/**
 * One part of the controls as a screen reader meets it: a button it can press, or a bar whose value
 * it can read and set. The parts are painted, not components, so the view lists these as its
 * accessible children.
 */
internal class AccessibleControl(
    private val controls: AwtPlayerControls,
    view: Component,
    val control: AwtControl,
) : AccessiblePart(view), AccessibleAction, AccessibleValue {

    private val isBar: Boolean get() = control == AwtControl.Seek || control == AwtControl.Volume
    override fun place(): Rectangle = controls.layout().parts[control] ?: Rectangle()

    override fun getAccessibleName(): String = controls.name(control)
    override fun getAccessibleDescription(): String? = controls.valueText(control)
    override fun getAccessibleRole(): AccessibleRole = when {
        isBar -> AccessibleRole.SLIDER
        control == AwtControl.Title -> AccessibleRole.LABEL
        else -> AccessibleRole.PUSH_BUTTON
    }
    override fun getAccessibleIndexInParent(): Int = controls.reachable().indexOf(control)
    override fun getAccessibleAction(): AccessibleAction = this
    override fun getAccessibleValue(): AccessibleValue? = if (isBar) this else null

    override fun getAccessibleStateSet(): AccessibleStateSet = AccessibleStateSet().apply {
        if (controls.enabled(control)) add(AccessibleState.ENABLED)
        if (control in controls.reachable()) {
            add(AccessibleState.VISIBLE)
            if (view.isShowing) add(AccessibleState.SHOWING)
        }
    }

    // A bar has two actions, as JSlider has, because VoiceOver steps a value only through them (#1499).
    override fun getAccessibleActionCount(): Int = if (isBar) 2 else if (control == AwtControl.Title) 0 else 1
    override fun getAccessibleActionDescription(i: Int): String? = when {
        i !in 0 until accessibleActionCount -> null
        !isBar -> AccessibleAction.CLICK
        i == 0 -> AccessibleAction.INCREMENT
        else -> AccessibleAction.DECREMENT
    }
    override fun doAccessibleAction(i: Int): Boolean {
        if (i !in 0 until accessibleActionCount || !controls.enabled(control)) return false
        if (isBar) controls.step(control, forward = i == 0) else controls.activate(control)
        return true
    }

    // The seek bar counts in seconds and the volume in tenths, whole numbers because a reader steps in them.
    override fun getCurrentAccessibleValue(): Number = ((controls.value(control) ?: 0f) * controls.units(control)).roundToInt()
    override fun getMinimumAccessibleValue(): Number = 0
    override fun getMaximumAccessibleValue(): Number = controls.units(control)
    override fun setCurrentAccessibleValue(n: Number?): Boolean {
        val wanted = n?.toFloat()?.takeIf { it.isFinite() } ?: return false
        if (!isBar) return false
        controls.setValue(control, (wanted / controls.units(control)).coerceIn(0f, 1f))
        return true
    }

    override fun isEnabled(): Boolean = controls.enabled(control)
    override fun isVisible(): Boolean = control in controls.reachable()
}

/** The application's button [id] as a screen reader meets it: a button, or a switch for one that is on or off (#1772). */
internal class AccessibleOwnButton(
    private val controls: AwtPlayerControls,
    view: Component,
    val id: String,
) : AccessiblePart(view), AccessibleAction {

    override fun place(): Rectangle = controls.layout().own[id] ?: Rectangle()
    override fun getAccessibleName(): String = controls.ownButton(id)?.name.orEmpty()
    override fun getAccessibleRole(): AccessibleRole =
        if (controls.ownButton(id)?.isOn != null) AccessibleRole.TOGGLE_BUTTON else AccessibleRole.PUSH_BUTTON

    override fun getAccessibleIndexInParent(): Int = controls.reachableOwn().indexOf(id).let { if (it < 0) it else controls.reachable().size + it }
    override fun getAccessibleAction(): AccessibleAction = this

    override fun getAccessibleStateSet(): AccessibleStateSet = AccessibleStateSet().apply {
        if (isEnabled) add(AccessibleState.ENABLED)
        if (controls.ownButton(id)?.isOn == true) add(AccessibleState.CHECKED)
        if (isVisible) {
            add(AccessibleState.VISIBLE)
            if (view.isShowing) add(AccessibleState.SHOWING)
        }
    }

    override fun getAccessibleActionCount(): Int = 1
    override fun getAccessibleActionDescription(i: Int): String? = AccessibleAction.CLICK.takeIf { i == 0 }
    override fun doAccessibleAction(i: Int): Boolean = i == 0 && controls.model.press(id)

    override fun isEnabled(): Boolean = controls.ownButton(id)?.isEnabled == true
    override fun isVisible(): Boolean = id in controls.reachableOwn()
}

/** What every painted part has in common for a screen reader: a place in [view], and nothing inside it. */
internal abstract class AccessiblePart(protected val view: Component) : AccessibleContext(), Accessible, AccessibleComponent {

    /** Where the part stands in [view] now. */
    protected abstract fun place(): Rectangle

    override fun getAccessibleContext(): AccessibleContext = this
    override fun getAccessibleChildrenCount(): Int = 0
    override fun getAccessibleChild(i: Int): Accessible? = null
    override fun getLocale(): Locale = view.locale
    override fun getAccessibleComponent(): AccessibleComponent = this
    override fun getBounds(): Rectangle = place()
    override fun getLocation(): Point = place().location
    override fun getSize(): Dimension = place().size
    override fun contains(p: Point): Boolean = Rectangle(place().size).contains(p)
    override fun getLocationOnScreen(): Point? {
        if (!view.isShowing) return null
        val origin = view.locationOnScreen
        val at = place()
        return Point(origin.x + at.x, origin.y + at.y)
    }
    override fun isShowing(): Boolean = isVisible && view.isShowing
    override fun isFocusTraversable(): Boolean = false
    override fun getAccessibleAt(p: Point): Accessible? = null
    override fun getBackground(): Color? = view.background
    override fun getForeground(): Color? = view.foreground
    override fun getCursor(): Cursor? = view.cursor
    override fun getFont(): Font? = view.font
    override fun getFontMetrics(f: Font): FontMetrics? = view.getFontMetrics(f)

    // The parts are laid out and painted by the controls, so nothing here can be set from outside.
    override fun setBackground(c: Color?) = Unit
    override fun setForeground(c: Color?) = Unit
    override fun setCursor(cursor: Cursor?) = Unit
    override fun setFont(f: Font?) = Unit
    override fun setEnabled(b: Boolean) = Unit
    override fun setVisible(b: Boolean) = Unit
    override fun setLocation(p: Point?) = Unit
    override fun setBounds(r: Rectangle?) = Unit
    override fun setSize(d: Dimension?) = Unit
    override fun requestFocus() = Unit
    override fun addFocusListener(l: FocusListener?) = Unit
    override fun removeFocusListener(l: FocusListener?) = Unit
}

/** The AWT event thread as a coroutine dispatcher, for the controls' watch of the player. */
internal object AwtEventThread : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        EventQueue.invokeLater(block)
    }
}

/** Lets a poke through at most once every [intervalNanos], for the moves of a mouse (#942). */
internal class MovePokes(private val intervalNanos: Long = 250_000_000L) {
    private var last: Long? = null

    /** True when a poke made at [nanos] is due, and then counts it as made. */
    fun due(nanos: Long): Boolean {
        val before = last
        if (before != null && nanos - before < intervalNanos) return false
        last = nanos
        return true
    }
}

/**
 * Which keys are held down, so a held one counts as one press (#1377). X11 reports the repeats of a
 * held key as releases and presses of the same moment, which are no new presses either.
 */
internal class HeldKeys {
    private val down = mutableSetOf<Int>()
    private val releasedAt = mutableMapOf<Int, Long>()

    /** Notes a press of [code] at [millis], and answers whether it repeats one that is held. */
    fun pressed(code: Int, millis: Long): Boolean {
        val repeated = releasedAt.remove(code)?.let { millis - it in 0..SAME_MOMENT_MILLIS } ?: (code in down)
        down += code
        return repeated
    }

    fun released(code: Int, millis: Long) {
        down -= code
        releasedAt[code] = millis
    }

    private companion object {
        const val SAME_MOMENT_MILLIS = 2L
    }
}

/** [text] as it fits into [room], with dots at its end when it is longer. */
internal fun cut(text: String, room: Int, width: (String) -> Int): String {
    if (width(text) <= room) return text
    var end = text.length
    while (end > 0) {
        end--
        if (end > 0 && text[end - 1].isHighSurrogate()) continue
        val shorter = text.substring(0, end).trimEnd() + "\u2026"
        if (width(shorter) <= room) return shorter
    }
    return ""
}

/** A pointer with nothing in it (#1698). */
private val HiddenCursor: Cursor by lazy {
    // Without a screen nobody sees one, and Java makes none.
    if (GraphicsEnvironment.isHeadless()) return@lazy object : Cursor("hidden") {}
    Toolkit.getDefaultToolkit().createCustomCursor(BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), Point(0, 0), "hidden")
}
