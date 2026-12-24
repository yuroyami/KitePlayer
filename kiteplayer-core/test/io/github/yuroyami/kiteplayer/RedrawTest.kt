package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest

/**
 * A held picture drawn again (#438, #463). A paused or ended player decodes the picture on screen
 * once more when asked, or when its look changes on a renderer that cannot redraw from a copy, and
 * keeps its position and its status. A playing player and a renderer that redraws by itself get
 * nothing.
 */
class RedrawTest {

    private suspend fun CoreHarness.pausedAt(after: kotlin.time.Duration): KitePlayer {
        val player = KitePlayer(core)
        openWithRenderer()
        player.play()
        run(after)
        player.pause()
        run(300.milliseconds)
        return player
    }

    private fun CoreHarness.status() = core.snapshots.value.status

    private fun CoreHarness.seeksCompleted() = events.count { it is PlayerEvent.SeekCompleted }

    @Test
    fun aRedrawOfAPausedPlayerDrawsThePictureAgainAndMovesNothing() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        val player = harness.pausedAt(2.seconds)
        val renderer = assertNotNull(harness.renderer)
        val before = renderer.count
        val shown = renderer.timestamps.last()
        val position = player.position()
        val seeks = harness.seeksCompleted()

        player.redrawPicture()
        harness.run(1.seconds)

