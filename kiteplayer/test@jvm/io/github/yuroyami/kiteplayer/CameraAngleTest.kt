package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Changes between the cameras of one stream while it plays (#1592). The three cameras differ in the height of their
 * picture, 180, 200 and 240 lines, and each has a second quality of twice that size.
 */
class CameraAngleTest {
    private val folder = createTempDirectory("cameras").toFile()

    @AfterTest
    fun removeTheFolder() {
        val _ = folder.deleteRecursively()
    }

    private fun ffmpeg(vararg arguments: String) {
        requireTestMedia(runCatching { ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start().also { it.inputStream.readBytes() }.waitFor() == 0 }.getOrDefault(false), "no ffmpeg on PATH")
        val process = ProcessBuilder("ffmpeg", "-v", "error", "-y", *arguments).directory(folder).redirectErrorStream(true).start()
        val said = process.inputStream.readBytes().decodeToString()
        assertEquals(0, process.waitFor(), said)
    }

    private val heights = listOf(180, 200, 240)

    /** The six pictures and the sound, as inputs, and how they are encoded. */
    private fun inputs(sizes: List<Int>) = sizes.flatMap { listOf("-f", "lavfi", "-i", "testsrc2=size=${if (it >= 360) 640 else 320}x$it:rate=25:duration=30") } +
        listOf("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=30")

    private val encoding = listOf("-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", "50", "-keyint_min", "50", "-sc_threshold", "0", "-c:a", "aac")

    private fun hls(groups: Boolean = true) {
        val sizes = heights + heights.map { it * 2 }
        val outputs = sizes.indices.flatMap { at ->
            listOf("-map", "$at:v", "-b:v", if (at < 3) "200k" else "600k") + encoding.dropLast(2) +
                listOf("-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_playlist_type", "vod", "v$at.m3u8")
        }
        ffmpeg(*(inputs(sizes) + outputs + listOf("-map", "6:a", "-c:a", "aac", "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-hls_playlist_type", "vod", "a.m3u8")).toTypedArray())
        fun group(id: String, first: Int) = """
            #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="$id",NAME="Main",DEFAULT=YES
            #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="$id",NAME="Behind the goal",LANGUAGE="en",URI="v${first + 1}.m3u8"
            #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="$id",NAME="Bench",URI="v${first + 2}.m3u8"
        """.trimIndent()
        File(folder, "main.m3u8").writeText(
            listOf(
                "#EXTM3U", "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Sound\",DEFAULT=YES,URI=\"a.m3u8\"",
                if (groups) group("low", 0) + "\n" + group("high", 3) else "",
                "#EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=320x180,CODECS=\"avc1.42c015,mp4a.40.2\",AUDIO=\"a\",VIDEO=\"low\"", "v0.m3u8",
                "#EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=640x360,CODECS=\"avc1.42c01e,mp4a.40.2\",AUDIO=\"a\",VIDEO=\"high\"", "v3.m3u8", "",
            ).joinToString("\n"),
        )
    }

    private fun dash() {
        val sizes = heights + heights.map { it * 2 }
        ffmpeg(
            *(inputs(sizes) + sizes.indices.flatMap { listOf("-map", "$it:v", "-b:v:$it", if (it < 3) "200k" else "600k") } + listOf("-map", "6:a") + encoding + listOf(
                "-f", "dash", "-seg_duration", "2", "-adaptation_sets", "id=0,streams=0,3 id=1,streams=1,4 id=2,streams=2,5 id=3,streams=6", "main.mpd",
            )).toTypedArray(),
        )
        val file = File(folder, "main.mpd")
        val views = listOf("Main", "Behind the goal", "Bench")
        file.writeText(
            file.readText().replace(Regex("<AdaptationSet id=\"([012])\"[^>]*>")) { set ->
                val at = set.groupValues[1].toInt()
                set.value + "<Viewpoint schemeIdUri=\"urn:mpeg:dash:viewpoint:2011\" value=\"$at\"/><Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"${if (at == 0) "main" else "alternate"}\"/><Label>${views[at]}</Label>"
            },
        )
    }

    private class Playing(val player: KitePlayer, val screen: CapturingScreen, val output: CapturingOutput, val asked: () -> List<String>)

    /** Opens [name] of the folder and plays it, then gives it to [block]. */
    private fun plays(name: String, network: Boolean, demux: DemuxPolicy = DemuxPolicy(maxVideoHeight = 240), block: suspend (Playing) -> Unit) {
        FixtureServer(folder).use { server ->
            runBlocking {
                val output = CapturingOutput(silenceAfter = 24_000)
                val screen = CapturingScreen()
                val player = KitePlayer.create(PlayerConfig(backends = Backends(ObservedBackend(), output), hardwareDecode = HwdecPolicy.Off))
                try {
                    withTimeout(30.seconds) {
                        player.attachRendererAndAwait(screen)
                        player.open(MediaItem(if (network) "${server.root}/$name" else File(folder, name).path, demux = demux))
                        player.play()
                        block(Playing(player, screen, output) { server.asked.toList() })
                    }
                } finally {
                    withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } }
                    output.close()
                    screen.close()
                }
            }
        }
    }

    /** Waits for a picture of [height] lines after the first [after] of them, and gives its place. */
    private suspend fun Playing.awaitPicture(height: Int, after: Int = 0): Int = withTimeoutOrNull(10.seconds) {
        while (true) {
            check(player.state.value.error == null) { "the player failed: ${player.state.value.error}" }
            val at = screen.pictures.withIndex().firstOrNull { it.index >= after && it.value.size.height == height }
            if (at != null) return@withTimeoutOrNull at.index
            delay(10)
        }
        @Suppress("UNREACHABLE_CODE") -1
    } ?: error("no picture of $height lines: ${screen.pictures.drop(after).map { it.size }.distinct()}, ${player.state.value}")

    private suspend fun Playing.changesBetweenThreeCameras(low: List<Int> = heights) {
        assertEquals(listOf("Main", "Behind the goal", "Bench"), player.state.value.tracks.angles.map { it.name })
        assertEquals(0, player.state.value.tracks.selectedAngle)
        var seen = awaitPicture(low[0])
        while (screen.pictures.size < 25) delay(10)
        for (camera in listOf(1, 2, 0)) {
            val at = player.position()
            val before = screen.pictures.size
            player.selectAngle(camera)
            assertEquals(camera, player.state.value.tracks.selectedAngle)
            seen = awaitPicture(low[camera], before)
            val shown = screen.pictures[seen].ptsMicros
            assertTrue(shown in at.inWholeMicroseconds - 300_000..at.inWholeMicroseconds + 1_000_000, "camera $camera begins at $shown us, and the change was at $at")
            while (screen.pictures.size < seen + 20) delay(10)
            val after = screen.pictures.drop(seen).take(20)
            assertEquals(setOf(low[camera]), after.map { it.size.height }.toSet(), "the pictures after the change")
            assertTrue(after.zipWithNext().all { (a, b) -> b.ptsMicros > a.ptsMicros }, "a picture goes back")
        }
    }

    @Test
    fun theCamerasOfAnHlsStreamChangeWhileTheSoundPlaysOn() {
        hls()
        plays("main.m3u8", network = true) { playing ->
            playing.changesBetweenThreeCameras()
            assertTrue(playing.output.longestSilence.get() < 4_800, "the sound stopped for ${playing.output.longestSilence.get()} frames")
            assertEquals(1, playing.asked().count { it == "main.m3u8" }, "the stream opened again")
        }
    }

    @Test
    fun aRestoreShowsTheCameraThatPlayed() {
        hls()
        plays("main.m3u8", network = true) { playing ->
            val player = playing.player
            player.selectAngle(1)
            val saved = PlayerMemento.fromProperties(player.memento().asProperties())
            player.selectAngle(0)
            player.restore(saved)
            assertEquals(1, player.state.value.tracks.selectedAngle)
        }
    }

    @Test
    fun theQualityChangesInsideTheCameraThatPlays() {
        hls()
        plays("main.m3u8", network = true) { playing ->
            val player = playing.player
            val _ = playing.awaitPicture(180)
            assertEquals(listOf(180, 360), player.state.value.tracks.variants.map { it.height })
            player.selectAngle(2)
            assertEquals(TrackMemento(2, "Bench"), player.memento().cameraAngle)
            val tracks = player.state.value.tracks
            assertEquals(listOf(2, 2), tracks.variants.map { it.angle })
            val _ = playing.awaitPicture(240)
            val before = playing.screen.pictures.size
            player.selectVariant(tracks.variants.last().index)
            assertEquals(2, player.state.value.tracks.selectedAngle)
            player.seek(20.seconds)
            val _ = playing.awaitPicture(480, before)
            // The player's own choice stays with the camera too.
            player.selectVariant(null)
            assertEquals(2, player.state.value.tracks.selectedAngle)
            assertFailsWith<IllegalArgumentException> { player.selectAngle(3) }
        }
    }

    @Test
    fun aPausedPlayerShowsTheOtherCameraOfItsMoment() {
        hls()
        plays("main.m3u8", network = true) { playing ->
            val _ = playing.awaitPicture(180)
            while (playing.screen.pictures.size < 25) delay(10)
            playing.player.pause()
            delay(300.milliseconds)
            val before = playing.screen.pictures.size
            val at = playing.player.position()
            playing.player.selectAngle(1)
            val shown = playing.screen.pictures[playing.awaitPicture(200, before)].ptsMicros
            assertTrue(shown in at.inWholeMicroseconds - 300_000..at.inWholeMicroseconds + 300_000, "the picture is of $shown us at $at")
            assertEquals(PlaybackStatus.Paused, playing.player.state.value.status)
        }
    }

    @Test
    fun theCamerasOfADashStreamChangeWhileTheSoundPlaysOn() {
        dash()
        plays("main.mpd", network = true) { playing ->
            playing.changesBetweenThreeCameras()
            assertEquals(1, playing.asked().count { it == "main.mpd" }, "the stream opened again")
            assertEquals(listOf("alternate"), playing.player.state.value.tracks.angles[2].roles)
            assertTrue(playing.output.longestSilence.get() < 4_800, "the sound stopped for ${playing.output.longestSilence.get()} frames")
        }
    }

    @Test
    fun theVideoTracksOfAMatroskaFileAreCameras() {
        ffmpeg(
            *(inputs(heights) + listOf("-map", "0:v", "-map", "1:v", "-map", "2:v", "-map", "3:a") + encoding +
                listOf("-metadata:s:v:0", "title=Main", "-metadata:s:v:1", "title=Behind the goal", "-metadata:s:v:2", "title=Bench", "film.mkv")).toTypedArray(),
        )
        plays("film.mkv", network = false, DemuxPolicy()) { playing ->
            playing.changesBetweenThreeCameras()
            assertTrue(playing.output.longestSilence.get() < 4_800, "the sound stopped for ${playing.output.longestSilence.get()} frames")
        }
    }

    @Test
    fun aStreamWithOneCameraListsNone() {
        hls(groups = false)
        plays("main.m3u8", network = true) { playing ->
            assertEquals(emptyList(), playing.player.state.value.tracks.angles)
            assertEquals(null, playing.player.state.value.tracks.selectedAngle)
            assertEquals(2, playing.player.state.value.tracks.variants.size)
        }
    }
}
