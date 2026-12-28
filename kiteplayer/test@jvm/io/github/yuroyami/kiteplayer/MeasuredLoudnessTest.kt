package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The player's loudness of real files, against the ebur128 filter of the ffmpeg command line (#1679). */
class MeasuredLoudnessTest {
    private val dir = File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "testmedia")

    private fun player() = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput())))

    private fun file(name: String): File =
        File(dir, name).also { requireTestMedia(it.isFile, "no ${it.path}; run scripts/testmedia.sh") }

    @Test
    fun realFilesReadAsFfmpegReadsThem() = runBlocking {
        val player = player()
        try {
            for (name in listOf("audio-flac.flac", "audio-mp3.mp3", "audio-aac.m4a", "audio-eac3.mkv")) {
                val file = file(name)
                val oracle = requireTestMedia(ffmpegLufs(file), "no ffmpeg on PATH")
                val read = assertNotNull(player.measureLoudness(MediaItem(file.absolutePath)))
                println("$name: $read, ffmpeg $oracle")
                assertTrue(abs(read.lufs - oracle) <= 0.2, "$name: $read, and ffmpeg says $oracle LUFS")
            }
        } finally {
            player.close()
        }
    }

    @Test
    fun theNextSongIsMeasuredWhileTheFirstPlays() = runBlocking {
        val player = player()
        try {
            player.setLoudnessTarget(-16f)
            val told = async(start = CoroutineStart.UNDISPATCHED) { player.events.filterIsInstance<PlayerEvent.LoudnessMeasured>().first() }
            val next = MediaItem(file("audio-flac.flac").absolutePath)
            player.openQueue(listOf(MediaItem(file("audio-mp3.mp3").absolutePath), next))
            player.play()
            val measured = withTimeout(30_000) { told.await() }
            assertEquals(next, measured.media)
            assertEquals(player.measureLoudness(next), measured.loudness)
        } finally {
            player.close()
        }
    }

    private fun ffmpegLufs(file: File): Double? {
        val process = try {
            ProcessBuilder("ffmpeg", "-nostats", "-i", file.absolutePath, "-map", "0:a:0", "-af", "ebur128", "-f", "null", "-")
                .redirectErrorStream(true).start()
        } catch (_: IOException) {
            return null
        }
        val lines = process.inputStream.bufferedReader().readLines()
        process.waitFor()
        return lines.map { it.trim() }.lastOrNull { it.startsWith("I:") && it.endsWith("LUFS") }
            ?.removePrefix("I:")?.removeSuffix("LUFS")?.trim()?.toDoubleOrNull()
    }
}