        assertTrue(renderer.count > before, "nothing was drawn again")
        assertEquals(shown, renderer.timestamps.last(), "another picture than the one on screen was drawn")
        assertEquals(position, player.position(), "the redraw moved the position")
        assertEquals(PlaybackStatus.Paused, harness.status())
        assertEquals(seeks, harness.seeksCompleted(), "the redraw announced itself as a seek")
        harness.close()
    }

    @Test
    fun aRedrawOfAnEndedPlayerDrawsItsLastFrameAndStaysEnded() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 3_000_000))
        val player = KitePlayer(harness.core)
        harness.openWithRenderer()
        player.play()
        harness.run(5.seconds)
        assertEquals(PlaybackStatus.Ended, harness.status())
        val renderer = assertNotNull(harness.renderer)
        val before = renderer.count
        val last = renderer.timestamps.last()
        val position = player.position()
        val endedEvents = harness.events.count { it is PlayerEvent.Ended }

        player.redrawPicture()
        harness.run(2.seconds)

        assertTrue(renderer.count > before, "nothing was drawn again")
        assertEquals(last, renderer.timestamps.last(), "the last frame was not the one drawn again")
        assertEquals(PlaybackStatus.Ended, harness.status())
        assertEquals(position, player.position(), "the redraw moved the position of an ended player")
        assertEquals(endedEvents, harness.events.count { it is PlayerEvent.Ended }, "the end was announced again")

        // Play still starts it from the beginning.
        player.play()
        harness.run(500.milliseconds)
        assertEquals(PlaybackStatus.Playing, harness.status())
        assertTrue(player.position() < 1.seconds, "play went on from ${player.position()}")
        harness.close()
    }

    @Test
    fun aChangeOfLookWhilePausedRedrawsOnlyARendererThatCannotItself() = runTest {
        val keeps = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        val keepsPlayer = keeps.pausedAt(2.seconds)
        val keepsBefore = assertNotNull(keeps.renderer).count
        keepsPlayer.setVideoAdjustments(VideoAdjustments(brightness = 0.5f))
        keeps.run(1.seconds)
        assertEquals(keepsBefore, keeps.renderer?.count, "a renderer that keeps its picture was redrawn by decoding")
        keeps.close()

        val android = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        assertNotNull(android.renderer).redrawsHeldPictureOverride = false
        val player = android.pausedAt(2.seconds)
        val renderer = assertNotNull(android.renderer)
        val position = player.position()
        for ((change, apply) in listOf<Pair<String, () -> Unit>>(
            "adjustments" to { player.setVideoAdjustments(VideoAdjustments(brightness = 0.5f)) },
            "scale" to { player.setVideoScale(VideoScale.Fill) },
            "framing" to { player.setVideoTransform(VideoTransform(zoom = 1.5f)) },
        )) {
            val before = renderer.count
            apply()
            android.run(1.seconds)
            assertTrue(renderer.count > before, "a change of $change was not drawn")
        }
        assertEquals(position, player.position())
        assertEquals(PlaybackStatus.Paused, android.status())
        android.close()
    }

    /** Android's view moves and scales the Surface, so a pinch on a paused picture decodes nothing (#1398). */
    @Test
    fun aHostThatFramesTheHeldPictureIsDecodedForOnlyWhenItTurns() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        val renderer = assertNotNull(harness.renderer)
        renderer.redrawsHeldPictureOverride = false
        renderer.framesHeldPictureOverride = true
        val player = harness.pausedAt(2.seconds)
        val before = renderer.count
        for (step in 1..20) player.setVideoTransform(VideoTransform(zoom = 1f + step / 20f, panX = 0.1f, aspectOverride = 2f))
        harness.run(1.seconds)
        assertEquals(before, renderer.count, "a zoom decoded the picture again")
        player.setVideoTransform(VideoTransform(zoom = 2f, rotationDegrees = 90))
        harness.run(1.seconds)
        assertTrue(renderer.count > before, "the turned picture was not drawn")
        harness.close()
    }

    /**
     * Thirty values in a row, as a slider gives, cost no more redraws than the engine can serve: one
     * runs and the next waits with the newest value, so the redraws never fall behind (#463). Each
     * read takes 10 ms here, so a redraw that decodes from a keyframe takes a while.
     */
    @Test
    fun aDraggedSliderCoalescesIntoAFewRedraws() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000, readDelayUs = 10_000))
        assertNotNull(harness.renderer).redrawsHeldPictureOverride = false
        val player = harness.pausedAt(2.seconds)
        val renderer = assertNotNull(harness.renderer)
        val before = renderer.count
        val seeksBefore = harness.source.seeks
        repeat(30) { step ->
            player.setVideoAdjustments(VideoAdjustments(brightness = step / 60f))
            harness.run(10.milliseconds)
        }
        harness.run(3.seconds)
        val redraws = harness.source.seeks - seeksBefore
        assertTrue(redraws in 1..10, "$redraws redraws for thirty values")
        assertTrue(renderer.count > before, "nothing was drawn")
        assertEquals(VideoAdjustments(brightness = 29 / 60f), renderer.adjustments, "the last value did not stand")
        harness.close()
    }

    /** A player opened paused before its view was ready showed black until play (#1501). */
    @Test
    fun aViewThatBecomesReadyBringsThePausedPictureAgain() = runTest {
        for (keepsPicture in listOf(false, true)) {
            val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
            val renderer = assertNotNull(harness.renderer)
            renderer.redrawsHeldPictureOverride = keepsPicture
            harness.openWithRenderer()
            harness.run(500.milliseconds)
            val before = renderer.count
            renderer.emit(io.github.yuroyami.kiteplayer.spi.RendererEvent.SurfaceAvailable)
            harness.run(1.seconds)
            assertEquals(keepsPicture, renderer.count == before)
            assertEquals(PlaybackStatus.Paused, harness.status())
            harness.close()
        }
    }

    /** The last picture of a closed player stayed in the view for as long as the page was open (#1500). */
    @Test
    fun closeTakesThePictureOff() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 12_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        val renderer = assertNotNull(harness.renderer)
        // The open cleared the one before.
        val before = renderer.clearedAt.toList()
        harness.close()
        assertEquals(before + renderer.count, renderer.clearedAt, "the clear comes once, after the last frame")
    }

    @Test
    fun aPlayingPlayerIsNeverRedrawnByDecoding() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        assertNotNull(harness.renderer).redrawsHeldPictureOverride = false
        val player = KitePlayer(harness.core)
        harness.openWithRenderer()
        player.play()
        harness.run(1.seconds)
        val seeksBefore = harness.backend.sessions.last().scriptedSource.seeks
        player.setVideoAdjustments(VideoAdjustments(brightness = 0.5f))
        player.redrawPicture()
        harness.run(1.seconds)
        assertEquals(seeksBefore, harness.source.seeks, "a playing player was sought to redraw")
        assertEquals(PlaybackStatus.Playing, harness.status())
        harness.close()
    }

    /** A subtitle setting changed while paused shows once its new overlay is out, on the picture (#463). */
    @Test
    fun aSubtitleSettingWhilePausedRedrawsAfterItsOverlay() = runTest {
        val script = MediaScript(
            durationUs = 20_000_000,
            subtitleCues = listOf(SubtitleCue.Text(0, 10_000_000, listOf(StyledSpan("a long line")))),
        )
        val harness = CoreHarness(this, script = script)
        assertNotNull(harness.renderer).redrawsHeldPictureOverride = false
        val player = harness.pausedAt(2.seconds)
        val renderer = assertNotNull(harness.renderer)
        val framesBefore = renderer.count
        val overlaysBefore = renderer.overlays.size

        player.setSubtitleScale(1.5f)
        harness.run(1.seconds)

        assertTrue(renderer.overlays.size > overlaysBefore, "the new size published no overlay")
        assertTrue(renderer.count > framesBefore, "the new size was not drawn on the paused picture")
        assertEquals(PlaybackStatus.Paused, harness.status())
        harness.close()
    }

    /** Where the blocks of sound handed to the output start, since the last cut. */
    private class HeardFrom : AudioTap {
        val starts = mutableListOf<Long>()

        override fun onAudio(pts: Pts, interleaved: FloatArray, frames: Int, format: AudioFormat) {
            starts += pts.micros
        }

        override fun onDiscontinuity() = starts.clear()
    }

    /**
     * A slide show has seconds between its pictures, so the picture on screen stands far before the
     * position. Reading that picture again leaves the sound where it was (#1825).
     */
    @Test
    fun aRedrawKeepsTheSoundOfTheHeldPosition() = runTest {
        val slides = MediaScript(
            durationUs = 20_000_000,
            videoTimestampsUs = listOf(0L, 10_000_000L, 18_000_000L),
            videoKeyframesUs = setOf(0L, 10_000_000L, 18_000_000L),
        )
        for (how in listOf("capture", "capture then pause", "redraw")) {
            val harness = CoreHarness(this, script = slides)
            val player = KitePlayer(harness.core)
            val heard = HeardFrom()
            player.attachAudioTap(heard)
            harness.openWithRenderer()
            player.seek(5.seconds)
            var from = 5.seconds
            when (how) {
                "capture" -> assertEquals(Duration.ZERO, player.captureFrame().pts.micros.microseconds)
                "redraw" -> player.redrawPicture()
                else -> {
                    player.play()
                    harness.run(1.seconds)
                    val capture = async { player.captureFrame() }
                    harness.run(20.milliseconds)
                    player.pause()
                    assertEquals(Duration.ZERO, capture.await().pts.micros.microseconds)
                    from = player.position()
                    assertTrue(from in 5.5.seconds..6.2.seconds, "it paused at $from")
                }
            }
            harness.run(500.milliseconds)
            assertEquals(from, player.position(), "$how moved the position")
            assertTrue((heard.starts.first().microseconds - from).absoluteValue < 1.milliseconds, "$how: the sound starts at ${heard.starts.first()} us")

            player.play()
            var last = from
            repeat(200) {
                harness.run(5.milliseconds)
                val now = player.position()
                assertTrue(now >= last && now <= from + 5.milliseconds * (it + 1) + 60.milliseconds, "$how: from $last to $now")
                last = now
            }
            assertTrue(last > from + 800.milliseconds, "$how: play went on to $last")
            harness.close()
        }
    }
}
