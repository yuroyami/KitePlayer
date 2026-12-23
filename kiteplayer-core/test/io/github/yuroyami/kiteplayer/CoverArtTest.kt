@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.SeekResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * An item's own cover picture reaches the application and the media session (#425): copied from the
 * cover's one packet, even when the picture is parked and nothing decodes it, and gone once the item
 * is.
 */
class CoverArtTest {

    private val song = MediaScript(durationUs = 3_000_000, videoIsCoverArt = true)

    @Test
    fun aSongsCoverIsPublishedOnceItIsRead() = runTest {
        val harness = CoreHarness(this, script = song)
        harness.openWithRenderer()
        harness.run(100.milliseconds)
        val cover = assertNotNull(harness.core.coverArt.value, "the cover was not published")
        assertEquals(true, cover.bytes.isNotEmpty())
        harness.core.stop()
        harness.run(100.milliseconds)
        assertNull(harness.core.coverArt.value, "the cover stayed after the item closed")
        harness.close()
    }

    @Test
    fun aParkedPicturesCoverIsPublishedToo() = runTest {
        val harness = CoreHarness(this, script = song, config = PlayerConfig(videoEnabled = false))
        harness.openWithRenderer()
        harness.run(100.milliseconds)
        assertNotNull(harness.core.coverArt.value, "an audio-only player got no cover")
        harness.close()
    }

    @Test
    fun aFilmHasNoCover() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 3_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(300.milliseconds)
        assertNull(harness.core.coverArt.value, "a film's picture was taken for a cover")
        harness.close()
    }

    @Test
    fun aCloseForgetsTheCoverAndTheTimedEventsAsAStopDoes() = runTest {
        val harness = CoreHarness(
            this,
            script = MediaScript(
                durationUs = 3_000_000,
                videoIsCoverArt = true,
                timedEvents = listOf(0L to listOf<TimedEvent>(PeriodStart(1.seconds, "ad", 1.seconds, 2.seconds))),
            ),
        )
        harness.openWithRenderer()
        harness.run(100.milliseconds)
        assertNotNull(harness.core.coverArt.value, "the cover was not published")
        assertEquals(1, harness.core.timedEvents.value.size)
        harness.close()
        assertNull(harness.core.coverArt.value, "a closed player keeps the picture in memory (#1225)")
        assertEquals(emptyList(), harness.core.timedEvents.value)
    }

    /** A song whose cover is one picture at the start and nothing after it, as every real one is (#1091). */
    private val coveredSong = MediaScript(durationUs = 120_000_000, videoIsCoverArt = true, videoEndUs = 40_000)

    private suspend fun TestScope.seekTime(mode: SeekMode, playing: Boolean): Duration {
        val harness = CoreHarness(this, script = coveredSong)
        harness.openWithRenderer()
        if (playing) harness.core.play()
        harness.run(2.seconds)
        val before = harness.clock.nanos()
        assertIs<SeekResult.Applied>(harness.core.seek(Pts(60_000_000), mode))
        val took = (harness.clock.nanos() - before).nanoseconds
        assertTrue(harness.core.position() >= 60.seconds - 1.milliseconds, "the seek landed at ${harness.core.position()}")
        assertTrue(harness.core.warningHistory().none { it.warning is PlaybackWarning.StartupIncomplete }, "a cover is no missing picture")
        harness.close()
        return took
    }

    @Test
    fun anExactSeekInASongWithACoverWaitsForNoPicture() = runTest {
        for (playing in listOf(true, false)) {
            val took = seekTime(SeekMode.Precise, playing)
            assertTrue(took < 100.milliseconds, "playing $playing, the seek took $took")
        }
    }

    @Test
    fun aDragInASongWithACoverWaitsForNoPicture() = runTest {
        val took = seekTime(SeekMode.KeyframeThenRefine, playing = true)
        assertTrue(took < 100.milliseconds, "the seek took $took")
    }

    @Test
    fun aSongWithACoverStartsAsSoonAsOneWithout() = runTest {
        suspend fun startOf(cover: Boolean): Duration {
            val script = MediaScript(
                durationUs = 120_000_000, hasVideo = cover, videoIsCoverArt = cover,
                videoEndUs = if (cover) 40_000L else null, readDelayUs = 5_000,
            )
            val harness = CoreHarness(this, script = script)
            harness.openWithRenderer()
            harness.core.play()
            val before = harness.clock.nanos()
            while (harness.core.snapshots.value.status != PlaybackStatus.Playing) harness.run(20.milliseconds)
            val took = (harness.clock.nanos() - before).nanoseconds
            if (cover) assertEquals(1, harness.renderer!!.timestamps.size, "the cover is on screen")
            harness.close()
            return took
        }
        val without = startOf(cover = false)
        val with = startOf(cover = true)
        assertTrue(with <= without + 200.milliseconds, "it started after $with with the cover and $without without")
    }

    /** A film whose sound goes on after its last picture: a seek there waits for no picture either (#1091). */
    @Test
    fun aSeekPastTheLastPictureWaitsForNone() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, videoEndUs = 10_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        val before = harness.clock.nanos()
        assertIs<SeekResult.Applied>(harness.core.seek(Pts(40_000_000), SeekMode.Precise))
        val took = (harness.clock.nanos() - before).nanoseconds
        assertTrue(took < 1.seconds, "the seek took $took")
        harness.close()
    }

    /** An inspection gives the cover that plays, and only when it is asked for (#1330). */
    @Test
    fun anInspectionReadsTheCoverWhenAsked() = runTest {
        val harness = CoreHarness(this, script = song)
        val item = MediaItem("scripted://song")
        assertNull(harness.core.inspect(item, cover = false).coverArt, "nobody asked")
        val inspected = assertNotNull(harness.core.inspect(item, cover = true).coverArt, "no cover")
        harness.openWithRenderer()
        harness.run(100.milliseconds)
        assertEquals(harness.core.coverArt.value, inspected)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }
}
