@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.AudioOutputMode
import io.github.yuroyami.kiteplayer.AudioOutputState
import io.github.yuroyami.kiteplayer.EqualizerFilter
import io.github.yuroyami.kiteplayer.EqualizerFilterKind
import io.github.yuroyami.kiteplayer.EqualizerSettings
import io.github.yuroyami.kiteplayer.HwdecKind
import io.github.yuroyami.kiteplayer.HwdecStatus
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStats
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.Tracks
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The panels that change the sound (#1744) and the subtitles (#1626). */
class ControlsPanelsTest {
    private val film = playingSnapshot(duration = 100).copy(
        media = MediaItem("film.mkv"),
        videoSize = VideoSize(1920, 1080),
        tracks = Tracks(
            all = listOf(
                TrackInfo(TrackId(1), TrackKind.Audio, "ac3", channels = 6),
                TrackInfo(TrackId(2), TrackKind.Subtitle, "subrip", language = "eng"),
                TrackInfo(TrackId(3), TrackKind.Subtitle, "subrip", language = "fre"),
            ),
            selectedAudio = TrackId(1),
            selectedSubtitle = TrackId(2),
        ),
    )
    private val allSound = PlayerControlsOptions(soundParts = PlayerControlsSoundPart.entries.toSet())

    private fun PlayerControlsModel.row(key: String) = state.value.rows.first { it.key == key }
    private fun ScriptedControlsPlayer.changes() = calls.filterNot { "inset" in it }

    @Test
    fun anAppThatSaysNothingHasNoSoundPanel() = runTest {
        val model = controlsModel(ScriptedControlsPlayer(film))
        assertEquals(setOf(PlayerControlsPanel.Subtitles), model.state.value.panels)
        model.openPanel(PlayerControlsPanel.Sound)
        assertNull(model.state.value.panel)
        model.options = allSound
        assertTrue(SideButton.Sound in model.state.value.sideButtons())
        model.hiddenButtons = setOf(PlayerControlsStandardButton.Sound, PlayerControlsStandardButton.SubtitleLook)
        assertEquals(emptySet(), model.state.value.panels)
    }

    @Test
    fun eachRowOfTheSoundChangesThePlayer() = runTest {
        val player = ScriptedControlsPlayer(film)
        val model = controlsModel(player)
        model.options = allSound
        SideButton.Sound.act(model)
        assertEquals(PlayerControlsPanel.Sound, model.state.value.panel)
        model.pressRow("night")
        model.moveRow("speech", 1)
        model.moveRow("speech", 5)
        model.moveRow("sound delay", -1)
        model.moveRow("sound delay", -1)
        model.pressRow("curve MoreBass")
        model.setRow("band 9", 14)
        model.pressRow("reset")
        assertEquals(
            listOf(
                "night true", "speech 3000", "speech 9000", "sound delay -50ms", "sound delay -100ms",
                "equalizer [6, 5, 4, 2, 0, 0, 0, 0, 0, 0] -6", "equalizer [6, 5, 4, 2, 0, 0, 0, 0, 0, 2] -6",
                "night false", "speech 0", "sound delay 0s", "equalizer [0, 0, 0, 0, 0, 0, 0, 0, 0, 0] 0",
            ),
            player.changes(),
        )
    }

    @Test
    fun aHeadphoneProfileStaysUnderTheBands() = runTest {
        val profile = EqualizerSettings.parse("Preamp: -6 dB\nFilter 1: ON PK Fc 125 Hz Gain -2.7 dB Q 0.55")
        val player = ScriptedControlsPlayer(film.copy(equalizer = profile))
        val model = controlsModel(player)
        model.options = allSound
        model.openPanel(PlayerControlsPanel.Sound)
        model.setRow("band 9", 16)
        assertEquals(profile.filters, player.state.value.equalizer.filters)
        assertEquals(-10f, player.state.value.equalizer.preampDb)
        model.pressRow("curve Flat")
        assertEquals(profile, player.state.value.equalizer)
    }

    @Test
    fun aChangeOfTheAppShowsInTheOpenPanel() = runTest {
        val player = ScriptedControlsPlayer(film)
        val model = controlsModel(player)
        model.options = allSound
        model.openPanel(PlayerControlsPanel.Sound)
        assertFalse(model.row("night").isOn)
        assertTrue(model.row("curve Flat").isOn)
        player.state.value = film.copy(
            nightMode = true, dialogueLevelDb = 6f, audioDelay = (-150).milliseconds,
            equalizer = EqualizerSettings(List(10) { if (it == 5) 3f else 0f }),
        )
        runCurrent()
        assertTrue(model.row("night").isOn)
        assertEquals("Medium", model.row("speech").value)
        assertEquals("-150 ms", model.row("sound delay").value)
        assertEquals("1 kHz" to "+3 dB", model.row("band 5").let { it.label to it.value })
        assertTrue(model.state.value.rows.none { it.kind == PlayerControlsRowKind.Choice && it.isOn })
    }

    @Test
    fun whatTheSoundCannotDoDoesNotShow() = runTest {
        val player = ScriptedControlsPlayer(film.copy(audioOutput = AudioOutputState(AudioOutputMode.Passthrough, 6, 48_000, "ac3")))
        val model = controlsModel(player)
        model.options = allSound
        model.openPanel(PlayerControlsPanel.Sound)
        assertEquals(listOf("sound delay", "reset"), model.state.value.rows.map { it.key })
        // A device with a centre speaker, and a sound with no centre channel, have no voices to raise.
        player.state.value = film.copy(audioOutput = AudioOutputState(AudioOutputMode.Pcm, 6, 48_000))
        runCurrent()
        assertTrue(model.state.value.rows.none { it.key == "speech" })
        // With no sound at all the open panel closes, and the controls hide again.
        player.state.value = film.copy(tracks = Tracks())
        runCurrent()
        assertNull(model.state.value.panel)
        advanceTimeBy(4.seconds)
        assertFalse(model.state.value.visible)
    }

    @Test
    fun anOpenPanelKeepsTheControlsUp() = runTest {
        val model = controlsModel(ScriptedControlsPlayer(film))
        model.openPanel(PlayerControlsPanel.Subtitles)
        advanceTimeBy(60.seconds)
        assertTrue(model.state.value.visible)
        model.closePanel()
        advanceTimeBy(4.seconds)
        assertFalse(model.state.value.visible)
        model.openPanel(PlayerControlsPanel.Subtitles)
        model.lock()
        assertNull(model.state.value.panel)
        model.openPanel(PlayerControlsPanel.Subtitles)
        assertNull(model.state.value.panel, "a locked player opens nothing")
    }

    @Test
    fun eachValueOfTheSubtitlesStopsAtItsLimits() = runTest {
        val player = ScriptedControlsPlayer(film.copy(subtitleStyle = SubtitleStyleOverride(bold = true)))
        val model = controlsModel(player)
        model.openPanel(PlayerControlsPanel.Subtitles)
        assertEquals("100 percent", model.row("size").value)
        assertEquals("Bottom", model.row("place").value)
        for (key in listOf("size", "place", "background", "subtitle delay")) {
            model.setRow(key, 1000)
            model.moveRow(key, 1)
        }
        assertEquals(listOf("size 2000", "place 500", "box ff000000", "delay 10s"), player.changes())
        assertEquals("50 percent up", model.row("place").value)
        assertEquals(2f, model.row("example").textScale)
        assertEquals(0xFF000000.toInt(), model.row("example").backgroundColor)
        player.calls.clear()
        for (key in listOf("size", "place", "background", "subtitle delay")) model.setRow(key, -1)
        assertEquals(listOf("size 500", "place 1000", "box null", "delay -10s"), player.changes())
        assertEquals(true, player.state.value.subtitleStyle?.bold, "the style of the app stays")
    }

    @Test
    fun aDelayOfTheAppFurtherOutKeepsItsPlace() = runTest {
        val player = ScriptedControlsPlayer(film.copy(subtitleDelay = 30.seconds))
        val model = controlsModel(player)
        model.openPanel(PlayerControlsPanel.Subtitles)
        model.moveRow("subtitle delay", -1)
        assertEquals(listOf("delay 29.95s"), player.changes())
    }

    /** What the app set for the headphones is not the viewer's to lose (review of #1744). */
    @Test
    fun settingAllBackKeepsTheHeadphoneProfile() = runTest {
        val filters = listOf(EqualizerFilter(EqualizerFilterKind.Peak, 1_000f, 3f, 1f))
        val now = EqualizerSettings(List(10) { if (it == 0) 6f else 0f }, -9f, filters)
        val row = PlayerControlsRow("reset", PlayerControlsRowKind.Button, "Reset")
        val changes = pressChanges(PlayerControlsPanel.Sound, row, film.copy(equalizer = now), allSound)
        assertEquals(EqualizerSettings(EqualizerSettings.Flat.gainsDb, -3f, filters), changes.filterIsInstance<PanelChange.Equalizer>().single().value)
    }

    @Test
    fun aSecondTrackIsChosenAndOneEntrySetsAllBack() = runTest {
        val player = ScriptedControlsPlayer(film.copy(subtitleScale = 1.5f, subtitlePosition = 0.8f, subtitleDelay = 2.seconds))
        val model = controlsModel(player)
        model.openPanel(PlayerControlsPanel.Subtitles)
        assertEquals(listOf("second off", "second 3"), model.state.value.rows.filter { it.kind == PlayerControlsRowKind.Choice }.map { it.key })
        model.pressRow("second 3")
        model.pressRow("align")
        model.pressRow("reset")
        runCurrent()
        assertTrue(player.changes().containsAll(listOf("second ${TrackId(3)}", "align", "size 1000", "place 1000", "box null", "delay ${Duration.ZERO}", "second null")), player.changes().toString())
    }

    @Test
    fun theStatisticsAreReadOnlyWhileTheyShowAndCopyNoAddress() = runTest {
        val secret = "https://user:pass@host.example/film.mkv?sig=5ecret"
        val signed = film.copy(
            media = MediaItem(secret, title = "Film $secret"),
            tracks = film.tracks.copy(
                all = film.tracks.all + TrackInfo(TrackId(9), TrackKind.Video, "h264", title = secret, frameRate = 23.976, bitrate = 4_200_000),
                selectedVideo = TrackId(9),
            ),
        )
        val player = ScriptedControlsPlayer(signed, Progress(bufferedAhead = 12.5.seconds))
        player.stats.value = PlaybackStats(
            decodedVideoFrames = 1200, droppedFramesLate = 3, avDrift = 12.milliseconds, ioBytesPerSecond = 250_000,
            hardwareDecode = HwdecStatus.HardwareZeroCopy(HwdecKind.MediaCodec),
        )
        val model = controlsModel(player)
        var copied = ""
        model.copyText = { copied = it }
        model.viewSize = VideoSize(1280, 720)
        val press = { model.key(PlayerControlsKey.D, shift = false, repeated = false, openMenu = {}, showShortcuts = {}) }
        assertFalse(press(), "the key belongs to the application until the option is on")
        model.options = PlayerControlsOptions(showsStatistics = true)
        assertTrue(press())
        advanceTimeBy(2.seconds + 1.milliseconds)
        assertEquals(List(3) { 1f }, model.row("Buffer").points)
        advanceTimeBy(100.seconds)
        assertEquals(61, model.row("Network").points.size)
        model.pressRow("copy")
        assertEquals(
            """
            Video: h264, 1920 x 1080, 24 fps, 4.2 Mbit/s
            Audio: ac3, 6 channels
            Decoder: Hardware, MediaCodec
            Shown in: 1280 x 720
            Dropped pictures: 3 / 1200
            Picture against sound: +12 ms
            Buffer: 12.5 s
            Network: 2 Mbit/s
            """.trimIndent(),
            copied,
        )
        assertTrue(press())
        assertNull(model.state.value.panel)
        player.stats.value = PlaybackStats()
        advanceTimeBy(5.seconds)
        assertEquals(emptyList(), model.state.value.rows)
    }
}
