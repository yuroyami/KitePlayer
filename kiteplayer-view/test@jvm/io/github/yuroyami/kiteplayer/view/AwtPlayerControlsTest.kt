@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.Tracks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.awt.Canvas
import java.awt.Rectangle
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The painted controls of the desktop view, against a scripted player (#469).
 *
 * The canvas here has no peer and no window: the mouse and key events are built by hand and sent
 * through the component, which is how AWT delivers real ones, and painting goes into an image.
 */
class AwtPlayerControlsTest {

    private val unconfined = CoroutineScope(Dispatchers.Unconfined)
    private val canvas = Canvas().apply { setSize(640, 360) }
    private var repaints = 0

    private fun controls(player: ScriptedControlsPlayer): AwtPlayerControls {
        // The timeout never fires here; PlayerControlsModelTest owns it.
        val model = PlayerControlsModel(player, unconfined, PlayerControlsStrings.Default, 1.hours, DefaultControlsSpeeds, unconfined)
        return AwtPlayerControls(canvas, model, unconfined) { repaints++ }
    }

    private fun mouse(id: Int, x: Int, y: Int) {
        canvas.dispatchEvent(MouseEvent(canvas, id, System.currentTimeMillis(), 0, x, y, 1, false, MouseEvent.BUTTON1))
    }

    private fun click(at: Rectangle) {
        mouse(MouseEvent.MOUSE_PRESSED, at.centerX.toInt(), at.centerY.toInt())
        mouse(MouseEvent.MOUSE_RELEASED, at.centerX.toInt(), at.centerY.toInt())
    }

    private var now = 1_000L

    /** A key pressed and let go of, half a second after the last one. */
    private fun press(code: Int, modifiers: Int = 0): Boolean {
        now += 500
        val used = keyDown(code, now, modifiers)
        keyUp(code, now + 80)
        return used
    }

    private fun keyDown(code: Int, at: Long, modifiers: Int = 0): Boolean {
        val event = KeyEvent(canvas, KeyEvent.KEY_PRESSED, at, modifiers, code, KeyEvent.CHAR_UNDEFINED)
        canvas.keyListeners.forEach { it.keyPressed(event) }
        return event.isConsumed
    }

    private fun keyUp(code: Int, at: Long) {
        val event = KeyEvent(canvas, KeyEvent.KEY_RELEASED, at, 0, code, KeyEvent.CHAR_UNDEFINED)
        canvas.keyListeners.forEach { it.keyReleased(event) }
    }

    /** What the player was asked, without the subtitle lift every shown bar starts with. */
    private val ScriptedControlsPlayer.commands: List<String> get() = calls.filterNot { it.startsWith("inset") }

    private fun AwtPlayerControls.part(control: AwtControl): Rectangle = layout().parts.getValue(control)

    @Test
    fun aClickOnAButtonReachesThePlayer() {
        val items = List(2) { io.github.yuroyami.kiteplayer.MediaItem("item$it.mp4") }
        val player = ScriptedControlsPlayer(playingSnapshot().copy(queue = items, queueIndex = 0, queueOrder = listOf(0, 1)))
        val controls = controls(player)
        click(controls.part(AwtControl.Play))
        click(controls.part(AwtControl.Next))
        click(controls.part(AwtControl.Mute))
        // The first item can start again, so its button works too (#1760).
        click(controls.part(AwtControl.Previous))
        assertEquals(listOf("pause", "next", "muted true", "previous"), player.commands)

        // A press that leaves the button before the release is not a click.
        val play = controls.part(AwtControl.Play)
        mouse(MouseEvent.MOUSE_PRESSED, play.centerX.toInt(), play.centerY.toInt())
        mouse(MouseEvent.MOUSE_RELEASED, 320, 100)
        assertEquals(4, player.commands.size)
        controls.close()
    }

    @Test
    fun aDragOnTheSeekBarScrubsAndOneOnTheVolumeSetsIt() {
        val player = ScriptedControlsPlayer(playingSnapshot(), Progress(position = 10.seconds))
        val controls = controls(player)
        val bar = controls.part(AwtControl.Seek)
        val inset = AwtControlsLayout.THUMB_RADIUS
        fun at(fraction: Float) = bar.x + inset + (fraction * (bar.width - 2 * inset)).toInt()
        mouse(MouseEvent.MOUSE_PRESSED, at(0.25f), bar.centerY.toInt())
        mouse(MouseEvent.MOUSE_DRAGGED, at(0.5f), bar.centerY.toInt())
        assertEquals(50.seconds, controls.model.state.value.scrubTarget)
        mouse(MouseEvent.MOUSE_RELEASED, at(0.5f), bar.centerY.toInt())
        assertNull(controls.model.state.value.scrubTarget)
        assertEquals(listOf("seek 25s KeyframeThenRefine", "seek 50s KeyframeThenRefine"), player.commands)

        val volume = controls.part(AwtControl.Volume)
        mouse(MouseEvent.MOUSE_PRESSED, volume.x + volume.width / 2, volume.centerY.toInt())
        mouse(MouseEvent.MOUSE_RELEASED, volume.x + volume.width / 2, volume.centerY.toInt())
        // Half the slider is an eighth of the amplitude.
        assertEquals("volume 125", player.calls.last())
        controls.close()
    }

    @Test
    fun theWheelChangesTheVolumeAndThePointerHidesUntilItMoves() {
        val player = ScriptedControlsPlayer(playingSnapshot().copy(media = io.github.yuroyami.kiteplayer.MediaItem("film.mkv")))
        val usual = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.CROSSHAIR_CURSOR)
        canvas.cursor = usual
        val controls = controls(player)
        canvas.dispatchEvent(java.awt.event.MouseWheelEvent(canvas, MouseEvent.MOUSE_WHEEL, 1, 0, 300, 100, 0, false, 0, 1, 1))
        assertEquals(0.95f, kotlin.math.cbrt(player.state.value.volume), 0.001f)
        assertEquals("Volume: 95 percent", controls.model.state.value.note?.text)
        assertEquals(usual, canvas.cursor)
        controls.model.hide()
        assertEquals("hidden", canvas.cursor.name)
        val image = BufferedImage(640, 360, BufferedImage.TYPE_INT_ARGB)
        controls.paint(image.createGraphics(), 640, 360)
        assertTrue((0 until 360).any { image.getRGB(320, it) != 0 }, "the volume shows without the controls")
        controls.model.poke()
        assertEquals(usual, canvas.cursor)
        controls.model.hide()
        controls.close()
        assertEquals(usual, canvas.cursor)
    }

    @Test
    fun aClickOnThePictureShowsAndHidesTheControls() {
        val player = ScriptedControlsPlayer(playingSnapshot())
        val controls = controls(player)
        click(Rectangle(300, 100, 2, 2))
        assertFalse(controls.model.state.value.visible)
        // Hidden controls take no press: a click where a button was only brings them back.
        click(controls.part(AwtControl.Play))
        assertTrue(controls.model.state.value.visible)
        assertEquals(emptyList(), player.commands)
        // A click on the strip the controls stand on, beside the buttons, keeps them up.
        click(Rectangle(320, 360 - 20, 2, 2))
        assertTrue(controls.model.state.value.visible)
        controls.close()
    }

    @Test
    fun theKeysPlaySeekAndChangeTheVolume() {
        val player = ScriptedControlsPlayer(playingSnapshot(), Progress(position = 30.seconds))
        val controls = controls(player)
        var fullScreen = 0
        assertTrue(press(KeyEvent.VK_SPACE))
        assertTrue(press(KeyEvent.VK_RIGHT))
        assertTrue(press(KeyEvent.VK_LEFT))
        assertTrue(press(KeyEvent.VK_DOWN))
        assertTrue(press(KeyEvent.VK_M))
        // F is the application's key until it gives a full screen action.
        assertFalse(press(KeyEvent.VK_F))
        controls.model.onFullScreen = { fullScreen++ }
        assertTrue(press(KeyEvent.VK_F))
        // An item with one audio track has nothing to choose.
        assertFalse(press(KeyEvent.VK_A))
        assertEquals(
            listOf("pause", "seek 40s KeyframeThenRefine", "seek 20s KeyframeThenRefine", "volume 729", "muted true"),
            player.commands,
        )
        assertEquals(1, fullScreen)

        // The first arrow while the controls are hidden only shows them.
        controls.model.hide()
        assertTrue(press(KeyEvent.VK_RIGHT))
        assertTrue(controls.model.state.value.visible)
        assertEquals(5, player.commands.size)
        controls.close()
    }

    @Test
    fun aKeyHeldDownIsOnePress() {
        val player = ScriptedControlsPlayer(playingSnapshot(), Progress(position = 30.seconds))
        val controls = controls(player)
        // Windows and macOS repeat the press alone.
        repeat(4) { assertTrue(keyDown(KeyEvent.VK_SPACE, 1_000L + it * 30)) }
        keyUp(KeyEvent.VK_SPACE, 1_200)
        assertEquals(listOf("pause"), player.commands)
        // X11 repeats a release and a press of the same moment.
        keyDown(KeyEvent.VK_M, 2_000)
        repeat(3) {
            keyUp(KeyEvent.VK_M, 2_500L + it * 30)
            keyDown(KeyEvent.VK_M, 2_500L + it * 30)
        }
        keyUp(KeyEvent.VK_M, 2_700)
        assertEquals(listOf("pause", "muted true"), player.commands)
        // A second press is one of its own.
        assertTrue(press(KeyEvent.VK_M))
        assertEquals("muted false", player.commands.last())
        // An arrow goes on for as long as it is held.
        repeat(3) { keyDown(KeyEvent.VK_RIGHT, 4_000L + it * 30) }
        assertEquals(3, player.commands.count { it.startsWith("seek") })
        controls.close()
    }

    @Test
    fun aShortcutOfTheApplicationIsLeftToIt() {
        val player = ScriptedControlsPlayer(playingSnapshot())
        val controls = controls(player)
        for (modifier in listOf(KeyEvent.CTRL_DOWN_MASK, KeyEvent.ALT_DOWN_MASK, KeyEvent.META_DOWN_MASK)) {
            assertFalse(press(KeyEvent.VK_M, modifier))
            assertFalse(press(KeyEvent.VK_SPACE, modifier))
        }
        assertEquals(emptyList(), player.commands)
        controls.close()
    }

    @Test
    fun onlyTheLeftMouseButtonPresses() {
        val player = ScriptedControlsPlayer(playingSnapshot())
        val controls = controls(player)
        val play = controls.part(AwtControl.Play)
        for (id in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED)) {
            canvas.dispatchEvent(MouseEvent(canvas, id, 0, 0, play.centerX.toInt(), play.centerY.toInt(), 1, true, MouseEvent.BUTTON3))
        }
        assertEquals(emptyList(), player.commands)
        controls.close()
    }

    @Test
    fun aMouseThatMovesShowsHiddenControls() {
        val controls = controls(ScriptedControlsPlayer(playingSnapshot()))
        controls.model.hide()
        canvas.dispatchEvent(MouseEvent(canvas, MouseEvent.MOUSE_MOVED, 0, 0, 200, 100, 0, false, MouseEvent.NOBUTTON))
        assertTrue(controls.model.state.value.visible, "the controls stayed hidden under a moving mouse")
        controls.close()
    }

    private val everything = playingSnapshot().copy(
        queue = List(2) { io.github.yuroyami.kiteplayer.MediaItem("item$it.mp4") },
        queueIndex = 0,
        queueOrder = listOf(0, 1),
        tracks = Tracks(
            all = listOf(
                TrackInfo(TrackId(1), TrackKind.Audio, "aac"), TrackInfo(TrackId(2), TrackKind.Audio, "aac"),
                TrackInfo(TrackId(3), TrackKind.Subtitle, "subrip"),
            ),
            variants = List(2) { io.github.yuroyami.kiteplayer.StreamVariant(index = it, bitrate = 1_000_000L * (it + 1)) },
        ),
    )

    @Test
    fun everyButtonOfANarrowCanvasHasItsSizeAndTheRestIsInOneMenu() {
        val controls = controls(ScriptedControlsPlayer(everything, Progress(position = 10.seconds)))
        controls.model.onFullScreen = {}
        controls.model.onPictureInPicture = {}
        for (width in listOf(320, 360, 390, 640, 960)) {
            canvas.setSize(width, 220)
            val layout = controls.layout()
            val inside = Rectangle(0, 0, width, 220)
            for ((control, place) in layout.parts) {
                assertTrue(inside.contains(place), "$control at $width: $place")
                if (control != AwtControl.Seek && control != AwtControl.Volume) assertEquals(AwtControlsLayout.BUTTON, place.width, "$control at $width")
                for ((other, taken) in layout.parts) if (other != control) assertFalse(place.intersects(taken), "$control and $other at $width")
            }
            assertTrue(AwtControl.FullScreen in layout.parts)
            // Each button is in the row or in the menu, and never in both.
            for (side in SideButton.entries.filterNot { it.onlyInMore }) assertTrue((AwtControl.valueOf(side.name) in layout.parts) != (side in layout.inMore), "$side at $width")
            assertEquals(layout.inMore.isNotEmpty(), AwtControl.More in layout.parts)
        }
        assertTrue(controls.layout().inMore.all { it.onlyInMore }, "a wide canvas has room for all the others")

        canvas.setSize(320, 220)
        var more: List<SideButton>? = null
        controls.openMore = { buttons, _, _ -> more = buttons }
        click(controls.part(AwtControl.More))
        assertEquals(controls.layout().inMore, more)
        controls.close()
    }

    @Test
    fun theBarShowsAGapForAChapterAndADotForAMarker() {
        val film = playingSnapshot(duration = 100).copy(
            chapters = listOf(io.github.yuroyami.kiteplayer.Chapter(0, 0.seconds), io.github.yuroyami.kiteplayer.Chapter(1, 50.seconds)),
            markers = listOf(io.github.yuroyami.kiteplayer.Marker(75.seconds, "a", showsOnSeekBar = true)),
        )
        fun picture(shown: io.github.yuroyami.kiteplayer.PlayerSnapshot): java.awt.image.BufferedImage {
            val controls = controls(ScriptedControlsPlayer(shown, Progress(position = 10.seconds)))
            canvas.setSize(640, 300)
            val image = java.awt.image.BufferedImage(640, 300, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            val g = image.createGraphics()
            g.color = java.awt.Color.GRAY
            g.fillRect(0, 0, 640, 300)
            controls.paint(g, 640, 300)
            g.dispose()
            controls.close()
            return image
        }
        canvas.setSize(640, 300)
        val bar = controls(ScriptedControlsPlayer(film)).let { it.part(AwtControl.Seek).also { _ -> it.close() } }
        val y = bar.y + bar.height / 2
        fun x(part: Double) = (bar.x + AwtControlsLayout.THUMB_RADIUS + part * (bar.width - 2 * AwtControlsLayout.THUMB_RADIUS)).toInt()
        val with = picture(film)
        val without = picture(film.copy(chapters = emptyList(), markers = emptyList()))
        fun light(image: java.awt.image.BufferedImage, at: Double) = java.awt.Color(image.getRGB(x(at), y)).let { it.red + it.green + it.blue }
        assertTrue(light(with, 0.5) < light(without, 0.5), "there is no gap at the chapter")
        val dot = java.awt.Color(with.getRGB(x(0.75), y))
        assertTrue(dot.red > 200 && dot.blue < 150, "there is no dot at the marker: $dot")
        assertEquals(without.getRGB(x(0.3), y), with.getRGB(x(0.3), y))
    }

    @Test
    fun ownButtonsAreThereInAWideAndInANarrowCanvasAndEveryoneIsPressedWithAKey() {
        val pressed = mutableListOf<String>()
        val own = listOf("like", "share", "chapters", "cast", "report").mapIndexed { at, id ->
            PlayerControlsButton(id, id, HeartIcon, if (at == 1) PlayerControlsPlace.Top else PlayerControlsPlace.Bottom) { pressed += id }
        }
        val controls = controls(ScriptedControlsPlayer(everything, Progress(position = 10.seconds)))
        controls.model.onFullScreen = {}
        controls.model.buttons = own
        for ((width, inRows) in listOf(960 to 5, 320 to 2)) {
            canvas.setSize(width, 300)
            val layout = controls.layout()
            assertEquals(inRows, layout.own.size, "at $width")
            assertEquals(own.size, layout.own.size + layout.ownInMore.size, "at $width")
            assertEquals(layout.ownInMore.isNotEmpty() || layout.inMore.isNotEmpty(), AwtControl.More in layout.parts)
            val every = layout.own.values + layout.parts.values
            for (place in every) {
                assertTrue(Rectangle(0, 0, width, 300).contains(place), "$place at $width")
                assertTrue(every.all { it === place || !it.intersects(place) }, "$place is covered at $width")
            }
            pressed.clear()
            for (key in KeyEvent.VK_1..KeyEvent.VK_5) assertTrue(press(key, KeyEvent.SHIFT_DOWN_MASK))
            assertFalse(press(KeyEvent.VK_6, KeyEvent.SHIFT_DOWN_MASK))
            assertEquals(own.map { it.id }, pressed, "at $width")
            pressed.clear()
            layout.own.values.forEach(::click)
            assertEquals(layout.own.keys.toList(), pressed)
        }
        controls.close()
    }

    @Test
    fun anOwnButtonChangesDuringPlayback() {
        val controls = controls(ScriptedControlsPlayer(playingSnapshot(), Progress(position = 10.seconds)))
        var on = false
        fun show() {
            controls.model.buttons = listOf(PlayerControlsButton("like", if (on) "Unlike" else "Like", HeartIcon, isOn = on) { on = !on; show() })
        }
        fun picture() = BufferedImage(640, 360, BufferedImage.TYPE_INT_ARGB).also { image ->
            image.createGraphics().also { controls.paint(it, 640, 360) }.dispose()
        }
        show()
        val at = controls.layout().own.getValue("like")
        val reader = AccessibleOwnButton(controls, canvas, "like")
        assertEquals("Like", reader.accessibleName)
        assertFalse(javax.accessibility.AccessibleState.CHECKED in reader.accessibleStateSet)
        val before = picture().getRGB(at.x + 5, at.centerY.toInt())
        assertTrue(press(KeyEvent.VK_1, KeyEvent.SHIFT_DOWN_MASK))
        assertEquals("Unlike", reader.accessibleName)
        assertTrue(javax.accessibility.AccessibleState.CHECKED in reader.accessibleStateSet)
        assertTrue(picture().getRGB(at.x + 5, at.centerY.toInt()) != before, "a button that is on looks as one that is off")
        assertTrue(reader.doAccessibleAction(0))
        assertEquals("Like", reader.accessibleName)
        controls.model.hide()
        assertEquals(emptyList(), controls.reachableOwn())
        controls.close()
    }

    @Test
    fun aButtonLeftOutIsNowhere() {
        val controls = controls(ScriptedControlsPlayer(everything, Progress(position = 10.seconds)))
        canvas.setSize(960, 300)
        assertTrue(AwtControl.Speed in controls.layout().parts && AwtControl.Volume in controls.layout().parts)
        controls.model.hiddenButtons = PlayerControlsStandardButton.entries.toSet()
        assertEquals(setOf(AwtControl.StepBack, AwtControl.Play, AwtControl.StepForward, AwtControl.Seek), controls.layout().parts.keys)
        controls.model.options = controls.model.options.copy(showsStepButtons = false)
        assertEquals(setOf(AwtControl.Play, AwtControl.Seek), controls.layout().parts.keys)
        assertFalse(press(KeyEvent.VK_S))
        assertFalse(press(KeyEvent.VK_M))
        controls.close()
    }

    @Test
    fun aLiveStreamHasItsWindowAsABarAndAButtonToItsEdge() {
        val window = io.github.yuroyami.kiteplayer.LiveWindow(100.seconds, 200.seconds)
        val player = ScriptedControlsPlayer(playingSnapshot().copy(duration = null), Progress(position = 140.seconds, liveWindow = window))
        val controls = controls(player)
        assertEquals(0.4f, controls.model.state.value.fraction)
        assertEquals("-1:00", controls.model.state.value.positionText)
        click(controls.part(AwtControl.Live))
        assertTrue(press(KeyEvent.VK_L))
        assertEquals(listOf("live", "live"), player.commands)
        player.progress.value = Progress(position = 190.seconds, liveWindow = window)
        assertEquals(PlayerControlsStrings.Default.live, controls.model.state.value.positionText)
        controls.close()
    }

    @Test
    fun aFailedItemShowsWhyAndIsTriedAgain() {
        val player = ScriptedControlsPlayer(
            playingSnapshot().copy(
                status = io.github.yuroyami.kiteplayer.PlaybackStatus.Failed,
                error = io.github.yuroyami.kiteplayer.PlaybackError.Internal("no route to the host"),
            ),
        )
        val controls = controls(player)
        controls.model.hide()
        val image = BufferedImage(640, 360, BufferedImage.TYPE_INT_ARGB)
        image.createGraphics().also { controls.paint(it, 640, 360) }.dispose()
        val retry = controls.part(AwtControl.Retry)
        assertTrue(image.getRGB(retry.x + retry.width / 2, retry.y + 3) != 0, "hidden controls hid the button too")
        assertEquals(listOf(AwtControl.Retry), controls.reachable())
        click(retry)
        assertTrue(press(KeyEvent.VK_R))
        assertEquals(listOf("play", "play"), player.commands)
        // A film that is gone says so and has nothing to press.
        player.state.value = player.state.value.copy(
            error = io.github.yuroyami.kiteplayer.PlaybackError.SourceUnavailable(
                "https://a.test/film.mp4", null, null, io.github.yuroyami.kiteplayer.SourceFailureReason.NotFound, 404,
            ),
        )
        assertEquals("This is not there any more", controls.name(AwtControl.Retry))
        assertFalse(controls.enabled(AwtControl.Retry))
        controls.close()
    }

    @Test
    fun aScreenReaderStepsABarAndReadsItInSeconds() {
        val player = ScriptedControlsPlayer(playingSnapshot(), Progress(position = 30.seconds))
        val controls = controls(player)
        val seek = AccessibleControl(controls, canvas, AwtControl.Seek).accessibleContext
        assertEquals(30, seek.accessibleValue.currentAccessibleValue)
        assertEquals(100, seek.accessibleValue.maximumAccessibleValue)
        assertEquals(2, seek.accessibleAction.accessibleActionCount)
        assertTrue(seek.accessibleAction.doAccessibleAction(0))
        assertTrue(seek.accessibleAction.doAccessibleAction(1))
        assertEquals(listOf("seek 40s KeyframeThenRefine", "seek 20s KeyframeThenRefine"), player.commands)
        assertFalse(seek.accessibleValue.setCurrentAccessibleValue(Double.NaN))
        assertTrue(seek.accessibleValue.setCurrentAccessibleValue(75))
        assertEquals("seek 1m 15s KeyframeThenRefine", player.commands.last())
        controls.close()
    }

    @Test
    fun aMenuButtonOpensItsMenuAtTheButton() {
        val tracks = Tracks(
            all = listOf(TrackInfo(TrackId(1), TrackKind.Audio, "aac"), TrackInfo(TrackId(2), TrackKind.Audio, "aac")),
        )
        val controls = controls(ScriptedControlsPlayer(playingSnapshot().copy(tracks = tracks)))
        val opened = mutableListOf<Triple<PlayerControlsMenu, Int, Int>>()
        controls.openMenu = { menu, x, y -> opened += Triple(menu, x, y) }
        val audio = controls.part(AwtControl.Audio)
        click(audio)
        click(controls.part(AwtControl.Speed))
        assertEquals(PlayerControlsMenu.Audio, opened[0].first)
        assertEquals(audio.x to audio.y, opened[0].second to opened[0].third)
        assertEquals(PlayerControlsMenu.Speed, opened[1].first)
        // An item with no subtitles and no variants has no button for either.
        assertFalse(AwtControl.Subtitles in controls.layout().parts)
        assertFalse(AwtControl.Quality in controls.layout().parts)
        controls.close()
    }

    @Test
    fun paintingDrawsTheControlsOnlyWhileTheyShow() {
        val player = ScriptedControlsPlayer(playingSnapshot(), Progress(position = 50.seconds, bufferedAhead = 20.seconds))
        val controls = controls(player)
        fun painted(): BufferedImage {
            val image = BufferedImage(640, 360, BufferedImage.TYPE_INT_ARGB)
            val g = image.createGraphics()
            controls.paint(g, 640, 360)
            g.dispose()
            return image
        }
        val play = controls.part(AwtControl.Play)
        val bar = controls.part(AwtControl.Seek)
        val shown = painted()
        // The pause icon's left bar, the played half of the seek bar, and nothing over the picture.
        assertEquals(0xFFFFFFFF.toInt(), shown.getRGB(play.x + 18 - 5, play.centerY.toInt()))
        assertEquals(0xFFFFFFFF.toInt(), shown.getRGB(bar.x + bar.width / 4, bar.centerY.toInt()))
        assertTrue(shown.getRGB(bar.x + bar.width * 3 / 4, bar.centerY.toInt()) != 0xFFFFFFFF.toInt())
        assertEquals(0, shown.getRGB(320, 100))

        controls.model.hide()
        val hidden = painted()
        assertEquals(0, hidden.getRGB(play.x + 18 - 5, play.centerY.toInt()))
        assertEquals(0, hidden.getRGB(bar.x + bar.width / 4, bar.centerY.toInt()))

        // A frame that goes to a floating window is left alone.
        controls.model.poke()
        controls.paintsHere = false
        assertEquals(0, painted().getRGB(bar.x + bar.width / 4, bar.centerY.toInt()))
        controls.close()
    }

    @Test
    fun aChangeAsksForARepaintAndTheBarKeepsSubtitlesAboveIt() {
        val player = ScriptedControlsPlayer(playingSnapshot())
        val controls = controls(player)
        val before = repaints
        player.progress.value = Progress(position = 5.seconds)
        assertTrue(repaints > before)
        // The bar covers the bottom row, the seek bar and their margins: 76 of 360 pixels.
        assertEquals(76f / 360f, controls.model.barShare)
        assertEquals("inset 211", player.calls.last())

        // Hidden controls do not ask for a repaint on every tick.
        controls.model.hide()
        val hidden = repaints
        player.progress.value = Progress(position = 6.seconds)
        assertEquals(hidden, repaints)
        controls.close()
    }

    @Test
    fun closingTakesTheListenersOffTheCanvas() {
        val controls = controls(ScriptedControlsPlayer(PlayerSnapshot()))
        assertEquals(1, canvas.mouseListeners.size)
        controls.close()
        assertEquals(0, canvas.mouseListeners.size)
        assertEquals(0, canvas.mouseMotionListeners.size)
        assertEquals(0, canvas.keyListeners.size)
    }

    @Test
    fun theRowAtTheTopHasAWayBackAndATitleThatEndsWithDots() {
        val long = "A very long title of a film ".repeat(12).trim()
        val player = ScriptedControlsPlayer(playingSnapshot().copy(media = io.github.yuroyami.kiteplayer.MediaItem("a.mkv", title = long, artist = "Someone")))
        val controls = controls(player)
        var left = 0
        assertTrue(AwtControl.Back !in controls.layout().parts)
        controls.model.onBack = { left++ }
        val back = controls.part(AwtControl.Back)
        val title = controls.part(AwtControl.Title)
        assertTrue(title.x >= back.x + back.width && title.x + title.width <= 640)
        click(back)
        assertEquals(1, left)
        // A press on the title leaves the controls as they are.
        click(title)
        assertTrue(controls.model.state.value.visible)
        // A screen reader reads all of it.
        assertEquals("$long, Someone", controls.name(AwtControl.Title))
        canvas.setSize(640, 200)
        controls.model.onBack = null
        assertTrue(AwtControl.Title !in controls.layout().parts, "a low player keeps its picture")
        controls.close()
    }

    @Test
    fun aLongLineIsCutWithDots() {
        assertEquals("short", cut("short", 5) { it.length })
        assertEquals("a lon\u2026", cut("a longer line", 6) { it.length })
        assertEquals("a\u2026", cut("a \uD83C\uDFAC film", 3) { it.length })
        assertEquals("", cut("film", 0) { it.length })
    }

    @Test
    fun theButtonThatSkipsAnIntroShowsWithoutTheControls() {
        val film = playingSnapshot(duration = 100).copy(
            chapters = listOf(io.github.yuroyami.kiteplayer.Chapter(0, 0.seconds, 20.seconds, skipType = io.github.yuroyami.kiteplayer.ChapterSkipType.OpeningCredits)),
        )
        val player = ScriptedControlsPlayer(film, Progress(position = 5.seconds))
        val controls = controls(player)
        val above = controls.part(AwtControl.Skip)
        assertTrue(above.y + above.height <= controls.layout().barTop)
        controls.model.hide()
        val at = controls.part(AwtControl.Skip)
        assertTrue(at.y > above.y && at.x + at.width <= 640)
        assertEquals(listOf(AwtControl.Skip), controls.reachable())
        click(at)
        assertTrue(press(KeyEvent.VK_ENTER))
        assertTrue(press(KeyEvent.VK_I))
        assertFalse(controls.model.state.value.visible)
        assertEquals(List(3) { "seek 20s KeyframeThenRefine" }, player.calls.filter { it.startsWith("seek") })
        controls.model.options = PlayerControlsOptions(skipPlace = PlayerControlsSkipPlace.Start)
        assertEquals(AwtControlsLayout.MARGIN, controls.part(AwtControl.Skip).x)
        controls.close()
    }

    @Test
    fun aLockedPlayerTakesNoClickAndNoKeyButAHeldOne() {
        val player = ScriptedControlsPlayer(playingSnapshot(duration = 100))
        val controls = controls(player)
        val play = controls.part(AwtControl.Play)
        controls.model.lock()
        click(play)
        assertTrue(press(KeyEvent.VK_RIGHT))
        assertTrue(press(KeyEvent.VK_K))
        assertEquals(emptyList(), player.calls.filterNot { "inset" in it })
        assertEquals(listOf(AwtControl.Unlock), controls.reachable())
        click(controls.part(AwtControl.Unlock))
        assertTrue(controls.model.state.value.locked, "a click on the lock is no long press")
        now += 500
        keyDown(KeyEvent.VK_ENTER, now)
        keyDown(KeyEvent.VK_ENTER, now + 40)
        assertFalse(controls.model.state.value.locked)
        assertTrue(controls.model.state.value.visible)
        controls.close()
    }
}
