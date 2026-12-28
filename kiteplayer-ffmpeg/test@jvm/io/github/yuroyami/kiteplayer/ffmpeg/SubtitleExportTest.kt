package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaClip
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.SubtitleConfig
import io.github.yuroyami.kiteplayer.SubtitleFile
import io.github.yuroyami.kiteplayer.SubtitleFileFormat
import io.github.yuroyami.kiteplayer.SubtitleSource
import io.github.yuroyami.kiteplayer.SubtitleTiming
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.subtitle.AssParser
import io.github.yuroyami.kiteplayer.subtitle.SubRipParser
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.WebVttParser
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The tracks of a Matroska film as files (#1635): ASS with a style, a place, two lines of one time and a font, SubRip with
 * tags, WebVTT with places, and the pictures of a Blu-ray. The `ffmpeg` command line makes the film, and the tests skip without it.
 */
class SubtitleExportTest {

    private val ass = """
        [Script Info]
        ScriptType: v4.00+
        PlayResX: 640
        PlayResY: 360

        [V4+ Styles]
        Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
        Style: Default,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,1,2,10,10,10,1
        Style: Sign,Kite Test,28,&H0000FFFF,&H000000FF,&H00000000,&H00000000,1,0,0,0,100,100,0,0,1,2,1,8,10,10,10,1

        [Events]
        Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
        Dialogue: 0,0:00:01.00,0:00:02.50,Default,Ann,0,0,0,,Hello, {\i1}you{\i0}
        Dialogue: 1,0:00:01.00,0:00:02.00,Sign,,0,0,0,,{\pos(320,40)}A SIGN
        Dialogue: 0,0:00:03.00,0:00:04.20,Default,Bob,0,0,0,,two\Nrows

    """.trimIndent()

    private val srt = "1\n00:00:01,040 --> 00:00:02,240\n{\\an8}Up <b>bold</b> and <i>slanted</i>\n\n" +
        "2\n00:00:03,000 --> 00:00:04,500\nin <font color=\"#00ff00\">green</font>\nand two rows\n\n"

    private val vtt = "WEBVTT\n\n00:00:01.040 --> 00:00:02.240 line:0 align:left\n<v Ann>Fish &amp; <i>chips</i>\n\n" +
        "00:00:03.000 --> 00:00:04.500 line:20% position:30% align:left\n5 &lt; 6\n\n"

    private val pictures = bluRaySubtitles(
        // The command line moves a file that starts later back to zero.
        0 to emptyList(),
        1 to listOf(PgsCaption(100, 900, forced = false)),
        2 to emptyList(),
        3 to listOf(PgsCaption(300, 100, forced = true), PgsCaption(600, 900, forced = false)),
        4 to emptyList(),
    )

    @Test
    fun eachTrackOfAFilmIsWrittenAsTheFileItCameFrom() = withFilm { player, film ->
        // Not open yet, and nothing plays.
        val item = MediaItem(film)
        val tracks = player.inspect(item).tracks.subtitles
        assertEquals(4, tracks.size, "$tracks")
        val (first, second, third, fourth) = tracks

        val script = player.exportSubtitles(item, first.id)
        assertEquals(SubtitleFileFormat.Ass, script.format)
        assertEquals(dialogue(ass), dialogue(script.textOrFail()))
        assertEquals(AssParser.parse(ass).lines(), AssParser.parse(script.textOrFail()).lines())
        assertEquals(1, "Style: Sign,Kite Test,28".toRegex().findAll(script.textOrFail()).count())
        assertEquals(listOf("kite.ttf"), script.fonts.map { it.name })

        val plain = player.exportSubtitles(item, second.id)
        assertEquals(SubtitleFileFormat.SubRip, plain.format)
        assertEquals(SubRipParser.parse(srt), SubRipParser.parse(plain.textOrFail()))

        val web = player.exportSubtitles(item, third.id)
        assertEquals(SubtitleFileFormat.WebVtt, web.format)
        assertEquals(WebVttParser.parse(vtt), WebVttParser.parse(web.textOrFail()))

        val sup = player.exportSubtitles(item, fourth.id)
        assertEquals(SubtitleFileFormat.Sup, sup.format)
        assertContentEquals(pictures, sup.bytes)
        assertEquals(null, sup.text)
    }

    @Test
    fun aTrackIsWrittenInEachFormatOfTextAndLoadsAgain() = withFilm { player, film ->
        val item = MediaItem(film)
        withTimeout(30.seconds) { player.open(item) }
        val tracks = player.state.value.tracks.subtitles
        for (track in tracks.dropLast(1)) {
            val known = player.readSubtitleLines(track.id).lines
            for (format in listOf(SubtitleFileFormat.SubRip, SubtitleFileFormat.WebVtt, SubtitleFileFormat.Ass)) {
                val file = player.exportSubtitles(track.id, format)
                assertEquals(format, file.format)
                val on = File(film).resolveSibling("${track.id.value}.${format.extension}").apply { writeBytes(file.bytes) }
                val added = withTimeout(30.seconds) { player.addExternalSubtitle(SubtitleSource(on.absolutePath)) }
                val again = withTimeout(30.seconds) { player.readSubtitleLines(added) }.lines
                assertEquals(known.lines(), again.lines(), "${track.codec} as $format:\n${file.text}")
                // A file beside the film is written too, in any format.
                assertEquals(known.lines(), SubRipParser.parse(player.exportSubtitles(added, SubtitleFileFormat.SubRip).textOrFail()).lines())
            }
        }
        val _ = assertFailsWith<UnsupportedOperationException> { player.exportSubtitles(tracks.last().id, SubtitleFileFormat.SubRip) }
        val _ = assertFailsWith<UnsupportedOperationException> { player.exportSubtitles(tracks.first().id, SubtitleFileFormat.Sup) }
        val _ = assertFailsWith<IllegalArgumentException> { player.exportSubtitles(TrackId(0)) }
    }

    @Test
    fun theDelayAndAClipMoveTheTimes() = withFilm { player, film ->
        val item = MediaItem(film)
        val tracks = player.inspect(item).tracks.subtitles
        val later = SubtitleTiming(delay = 500.milliseconds)
        for (track in tracks.dropLast(1)) {
            val moved = SubRipParser.parse(player.exportSubtitles(item, track.id, SubtitleFileFormat.SubRip, later).textOrFail())
            val still = SubRipParser.parse(player.exportSubtitles(item, track.id, SubtitleFileFormat.SubRip).textOrFail())
            assertEquals(still.map { it.startMicros + 500_000 to it.endMicros + 500_000 }, moved.map { it.startMicros to it.endMicros })
        }
        val script = player.exportSubtitles(item, tracks.first().id, timing = later).textOrFail()
        assertTrue("Dialogue: 0,0:00:03.50,0:00:04.70,Default,Bob" in script, script)
        val sup = player.exportSubtitles(item, tracks.last().id, timing = later).bytes
        assertEquals(45_000, (sup[2].toInt() and 0xFF shl 24) or (sup[3].toInt() and 0xFF shl 16) or (sup[4].toInt() and 0xFF shl 8) or (sup[5].toInt() and 0xFF))
        // A line that is over before the start is left out, and one that runs over it starts there.
        val sooner = player.exportSubtitles(item, tracks.first().id, timing = SubtitleTiming(delay = (-2200).milliseconds)).textOrFail()
        assertEquals(listOf("0,0:00:00.00,0:00:00.30,Default,Ann,0,0,0,,Hello, {\\i1}you{\\i0}", "0,0:00:00.80,0:00:02.00,Default,Bob,0,0,0,,two\\Nrows"), dialogue(sooner))
        val clip = item.copy(clip = MediaClip(start = 2.seconds, end = 6.seconds))
        assertEquals(listOf(0L to 500_000L, 1_000_000L to 2_200_000L), AssParser.parse(player.exportSubtitles(clip, tracks.first().id).textOrFail()).map { it.startMicros to it.endMicros })
    }

    private fun SubtitleFile.textOrFail(): String = checkNotNull(text) { "$this has no text" }

    /** When each line shows and what it says. ASS times have hundredths of a second, as have those of the film that need it. */
    private fun List<SubtitleCue>.lines() = filterIsInstance<SubtitleCue.Text>().map { Triple(it.startMicros / 10_000, it.endMicros / 10_000, it.plainText) }.sortedWith(compareBy({ it.first }, { it.third }))

    private fun dialogue(script: String) = script.lines().filter { it.startsWith("Dialogue:") }.map { it.substringAfter(": ") }

    private fun withFilm(block: suspend (KitePlayer, String) -> Unit) = runBlocking {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH") ?: return@runBlocking
        val directory = Files.createTempDirectory("subtitleexport").toFile()
        val player = KitePlayer.create(
            PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput()), subtitles = SubtitleConfig(autoSelect = false, typesetting = false)),
        )
        try {
            fun put(name: String, bytes: ByteArray) = File(directory, name).apply { writeBytes(bytes) }.absolutePath
            val film = File(directory, "film.mkv")
            val process = ProcessBuilder(
                ffmpeg, "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=s=160x90:r=10:d=6",
                "-i", put("a.ass", ass.encodeToByteArray()), "-i", put("b.srt", srt.encodeToByteArray()),
                "-i", put("c.vtt", vtt.encodeToByteArray()), "-i", put("d.sup", pictures),
                "-map", "0:v", "-map", "1:s", "-map", "2:s", "-map", "3:s", "-map", "4:s", "-c:v", "libx264", "-preset", "ultrafast",
                "-pix_fmt", "yuv420p", "-c:s", "copy", "-attach", put("kite.ttf", ByteArray(64) { 7 }), "-metadata:s:t", "mimetype=font/ttf",
                film.absolutePath,
            ).redirectErrorStream(true).start()
            val log = process.inputStream.readBytes().decodeToString()
            assertEquals(0, process.waitFor(), "ffmpeg could not write the film: $log")
            block(player, film.absolutePath)
        } finally {
            player.closeAndAwait()
            directory.deleteRecursively()
        }
    }
}
