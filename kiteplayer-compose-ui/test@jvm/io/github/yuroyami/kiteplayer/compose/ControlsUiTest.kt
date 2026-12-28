@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsDisplayed
import io.github.yuroyami.kiteplayer.LiveWindow
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.StreamVariant
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.Tracks
import io.github.yuroyami.kiteplayer.view.PlayerControlsPlace
import io.github.yuroyami.kiteplayer.view.PlayerControlsStandardButton
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The default controls as a screen reader, a keyboard and a finger meet them (#469). */
@OptIn(ExperimentalTestApi::class)
class ControlsUiTest {

    private val everything = PlayerSnapshot(
        status = PlaybackStatus.Paused,
        duration = 100.seconds,
        seekable = true,
        queue = List(3) { MediaItem("item$it.mp4") },
        queueIndex = 1,
        tracks = Tracks(
            all = listOf(
                TrackInfo(TrackId(1), TrackKind.Audio, "aac", language = "ja"),
                TrackInfo(TrackId(2), TrackKind.Audio, "aac", language = "en"),
                TrackInfo(TrackId(3), TrackKind.Subtitle, "ass", language = "en"),
            ),
            selectedAudio = TrackId(1),
            variants = listOf(StreamVariant(index = 0, bitrate = 800_000, height = 360), StreamVariant(index = 1, bitrate = 3_000_000, height = 720)),
            selectedVariant = 0,
        ),
    )

    private val buttons = listOf(
        "Previous", "Play", "Next", "Mute", "Audio", "Subtitles", "Quality", "Speed", "Picture in picture", "Full screen",
    )

    private fun ComposeUiTest.showControls(
        target: ScriptedTarget,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        visibility: ControlsVisibility? = null,
        size: DpSize = DpSize(640.dp, 360.dp),
    ) {
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                val source = remember { target.source() }
                val shown = visibility ?: remember { ControlsVisibility() }
                ControlsTimeout(shown, source.snapshot.playRequested, 3.seconds)
                Controls(source, Modifier.size(size), shown, DefaultControlsStyle, DefaultControlsLabels, onFullScreen = {}, onPictureInPicture = {})
            }
        }
    }

    private fun ComposeUiTest.showWithOwn(target: ScriptedTarget, size: () -> DpSize, additions: () -> ControlsAdditions) {
        setContent {
            val source = remember { target.source() }
            val shown = remember { ControlsVisibility() }
            Controls(
                source, Modifier.size(size()), shown, DefaultControlsStyle, DefaultControlsLabels,
                onFullScreen = {}, onPictureInPicture = {}, additions = additions(),
            )
        }
    }

    private fun own(id: String, place: PlayerControlsPlace = PlayerControlsPlace.Bottom, isOn: Boolean? = null, onPress: () -> Unit) =
        KitePlayerControlsButton(id, id, ControlIcons.Next, place, isOn, onPress = onPress)

    @Test
    fun ownButtonsAreThereInAWideAndInANarrowPlayerAndEveryoneIsPressedWithTheKeyboard() = runComposeUiTest {
        val pressed = mutableListOf<String>()
        val buttons = listOf(own("Share", PlayerControlsPlace.Top) { pressed += "Share" }) +
            listOf("Like", "Chapters", "Report").map { id -> own(id) { pressed += id } }
        var size by mutableStateOf(DpSize(960.dp, 540.dp))
        showWithOwn(ScriptedTarget(everything), { size }) { ControlsAdditions(buttons) }
        for (button in buttons) {
            onNodeWithContentDescription(button.name).requestFocus().assert(isFocused())
            onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        }
        onNodeWithContentDescription("More").assertDoesNotExist()
        assertEquals(buttons.map { it.id }, pressed)

        // Six places: full screen, the subtitles, the audio, the menu and two of the own buttons.
        pressed.clear()
        size = DpSize(320.dp, 300.dp)
        waitForIdle()
        for (id in listOf("Share", "Like", "Chapters")) {
            onNodeWithContentDescription(id).requestFocus().assert(isFocused())
            onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        }
        onNodeWithContentDescription("Report").assertDoesNotExist()
        onNodeWithContentDescription("More").requestFocus().assert(isFocused())
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithText("Report").requestFocus().assert(isFocused())
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        assertEquals(listOf("Share", "Like", "Chapters", "Report"), pressed)
        waitForIdle()
        onNodeWithContentDescription("More").assert(isFocused())
    }

    @Test
    fun anOwnButtonChangesDuringPlaybackAndTheTabKeyReachesIt() = runComposeUiTest {
        var on by mutableStateOf(false)
        val target = ScriptedTarget(everything.copy(status = PlaybackStatus.Playing, playRequested = true))
        showWithOwn(target, { DpSize(960.dp, 540.dp) }) {
            ControlsAdditions(listOf(own("Like", PlayerControlsPlace.Top, on) { on = !on }))
        }
        onNodeWithContentDescription("Pause").requestFocus().assert(isFocused())
        var tabs = 0
        while (focusedLabel() != "Like" && tabs++ < 20) onNode(isFocused()).performKeyInput { pressKey(Key.Tab) }
        onNodeWithContentDescription("Like").assert(isFocused())
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithContentDescription("Like").assert(isFocused())
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
    }

    @Test
    fun contentOfTheApplicationStandsInBothRowsAndTakesItsRoom() = runComposeUiTest {
        showWithOwn(ScriptedTarget(everything), { DpSize(520.dp, 300.dp) }) {
            ControlsAdditions(
                topContent = { BasicText("Now live") },
                bottomContent = { Box(Modifier.width(150.dp).height(20.dp)) { BasicText("Chat 12") } },
            )
        }
        waitForIdle()
        onNodeWithText("Now live").assertExists()
        val chat = onNodeWithText("Chat 12").fetchSemanticsNode().boundsInRoot
        val more = onNodeWithContentDescription("More").fetchSemanticsNode().boundsInRoot
        val fullScreen = onNodeWithContentDescription("Full screen").fetchSemanticsNode().boundsInRoot
        assertTrue(chat.left >= 0f && chat.right <= fullScreen.left && fullScreen.right <= more.left, "$chat $fullScreen $more")
        assertTrue(more.right <= 520f, "the menu for more left the player: $more")
        assertEquals(48f, more.width)
    }

    @Test
    fun wideContentInASmallPlayerLeavesTheMenuItsRoomAndKeepsItsState() = runComposeUiTest {
        var size by mutableStateOf(DpSize(360.dp, 202.dp))
        var made = 0
        showWithOwn(ScriptedTarget(everything), { size }) {
            ControlsAdditions(bottomContent = {
                val _ = remember { ++made }
                Box(Modifier.width(200.dp).height(20.dp))
            })
        }
        for (next in listOf(DpSize(360.dp, 202.dp), DpSize(320.dp, 180.dp), DpSize(520.dp, 300.dp), DpSize(960.dp, 540.dp), DpSize(360.dp, 400.dp))) {
            size = next
            waitForIdle()
            onAllNodesWithContentDescription("More").fetchSemanticsNodes().forEach { assertEquals(48f, it.boundsInRoot.width, "at $next") }
        }
        assertEquals(1, made)
    }

    @Test
    fun aButtonLeftOutIsNowhere() = runComposeUiTest {
        showWithOwn(ScriptedTarget(everything), { DpSize(960.dp, 540.dp) }) {
            ControlsAdditions(hiddenButtons = PlayerControlsStandardButton.entries.toSet())
        }
        listOf("Previous", "Next", "Mute", "Volume", "Audio", "Subtitles", "Quality", "Speed", "More")
            .forEach { onNodeWithContentDescription(it).assertDoesNotExist() }
        listOf("Play", "Seek", "Full screen", "Picture in picture").forEach { onNodeWithContentDescription(it).assertExists() }
    }

    /** What the controls asked of the player, leaving out the subtitle lift that showing them makes. */
    private fun ScriptedTarget.commands(): List<String> = callsSoFar().filterNot { it.startsWith("inset") }

    /** A tap on the picture away from the buttons in its middle. */
    private fun SemanticsNodeInteraction.tapPicture() {
        performTouchInput { click(Offset(width * 0.1f, height * 0.1f)) }
    }

    private fun SemanticsNodeInteraction.role(): Role? = fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role)

    @Test
    fun `every control has a role and a label`() = runComposeUiTest {
        showControls(ScriptedTarget(everything, Progress(position = 10.seconds)))
        buttons.forEach { label -> assertEquals(Role.Button, onNodeWithContentDescription(label).role(), label) }
        listOf("Seek", "Volume").forEach { label ->
            onNodeWithContentDescription(label)
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
                .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        }
        onNodeWithContentDescription("Seek")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "0:10 of 1:40"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(10f, 0f..100f, steps = 9)))
        onNodeWithContentDescription("Volume").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "100 percent"))
        onNodeWithContentDescription("Hide controls").assertExists()
    }

    @Test
    fun `setting the seek bar's progress seeks the player`() = runComposeUiTest {
        val target = ScriptedTarget(everything)
        showControls(target)
        onNodeWithContentDescription("Seek").performSemanticsAction(SemanticsActions.SetProgress) { val _ = it(30f) }
        onNodeWithContentDescription("Volume").performSemanticsAction(SemanticsActions.SetProgress) { val _ = it(0.5f) }
        assertEquals(listOf("seek 30s KeyframeThenRefine", "volume 0.125"), target.commands())
    }

    @Test
    fun `tab reaches every control`() = runComposeUiTest {
        showControls(ScriptedTarget(everything))
        onNodeWithContentDescription("Play").requestFocus().assert(isFocused())
        val reached = mutableSetOf<String>()
        repeat(20) {
            onNode(isFocused()).performKeyInput { pressKey(Key.Tab) }
            onNode(isFocused()).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription)?.let { reached += it }
        }
        assertTrue(reached.containsAll(buttons + "Seek" + "Volume"), "Tab reached only $reached")
    }

    @Test
    fun `arrow keys move between controls and step the seek bar`() = runComposeUiTest {
        val target = ScriptedTarget(everything, Progress(position = 40.seconds))
        showControls(target)
        onNodeWithContentDescription("Play").requestFocus().assert(isFocused())
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionRight) }
        onNodeWithContentDescription("Forward 10 seconds").assert(isFocused())
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionLeft) }
        onNodeWithContentDescription("Play").assert(isFocused())

        onNodeWithContentDescription("Seek").requestFocus().assert(isFocused())
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionRight) }
        assertEquals(listOf("seek 50s KeyframeThenRefine"), target.commands())
        // Space plays from whatever control has focus, rather than pressing that control.
        onNode(isFocused()).performKeyInput { pressKey(Key.Spacebar) }
        onNodeWithContentDescription("Next").requestFocus().assert(isFocused())
        onNode(isFocused()).performKeyInput { pressKey(Key.Spacebar) }
        assertEquals(listOf("seek 50s KeyframeThenRefine", "play", "play"), target.commands())
    }

    /** The label of the control that has focus. */
    private fun ComposeUiTest.focusedLabel(): String? =
        onNode(isFocused()).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()

    @Test
    fun theVolumeSliderLetsFocusGoAtEitherEnd() = runComposeUiTest {
        // A television's width, where the slider sits between the mute button and the menus (#666).
        showControls(ScriptedTarget(everything), size = DpSize(960.dp, 540.dp))
        onNodeWithContentDescription("Volume").requestFocus().assert(isFocused())
        repeat(12) { onNode(isFocused()).performKeyInput { pressKey(Key.DirectionLeft) } }
        onNodeWithContentDescription("Mute").assert(isFocused())
    }

    @Test
    fun arrowKeysAloneReachMuteAndSpeedOnAWideScreen() = runComposeUiTest {
        showControls(ScriptedTarget(everything), size = DpSize(960.dp, 540.dp))
        onNodeWithContentDescription("Play").requestFocus().assert(isFocused())
        val reached = mutableSetOf<String>()
        fun press(key: Key, times: Int) = repeat(times) {
            onNode(isFocused()).performKeyInput { pressKey(key) }
            focusedLabel()?.let { reached += it }
        }
        press(Key.DirectionDown, 2)
        press(Key.DirectionLeft, 24)
        press(Key.DirectionRight, 36)
        assertTrue(reached.containsAll(listOf("Mute", "Volume", "Audio", "Speed")), "the arrow keys reached only $reached")
    }

    @Test
    fun theSeekBarDoesNotSeekPastEitherEnd() = runComposeUiTest {
        val target = ScriptedTarget(everything, Progress(position = 0.seconds))
        showControls(target)
        onNodeWithContentDescription("Seek").requestFocus().assert(isFocused())
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionLeft) }
        assertEquals(emptyList(), target.commands(), "a left press at the start seeked")
    }

    @Test
    fun `a tap and the timeout hide the controls alike`() = runComposeUiTest {
        mainClock.autoAdvance = false
        val target = ScriptedTarget(everything.copy(status = PlaybackStatus.Playing, playRequested = true))
        val visibility = ControlsVisibility()
        showControls(target, visibility = visibility)
        mainClock.advanceTimeBy(100)
        onNodeWithContentDescription("Pause").assertExists()
        assertTrue(target.insetAsked > 0f, "the controls lifted no subtitles")

        mainClock.advanceTimeBy(3_100)
        val timedOut = hiddenState(target)

        onNodeWithContentDescription("Show controls").tapPicture()
        mainClock.advanceTimeBy(100)
        onNodeWithContentDescription("Pause").assertExists()
        onNodeWithContentDescription("Hide controls").tapPicture()
        mainClock.advanceTimeBy(100)
        assertEquals(timedOut, hiddenState(target))
    }

    /** What a hidden player shows: the picture's label, no buttons, and subtitles where they were. */
    private fun ComposeUiTest.hiddenState(target: ScriptedTarget): String {
        onNodeWithContentDescription("Pause").assertDoesNotExist()
        onNodeWithContentDescription("Seek").assertDoesNotExist()
        onNodeWithContentDescription("Show controls").assertExists()
        return "subtitles above ${target.insetAsked}"
    }

    /** The controls stay as long as an accessibility service recommends, the user's time to take action (#653). */
    @Test
    fun theControlsWaitAsLongAsAScreenReaderAsks() = runComposeUiTest {
        mainClock.autoAdvance = false
        val target = ScriptedTarget(everything.copy(status = PlaybackStatus.Playing, playRequested = true))
        val twoMinutes = object : androidx.compose.ui.platform.AccessibilityManager {
            override fun calculateRecommendedTimeoutMillis(
                originalTimeoutMillis: Long,
                containsIcons: Boolean,
                containsText: Boolean,
                containsControls: Boolean,
            ): Long = 120_000
        }
        setContent {
            CompositionLocalProvider(androidx.compose.ui.platform.LocalAccessibilityManager provides twoMinutes) {
                val source = remember { target.source() }
                val shown = remember { ControlsVisibility() }
                ControlsTimeout(shown, source.snapshot.playRequested, 3.seconds)
                Controls(source, Modifier.size(640.dp, 360.dp), shown, DefaultControlsStyle, DefaultControlsLabels, onFullScreen = {}, onPictureInPicture = {})
            }
        }
        mainClock.advanceTimeBy(5_000)
        onNodeWithContentDescription("Pause").assertExists()
        mainClock.advanceTimeBy(120_000)
        onNodeWithContentDescription("Pause").assertDoesNotExist()
    }

    @Test
    fun `a paused player keeps its controls`() = runComposeUiTest {
        mainClock.autoAdvance = false
        showControls(ScriptedTarget(everything))
        mainClock.advanceTimeBy(10_000)
        onNodeWithContentDescription("Play").assertExists()
    }

    @Test
    fun `the transport row and the seek bar stay left to right in a right to left layout`() = runComposeUiTest {
        val target = ScriptedTarget(everything)
        showControls(target, LayoutDirection.Rtl)
        val previous = onNodeWithContentDescription("Previous").fetchSemanticsNode().boundsInRoot
        val play = onNodeWithContentDescription("Play").fetchSemanticsNode().boundsInRoot
        val next = onNodeWithContentDescription("Next").fetchSemanticsNode().boundsInRoot
        assertTrue(previous.right <= play.left && play.right <= next.left, "previous $previous, play $play, next $next")

        // The left of the bar is the start of the item in either direction.
        onNodeWithContentDescription("Seek").performTouchInput { click(Offset(centerLeft.x + 7.dp.toPx(), centerLeft.y)) }
        assertEquals("seek 0s KeyframeThenRefine", target.callsSoFar().first { it.startsWith("seek") })

        // The other buttons follow the layout: the volume starts on the right.
        val mute = onNodeWithContentDescription("Mute").fetchSemanticsNode().boundsInRoot
        val fullScreen = onNodeWithContentDescription("Full screen").fetchSemanticsNode().boundsInRoot
        assertTrue(fullScreen.right <= mute.left, "mute $mute, full screen $fullScreen")
    }

    @Test
    fun `a menu lists every choice and closes on a pick`() = runComposeUiTest {
        val target = ScriptedTarget(everything)
        showControls(target)
        onNodeWithContentDescription("Audio").performClick()
        onNodeWithText("Japanese").assertIsSelected()
        onNodeWithText("English").performClick()
        onNodeWithText("Japanese").assertDoesNotExist()
        assertEquals(listOf("select Audio stream2"), target.commands())

        onNodeWithContentDescription("Quality").performClick()
        onNodeWithText("Automatic").assertIsSelected()
        onNodeWithText("720p").assertExists()
        onNodeWithContentDescription("Quality").performClick()
        onNodeWithText("Automatic").assertDoesNotExist()
    }

    /** A menu whose button went away closes, and Escape after it does not crash (#934). */
    @Test
    fun aMenuWhoseButtonVanishedClosesWithoutACrash() = runComposeUiTest {
        val target = ScriptedTarget(everything)
        showControls(target)
        onNodeWithContentDescription("Audio").requestFocus().assert(isFocused())
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Japanese").assertExists()
        // A new item with one audio track: the Audio button hides while its menu is open.
        val tracks = everything.tracks
        target.snapshot.value = everything.copy(
            tracks = tracks.copy(all = tracks.all.filterNot { it.id == TrackId(2) }),
        )
        waitForIdle()
        onNodeWithContentDescription("Audio").assertDoesNotExist()
        onNodeWithText("Japanese").assertDoesNotExist()
        onRoot().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
    }

    @Test
    fun `escape closes a menu and gives focus back to its button`() = runComposeUiTest {
        showControls(ScriptedTarget(everything))
        onNodeWithContentDescription("Speed").requestFocus().assert(isFocused())
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Normal").assert(isFocused())
        onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
        onNodeWithText("Normal").assertDoesNotExist()
        onNodeWithContentDescription("Speed").assert(isFocused())
    }

    @Test
    fun `subtitles move above the controls and back`() = runComposeUiTest {
        val target = ScriptedTarget(everything)
        val visibility = ControlsVisibility()
        showControls(target, visibility = visibility)
        waitForIdle()
        val lifted = target.insetAsked
        assertTrue(lifted > 0f && lifted < 0.5f, "lifted above $lifted")
        // The user's own position is never touched, so a memento taken now saves no lift (#648).
        assertEquals(1f, target.snapshot.value.subtitlePosition)
        runOnIdle { visibility.hide() }
        waitForIdle()
        assertEquals(0f, target.insetAsked)
        assertEquals(1f, target.snapshot.value.subtitlePosition)
    }

    @Test
    fun `a sideways finger over the picture scrubs and a mouse does not`() = runComposeUiTest {
        val target = ScriptedTarget(everything, Progress(position = 10.seconds))
        showControls(target)
        onNodeWithContentDescription("Hide controls").performTouchInput {
            swipe(Offset(width * 0.25f, height * 0.25f), Offset(width * 0.75f, height * 0.25f), durationMillis = 300)
        }
        val seeks = target.callsSoFar().filter { it.startsWith("seek") }
        // Half the width of a 100 second item, from 10 seconds.
        assertEquals("seek 1m KeyframeThenRefine", seeks.last(), seeks.toString())
        // A drag is not a tap, so the controls stay.
        onNodeWithContentDescription("Hide controls").performMouseInput {
            press()
            moveBy(Offset(200f, 0f))
            release()
        }
        assertEquals(seeks, target.callsSoFar().filter { it.startsWith("seek") })
    }

    /** The controls at [size], with every button on, and [insets] round them. */
    private fun ComposeUiTest.showAt(
        target: ScriptedTarget,
        size: DpSize,
        modifier: Modifier = Modifier,
        insets: WindowInsets = WindowInsets(0, 0, 0, 0),
        visibility: ControlsVisibility = ControlsVisibility(),
        fullScreen: Boolean = false,
    ) = setContent {
        val source = remember { target.source() }
        Controls(source, modifier.size(size), visibility, DefaultControlsStyle, DefaultControlsLabels, {}, {}, insets, fullScreen)
    }

    /** Over a white picture the times had 3 to 1, and the end of the seek bar could not be seen (#1865). */
    @Test
    fun theControlsCanBeReadOverAWhitePicture() = runComposeUiTest {
        val target = ScriptedTarget(everything)
        setContent {
            Box(Modifier.size(640.dp, 360.dp).background(Color.White)) {
                val source = remember { target.source() }
                Controls(source, Modifier.fillMaxSize(), remember { ControlsVisibility() }, DefaultControlsStyle, DefaultControlsLabels, {}, {})
            }
        }
        val pixels = onRoot().captureToImage().toPixelMap()
        fun contrast(a: Color, b: Color): Float {
            val (dark, light) = listOf(a.luminance(), b.luminance()).sorted()
            return (light + 0.05f) / (dark + 0.05f)
        }
        val bar = onNodeWithContentDescription(DefaultControlsLabels.seekBar).fetchSemanticsNode().boundsInRoot
        val middle = bar.center.y.toInt()
        val end = (bar.right - 20).toInt()
        val track = contrast(pixels[end, middle], pixels[end, bar.top.toInt() + 2])
        assertTrue(track >= 3f, "the rest of the seek bar has a contrast of $track")
        // The times stand just under the bar, and their brightest pixel is the letter itself.
        val times = List(200) { x -> List(24) { y -> pixels[8 + x, bar.bottom.toInt() + y] } }.flatten()
        val letters = contrast(times.maxBy { it.luminance() }, times.minBy { it.luminance() }).coerceAtMost(contrast(Color.White, pixels[4, bar.bottom.toInt()]))
        assertTrue(letters >= 4.5f, "the times have a contrast of $letters")
        val play = onNodeWithContentDescription("Play").fetchSemanticsNode().boundsInRoot
        val sign = contrast(Color.White, pixels[play.left.toInt() + 1, play.top.toInt() + 1])
        assertTrue(sign >= 3f, "the play sign has a contrast of $sign")
        assertTrue(pixels[320, 20].luminance() > 0.2f, "the picture stays visible above the bar")
    }

    /** The play button and the seek bar never meet, at the sizes of an inline player on a phone (#1493). */
    @Test
    fun thePlayButtonIsClearOfTheSeekBarAtEverySize() {
        for ((width, height) in listOf(320 to 180, 360 to 202, 412 to 232, 480 to 270, 640 to 360)) runComposeUiTest {
            val target = ScriptedTarget(everything)
            showAt(target, DpSize(width.dp, height.dp))
            val play = onNodeWithContentDescription("Play").fetchSemanticsNode().boundsInRoot
            val seek = onNodeWithContentDescription("Seek").fetchSemanticsNode().boundsInRoot
            assertFalse(play.overlaps(seek), "at $width by $height play is at $play and the seek bar at $seek")
            onNodeWithContentDescription("Play").performTouchInput { click(Offset(this.width / 2f, this.height * 0.9f)) }
            assertEquals(listOf("play"), target.commands(), "at $width by $height")
        }
    }

    /** What has no place is in one more menu, and every button that shows has its size (#1497). */
    @Test
    fun everyButtonOfANarrowPlayerHasItsSizeAndTheRestIsInOneMenu() {
        for (width in listOf(320, 360, 390)) for (height in listOf(180, 400)) runComposeUiTest {
            showAt(ScriptedTarget(everything), DpSize(width.dp, height.dp))
            val shown = (buttons + "More").mapNotNull { label ->
                onAllNodesWithContentDescription(label).fetchSemanticsNodes().firstOrNull()?.let { label to it.boundsInRoot }
            }
            for ((label, place) in shown) {
                assertTrue(place.width >= 47.5f * density.density && place.right <= width * density.density + 0.5f, "$label at $width: $place")
                for ((other, taken) in shown) if (other != label) assertFalse(place.overlaps(taken), "$label and $other at $width")
            }
            val labels = shown.map { it.first }
            assertTrue("Full screen" in labels && "Subtitles" in labels, "$labels")
            if ("More" !in labels) return@runComposeUiTest assertTrue(labels.containsAll(buttons), "$labels")
            onNodeWithContentDescription("More").performClick()
            for (label in buttons - labels.toSet()) onNodeWithText(label).assertExists()
        }
    }

    @Test
    fun theMenuForMoreHasTheChaptersThePictureSizeAndTheSleepTimer() = runComposeUiTest {
        val film = everything.copy(
            media = io.github.yuroyami.kiteplayer.MediaItem("film.mp4"),
            videoSize = io.github.yuroyami.kiteplayer.VideoSize(1920, 1080),
            chapters = List(40) { io.github.yuroyami.kiteplayer.Chapter(it, (it * 2).seconds, title = "Part $it") },
        )
        val target = ScriptedTarget(film, Progress(position = 61.seconds))
        showAt(target, DpSize(960.dp, 540.dp))
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Chapters").performScrollTo().performClick()
        waitForIdle()
        // The list opens at the chapter that plays.
        onNodeWithText("1:00  Part 30").assertIsDisplayed()
        onNodeWithText("0:02  Part 1").performScrollTo().performClick()
        assertEquals("seek 2s KeyframeThenRefine", target.commands().last())
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Picture size").performScrollTo().performClick()
        onNodeWithText("4:3").performScrollTo().performClick()
        assertEquals(listOf("scale Fit", "aspect 133 zoom 100"), target.commands().takeLast(2))
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Sleep timer").performScrollTo().performClick()
        onNodeWithText("30 minutes").performScrollTo().performClick()
        assertEquals("sleep ${io.github.yuroyami.kiteplayer.SleepTimer.After(30.minutes)} 10s", target.commands().last())
    }

    @Test
    fun aPinchChangesThePictureSizeAndNeitherSeeksNorToggles() = runComposeUiTest {
        val film = everything.copy(videoSize = io.github.yuroyami.kiteplayer.VideoSize(1440, 1080), shownAspect = 4f / 3f)
        val target = ScriptedTarget(film, Progress(position = 10.seconds))
        showAt(target, DpSize(640.dp, 360.dp))
        onNodeWithContentDescription("Hide controls").performTouchInput {
            val y = height * 0.2f
            down(0, Offset(width * 0.45f, y))
            down(1, Offset(width * 0.55f, y))
            for (step in 1..10) {
                updatePointerTo(0, Offset(width * (0.45f - step * 0.02f), y))
                updatePointerTo(1, Offset(width * (0.55f + step * 0.02f), y))
                move()
            }
            up(0)
            up(1)
        }
        waitForIdle()
        assertEquals(io.github.yuroyami.kiteplayer.VideoScale.Fill, target.snapshot.value.videoScale)
        assertTrue(target.snapshot.value.videoTransform.zoom > 1.5f, "${target.snapshot.value.videoTransform}")
        assertTrue(target.commands().none { it.startsWith("seek") }, "${target.commands()}")
        onNodeWithContentDescription("Play").assertExists()
    }

    @Test
    fun aMenuInsideTheMenuOfTheOthersOpensAndPicks() = runComposeUiTest {
        val target = ScriptedTarget(everything)
        showAt(target, DpSize(320.dp, 180.dp))
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Speed").performScrollTo().performClick()
        onNodeWithText("1.5x").performScrollTo().performClick()
        assertEquals(listOf("speed 1.5"), target.commands())
        onNodeWithText("1.5x").assertDoesNotExist()
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Mute").performScrollTo().performClick()
        assertEquals("muted true", target.commands().last())
        onNodeWithText("Mute").assertDoesNotExist()
    }

    /** An inset that the page consumed, or that ends before the player, moves nothing (#1495). */
    @Test
    fun insetsCountOnlyWhereThePlayerMeetsThem() {
        fun lift(insets: WindowInsets, modifier: Modifier): Float {
            val target = ScriptedTarget(everything)
            var asked = 0f
            runComposeUiTest {
                setContent {
                    // The page fills the window, whose lower edge the bars take.
                    Box(Modifier.fillMaxSize().then(modifier)) {
                        val source = remember { target.source() }
                        Controls(source, Modifier.size(640.dp, 360.dp), ControlsVisibility(), DefaultControlsStyle, DefaultControlsLabels, {}, {}, insets)
                    }
                }
                waitForIdle()
                asked = target.insetAsked
            }
            return asked
        }
        val bars = WindowInsets(0, 0, 0, 48)
        val plain = lift(WindowInsets(0, 0, 0, 0), Modifier)
        assertTrue(plain > 0f)
        assertEquals(plain, lift(bars, Modifier.consumeWindowInsets(bars)), 0.001f)
        assertEquals(plain, lift(bars, Modifier), 0.001f, "the player ends above the bars of the window")
    }

    @Test
    fun aMouseThatMovesShowsHiddenControls() = runComposeUiTest {
        val visibility = ControlsVisibility(visible = false)
        showAt(ScriptedTarget(everything.copy(playRequested = true)), DpSize(960.dp, 540.dp), visibility = visibility)
        onRoot().performMouseInput {
            moveTo(Offset(100f, 100f))
            moveTo(Offset(220f, 160f))
        }
        waitForIdle()
        assertTrue(visibility.visible, "the controls stayed hidden under a moving mouse")
    }

    @Test
    fun anUpwardFingerOverThePictureIsLeftToThePage() = runComposeUiTest {
        val target = ScriptedTarget(everything, Progress(position = 10.seconds))
        showControls(target)
        onNodeWithContentDescription("Hide controls").performTouchInput {
            swipe(Offset(width * 0.25f, height * 0.4f), Offset(width * 0.32f, height * 0.02f), durationMillis = 300)
        }
        assertEquals(emptyList(), target.commands())
    }

    @Test
    fun eachMediaKeyDoesWhatItSaysAndAHeldOneDoesItOnce() = runComposeUiTest {
        val target = ScriptedTarget(everything, Progress(position = 40.seconds))
        showControls(target)
        onNodeWithContentDescription("Seek").requestFocus()
        for (key in listOf(Key.MediaPlay, Key.MediaPause, Key.MediaNext, Key.MediaPrevious, Key.MediaFastForward, Key.MediaRewind)) {
            onRoot().performKeyInput { pressKey(key) }
        }
        val expected = listOf("play", "pause", "next", "previous", "seek 50s KeyframeThenRefine", "seek 30s KeyframeThenRefine")
        assertEquals(expected, target.commands())
        onRoot().performKeyInput {
            keyDown(Key.Spacebar)
            advanceEventTime(2_000)
            keyUp(Key.Spacebar)
        }
        assertEquals(expected + "play", target.commands())
        // A shortcut of the application is left to it.
        onRoot().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Spacebar) } }
        assertEquals(expected + "play", target.commands())
    }

    @Test
    fun aLiveStreamHasItsWindowAsABarAndAButtonToItsEdge() = runComposeUiTest {
        val window = LiveWindow(100.seconds, 200.seconds)
        val target = ScriptedTarget(everything.copy(duration = null), Progress(position = 140.seconds, liveWindow = window))
        showControls(target)
        onNodeWithContentDescription("Seek")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(40f, 0f..100f, steps = 9)))
        onNodeWithContentDescription("Live").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "-1:00")).performClick()
        assertEquals(listOf("live"), target.commands())
        target.progress.value = Progress(position = 190.seconds, liveWindow = window)
        waitForIdle()
        onNodeWithContentDescription("Live").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Live"))
    }

    @Test
    fun aWaitShowsAfterHalfASecondAndAFailedItemIsTriedAgain() = runComposeUiTest {
        mainClock.autoAdvance = false
        val target = ScriptedTarget(everything.copy(status = PlaybackStatus.Buffering, playRequested = true))
        val visibility = ControlsVisibility()
        showControls(target, visibility = visibility)
        mainClock.advanceTimeBy(300)
        onNodeWithContentDescription("Loading").assertDoesNotExist()
        mainClock.advanceTimeBy(400)
        onNodeWithContentDescription("Loading").assertExists()

        target.snapshot.value = everything.copy(
            status = PlaybackStatus.Failed, playRequested = true, error = PlaybackError.Internal("no route to the host"),
        )
        mainClock.advanceTimeBy(10_000)
        onNodeWithContentDescription("Loading").assertDoesNotExist()
        assertTrue(visibility.visible, "the controls hid the failure")
        onNodeWithContentDescription("Try again").performClick()
        assertEquals(listOf("play"), target.commands())
        target.snapshot.value = target.snapshot.value.copy(error = PlaybackError.SchemeUnsupported("rtsp://cam.test/1", "rtsp"))
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("This kind of link does not play here").assertExists()
        onNodeWithContentDescription("Try again").assertDoesNotExist()
    }

    @Test
    fun theFullScreenButtonOffersTheWayBack() = runComposeUiTest {
        showAt(ScriptedTarget(everything), DpSize(640.dp, 360.dp), fullScreen = true)
        onNodeWithContentDescription("Exit full screen").assertExists()
        onNodeWithContentDescription("Full screen").assertDoesNotExist()
    }

    @Test
    fun theTitleStandsAtTheTopBesideTheWayBack() = runComposeUiTest {
        val long = "A very long title of a film ".repeat(12).trim()
        val target = ScriptedTarget(everything.copy(media = MediaItem("a.mkv", title = long, artist = "Someone")))
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var size by mutableStateOf(DpSize(640.dp, 360.dp))
        var left = 0
        var onBack by mutableStateOf<(() -> Unit)?>({ left++ })
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                val source = remember { target.source() }
                val shown = remember { ControlsVisibility() }
                Controls(
                    source, Modifier.size(size), shown, DefaultControlsStyle, DefaultControlsLabels,
                    onFullScreen = {}, onPictureInPicture = {}, additions = ControlsAdditions(onBack = onBack),
                )
            }
        }
        fun ends() = onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot to
            onNodeWithText(long).fetchSemanticsNode().boundsInRoot
        ends().let { (back, title) -> assertTrue(back.right <= title.left && title.right <= 640 * density.density, "$back $title") }
        onNodeWithText("Someone").assertIsDisplayed()
        onNodeWithContentDescription("Back").performClick()
        assertEquals(1, left)
        direction = LayoutDirection.Rtl
        waitForIdle()
        ends().let { (back, title) -> assertTrue(back.left >= title.right, "$back $title") }
        onBack = null
        waitForIdle()
        onNodeWithText(long).assertIsDisplayed()
        size = DpSize(640.dp, 200.dp)
        waitForIdle()
        onNodeWithText(long).assertDoesNotExist()
    }

    @Test
    fun theLettersWorkButNotWhileTheViewerTypes() = runComposeUiTest {
        val target = ScriptedTarget(everything)
        var text by mutableStateOf("")
        showWithOwn(target, { DpSize(640.dp, 360.dp) }) {
            ControlsAdditions(topContent = {
                androidx.compose.foundation.text.BasicTextField(
                    text, { text = it }, Modifier.size(80.dp, 30.dp).semantics { contentDescription = "Search" },
                )
            })
        }
        onNodeWithContentDescription("Play").requestFocus()
        val root = onRoot()
        root.performKeyInput { pressKey(Key.K); pressKey(Key.Five); pressKey(Key.M); withKeyDown(Key.ShiftLeft) { pressKey(Key.Period) } }
        waitForIdle()
        assertEquals(listOf("play", "seek 50s KeyframeThenRefine", "muted true", "speed 1.25"), target.commands())
        root.performKeyInput { pressKey(Key.H) }
        waitForIdle()
        onNodeWithText("Keyboard shortcuts").assertExists()
        onNodeWithText("Shift+A: Next audio track").assertExists()
        root.performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithText("Keyboard shortcuts").assertDoesNotExist()
        val before = target.commands()
        onNodeWithContentDescription("Search").requestFocus()
        root.performKeyInput { pressKey(Key.K); pressKey(Key.M); pressKey(Key.Spacebar) }
        waitForIdle()
        assertEquals(before, target.commands())
    }

    @Test
    fun theButtonToSkipShowsWithoutTheControlsAndARemoteReachesIt() = runComposeUiTest {
        val film = everything.copy(
            status = PlaybackStatus.Playing,
            chapters = listOf(
                io.github.yuroyami.kiteplayer.Chapter(0, 0.seconds, 20.seconds, skipType = io.github.yuroyami.kiteplayer.ChapterSkipType.OpeningCredits),
                io.github.yuroyami.kiteplayer.Chapter(1, 80.seconds, skipType = io.github.yuroyami.kiteplayer.ChapterSkipType.EndCredits),
            ),
            queueOrder = listOf(0, 1, 2),
        )
        val target = ScriptedTarget(film, Progress(position = 5.seconds))
        val visibility = ControlsVisibility()
        setContent {
            val source = remember { target.source() }
            Controls(
                source, Modifier.size(640.dp, 360.dp), visibility, DefaultControlsStyle, DefaultControlsLabels, onFullScreen = null, onPictureInPicture = null,
                options = io.github.yuroyami.kiteplayer.view.PlayerControlsOptions(nextCountdown = 5.seconds),
            )
        }
        onNodeWithContentDescription("Play").requestFocus()
        visibility.hide()
        waitForIdle()
        onNodeWithText("Skip intro").performClick()
        onRoot().performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertFalse(visibility.visible)
        assertEquals(List(2) { "seek 20s KeyframeThenRefine" }, target.commands())
        target.progress.value = Progress(position = 81.seconds)
        waitForIdle()
        onNodeWithText("Next in 5").assertIsDisplayed()
        // A mouse that moves shows the controls, and the button stands above their bar then.
        visibility.show()
        waitForIdle()
        onNodeWithText("Stay here").performClick()
        waitForIdle()
        onNodeWithText("Play next").performClick()
        waitForIdle()
        assertEquals("next", target.commands().last())
    }

    @Test
    fun lockedControlsTakeNoTouchUntilALongPressOnTheLock() = runComposeUiTest {
        val film = everything.copy(status = PlaybackStatus.Playing, media = MediaItem("film.mp4"))
        val target = ScriptedTarget(film, Progress(position = 5.seconds))
        val visibility = ControlsVisibility()
        showControls(target, visibility = visibility)
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Lock the controls").performScrollTo().performClick()
        waitForIdle()
        assertTrue(visibility.locked && !visibility.visible)
        onNodeWithContentDescription("Play").assertDoesNotExist()
        onRoot().performTouchInput { click(center) }
        onRoot().performTouchInput { swipe(center, centerRight, 300) }
        onRoot().performKeyInput { pressKey(Key.K); pressKey(Key.DirectionRight) }
        waitForIdle()
        assertEquals(emptyList(), target.commands())
        assertTrue(visibility.lockShown)
        onRoot().performTouchInput { longClick(androidx.compose.ui.geometry.Offset(28f, centerY)) }
        waitForIdle()
        assertTrue(!visibility.locked && visibility.visible)
        // A held Enter opens it too, and is no press on a button.
        visibility.lock()
        waitForIdle()
        onNodeWithContentDescription("Unlock the controls").requestFocus()
        onRoot().performKeyInput { keyDown(Key.Enter); advanceEventTime(900); keyUp(Key.Enter) }
        waitForIdle()
        assertFalse(visibility.locked)
        assertEquals(emptyList(), target.commands())
    }

    @Test
    fun aPanelStaysOpenWhileItsRowsChangeThePlayer() = runComposeUiTest {
        val target = ScriptedTarget(everything.copy(videoSize = io.github.yuroyami.kiteplayer.VideoSize(640, 360), tracks = everything.tracks.copy(selectedSubtitle = TrackId(3))))
        val visibility = ControlsVisibility()
        setContent {
            val source = remember { target.source() }
            Controls(
                source, Modifier.size(640.dp, 720.dp), visibility, DefaultControlsStyle, DefaultControlsLabels, onFullScreen = null, onPictureInPicture = null,
                options = io.github.yuroyami.kiteplayer.view.PlayerControlsOptions(
                    soundParts = io.github.yuroyami.kiteplayer.view.PlayerControlsSoundPart.entries.toSet(),
                ),
            )
        }
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Sound").performScrollTo().performClick()
        onNodeWithText("Night mode").performClick()
        onNodeWithText("Night mode").assertIsOn()
        val delay = onNodeWithContentDescription("Sound delay")
        delay.performScrollTo().requestFocus()
        onRoot().performKeyInput { pressKey(Key.DirectionRight); pressKey(Key.DirectionRight) }
        waitForIdle()
        delay.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "+100 ms"))
        onNodeWithText("More treble").performScrollTo().performClick()
        assertEquals(
            listOf("night true", "sound delay 50ms", "sound delay 100ms", "equalizer [0, 0, 0, 0, 0, 1, 2, 4, 5, 6] -6"),
            target.commands(),
        )
        onNodeWithText("Close").performClick()
        onNodeWithText("Night mode").assertDoesNotExist()
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Subtitle settings").performScrollTo().performClick()
        onNodeWithText("Subtitles look like this", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("Press when a voice starts").performScrollTo().performClick()
        waitForIdle()
        assertEquals("align", target.commands().last())
        onRoot().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithText("Subtitles look like this", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun theStatisticsOpenWithAKeyAndShowGraphs() = runComposeUiTest {
        val target = ScriptedTarget(everything.copy(media = MediaItem("film.mp4")), Progress(bufferedAhead = 20.seconds))
        setContent {
            val source = remember { target.source() }
            Controls(
                source, Modifier.size(640.dp, 720.dp), remember { ControlsVisibility() }, DefaultControlsStyle, DefaultControlsLabels,
                onFullScreen = null, onPictureInPicture = null,
                options = io.github.yuroyami.kiteplayer.view.PlayerControlsOptions(showsStatistics = true),
            )
        }
        onNodeWithContentDescription("Play").requestFocus()
        onRoot().performKeyInput { pressKey(Key.D) }
        waitForIdle()
        onNodeWithText("aac").assertIsDisplayed()
        onNodeWithText("20 s").assertIsDisplayed()
        onNodeWithText("Copy as text").performClick()
        onRoot().performKeyInput { pressKey(Key.D) }
        waitForIdle()
        onNodeWithText("Copy as text").assertDoesNotExist()
    }

    @Test
    fun theWheelChangesTheVolumeAndMovesThePositionOverTheBar() = runComposeUiTest {
        val target = ScriptedTarget(everything.copy(media = MediaItem("film.mkv"), volume = 0.125f), Progress(position = 50.seconds))
        showControls(target)
        onRoot().performMouseInput { moveTo(Offset(width * 0.2f, height * 0.4f)); scroll(-1f) }
        waitForIdle()
        assertEquals(0.55f, kotlin.math.cbrt(target.snapshot.value.volume), 0.001f)
        onNodeWithText("Volume: 55 percent", useUnmergedTree = true).assertExists()
        // A trackpad sends many small parts.
        onRoot().performMouseInput { repeat(10) { scroll(0.1f) } }
        waitForIdle()
        assertEquals(0.5f, kotlin.math.cbrt(target.snapshot.value.volume), 0.001f)
        onNodeWithContentDescription("Seek").performMouseInput { moveTo(center); scroll(-2f) }
        waitForIdle()
        assertEquals("seek 1m KeyframeThenRefine", target.commands().last())
        mainClock.advanceTimeBy(1_500)
        onNodeWithText("1:00", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun theWheelIsLeftToThePageWhereTheOptionSaysSo() = runComposeUiTest {
        val target = ScriptedTarget(everything.copy(media = MediaItem("film.mkv")), Progress(position = 50.seconds))
        setContent {
            Controls(
                remember { target.source() }, Modifier.size(640.dp, 360.dp), remember { ControlsVisibility() }, DefaultControlsStyle, DefaultControlsLabels, null, null,
                options = io.github.yuroyami.kiteplayer.view.PlayerControlsOptions(wheel = io.github.yuroyami.kiteplayer.view.PlayerControlsWheel.Off),
            )
        }
        onRoot().performMouseInput { moveTo(center); scroll(-1f) }
        onNodeWithContentDescription("Seek").performMouseInput { moveTo(center); scroll(-1f) }
        waitForIdle()
        assertEquals(emptyList(), target.commands())
    }
}
