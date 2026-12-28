@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kitecanvas.vector.KitePath
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaItem
import kotlinx.coroutines.test.runTest
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A heart for the tests, in the language of an SVG file. */
internal val HeartIcon = PlayerControlsIcon("M12 21l-1.5-1.3C5.4 15.4 2 12.3 2 8.5 2 5.4 4.4 3 7.5 3c1.7 0 3.4.8 4.5 2.1C13.1 3.8 14.8 3 16.5 3 19.6 3 22 5.4 22 8.5c0 3.8-3.4 6.9-8.6 11.5z")

/** The application's own buttons in the default controls (#1772). */
class PlayerControlsButtonTest {

    private fun button(id: String, place: PlayerControlsPlace = PlayerControlsPlace.Bottom, onPress: () -> Unit = {}) =
        PlayerControlsButton(id, id.uppercase(), HeartIcon, place, onPress = onPress)

    private val top = PlayerControlsPlace.Top
    private val bottom = PlayerControlsPlace.Bottom

    private val inTheRow = SideButton.entries.filterNot { it.onlyInMore }

    @Test
    fun aMenuFewNeedStandsInTheMenuForMoreAndPushesNoOtherOut() {
        // Seven places hold the buttons but not the menu for more beside them.
        for ((room, shown) in listOf(8 to inTheRow, 7 to inTheRow - setOf(SideButton.Mute))) {
            val places = placeControls(SideButton.entries, emptyList(), room = room * 48f, topRoom = 0f, size = 48f)
            assertEquals(shown, places.side.shown)
            assertEquals(SideButton.entries.toSet() - shown.toSet(), places.side.inMore.toSet())
            assertTrue(places.hasMore)
        }
    }

    @Test
    fun aWideRowHoldsEveryButton() {
        val places = placeControls(inTheRow, listOf(bottom, top, bottom), room = 900f, topRoom = 900f, size = 48f)
        assertEquals(inTheRow, places.side.shown)
        assertEquals(listOf(0, 2), places.bottom)
        assertEquals(listOf(1), places.top)
        assertFalse(places.hasMore)
    }

    @Test
    fun aNarrowRowMovesOwnButtonsIntoTheMenuByTheRuleOfTheOthers() {
        // Six places: one is for the menu, three are for full screen, the subtitles and the audio.
        val places = placeControls(inTheRow, listOf(bottom, bottom, bottom), room = 6 * 48f, topRoom = 300f, size = 48f)
        assertEquals(listOf(SideButton.Audio, SideButton.Subtitles, SideButton.FullScreen), places.side.shown)
        assertEquals(listOf(0, 1), places.bottom)
        assertEquals(listOf(2), places.inMore)
        assertTrue(places.hasMore)
        for (room in 0..900 step 12) {
            val at = placeControls(SideButton.entries, listOf(bottom, top, bottom, top), room.toFloat(), room.toFloat(), 48f)
            assertEquals(4, (at.top + at.bottom + at.inMore).toSet().size, "a button is lost or twice at $room")
            assertEquals(SideButton.entries.toSet(), (at.side.shown + at.side.inMore).toSet(), "at $room")
            val taken = at.side.shown.size + at.bottom.size + if (at.hasMore) 1 else 0
            assertTrue(taken * 48 <= room + 1 || taken == 1, "$taken buttons in $room")
        }
    }

    @Test
    fun aTopRowWithNoRoomGivesItsButtonsToTheMenuToo() {
        val places = placeControls(listOf(SideButton.Mute), listOf(top, top, top), room = 300f, topRoom = 100f, size = 48f)
        assertEquals(listOf(0, 1), places.top)
        assertEquals(listOf(2), places.inMore)
        assertEquals(listOf(SideButton.Mute), places.side.shown)
    }

    @Test
    fun aPressRunsTheActionTheButtonHasNow() = runTest {
        val model = controlsModel(ScriptedControlsPlayer(playingSnapshot()))
        val pressed = mutableListOf<String>()
        val first = button("like") { pressed += "first" }
        model.buttons = listOf(first)
        assertEquals(listOf(first), model.state.value.buttons)
        model.press(first)
        model.buttons = listOf(first.copy(isOn = true) { pressed += "second" })
        assertEquals(true, model.state.value.buttons.single().isOn)
        model.press(first)
        model.buttons = listOf(first.copy(isEnabled = false))
        model.press(first)
        model.buttons = emptyList()
        model.press(first)
        assertEquals(listOf("first", "second"), pressed)
    }

