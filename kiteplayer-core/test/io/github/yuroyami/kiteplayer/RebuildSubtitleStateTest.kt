package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

private const val SRT = "1\n00:00:01,000 --> 00:00:05,000\nFrom the file\n\n"

/** Serves one fixed SRT file, as an application's own subtitle reader would. */
private class SrtIo : MediaIo {
    private val bytes = SRT.encodeToByteArray()
    override val size: Long = bytes.size.toLong()
    override val seekable: Boolean = true
    private var at = 0

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (at >= bytes.size) return -1
        val n = minOf(length, bytes.size - at)
        bytes.copyInto(into, offset, at, at + n)
        at += n
        return n
    }

    override suspend fun seek(position: Long) {
        at = position.toInt()
    }

    override fun close() = Unit
}

/**
 * The subtitle state survives a rebuild of the playback graph (#212).
 *
 * A video track switch, a renderer swap and a hardware decoder recovery all rebuild the session.
 * The rebuild replaces the track table with the container's own, so each case checks that the
 * external rows and both subtitle selections come back.
 */
class RebuildSubtitleStateTest {

    private val config = PlayerConfig(
        subtitles = SubtitleConfig(preferredLanguages = listOf("eng")),
        progressInterval = 50.milliseconds,
    )

    private fun cue(start: Long, end: Long, text: String): SubtitleCue =
        SubtitleCue.Text(start, end, listOf(StyledSpan(text)))

    private fun texts(cues: List<SubtitleCue>) = cues.filterIsInstance<SubtitleCue.Text>().map { it.plainText }

    private suspend fun openWithExternal(harness: CoreHarness) {
        harness.attachRenderer()
        harness.core.open(
            MediaItem(
                "scripted://media",
                externalSubtitles = listOf(SubtitleSource(uri = "memory://subs.srt", io = { SrtIo() })),
            ),
        )
    }

    private fun externalId(harness: CoreHarness): TrackId =
        harness.core.snapshots.value.tracks.all.single { it.kind == TrackKind.Subtitle && it.id.value < 0 }.id

