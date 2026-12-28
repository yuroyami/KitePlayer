@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.Tracks
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JRadioButton
import javax.swing.JSlider
import javax.swing.KeyStroke
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The panel of the desktop view, which Swing draws (#1744). */
class AwtPanelTest {
    @Test
    fun theControlsChangeThePlayerAndFollowIt() = runTest {
        val film = playingSnapshot(duration = 100).copy(
            tracks = Tracks(all = listOf(TrackInfo(TrackId(1), TrackKind.Audio, "ac3", channels = 6)), selectedAudio = TrackId(1)),
        )
        val player = ScriptedControlsPlayer(film)
        val model = controlsModel(player)
        model.options = PlayerControlsOptions(soundParts = PlayerControlsSoundPart.entries.toSet())
        model.openPanel(PlayerControlsPanel.Sound)
        val panel = AwtPanel(model)
        panel.show(model.state.value)
        val night = panel.controls.getValue("night") as JCheckBox
        val band = panel.controls.getValue("band 0") as JSlider
        assertEquals("Night mode", night.text)
        assertEquals("31 Hz" to "0 dB", band.accessibleContext.let { it.accessibleName to it.accessibleDescription })
        night.doClick(0)
        (panel.controls.getValue("curve MoreBass") as JRadioButton).doClick(0)
        assertTrue(night.isSelected)
        assertEquals(18, band.value)
        band.value = 13
        assertEquals(
            listOf("night true", "equalizer [6, 5, 4, 2, 0, 0, 0, 0, 0, 0] -6", "equalizer [1, 5, 4, 2, 0, 0, 0, 0, 0, 0] -5"),
            player.calls.filterNot { "inset" in it },
        )
        player.state.value = film.copy(nightMode = false)
        runCurrent()
        panel.show(model.state.value)
        assertSame(night, panel.controls.getValue("night"), "the control under the pointer stays")
        assertTrue(!night.isSelected && band.value == 12)
        // Escape closes it.
        val close = panel.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0))
        panel.actionMap.get(close).actionPerformed(ActionEvent(panel, 0, null))
        assertNull(model.state.value.panel)
    }
}
