package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The app moves the sound to another output device while the item plays (#1182). */
class AudioOutputDeviceChangeTest {

    private val headphones = ScriptedSink()

    private fun TestScope.playing(harness: CoreHarness): KitePlayer {
        harness.output.deviceSinks = mutableMapOf("speakers" to ScriptedSink(), "headphones" to headphones, "broken" to null)
        backgroundScope.launch { headphones.runDevice(harness.clock) }
        return KitePlayer(harness.core)
    }

    private fun PlaybackException.device() = (error as PlaybackError.AudioDeviceUnavailable).device

    @Test
    fun theSoundMovesAndThePositionGoesOn() = runTest {
        val harness = CoreHarness(this)
        val player = playing(harness)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(500.milliseconds)
        assertEquals(listOf("speakers", "headphones", "broken"), player.audioOutputDevices.first().map { it.id })
        assertNull(player.state.value.audioSettings.outputDeviceId)

        val before = harness.core.position().inWholeMilliseconds
        val pictures = harness.renderer!!.presentations.size
        val change = async { player.setAudioOutputDevice("headphones") }
        harness.run(1.seconds)
        change.await()

        assertTrue(harness.sink.closed, "the old device is let go")
        assertTrue(headphones.framesPlayed > 20_000, "${headphones.framesPlayed}")
        val moved = harness.core.position().inWholeMilliseconds - before
        assertTrue(moved in 900..1_100, "the position runs on, and moved $moved ms in one second")
        assertTrue(harness.renderer!!.presentations.size > pictures + 10, "the picture plays on")
        assertEquals("headphones", player.state.value.audioSettings.outputDeviceId)
        assertEquals(PlaybackStatus.Playing, player.state.value.status)
        assertEquals("headphones", player.memento().audioOutputDevice)
        harness.close()
    }

    @Test
    fun aDeviceThatIsGoneOrDoesNotOpenLeavesTheOldOnePlaying() = runTest {
        val harness = CoreHarness(this)
        val player = playing(harness)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(500.milliseconds)
        for (id in listOf("unplugged", "broken")) {
            val before = harness.sink.framesPlayed
            val change = async { runCatching { player.setAudioOutputDevice(id) }.exceptionOrNull() }
            harness.run(1.seconds)
            assertEquals(id, (change.await() as PlaybackException).device())
            assertTrue(harness.sink.framesPlayed - before > 30_000, "the old device plays on after $id")
            assertNull(player.state.value.audioSettings.outputDeviceId)
            assertEquals(PlaybackStatus.Playing, player.state.value.status)
        }
        harness.close()
    }

    @Test
    fun aChoiceBeforeTheOpenAndOneAfterTheEndHold() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 1_000_000))
        val player = playing(harness)
        val early = async { player.setAudioOutputDevice("headphones") }
        harness.run(50.milliseconds)
        early.await()
        harness.openWithRenderer()
        harness.core.play()
        harness.run(3.seconds)
        assertEquals(0, harness.sink.openCount)
        assertTrue(headphones.framesPlayed > 30_000, "${headphones.framesPlayed}")
        assertEquals(PlaybackStatus.Ended, player.state.value.status)

        val late = async { player.setAudioOutputDevice(null) }
        harness.run(100.milliseconds)
        late.await()
        assertNull(player.state.value.audioSettings.outputDeviceId)
        harness.core.seek(Pts(0), SeekMode.Precise)
        harness.core.play()
        harness.run(500.milliseconds)
        assertTrue(headphones.closed, "the replay moves to the default device")
        assertTrue(harness.sink.framesPlayed > 10_000, "${harness.sink.framesPlayed}")
        harness.close()
    }

    @Test
    fun aPlatformThatOwnsTheRouteRefusesAChoice() = runTest {
        val harness = CoreHarness(this)
        val player = KitePlayer(harness.core)
        assertEquals(emptyList(), player.audioOutputDevices.first())
        val refused = assertFailsWith<PlaybackException> { player.setAudioOutputDevice("headphones") }
        assertEquals("headphones", refused.device())
        harness.close()
    }

    @Test
    fun aRestoreGoesBackToTheDeviceOrToTheDefaultWhenItIsGone() = runTest {
        for (gone in listOf(false, true)) {
            val harness = CoreHarness(this)
            val player = playing(harness)
            harness.attachRenderer()
            val saved = player.memento().copy(
                queue = listOf(MediaItem("scripted://one")), queueIndex = 0,
                audioOutputDevice = if (gone) "unplugged" else "headphones",
            )
            assertEquals(saved, PlayerMemento.fromProperties(saved.asProperties()))
            val back = async { player.restore(saved) }
            harness.run(500.milliseconds)
            back.await()
            assertEquals(if (gone) null else "headphones", player.state.value.audioSettings.outputDeviceId)
            assertEquals(if (gone) 1 else 0, harness.sink.openCount)
            assertEquals(
                if (gone) 1 else 0,
                harness.core.warningHistory().count { it.warning is PlaybackWarning.AudioDeviceChanged },
            )
            harness.close()
        }
    }
}
