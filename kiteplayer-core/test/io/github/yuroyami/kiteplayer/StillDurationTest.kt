package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** How long a photo of a queue stays: what the item says, or the player's setting, or for ever (#1662). */
class StillDurationTest {

    private val photo = MediaScript(durationUs = 40_000, hasAudio = false, videoIsPicture = true)

    private suspend fun TestScope.opened(
        item: MediaItem,
        config: PlayerConfig = PlayerConfig(),
        script: MediaScript = photo,
    ): CoreHarness {
        val harness = CoreHarness(this, script = script, config = config)
        harness.attachRenderer()
        harness.core.open(item)
        return harness
    }

    private val CoreHarness.status get() = core.snapshots.value.status
    private val CoreHarness.length get() = core.snapshots.value.duration

    private fun near(expected: Duration, actual: Duration) =
        assertTrue(actual in expected - 100.milliseconds..expected + 100.milliseconds, "expected about $expected, was $actual")

    @Test
    fun aShortAndALongTimeAreTheLengthOfThePhoto() = runTest {
        for (time in listOf(2.seconds, 1.minutes)) {
            val harness = opened(MediaItem("scripted://photo", stillDuration = time))
            assertEquals(time, harness.length)
            assertTrue(harness.core.snapshots.value.seekable)
            harness.core.play()
            harness.run(time / 2)
            near(time / 2, harness.core.position())
            near(time / 2, harness.core.progress.value.position + 100.milliseconds)
            harness.run(time / 2 - 300.milliseconds)
            assertEquals(PlaybackStatus.Playing, harness.status, "$time")
            harness.run(600.milliseconds)
            assertEquals(PlaybackStatus.Ended, harness.status, "$time")
            assertEquals(time, harness.core.position())
            harness.close()
        }
    }

    @Test
    fun aPauseHoldsThePhotoAndASeekMovesInIt() = runTest {
        val harness = opened(MediaItem("scripted://photo", stillDuration = 10.seconds))
        harness.core.play()
        harness.run(3.seconds)
        harness.core.pause()
        harness.run(100.milliseconds)
        val held = harness.core.position()
        near(3.seconds, held)
        harness.run(30.seconds)
        assertEquals(held, harness.core.position())
        harness.core.play()
        harness.run(1.seconds)
        near(4.seconds, harness.core.position())
        harness.core.seek(Pts(8_000_000), SeekMode.Precise)
        near(8.seconds, harness.core.position())
        harness.run(1.seconds)
        near(9.seconds, harness.core.position())
        assertEquals(PlaybackStatus.Playing, harness.status)
        harness.run(1500.milliseconds)
        assertEquals(PlaybackStatus.Ended, harness.status)
        harness.close()
    }

    @Test
    fun aPhotoWithNoEndStaysUntilTheViewerGoesOn() = runTest {
        val harness = CoreHarness(this, script = photo)
        harness.attachRenderer()
        harness.core.openQueue(
            listOf(MediaItem("scripted://one", stillDuration = Duration.INFINITE), MediaItem("scripted://two", stillDuration = 1.seconds)), 0,
        )
        assertNull(harness.length)
        harness.core.play()
        // Each played minute costs seconds of real time in a web or debug run, which ends a test after one minute.
        harness.run(2.minutes)
        assertEquals(0, harness.core.snapshots.value.queueIndex)
        near(2.minutes, harness.core.position())
        harness.core.pause()
        harness.run(1.minutes)
        near(2.minutes, harness.core.position())
        harness.core.play()
        harness.core.seek(Pts(90_000_000), SeekMode.Precise)
        harness.run(1.seconds)
        near(91.seconds, harness.core.position())
        KitePlayer(harness.core).next()
        harness.run(500.milliseconds)
        assertEquals(1, harness.core.snapshots.value.queueIndex)
        near(500.milliseconds, harness.core.position())
        harness.run(1.seconds)
        assertEquals(PlaybackStatus.Ended, harness.status)
        harness.close()
    }

