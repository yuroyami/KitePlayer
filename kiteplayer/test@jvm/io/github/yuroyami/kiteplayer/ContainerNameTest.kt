package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which kind of file plays, and how large it is (#1776). */
class ContainerNameTest {

    private val media = File(System.getenv("KITEPLAYER_TESTMEDIA"))

    @Test
    fun aFileIsNamedByItsContentAndHasItsSize() = runBlocking {
        val expected = mapOf(
            "multitrack.mkv" to MediaContainer.Matroska,
            "vp9.webm" to MediaContainer.WebM,
            "sync1080p30.mp4" to MediaContainer.Mp4,
            "audio-aac.m4a" to MediaContainer.Mp4,
            "timecode.mov" to MediaContainer.QuickTime,
            "ts-gop2.ts" to MediaContainer.MpegTs,
            "ps-gop2.mpg" to MediaContainer.MpegPs,
            "vob-mpeg2.vob" to MediaContainer.MpegPs,
            "avi-mpeg4.avi" to MediaContainer.Avi,
            "flv-flv1.flv" to MediaContainer.Flv,
            "wmv-msmpeg4.wmv" to MediaContainer.Asf,
            "audio-chained.ogg" to MediaContainer.Ogg,
            "surround51side.wav" to MediaContainer.Wav,
            "audio-flac.flac" to MediaContainer.Flac,
            "audio-mp3.mp3" to MediaContainer.Mp3,
        )
        KitePlayer().use { player ->
            val found = expected.keys.associateWith { name ->
                val inspection = player.inspect(MediaItem(File(media, name).path))
                assertEquals(File(media, name).length(), inspection.sizeBytes, name)
                inspection.container
            }
            assertEquals<Map<String, MediaContainer?>>(expected, found)
        }
    }

    @Test
    fun aWrongEndingDoesNotFoolIt() = runBlocking {
        val folder = Files.createTempDirectory("kite-container").toFile()
        try {
            val film = File(folder, "film.mp4")
            File(media, "multitrack.mkv").copyTo(film)
            KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()))).use { player ->
                player.open(MediaItem(film.path))
                assertEquals(MediaContainer.Matroska, player.state.value.container)
                assertEquals(film.length(), player.state.value.sizeBytes)
                player.stop()
                assertEquals(null, player.state.value.container)
                assertEquals(null, player.state.value.sizeBytes)
            }
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun aReaderOfTheAppGivesBothToo() = runBlocking {
        val file = File(media, "vp9.webm")
        KitePlayer().use { player ->
            val inspection = player.inspect(MediaItem(file.path, io = MediaIo.ofBytes(file.readBytes())))
            assertEquals(MediaContainer.WebM, inspection.container)
            assertEquals(file.length(), inspection.sizeBytes)
        }
    }

    @Test
    fun aStreamIsNamedAndNotItsSegments() = runBlocking {
        val folder = Files.createTempDirectory("kite-container").toFile()
        try {
            val smooth = File(folder, "film.ism").also { File(media, "smooth").copyRecursively(it) }
            val streams = mapOf(
                File(media, "hls/ladder.m3u8") to MediaContainer.Hls,
                File(media, "hls/ts.m3u8") to MediaContainer.Hls,
                File(media, "dash/period-a.mpd") to MediaContainer.Dash,
                File(smooth, "Manifest") to MediaContainer.SmoothStreaming,
            )
            KitePlayer().use { player ->
                for ((file, container) in streams) {
                    val inspection = player.inspect(MediaItem(file.path))
                    assertEquals(container, inspection.container, file.path)
                    assertEquals(null, inspection.sizeBytes, file.path)
                }
            }
        } finally {
            folder.deleteRecursively()
        }
    }
}
