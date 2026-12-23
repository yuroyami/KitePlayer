package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A sound decoder that throws costs the sound a moment, or the sound itself, but never the picture (#1139). */
class SoundDecoderFailureTest {

    /** The scripted sound decoder reads this list for each packet. While [left] is above zero, it throws. */
    private class BadPackets : AbstractList<LongRange>() {
        var left = 0
        override val size: Int get() = 1
        override fun get(index: Int): LongRange {
            if (left > 0) {
                left--
                error("the decoder refused one packet")
            }
            return LongRange.EMPTY
        }
    }

    private fun CoreHarness.lostSounds(): Int =
        core.warningHistory().count { it.warning is PlaybackWarning.TrackDeselected }

    @Test
    fun oneErrorOfTheSoundDecoderCostsAMomentOfSound() = runTest {
        val damage = BadPackets()
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, audioSilentUs = damage))
        try {
            harness.openWithRenderer("film.ts")
            harness.core.play()
            harness.run(3.seconds)
            damage.left = 1
            harness.run(5.seconds)

            val snapshot = harness.core.snapshots.value
            assertEquals(PlaybackStatus.Playing, snapshot.status)
            assertNotNull(snapshot.tracks.selectedAudio, "the sound stays")
            assertTrue(harness.core.position().inWholeMilliseconds in 7_500..8_300, "the position went on, was ${harness.core.position()}")
            assertEquals(0, harness.lostSounds())
        } finally {
            harness.close()
        }
    }

    @Test
    fun aDecoderReplacedRightAfterASeekPlaysNothingBeforeTheTarget() = runTest {
        val damage = BadPackets()
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, keyframeIntervalUs = 4_000_000, audioSilentUs = damage))
        try {
            harness.openWithRenderer("film.ts")
            harness.core.play()
            harness.run(3.seconds)
            // Paused with a full buffer, so the packet that breaks the decoder is one after the seek.
            harness.core.pause()
            harness.run(2.seconds)
            damage.left = 1
            val target = 22_500.milliseconds
            val _ = harness.core.seek(Pts(target.inWholeMicroseconds), SeekMode.Precise)
            harness.core.play()
            var before = target
            repeat(100) {
                harness.run(20.milliseconds)
                val at = harness.core.position()
                assertTrue(at >= before - 40.milliseconds, "the position went back from $before to $at")
                before = at
                val drift = harness.core.stats.value.avDrift
                assertTrue(drift.absoluteValue < 100.milliseconds, "picture and sound are $drift apart at $at")
            }
            assertEquals(0, damage.left)
            assertTrue(before > target + 1.seconds, "it plays on, was $before")
            assertEquals(0, harness.lostSounds())
        } finally {
            harness.close()
        }
    }

    @Test
    fun aSoundDecoderThatAlwaysThrowsLeavesTheFilmSilent() = runTest {
        val damage = BadPackets()
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, audioSilentUs = damage))
        try {
            harness.openWithRenderer("film.ts")
            harness.core.play()
            harness.run(3.seconds)
            damage.left = Int.MAX_VALUE
            harness.run(6.seconds)

            val snapshot = harness.core.snapshots.value
            assertEquals(PlaybackStatus.Playing, snapshot.status)
            assertNull(snapshot.tracks.selectedAudio)
            assertEquals(1, harness.lostSounds())
            val at = harness.core.position()
            harness.run(2.seconds)
            assertTrue(harness.core.position().inWholeMilliseconds > at.inWholeMilliseconds + 1_000, "the picture plays on")
        } finally {
            harness.close()
        }
    }

    @Test
    fun aSongWhoseDecoderAlwaysThrowsFails() = runTest {
        val damage = BadPackets()
        val script = MediaScript(durationUs = 60_000_000, audioSilentUs = damage, hasVideo = false)
        val harness = CoreHarness(this, script = script)
        try {
            harness.openWithRenderer("song.flac")
            harness.core.play()
            harness.run(3.seconds)
            damage.left = Int.MAX_VALUE
            harness.run(6.seconds)

            assertEquals(PlaybackStatus.Failed, harness.core.snapshots.value.status)
            assertIs<PlaybackError.DecoderFailed>(harness.core.snapshots.value.error)
        } finally {
            harness.close()
        }
    }
}