    @Test
    fun theSettingIsTheDefaultAndCanChangeWhileThePhotoShows() = runTest {
        val harness = opened(MediaItem("scripted://photo"), PlayerConfig(stillDuration = 3.seconds))
        assertEquals(3.seconds, harness.length)
        harness.core.play()
        harness.run(2.seconds)
        KitePlayer(harness.core).reconfigure { stillDuration = 6.seconds }
        harness.run(2.seconds)
        assertEquals(6.seconds, harness.length)
        assertEquals(PlaybackStatus.Playing, harness.status)
        harness.run(2500.milliseconds)
        assertEquals(PlaybackStatus.Ended, harness.status)
        harness.close()
        assertEquals(5.seconds, PlayerConfig().stillDuration)
        assertFailsWith<IllegalArgumentException> { PlayerConfig(stillDuration = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { MediaItem("a.png", stillDuration = Duration.ZERO) }
    }

    @Test
    fun aPhotoStartsAtItsStartPositionAndRepeats() = runTest {
        val harness = opened(MediaItem("scripted://photo", stillDuration = 4.seconds, startPosition = 3.seconds))
        assertEquals(3.seconds, harness.core.position())
        assertEquals(emptyList(), harness.core.warningHistory().map { it.warning })
        harness.core.setLoop(LoopMode.One)
        harness.core.play()
        harness.run(2.seconds)
        assertEquals(PlaybackStatus.Playing, harness.status)
        near(1.seconds, harness.core.position())
        harness.close()
    }

    @Test
    fun aFilmAndASongWithACoverKeepTheirOwnLength() = runTest {
        for (script in listOf(MediaScript(durationUs = 3_000_000), MediaScript(durationUs = 3_000_000, videoIsCoverArt = true))) {
            val harness = opened(MediaItem("scripted://media", stillDuration = 1.seconds), script = script)
            assertEquals(3.seconds, harness.length)
            harness.core.play()
            harness.run(2.seconds)
            assertEquals(PlaybackStatus.Playing, harness.status)
            harness.close()
        }
    }

    @Test
    fun aMementoKeepsTheTime() {
        for (time in listOf(null, 2.seconds, Duration.INFINITE)) {
            val memento = PlayerMemento(
                queue = listOf(MediaItem("a.png", stillDuration = time)), queueIndex = 0, position = 1.seconds, speed = 1.0,
                preservePitch = true, volume = 1f, muted = false, loop = LoopMode.Off, shuffle = false, subtitleDelay = 0.seconds,
                audioDelay = 0.seconds, audioLanguage = null, subtitleLanguage = null, subtitlesOff = false,
            )
            assertEquals(time, PlayerMemento.fromProperties(memento.asProperties()).queue.single().stillDuration)
        }
    }

    @Test
    fun aPhotoFromASourceThatCannotSeekGoesBackAllTheSame() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 40_000, hasAudio = false, videoIsPicture = true, seekable = false))
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://photo", stillDuration = 10.seconds))
        assertTrue(harness.core.snapshots.value.seekable)
        harness.core.play()
        harness.run(1.seconds)
        harness.core.seek(Pts(8_000_000), SeekMode.Precise)
        near(8.seconds, harness.core.position())
        harness.run(3.seconds)
        assertEquals(PlaybackStatus.Ended, harness.status)
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(PlaybackStatus.Playing, harness.status)
        near(1.seconds, harness.core.position())
        KitePlayer(harness.core).setAbLoop(1.seconds, 2.seconds)
        harness.run(5500.milliseconds)
        assertTrue(harness.core.position() in 900.milliseconds..2100.milliseconds, "at ${harness.core.position()}")
        assertEquals(emptyList(), harness.core.warningHistory().map { it.warning })
        harness.close()
    }

    @Test
    fun aStartPastTheEndOfAPhotoIsReported() = runTest {
        val harness = opened(MediaItem("scripted://photo", stillDuration = 4.seconds, startPosition = 9.seconds))
        assertEquals(Duration.ZERO, harness.core.position())
        assertEquals(
            listOf<PlaybackWarning>(PlaybackWarning.StartPositionIgnored(9.seconds, "past the end of the media")),
            harness.core.warningHistory().map { it.warning },
        )
        harness.close()
    }
}
