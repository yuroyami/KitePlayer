package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.RecordingSink
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.ofBytes
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The FFmpeg source's recording, written from real media and read back. The house clip has a
 * keyframe every second.
 */
class SourceRecordingTest {

    @Test
    fun aRecordingStartsAtTheNextKeyframeAndHoldsWhatWasRead() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-keyframe.mkv")
        val source = openSource("$mediaDir/sync1080p30.mp4")
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            // Half a second in, so the file has to wait for the keyframe at one second.
            source.readUntil(500_000)
            source.startRecording(path)
            assertEquals(path, source.recordingPath)
            source.readUntil(3_000_000)
            source.stopRecording()
            assertNull(source.recordingPath)
        } finally {
            source.close()
        }

        val recorded = openSource(path)
        try {
            assertEquals(listOf(TrackKind.Video, TrackKind.Audio), recorded.streams.map { it.kind })
            val seconds = assertNotNull(recorded.duration, "the file must state its duration").micros / 1e6
            assertTrue(seconds in 1.5..2.5, "two seconds were recorded and the file holds $seconds")
            val video = recorded.streams.first { it.kind == TrackKind.Video }
            recorded.selectStreams(setOf(video.index))
            val first = assertNotNull(recorded.readPacket(), "the file holds no picture")
            first.use { assertTrue(it.isKeyframe, "the file must start on a keyframe") }
        } finally {
            recorded.close()
        }
    }

    /** Bytes in memory, written at any position when it can seek. */
    private class MemorySink(override val seekable: Boolean, private val failAfter: Int = Int.MAX_VALUE) : RecordingSink {
        var bytes = ByteArray(0)
        var closes = 0
        private var position = 0

        override fun write(from: ByteArray, offset: Int, length: Int) {
            if (position + length > failAfter) throw IllegalStateException("the disk of the test is full")
            if (position + length > bytes.size) bytes = bytes.copyOf(position + length)
            from.copyInto(bytes, position, offset, offset + length)
            position += length
        }

        override fun seek(position: Long) {
            check(seekable) { "a sink that cannot seek was asked to" }
            this.position = position.toInt()
        }

        override fun close() {
            closes++
        }
    }

    private suspend fun recordInto(sink: MemorySink, warnings: MutableList<PlaybackWarning> = mutableListOf()): Boolean {
        val mediaDir = formatMatrixMediaDir() ?: return false
        val source = openSource("$mediaDir/sync1080p30.mp4")
        source.onWarning = { warnings += it }
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(sink)
            source.readUntil(2_000_000)
            source.stopRecording()
        } finally {
            source.close()
        }
        return true
    }

    /** A recording into memory holds what a file holds, with its length when the place can seek (#1328). */
    @Test
    fun aRecordingIntoASinkOpensAgain() = runBlocking {
        for (seekable in listOf(true, false)) {
            val sink = MemorySink(seekable)
            if (!recordInto(sink)) return@runBlocking
            assertEquals(1, sink.closes, "the sink is closed once")
            val recorded = openSource(MediaItem("memory.mkv", io = MediaIo.ofBytes(sink.bytes)))
            try {
                assertEquals(listOf(TrackKind.Video, TrackKind.Audio), recorded.streams.map { it.kind })
                if (seekable) assertTrue(assertNotNull(recorded.duration).micros in 1_500_000..2_500_000)
                recorded.selectStreams(recorded.streams.map { it.index }.toSet())
                assertNotNull(recorded.readPacket(), "the recording holds no packet").close()
            } finally {
                recorded.close()
            }
        }
    }

    /** A sink that throws ends the recording, and the warning has its own words (#1328). */
    @Test
    fun aSinkThatFailsEndsTheRecordingWithItsReason() = runBlocking {
        val warnings = mutableListOf<PlaybackWarning>()
        val sink = MemorySink(seekable = true, failAfter = 100_000)
        if (!recordInto(sink, warnings)) return@runBlocking
        val stopped = warnings.filterIsInstance<PlaybackWarning.RecordingStopped>().single()
        assertEquals("the recording sink", stopped.path)
        assertTrue("the disk of the test is full" in stopped.reason, stopped.reason)
        assertEquals(1, sink.closes)
    }

    @Test
    fun aRecordingHoldsEveryAudioAndSubtitleTrack() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-tracks.mkv")
        val source = openSource("$mediaDir/multitrack.mkv")
        val codecs = source.streams.map { it.codec }
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(path)
            source.readUntil(2_000_000)
            source.stopRecording()
        } finally {
            source.close()
        }

        val recorded = openSource(path)
        try {
            assertEquals(listOf("h264", "aac", "aac", "subrip", "subrip"), codecs)
            assertEquals(codecs, recorded.streams.map { it.codec })
        } finally {
            recorded.close()
        }
    }

    /**
     * A track selected while the recording runs is in the file. The copy streams were declared
     * from the streams selected at the start, and every packet of a later one was dropped (#868).
     */
    @Test
    fun aTrackSelectedDuringTheRecordingIsInTheFile() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-late-track.mkv")
        val source = openSource("$mediaDir/multitrack.mkv")
        val audio = source.streams.filter { it.kind == TrackKind.Audio }
        val video = source.streams.first { it.kind == TrackKind.Video }
        try {
            source.selectStreams(setOf(video.index, audio[0].index))
            source.startRecording(path)
            source.readUntil(1_000_000)
            source.selectStreams(setOf(video.index, audio[0].index, audio[1].index))
            source.readUntil(2_500_000)
            source.stopRecording()
        } finally {
            source.close()
        }

        val recorded = openSource(path)
        try {
            val second = recorded.streams.filter { it.kind == TrackKind.Audio }.getOrNull(1)
            assertNotNull(second, "the second sound track is not in the file: ${recorded.streams.map { it.codec }}")
            recorded.selectStreams(setOf(second.index))
            val packet = assertNotNull(recorded.readPacket(), "the second sound track holds no packet")
            packet.close()
        } finally {
            recorded.close()
        }
    }

    /** With only the sound read, no keyframe of the picture ever comes, and the file held nothing (#1150). */
    @Test
    fun aRecordingOfTheSoundAloneHoldsIt() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-sound.mkv")
        val source = openSource("$mediaDir/sync1080p30.mp4")
        try {
            source.selectStreams(setOf(source.streams.first { it.kind == TrackKind.Audio }.index))
            source.startRecording(path)
            source.readUntil(3_000_000)
            source.stopRecording()
        } finally {
            source.close()
        }
        val recorded = openSource(path)
        try {
            val seconds = assertNotNull(recorded.duration, "the file must state its duration").micros / 1e6
            assertTrue(seconds in 2.5..3.5, "three seconds were recorded and the file holds $seconds")
        } finally {
            recorded.close()
        }
    }

    /** A camera's timecode track is data, which failed the file header and with it the recording (#1086). */
    @Test
    fun aDataStreamIsLeftOutAndTheRestIsRecorded() = runBlocking {
        assertEquals(listOf("mpeg4", "aac"), recordedCodecs("timecode.mov"))
    }

    /** A font travels with the subtitles that need it. */
    @Test
    fun aFileWithAFontIsRecorded() = runBlocking {
        assertEquals(listOf("h264", "ass"), recordedCodecs("typeset.mkv"))
    }

    /** The codecs of the tracks in a recording of the first two seconds of [name], which must not stop early. */
    private suspend fun recordedCodecs(name: String): List<String> {
        val mediaDir = formatMatrixMediaDir() ?: error("no testmedia directory")
        val path = recordingScratchPath("kiteplayer-recording-of-${name.substringBefore('.')}.mkv")
        val source = openSource("$mediaDir/$name")
        val warnings = mutableListOf<PlaybackWarning>()
        source.onWarning = { warnings += it }
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(path)
            source.readUntil(2_000_000)
            source.stopRecording()
        } finally {
            source.close()
        }
        assertEquals(emptyList(), warnings.filterIsInstance<PlaybackWarning.RecordingStopped>())
        val recorded = openSource(path)
        return try {
            recorded.streams.map { it.codec }
        } finally {
            recorded.close()
        }
    }

    @Test
    fun aSeekEndsTheRecordingWithAWarningAndLeavesAValidFile() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-seek.mkv")
        val source = openSource("$mediaDir/sync1080p30.mp4")
        val warnings = mutableListOf<PlaybackWarning>()
        source.onWarning = { warnings += it }
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(path)
            source.readUntil(1_500_000)
            source.seekToKeyframe(Pts(6_000_000))
            assertNull(source.recordingPath, "a seek must end the recording")
            assertEquals(path, warnings.filterIsInstance<PlaybackWarning.RecordingStopped>().single().path)
            // Nothing read after the seek may reach the file.
            source.readUntil(8_000_000)
        } finally {
            source.close()
        }

        val recorded = openSource(path)
        try {
            val seconds = assertNotNull(recorded.duration, "the file must state its duration").micros / 1e6
            assertTrue(seconds in 1.0..2.0, "a second and a half was recorded and the file holds $seconds")
        } finally {
            recorded.close()
        }
    }

    @Test
    fun closingTheSourceFinishesTheFile() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-close.mkv")
        val source = openSource("$mediaDir/sync1080p30.mp4")
        source.selectStreams(source.streams.map { it.index }.toSet())
        source.startRecording(path)
        source.readUntil(2_000_000)
        source.close()

        val recorded = openSource(path)
        try {
            val seconds = assertNotNull(recorded.duration, "the file must state its duration").micros / 1e6
            assertTrue(seconds in 1.5..2.5, "two seconds were recorded and the file holds $seconds")
        } finally {
            recorded.close()
        }
    }

    @Test
    fun aSecondStartIsRefusedAndTheFirstRecordingGoesOn() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-first.mkv")
        val source = openSource("$mediaDir/sync1080p30.mp4")
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(path)
            assertFailsWith<IllegalStateException> {
                source.startRecording(recordingScratchPath("kiteplayer-recording-second.mkv"))
            }
            assertEquals(path, source.recordingPath)
        } finally {
            source.close()
        }
    }

    @Test
    fun aPathThatCannotBeCreatedIsRefused() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val source = openSource("$mediaDir/sync1080p30.mp4")
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            assertFailsWith<IllegalArgumentException> {
                source.startRecording(recordingScratchPath("kiteplayer-no-such-directory/recording.mkv"))
            }
            assertNull(source.recordingPath)
        } finally {
            source.close()
        }
    }

    /** #1843: the text and the title were missing, and nothing said so. */
    @Test
    fun aRecordingOfAnMp4KeepsItsTextAndItsTitle() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-tagged.mkv")
        val warnings = mutableListOf<PlaybackWarning>()
        val source = openSource("$mediaDir/film-tagged.mp4")
        source.onWarning = { warnings += it }
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(path)
            source.readUntil(10_000_000)
            source.stopRecording()
        } finally {
            source.close()
        }
        val leftOut = warnings.filterIsInstance<PlaybackWarning.RecordingTrackLeftOut>().single()
        assertEquals(listOf(path, "deu", "ttml"), listOf(leftOut.path, leftOut.language, leftOut.codec))

        val recorded = openSource(path)
        try {
            assertEquals(listOf("h264", "subrip"), recorded.streams.map { it.codec })
            val tags = recorded.metadata.mapKeys { it.key.lowercase() }
            assertEquals(listOf("The film", "Someone"), listOf(tags["title"], tags["artist"]))
            assertNull(tags["major_brand"])
            val subtitle = recorded.streams.single { it.kind == TrackKind.Subtitle }
            assertEquals("eng", subtitle.language)
            recorded.selectStreams(setOf(subtitle.index))
            val lines = mutableListOf<Triple<Long?, Long?, String>>()
            while (true) {
                val packet = recorded.readPacket() ?: break
                packet.use { lines += Triple(it.pts?.micros, it.duration?.micros, it.copyBytes().decodeToString()) }
            }
            assertEquals(
                listOf(
                    Triple<Long?, Long?, String>(500_000, 1_000_000, "<i>Off screen, a voice</i>"),
                    Triple<Long?, Long?, String>(1_500_000, 1_000_000, "A plain line with one <b>bold</b> word"),
                    Triple<Long?, Long?, String>(2_500_000, 1_000_000, "日本語 and a red <u>word</u>"),
                ),
                lines,
            )
        } finally {
            recorded.close()
        }
    }

    @Test
    fun aRecordingNamesTheChaptersOfItsPart() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-chapters.mkv")
        val source = openSource("$mediaDir/chapters.mkv")
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.seekToKeyframe(Pts(3_500_000))
            source.startRecording(path)
            source.readUntil(7_000_000)
            source.stopRecording()
        } finally {
            source.close()
        }
        val recorded = openSource(path)
        try {
            assertEquals(listOf("Middle", "Ending"), recorded.chapters.map { it.title })
            // The part begins at the keyframe of 3 s, so the chapter of 5 s starts two seconds into it.
            val starts = recorded.chapters.map { it.start.inWholeMilliseconds }
            assertEquals(0L, starts[0])
            assertTrue(starts[1] in 1_950L..2_050L, "the second chapter starts at ${starts[1]} ms")
            assertTrue(recorded.chapters[1].end!!.inWholeMilliseconds in 3_900L..4_200L, "it ends with the file")
        } finally {
            recorded.close()
        }
    }

    private class Copied(val stream: Int, val micros: Long, val bytes: List<Byte>)

    /** Every packet of the file at [path] in reading order, with what it holds. */
    private suspend fun packetsOf(path: String): List<Copied> {
        val source = openSource(path)
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            return buildList {
                while (true) {
                    val packet = source.readPacket() ?: break
                    packet.use { add(Copied(it.streamIndex, it.pts!!.micros, it.copyBytes().toList())) }
                }
            }
        } finally {
            source.close()
        }
    }

    /** The reads go ahead of the viewer, back, and back again, and the file holds each watched packet once (#1842). */
    @Test
    fun aRecordingOfWhatIsWatchedHoldsThatAlone() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-watched.mkv")
        val source = openSource("$mediaDir/sync1080p30.mp4")
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.readUntil(6_000_000)
            source.startRecording(path)
            source.recordUpTo(Pts(2_500_000))
            // Read before the engine got to its seek.
            source.readUntil(7_500_000)
            source.seekToKeyframe(Pts(2_500_000))
            source.readUntil(3_500_000)
            source.recordUpTo(Pts(3_000_000))
            source.seekToKeyframe(Pts(2_500_000))
            source.readUntil(8_000_000)
            source.recordUpTo(Pts(4_500_000))
            source.stopRecording()
        } finally {
            source.close()
        }
        val whole = packetsOf("$mediaDir/sync1080p30.mp4")
        val recorded = packetsOf(path)
        for (stream in setOf(0, 1)) {
            val held = recorded.filter { it.stream == stream }
            val began = whole.filter { it.stream == stream }.dropWhile { it.micros < 2_000_000 }
            assertEquals(began.take(held.size).map { it.bytes }, held.map { it.bytes }, "stream $stream holds other packets")
            val endsAt = began[held.size - 1].micros
            assertTrue(endsAt in 4_400_000..4_700_000, "stream $stream ends at $endsAt")
        }
    }

    /** A recording that ends before its first picture leaves the film that was at its path (#1842). */
    @Test
    fun aRecordingWithNothingInItKeepsTheFileThatWasThere() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-kept.mkv")
        val source = openSource("$mediaDir/sync1080p30.mp4")
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(path)
            source.readUntil(1_000_000)
            source.stopRecording()
            val before = packetsOf(path).size
            source.startRecording(path)
            source.recordUpTo(Pts(500_000))
            // Read from far ahead, and never from the place that is watched.
            source.readUntil(3_000_000)
            assertFailsWith<IllegalStateException> { source.stopRecording() }
            assertEquals(before, packetsOf(path).size)
        } finally {
            source.close()
        }
    }

    /** TrueHD has 1200 packets a second and Matroska counts milliseconds, so many of them share a time (#1842). */
    @Test
    fun packetsOfOneTimeAreAllRecorded() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-truehd.mkv")
        val source = openSource("$mediaDir/audio-truehd.mkv")
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.readUntil(500_000)
            source.startRecording(path)
            source.recordUpTo(Pts(600_000))
            source.seekToKeyframe(Pts(500_000))
            source.readUntil(900_000)
            source.recordUpTo(Pts(800_000))
            source.seekToKeyframe(Pts(700_000))
            source.readUntil(1_500_000)
            source.recordUpTo(Pts(1_200_000))
            source.stopRecording()
        } finally {
            source.close()
        }
        val recorded = packetsOf(path)
        val whole = packetsOf("$mediaDir/audio-truehd.mkv")
        assertTrue(whole.zipWithNext().any { (one, next) -> one.micros == next.micros }, "no two packets share a time")
        val began = whole.filter { it.micros in 599_000..1_200_000 }.takeLast(recorded.size)
        assertTrue(recorded.size in 700..740, "${recorded.size} packets")
        assertEquals(began.map { it.bytes }, recorded.map { it.bytes })
    }

    /** After a seek FFmpeg gives the first pictures of a Matroska film no decode time, and they count all the same. */
    @Test
    fun aMatroskaFilmIsRecordedWithEveryPicture() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val film = recordingScratchPath("kiteplayer-recording-film.mkv")
        val clear = openSource("$mediaDir/protected-clear.mp4")
        try {
            clear.selectStreams(clear.streams.map { it.index }.toSet())
            clear.startRecording(film)
            clear.readUntil(Long.MAX_VALUE)
            clear.stopRecording()
        } finally {
            clear.close()
        }
        val path = recordingScratchPath("kiteplayer-recording-of-film.mkv")
        val source = openSource(film)
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.readUntil(500_000)
            source.startRecording(path)
            source.recordUpTo(Pts(1_200_000))
            source.seekToKeyframe(Pts(1_200_000))
            source.readUntil(1_400_000)
            source.recordUpTo(Pts(1_300_000))
            source.seekToKeyframe(Pts(1_200_000))
            source.readUntil(Long.MAX_VALUE)
            source.recordUpTo(Pts(5_000_000))
            source.stopRecording()
        } finally {
            source.close()
        }
        val pictures = packetsOf(film).filter { it.stream == 0 }
        assertTrue(pictures.zipWithNext().any { (one, next) -> next.micros < one.micros }, "the film has no B-frames")
        val began = pictures.dropWhile { it.micros < 990_000 }
        assertEquals(began.map { it.bytes }, packetsOf(path).filter { it.stream == 0 }.map { it.bytes })
    }

    /** A stop before the first packet says so (#1150), and leaves no file (#1842). */
    @Test
    fun aRecordingWithNothingInItLeavesNoFile() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-none.mkv")
        val source = openSource("$mediaDir/sync1080p30.mp4")
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(path)
            val refusal = assertFailsWith<IllegalStateException> { source.stopRecording() }
            assertTrue("nothing was recorded" in refusal.message.orEmpty())
            assertNull(source.recordingPath)
        } finally {
            source.close()
        }
        assertFailsWith<Exception>("a file of no use was left") { openSource(path).close() }
    }

    private suspend fun openSource(path: String): KiteFFmpegSource =
        openSource(MediaItem(path))

    /** Reads and drops packets until one is timed at [micros] or later, or the media ends. */
    private suspend fun KiteFFmpegSource.readUntil(micros: Long) {
        while (true) {
            val packet = readPacket() ?: return
            val pts = packet.pts?.micros
            packet.close()
            if (pts != null && pts >= micros) return
        }
    }
}
