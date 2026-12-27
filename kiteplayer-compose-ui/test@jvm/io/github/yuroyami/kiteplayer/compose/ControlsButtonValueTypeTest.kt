package io.github.yuroyami.kiteplayer.compose

import io.github.yuroyami.kiteplayer.view.PlayerControlsPlace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** The button is a plain class with hand-written equals, hashCode, toString and copy (#676). */
class ControlsButtonValueTypeTest {
    @Test
    fun eachPropertyTakesPart() {
        val base = KitePlayerControlsButton("like", "Like", ControlIcons.Play) {}
        assertEquals(base, base.copy())
        assertEquals(base.hashCode(), base.copy().hashCode())
        val changed = listOf(
            base.copy(id = "b"), base.copy(name = "b"), base.copy(icon = ControlIcons.Pause), base.copy(place = PlayerControlsPlace.Top),
            base.copy(isOn = true), base.copy(isEnabled = false), base.copy(onPress = { error("another action") }),
        )
        for (value in changed) {
            assertNotEquals(base, value)
            assertNotEquals(base.hashCode(), value.hashCode(), "$value")
            assertNotEquals(base.toString(), value.toString())
        }
    }
}
