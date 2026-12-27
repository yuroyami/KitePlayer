@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.SubtitleConfig
import io.github.yuroyami.kiteplayer.SubtitleSource
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.SubtitleTypesetter
import io.github.yuroyami.kiteplayer.spi.SubtitleTypesetterProvider
import io.github.yuroyami.kiteplayer.spi.SubtitleTypesetters
import io.github.yuroyami.kiteplayer.spi.TypesetFrame
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A sign of an ASS script whose words an app changes stays where its author put it (#1638): in the event a
 * typesetter gets and in the line the built-in rasterizer draws, from a file of its own and from inside a
 * Matroska film. The `ffmpeg` command line makes the film, and the test skips without it.
 */
class AssLineFilterTest {

    private class Recorder : SubtitleTypesetter, SubtitleTypesetterProvider {
        val calls = CopyOnWriteArrayList<String>()
        override val id = "test.recorder"
        override fun create(): SubtitleTypesetter = this
        override fun openTrack(header: ByteArray) { calls += "open" }
        override fun openDocument(script: ByteArray) { calls += "document" }
        override fun addEvent(payload: ByteArray, startMillis: Long, durationMillis: Long) {
            calls += "${payload.decodeToString().trim()} $startMillis+$durationMillis"
        }
        override fun clearEvents() { calls += "clear" }
        override fun addFont(name: String, data: ByteArray) = Unit
        override fun render(timeMillis: Long, frame: TypesetFrame): List<OverlayImage>? = null
        override fun close() = Unit
    }

    private val script = """
        [Script Info]
        ScriptType: v4.00+
        PlayResX: 640
        PlayResY: 360

        [V4+ Styles]
        Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
        Style: Sign,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,0,2,10,10,10,1

        [Events]
        Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
        Dialogue: 0,0:00:00.00,0:00:04.00,Sign,,0,0,0,,{\an7\pos(160,90)\fad(200,0)}To the {\i1}old{\i0} town
        Dialogue: 0,0:00:02.00,0:00:03.00,Sign,,0,0,0,,{\p1}m 0 0 l 90 0 90 90{\p0}
    """.trimIndent() + "\n"

    @Test
    fun aChangedSignStaysInItsPlace() = runBlocking {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH") ?: return@runBlocking
        val directory = Files.createTempDirectory("asslines").toFile()
        val recorder = Recorder()
        SubtitleTypesetters.register(recorder)
        try {
            val file = File(directory, "sign.ass").also { it.writeText(script) }
            val film = File(directory, "film.mkv")
            val process = ProcessBuilder(
                ffmpeg, "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=s=160x90:r=10:d=5", "-i", file.absolutePath,
                "-map", "0:v", "-map", "1:s", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:s", "copy", film.absolutePath,
            ).redirectErrorStream(true).start()
            val log = process.inputStream.readBytes().decodeToString()
            assertEquals(0, process.waitFor(), "ffmpeg could not write the film: $log")

            for (typesetting in listOf(true, false)) for (index in 0..1) {
                val name = "typesetting $typesetting track $index"
                recorder.calls.clear()
                val player = KitePlayer.create(
                    PlayerConfig(
                        backends = Backends(KiteFFmpegMediaBackend(), PacedOutput()),
                        subtitles = SubtitleConfig(autoSelect = false, typesetting = typesetting),
                    ),
                )
                try {
                    player.setSubtitleLineFilter { _, line -> listOf(line.mapText { it.replace("old", "new") }) }
                    withTimeout(30.seconds) { player.open(MediaItem(film.absolutePath, externalSubtitles = listOf(SubtitleSource(file.absolutePath)))) }
                    val track = player.state.value.tracks.subtitles[index]
                    val _ = player.selectTrack(TrackKind.Subtitle, track.id)
                    val shown = withTimeout(20.seconds) {
                        player.subtitleCues.first { cues -> cues.any { (it as SubtitleCue.Text).plainText == "To the new town" } }
                    }.single() as SubtitleCue.Text
                    assertEquals(0.25f to 0.25f, shown.layout.positionX to shown.layout.positionY, name)
                    assertEquals(listOf(false, true, false), shown.spans.map { it.style.italic }, name)
                    if (!typesetting) continue
                    val wanted = "0,0,Sign,,0,0,0,,{\\an7\\pos(160,90)\\fad(200,0)}To the {\\i1}new{\\i0} town 0+4000"
                    withTimeout(20.seconds) { while (recorder.calls.lastOrNull() != wanted) delay(20.milliseconds) }
                    // A drawing has no words, so the filter is not asked, and it is drawn all the same.
                    player.play()
                    withTimeout(20.seconds) { while (recorder.calls.none { "m 0 0 l 90 0 90 90" in it && it.endsWith(" 2000+1000") }) delay(20.milliseconds) }
                    assertTrue("document" !in recorder.calls, "$name: ${recorder.calls}")
                } catch (failure: Throwable) {
                    throw AssertionError("$name: ${recorder.calls} ${player.subtitleCues.value}", failure)
                } finally {
                    player.closeAndAwait()
                }
            }
        } finally {
            // The other tests of this module draw with no typesetter. The call is internal to the core module.
            SubtitleTypesetters::class.java.methods.single { it.name.startsWith("resetForTesting") }.invoke(SubtitleTypesetters)
            directory.deleteRecursively()
        }
    }
}
