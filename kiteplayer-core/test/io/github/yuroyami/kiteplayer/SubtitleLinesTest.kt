package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The lines of a subtitle track as a list (#1636). */
class SubtitleLinesTest {

    private fun line(from: Int, to: Int, text: String) = SubtitleCue.Text(from * 1_000_000L, to * 1_000_000L, listOf(StyledSpan(text)))

    private val lines = (0 until 30).map { line(it * 2, it * 2 + 1, "line $it") }

    private class Reader(private val bytes: ByteArray) : MediaIo {
        private var at = 0
        override val size: Long = bytes.size.toLong()
        override val seekable: Boolean = true
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (at >= bytes.size) return -1
            val count = minOf(length, bytes.size - at)
            bytes.copyInto(into, offset, at, at + count)
            at += count
            return count
        }
        override suspend fun seek(position: Long) {
            at = position.toInt()
        }
        override fun close() = Unit
    }

    @Test
    fun anExternalFileGivesAllItsLinesAtOnce() = runTest {
        val srt = "1\n00:00:01,000 --> 00:00:02,000\nHello\n\n2\n00:01:03,000 --> 00:01:04,000\nThere\n"
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000))
        val player = KitePlayer(harness.core)
        player.open(MediaItem("scripted://one", externalSubtitles = listOf(SubtitleSource(uri = "memory://a.srt", io = { Reader(srt.encodeToByteArray()) }))))
        val track = player.state.value.tracks.subtitles.single().id
        val known = player.subtitleLines(track).first()
        assertTrue(known.isComplete)
        assertEquals(track, known.track)
        assertEquals(listOf("Hello", "There"), known.lines.map { it.plainText })
        assertEquals(listOf(1_000_000L to 2_000_000L, 63_000_000L to 64_000_000L), known.lines.map { it.startMicros to it.endMicros })
        assertEquals(known, player.readSubtitleLines(track))
        harness.close()
    }

    @Test
    fun anEmbeddedTrackGrowsAndNeverLosesALine() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 70_000_000, subtitleCues = lines))
        val player = KitePlayer(harness.core)
        harness.openWithRenderer()
        val track = checkNotNull(player.state.value.tracks.selectedSubtitle)
        val seen = ArrayList<SubtitleLines>()
        val watching = launch { player.subtitleLines(track).toList(seen) }
        harness.run(100.milliseconds)
        assertTrue(seen.last().lines.size < lines.size, "the first list is ${seen.last()}")
        assertTrue(seen.none { it.isComplete })
        player.play()
        harness.run(45.seconds)
        player.seek(3.seconds)
        harness.run(5.seconds)
        // What is far behind the picture is still in the list, and the seek back doubled nothing.
        assertEquals(lines.take(seen.last().lines.size), seen.last().lines)
        assertTrue(seen.last().lines.size >= 23, "only ${seen.last().lines.size} lines after 45 s")
        assertTrue(seen.zipWithNext().all { (a, b) -> a.lines.size <= b.lines.size })
        player.stop()
        harness.run(1.seconds)
        assertTrue(watching.isCompleted, "the flow goes on after its item")
        harness.close()
    }

    @Test
    fun theWholeTrackIsReadWithoutPlaying() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 70_000_000, subtitleCues = lines))
        val player = KitePlayer(harness.core)
        harness.openWithRenderer()
        val track = checkNotNull(player.state.value.tracks.selectedSubtitle)
        val all = player.readSubtitleLines(track)
        assertEquals(lines, all.lines)
        assertTrue(all.isComplete)
        assertEquals(all, player.subtitleLines(track).first())
        assertEquals(PlaybackStatus.Paused, player.state.value.status)
        harness.close()
    }

    @Test
    fun aClipCountsFromItsStart() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 70_000_000, subtitleCues = lines))
        val player = KitePlayer(harness.core)
        player.open(MediaItem("scripted://one", clip = MediaClip(20_500.milliseconds, 30.seconds)))
        val track = player.state.value.tracks.subtitles.single().id
        val all = player.readSubtitleLines(track).lines
        assertEquals(listOf("line 10", "line 11", "line 12", "line 13", "line 14"), all.map { it.plainText })
        // The line that runs over the start of the clip begins with it.
        assertEquals(listOf(0L to 500_000L, 1_500_000L to 2_500_000L), all.take(2).map { it.startMicros to it.endMicros })
        harness.close()
    }

    @Test
    fun thePresentLineFollowsTheDelay() {
        val list = SubtitleLines(TrackId(2), listOf(line(1, 2, "a"), line(5, 6, "b"), line(9, 10, "c")), isComplete = true)
        assertEquals(-1, list.indexAt(500.milliseconds))
        assertEquals(0, list.indexAt(1.seconds))
        assertEquals(0, list.indexAt(4.seconds))
        assertEquals(1, list.indexAt(5.seconds))
        assertEquals(0, list.indexAt(5.seconds, delay = 2.seconds))
        assertEquals(2, list.indexAt(8.seconds, delay = (-1).seconds))
        assertEquals(1, list.indexAtMillis(5_000, 0))
    }

    @Test
    fun aSearchGivesTheLinesAndTheirTimes() {
        val list = SubtitleLines(TrackId(2), listOf(line(1, 2, "Good\nmorning"), line(5, 6, "no"), line(9, 10, "a GOOD morning")), isComplete = true)
        assertEquals(listOf(1_000_000L, 9_000_000L), list.search("good  Morning").map { it.startMicros })
        assertEquals(emptyList(), list.search(" "))
    }

    @Test
    fun aTrackThatHasNoLinesIsRefused() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000, subtitleCues = lines.take(2), subtitleCodec = "hdmv_pgs_subtitle"))
        val player = KitePlayer(harness.core)
        assertFailsWith<IllegalStateException> { player.subtitleLines(TrackId(2)).first() }
        harness.openWithRenderer()
        assertFailsWith<IllegalArgumentException> { player.readSubtitleLines(TrackId(77)) }
        assertFailsWith<UnsupportedOperationException> { player.readSubtitleLines(player.state.value.tracks.subtitles.single().id) }
        harness.close()
    }
}