    @Test
    fun oneNameIsOneButton() = runTest {
        val model = controlsModel(ScriptedControlsPlayer(playingSnapshot()))
        model.buttons = listOf(button("a"), button("b"), button("a"))
        assertEquals(listOf("a", "b"), model.state.value.buttons.map { it.id })
    }

    @Test
    fun aHiddenButtonHasNoPlace() = runTest {
        val items = List(2) { MediaItem("item$it.mp4") }
        val player = ScriptedControlsPlayer(playingSnapshot().copy(queue = items, queueIndex = 0, queueOrder = listOf(0, 1)))
        val model = controlsModel(player)
        assertTrue(model.state.value.hasQueue)
        assertEquals(listOf(SideButton.Mute, SideButton.Speed), model.state.value.sideButtons())
        model.hiddenButtons = setOf(PlayerControlsStandardButton.Speed, PlayerControlsStandardButton.PreviousAndNext)
        assertFalse(model.state.value.hasQueue)
        assertFalse(model.state.value.offers(PlayerControlsMenu.Speed))
        assertEquals(listOf(SideButton.Mute), model.state.value.sideButtons())
        model.hiddenButtons = setOf(PlayerControlsStandardButton.Volume)
        assertEquals(listOf(SideButton.Speed), model.state.value.sideButtons())
    }

    @Test
    fun theButtonAndItsIconKeepTheContractOfADataClass() {
        val icon = PlayerControlsIcon("M2 2h20v20z")
        assertGrowsLikeADataClass(icon, icon.copy(), listOf("pathData", "stroked"), listOf(icon.copy(pathData = "M2 2h20z"), icon.copy(stroked = true)))
        val base = button("a")
        assertGrowsLikeADataClass(
            base,
            base.copy(),
            listOf("id", "name", "icon", "place", "isOn", "isEnabled"),
            listOf(
                base.copy(id = "b"), base.copy(name = "b"), base.copy(icon = icon), base.copy(place = top),
                base.copy(isOn = false), base.copy(isEnabled = false),
            ),
        )
        assertFalse(base == base.copy(onPress = { error("another action") }))
        assertTrue(base.looksLike(base.copy(onPress = { error("another action") })))
    }

    @Test
    fun aPathIsReadAsAnSvgFileHoldsIt() {
        fun points(data: String): List<List<Double>> = parsePathData(data).segments.map { segment ->
            when (segment) {
                is KitePath.Segment.MoveTo -> listOf(segment.x, segment.y)
                is KitePath.Segment.LineTo -> listOf(segment.x, segment.y)
                is KitePath.Segment.CurveTo -> listOf(segment.x1, segment.y1, segment.x2, segment.y2, segment.x3, segment.y3)
                else -> emptyList()
            }
        }
        assertEquals(points("M1 2L4 2L4 6L1 6Z"), points("m1,2h3v4H1z"))
        assertEquals(points("M1 2L4 2L4 6"), points("M1 2 4 2 4 6"))
        assertEquals(points("M.5.5L1.5-2"), points("m0.5 0.5 1-2.5"))
        assertEquals(points("M0 0C1 1 2 1 3 0C4-1 5-1 6 0"), points("M0 0c1 1 2 1 3 0s2-1 3 0"))
        // After a close the next line starts where the subpath did.
        assertEquals(points("M5 5L9 5ZM5 5L5 9"), points("M5 5h4zv4"))
    }

    @Test
    fun anArcStaysOnItsCircle() {
        // Half a turn round (12, 12), with the flags written together as an icon set does.
        val arc = parsePathData("M4 12a8 8 0 0116 0").segments.drop(1).map { it as KitePath.Segment.CurveTo }
        assertEquals(20.0, arc.last().x3, 1e-9)
        assertEquals(12.0, arc.last().y3, 1e-9)
        for (piece in arc) assertEquals(8.0, hypot(piece.x3 - 12, piece.y3 - 12), 1e-9)
        assertEquals(4.0, arc.first().y3, 1e-9, "the arc goes over the top")
        val under = parsePathData("M4 12a8 8 0 1 0 16 0").segments[1] as KitePath.Segment.CurveTo
        assertEquals(20.0, under.y3, 1e-9)
    }

    @Test
    fun aTextThatIsNoPathIsRefused() {
        for (broken in listOf("", "  ", "heart", "L1 2", "M1", "M1 2 L", "M1 2 X3", "M1 2 A8 8 0 2 1 3 4", "M1 2 L3 -")) {
            assertFailsWith<IllegalArgumentException>("'$broken' was read") { PlayerControlsIcon(broken) }
        }
    }
}
