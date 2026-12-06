package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.SeekResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A seek cuts a demux read that does not end, when the source reads again after a cut, instead of
 * being refused because the demux lane did not park (#713).
 */
class SeekCutReadTest {

    @Test
    fun aSeekCutsAWedgedReadAndLands() = runTest(timeout = 60.seconds) {
        val harness = wedgedHarness()

        val result = harness.core.seek(Pts(12_000_000), SeekMode.Precise)

        assertIs<SeekResult.Applied>(result, "the seek was not applied: $result")
        assertEquals(1, harness.source.cancelCalls, "the seek cuts the read once")
        harness.run(1.seconds)
        assertTrue(harness.core.position() >= 12.seconds, "the player did not play on from 12 s: ${harness.core.position()}")
        harness.close()
    }

    /** The audio lane holds the seek past its deadline, so the reads go on from where they were. */
    @Test
    fun aCutReadWhoseSeekIsRefusedReadsOnFromWhereItWas() = runTest(timeout = 60.seconds) {
        val harness = wedgedHarness()
        harness.faults.audioDecodeHiccup = 3.seconds
        harness.run(50.milliseconds)
        val before = harness.core.position()
        val shownBefore = harness.renderer!!.timestamps.size

        val result = harness.core.seek(Pts(12_000_000), SeekMode.Precise)

        assertIs<SeekResult.Rejected>(result, "the seek was not refused: $result")
        val warning = harness.core.warningHistory().map { it.warning }
            .filterIsInstance<PlaybackWarning.CommandRefused>().single { it.member == "seek" }
        assertTrue("audio" in warning.detail && "demux" !in warning.detail, "the cut demux lane parked, the audio lane did not: ${warning.detail}")
        assertEquals(1, harness.source.cancelCalls, "the seek cuts the read once")
        harness.run(10.seconds)
        val resumedAt = harness.source.seekTargets.single()
        assertTrue(resumedAt < 12_000_000, "the reads went to the refused target: $resumedAt")
        val shown = harness.renderer!!.timestamps.drop(shownBefore).map { it.micros }
        assertTrue(shown.zipWithNext().all { (a, b) -> b > a }, "the pictures went back: ${shown.take(20)}")
        val moved = harness.core.position() - before
        assertTrue(moved >= 7.seconds, "playback must go on after the refused seek, moved $moved in 10 s")
        harness.close()
    }

    /** A playing harness whose demux read wedges after 200 reads, on a source that recovers from a cut. */
    private suspend fun TestScope.wedgedHarness(): CoreHarness {
        val harness = CoreHarness(
            this,
            script = MediaScript(durationUs = 20_000_000),
            faults = FaultPlan().apply {
                readWedgesAfter = 200
                recoversFromCancel = true
            },
            config = PlayerConfig(buffer = BufferPolicy(stallTimeout = 10.minutes)),
        )
        harness.openWithRenderer()
        harness.core.play()
        repeat(3_000) {
            if (harness.source.wedgedAtNanos != null) return@repeat
            harness.run(10.milliseconds)
        }
        assertTrue(harness.source.wedgedAtNanos != null, "the scripted read never wedged")
        return harness
    }
}