    /**
     * The renderer outlives each session and keeps an overlay's pictures by its number, so a new
     * item's first line must never carry a number the last item used, or the old text shows (#891).
     */
    @Test
    fun aNewItemsFirstOverlayCarriesANumberNoEarlierOverlayHad() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 6_000_000), config = config)
        openWithExternal(harness)
        assertIs<TrackChange.Applied>(harness.core.selectTrack(TrackKind.Subtitle, externalId(harness)))
        harness.core.play()
        harness.run(1500.milliseconds)
        val firstItem = harness.renderer!!.overlays.filterNotNull().map { it.contentHash }
        assertTrue(firstItem.isNotEmpty(), "the first item published no overlay")

        harness.core.stop()
        openWithExternal(harness)
        assertIs<TrackChange.Applied>(harness.core.selectTrack(TrackKind.Subtitle, externalId(harness)))
        harness.core.play()
        harness.run(1500.milliseconds)
        val secondItem = harness.renderer!!.overlays.filterNotNull().drop(firstItem.size).filter { it.images.isNotEmpty() }
        assertTrue(secondItem.isNotEmpty(), "the second item drew no line")
        assertTrue(secondItem.first().contentHash > firstItem.max(), "the new line reused ${secondItem.first().contentHash} of $firstItem")
        harness.close()
    }

    /**
     * A rebuild opens the new session where the viewer is, rather than filling its read-ahead from
     * the start of the file and then seeking back, which over the network read megabytes for
     * nothing (#812).
     */
    @Test
    fun aVideoRebuildReadsFromThePositionNotFromTheStart() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000), config = config)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(20.seconds)
        val opens = harness.backend.sessions.size
        assertIs<TrackChange.Applied>(harness.core.selectTrack(TrackKind.Video, TrackId(0)))
        harness.run(1500.milliseconds)
        assertTrue(harness.backend.sessions.size > opens, "the video change did not rebuild")
        val rebuilt = harness.source
        assertEquals(0, rebuilt.readsBeforeFirstSeek, "the rebuilt session read before it moved to the position")
        assertTrue(rebuilt.seekTargets.first() > 19_000_000, "its first move went to ${rebuilt.seekTargets.first()}")
        assertTrue(harness.core.position() > 20.seconds, "the position went back to ${harness.core.position()}")
        harness.close()
    }

    /**
     * The subtitle delay is not coalesced, because a line query reads it: a query sent between
     * two delay calls sees the first, not the newest that would otherwise apply at the first's
     * place in the mailbox (#789).
     */
    @Test
    fun aLineQuerySentBetweenTwoDelayCallsSeesTheFirst() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000), config = config)
        openWithExternal(harness)
        assertIs<TrackChange.Applied>(harness.core.selectTrack(TrackKind.Subtitle, externalId(harness)))
        harness.core.play()
        harness.run(3.seconds)
        harness.core.pause()
        harness.run(200.milliseconds)
        // All three before the actor runs, as they are while it is busy.
        harness.core.post(io.github.yuroyami.kiteplayer.internal.CoreCommand.SetSubtitleDelay(1.seconds, kotlinx.coroutines.CompletableDeferred()))
        val line = kotlinx.coroutines.CompletableDeferred<Long>()
        harness.core.post(io.github.yuroyami.kiteplayer.internal.CoreCommand.SubtitleLine(0, false, line))
        harness.core.post(io.github.yuroyami.kiteplayer.internal.CoreCommand.SetSubtitleDelay(5.seconds, kotlinx.coroutines.CompletableDeferred()))
        harness.run(200.milliseconds)
        assertEquals(2_000_000L, line.await(), "the line that starts at 1 s, read with the 1 s delay sent before the query")
        assertEquals(5.seconds, harness.core.snapshots.value.subtitleDelay, "and the delay sent last applies")
        harness.close()
    }

    @Test
    fun anExternalPrimarySurvivesAVideoRebuild() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 6_000_000), config = config)
        openWithExternal(harness)
        val external = externalId(harness)
        assertIs<TrackChange.Applied>(harness.core.selectTrack(TrackKind.Subtitle, external))
        harness.core.play()
        harness.run(300.milliseconds)

        assertIs<TrackChange.Applied>(harness.core.selectTrack(TrackKind.Video, TrackId(0)))
        harness.run(1500.milliseconds)

        val tracks = harness.core.snapshots.value.tracks
        assertEquals(external, tracks.selectedSubtitle, "the rebuild dropped the external selection")
        assertTrue(tracks.all.any { it.id == external }, "the rebuild dropped the external row")
        assertEquals(listOf("From the file"), texts(harness.core.subtitleCues.value))
        harness.close()
    }

    @Test
    fun theSecondarySurvivesAVideoRebuild() = runTest {
        val script = MediaScript(
            durationUs = 6_000_000,
            subtitleCues = listOf(cue(500_000, 5_000_000, "primary line")),
            additionalSubtitleTracks = listOf(
                ScriptedSubtitleTrack(
                    index = 3,
                    cues = listOf(cue(500_000, 5_000_000, "secondary line")),
                    language = "jpn",
                    title = "scripted subtitle B",
                ),
            ),
        )
        val harness = CoreHarness(this, script = script, config = config)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(300.milliseconds)
        assertIs<TrackChange.Applied>(harness.core.selectSecondarySubtitle(TrackId(3)))

        assertIs<TrackChange.Applied>(harness.core.selectTrack(TrackKind.Video, TrackId(0)))
        harness.run(1500.milliseconds)

        assertEquals(
            TrackId(3),
            harness.core.snapshots.value.tracks.selectedSecondarySubtitle,
            "the rebuild dropped the secondary selection",
        )
        assertEquals(listOf("primary line", "secondary line"), texts(harness.core.subtitleCues.value))
        harness.close()
    }

    private fun recoveringHarness(scope: TestScope): CoreHarness {
        val harness = CoreHarness(
            scope = scope,
            script = MediaScript(durationUs = 6_000_000),
            faults = FaultPlan().apply { videoDecodeFailsAfterFrames = 12 },
            config = config.copy(hardwareDecode = HwdecPolicy.Auto),
        )
        harness.backend.videoDecoderStatus.value = HwdecStatus.HardwareWithDownload(HwdecKind.VideoToolbox)
        return harness
    }

    @Test
    fun anExternalSubtitleSurvivesADecoderRecovery() = runTest {
        val harness = recoveringHarness(this)
        openWithExternal(harness)
        val external = externalId(harness)
        assertIs<TrackChange.Applied>(harness.core.selectTrack(TrackKind.Subtitle, external))
        harness.core.play()
        harness.run(1500.milliseconds)
        assertEquals(2, harness.backend.openCalls, "the decoder never failed, so this proves nothing")

        val tracks = harness.core.snapshots.value.tracks
        assertTrue(tracks.all.any { it.id == external }, "the recovery dropped the external row")
        assertEquals(external, tracks.selectedSubtitle, "the recovery dropped the external selection")
        assertEquals(listOf("From the file"), texts(harness.core.subtitleCues.value))
        // Selecting it again must not claim it belongs to other media.
        assertIs<TrackChange.Applied>(harness.core.selectTrack(TrackKind.Subtitle, external))
        harness.run(1.seconds)
        harness.close()
    }

    /** A choice that did not apply leaves the selection before it, as it does for the sound (#1220). */
    @Test
    fun aRefusedTrackLeavesTheSubtitleFileShowing() = runTest {
        val cue = SubtitleCue.Text(startMicros = 0, endMicros = 9_000_000, spans = listOf(StyledSpan("track line")))
        val harness = CoreHarness(
            this,
            script = MediaScript(
                durationUs = 10_000_000,
                additionalSubtitleTracks = listOf(ScriptedSubtitleTrack(index = 6, cues = listOf(cue), decoderAccepted = false)),
            ),
        )
        harness.openWithRenderer()
        harness.core.play()
        val added = harness.core.addExternalSubtitle(
            SubtitleSource("memory://file.srt", io = MediaIo.ofBytes("1\n00:00:00,000 --> 00:00:09,000\nfile line\n".encodeToByteArray())),
        )
        harness.run(1.seconds)
        assertEquals("file line", harness.core.subtitleCues.value.filterIsInstance<SubtitleCue.Text>().single().spans.joinToString("") { it.text })
        val change = harness.core.selectTrack(TrackKind.Subtitle, TrackId(6))
        assertTrue(change is TrackChange.Discarded, "the track was taken: $change")
        harness.run(1.seconds)
        assertEquals(added, harness.core.snapshots.value.tracks.selectedSubtitle)
        assertEquals("file line", harness.core.subtitleCues.value.filterIsInstance<SubtitleCue.Text>().single().spans.joinToString("") { it.text })
        harness.close()
    }

    /**
     * A file that loads and a track chosen in the same moment: the later choice wins, and the next
     * rebuild must not turn the file on (#1248).
     */
    @Test
    fun aTrackChosenAsAFileLoadsStaysChosenThroughARebuild() = runTest {
        val cue = SubtitleCue.Text(startMicros = 0, endMicros = 9_000_000, spans = listOf(StyledSpan("track line")))
        val harness = CoreHarness(
            this,
            script = MediaScript(
                durationUs = 10_000_000,
                additionalSubtitleTracks = listOf(ScriptedSubtitleTrack(index = 6, cues = listOf(cue))),
            ),
        )
        harness.openWithRenderer()
        harness.core.play()
        assertIs<TrackChange.Applied>(harness.core.selectTrack(TrackKind.Subtitle, TrackId(6)))
        // The moment the file joins the table, the viewer picks the track again and changes the video.
        val picks = listOf(CompletableDeferred<TrackChange>(), CompletableDeferred())
        val watching = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            harness.core.snapshots.first { snapshot -> snapshot.tracks.all.any { it.id.value < 0 } }
            harness.core.post(CoreCommand.SelectTrack(TrackKind.Subtitle, TrackId(6), picks[0]))
            harness.core.post(CoreCommand.SelectTrack(TrackKind.Video, TrackId(0), picks[1]))
        }
        val add = backgroundScope.async { runCatching { harness.core.addExternalSubtitle(SubtitleSource("memory://late.srt", io = { SrtIo() })) } }
        harness.run(2.seconds)
        assertTrue(watching.isCompleted, "the file never loaded")
        picks.forEach { assertIs<TrackChange.Applied>(it.await()) }
        assertTrue(add.await().isFailure, "the file's own selection was replaced")
        assertEquals(TrackId(6), harness.core.snapshots.value.tracks.selectedSubtitle, "the rebuild turned the file on")
        harness.close()
    }
}
