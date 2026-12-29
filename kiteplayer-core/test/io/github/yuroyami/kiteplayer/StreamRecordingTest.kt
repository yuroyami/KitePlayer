@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.RecordingPlace
import io.github.yuroyami.kiteplayer.spi.SourceRun
import io.github.yuroyami.kiteplayer.spi.SourceRuns
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** A recording that reads its item for itself (#1537). */
class StreamRecordingTest {

    private fun TestScope.harness(recordable: Boolean = true) =
        CoreHarness(this, script = MediaScript(durationUs = 20_000_000, recordable = recordable))

    @Test
    fun aRecordingNeedsNoPlayback() = runTest {
        val harness = harness()
        val player = KitePlayer(harness.core)
        val recording = player.recordStream(MediaItem("scripted://channel"), "/films/news.mkv", RecordingOptions(partDuration = 8.seconds))
        val done = recording.awaitEnd()
        assertEquals(StreamRecordingStatus.Finished, done.status, "$done")
        assertNull(done.error)
        assertEquals(listOf("/films/news.mkv", "/films/news-2.mkv", "/films/news-3.mkv"), done.parts)
        assertTrue(done.recorded > 19.seconds, "$done")
        assertTrue(done.bytesRead > 0)
        assertEquals(PlaybackStatus.Idle, player.state.value.status, "the player played something")
        val session = harness.backend.sessions.single()
        assertEquals(1, session.closeCount)
        assertEquals("stop", session.recordingSource?.calls?.last())
        player.closeAndAwait()
    }

    /** Each run of a stream whose codec changes has a file of its own (review of #1537). */
    @Test
    fun aStreamInRunsIsRecordedToItsEnd() = runTest {
        val runs = listOf(SourceRun("a", Pts(10_000_000)), SourceRun("b", Pts(6_000_000)), SourceRun("c", Pts(4_000_000)))
        val harness = CoreHarness(this)
        harness.backend.scriptFor = { item ->
            val at = runs.indexOfFirst { it.key == item.demux.streamRun }.coerceAtLeast(0)
            MediaScript(durationUs = runs[at].duration!!.micros, recordable = true, streamRuns = { SourceRuns(runs, at, runs[at].duration, live = false) })
        }
        val player = KitePlayer(harness.core)
        val done = player.recordStream(MediaItem("scripted://channel"), "a.mkv").awaitEnd()
        assertEquals(StreamRecordingStatus.Finished, done.status, "$done")
        assertEquals(listOf("a.mkv", "a-2.mkv", "a-3.mkv"), done.parts)
        assertTrue(done.recorded in 19.seconds..20.seconds, "$done")
        val one = player.recordStream(MediaItem("scripted://channel", demux = DemuxPolicy(streamRun = "b")), "b.mkv").awaitEnd()
        assertEquals(listOf("b.mkv"), one.parts)
        player.closeAndAwait()
    }

    /** A programme that ended before the time that was set is not read again from its start. */
    @Test
    fun aLiveStreamThatBecameAFilmIsNotRecordedTwice() = runTest {
        val harness = CoreHarness(this)
        var opens = 0
        harness.backend.scriptFor = { MediaScript(durationUs = 20_000_000, recordable = true, live = opens++ == 0) }
        val player = KitePlayer(harness.core)
        val done = player.recordStream(MediaItem("scripted://channel"), "a.mkv", RecordingOptions(end = Clock.System.now() + 5.hours)).awaitEnd()
        assertEquals(StreamRecordingStatus.Finished, done.status, "$done")
        assertEquals(listOf("a.mkv"), done.parts)
        assertEquals(2, opens)
        player.closeAndAwait()
    }

    @Test
    fun aStopAndACloseFinishTheFile() = runTest {
        val harness = harness()
        val player = KitePlayer(harness.core)
        val later = RecordingOptions(start = Clock.System.now() + 5.hours)
        val waiting = player.recordStream(MediaItem("scripted://channel"), "a.mkv", later)
        assertEquals(StreamRecordingStatus.Waiting, waiting.state.value.status)
        assertEquals(StreamRecordingStatus.Finished, waiting.stop().status)
        assertEquals(emptyList(), waiting.state.value.parts)
        assertTrue(harness.backend.sessions.isEmpty(), "a recording that never began opened its stream")
        val closed = player.recordStream(MediaItem("scripted://channel"), "b.mkv", later)
        player.closeAndAwait()
        assertEquals(StreamRecordingStatus.Finished, closed.state.value.status)
        val _ = assertFailsWith<IllegalStateException> { player.recordStream(MediaItem("scripted://channel"), "c.mkv") }
    }

    @Test
    fun aBackendThatCannotRecordSaysSo() = runTest {
        val player = KitePlayer(harness(recordable = false).core)
        val ended = player.recordStream(MediaItem("scripted://channel"), "a.mkv").awaitEnd()
        assertEquals(StreamRecordingStatus.Failed, ended.status)
        val _ = assertIs<PlaybackError.ConfigurationInvalid>(ended.error)
        player.closeAndAwait()
    }

    @Test
    fun theFilesAfterTheFirstAreNumbered() {
        fun second(path: String) = RecordingPlace(path, null).pathOf(2)
        assertEquals("/a.b/film-2.mkv", second("/a.b/film.mkv"))
        assertEquals("/a.b/film-2", second("/a.b/film"))
        assertEquals("C:\\tv\\.film-2", second("C:\\tv\\.film"))
        assertFailsWith<IllegalArgumentException> { RecordingOptions(partBytes = 0) }
        val now = Clock.System.now()
        assertFailsWith<IllegalArgumentException> { RecordingOptions(start = now, end = now) }
    }
}
