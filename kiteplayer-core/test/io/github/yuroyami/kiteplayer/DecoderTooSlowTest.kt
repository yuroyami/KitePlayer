package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.DecodeLimits
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A quality that the device does not decode in time gives way to an easier one, and stays away (#1791). */
class DecoderTooSlowTest {

    private val ladder = listOf(
        StreamVariant(index = 0, bitrate = 8_000_000, width = 3840, height = 2160, frameRate = 25.0, codecs = "hvc1.1,mp4a.40.2"),
        // Less data for the same picture, which is no less work.
        StreamVariant(index = 1, bitrate = 6_000_000, width = 3840, height = 2160, frameRate = 25.0, codecs = "hvc1.1,mp4a.40.2"),
        StreamVariant(index = 2, bitrate = 4_000_000, width = 1920, height = 1080, frameRate = 25.0, codecs = "hvc1.1,mp4a.40.2"),
        StreamVariant(index = 3, bitrate = 800_000, width = 640, height = 360, frameRate = 25.0, codecs = "hvc1.1,mp4a.40.2"),
    )

    private fun TestScope.film(limits: DecodeLimits = DecodeLimits(), config: PlayerConfig = PlayerConfig(), slow: Set<Int> = setOf(0, 1), decode: Duration = 160.milliseconds): CoreHarness {
        val faults = FaultPlan()
        val script = MediaScript(durationUs = 240_000_000, variants = ladder, linkBitsPerSecond = { 100_000_000L })
        val harness = CoreHarness(this, config = config, script = script, faults = faults, decodeLimits = limits)
        faults.videoDecodeSendDelayNow = { if (harness.core.snapshots.value.tracks.selectedVariant in slow) decode else Duration.ZERO }
        return harness
    }

    private val CoreHarness.lowered
        get() = core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.VariantLowered>()

    @Test
    fun aQualityThatTheDeviceDoesNotDecodeInTimeGivesWayOnce() = runTest {
        val harness = film()
        harness.openWithRenderer()
        harness.core.play()
        harness.run(15.seconds)
        assertEquals(listOf(0 to 2), harness.lowered.map { it.from to it.to }, "the smaller picture: ${harness.lowered}")
        assertTrue("pictures" in harness.lowered.single().detail, harness.lowered.single().detail)
        harness.run(150.seconds)
        assertEquals(1, harness.lowered.size, "it went back up: ${harness.lowered}")
        assertEquals(2, harness.core.snapshots.value.tracks.selectedVariant)
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
    }

    @Test
    fun theNextFilmDoesNotStartWithTheQualityThatFailed() = runTest {
        val limits = DecodeLimits()
        val first = film(limits)
        first.openWithRenderer()
        first.core.play()
        first.run(15.seconds)
        assertEquals(1, first.lowered.size)
        first.close()

        val second = film(limits)
        second.openWithRenderer()
        assertEquals(2, second.core.snapshots.value.tracks.selectedVariant)
        second.core.play()
        second.run(60.seconds)
        assertEquals(2, second.core.snapshots.value.tracks.selectedVariant)
        assertEquals(emptyList(), second.lowered)
        second.close()
    }

    @Test
    fun aQualityThatTheViewerPickedStays() = runTest {
        val harness = film()
        harness.openWithRenderer()
        harness.core.selectVariant(0)
        harness.core.play()
        harness.run(30.seconds)
        assertEquals(emptyList(), harness.lowered)
        harness.close()
    }

    @Test
    fun aDecoderALittleTooSlowGivesWayToo() = runTest {
        val harness = film(decode = 50.milliseconds, config = PlayerConfig(frameDrop = FrameDropPolicy.LateAndDecode))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(40.seconds)
        assertEquals(listOf(0 to 2), harness.lowered.map { it.from to it.to }, "${harness.lowered}")
        harness.close()
    }

    @Test
    fun aFewLostPicturesChangeNothing() = runTest {
        val harness = film(slow = emptySet())
        harness.openWithRenderer()
        harness.core.play()
        harness.run(5.seconds)
        repeat(3) {
            // A second of slow pictures after each seek.
            val faults = harness.faults
            faults.videoDecodeSendDelay = 160.milliseconds
            harness.core.seek(Pts((30L + it * 30) * 1_000_000), SeekMode.Precise)
            harness.run(1500.milliseconds)
            faults.videoDecodeSendDelay = Duration.ZERO
            harness.run(8.seconds)
        }
        assertEquals(emptyList(), harness.lowered)
        harness.close()
    }

    @Test
    fun aLimitCountsForItsCodecAndForTheSpeed() {
        val limits = DecodeLimits()
        limits.note(ladder[0], 1.0)
        assertTrue(limits.refuses(ladder[1], 1.0))
        assertTrue(!limits.refuses(ladder[2], 1.0))
        assertTrue(limits.refuses(ladder[2], 4.0))
        val old = StreamVariant(index = 4, bitrate = 9_000_000, width = 3840, height = 2160, frameRate = 25.0, codecs = "avc1.640033")
        assertTrue(!limits.refuses(old, 1.0) && limits.isEasier(old, ladder[0]) && !limits.isEasier(ladder[0], old))
    }
}
