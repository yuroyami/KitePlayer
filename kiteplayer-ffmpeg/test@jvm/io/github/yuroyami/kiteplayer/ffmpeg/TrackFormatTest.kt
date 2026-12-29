package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.PixelFormat
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.ObjectAudio
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.TrackDynamicRange
import io.github.yuroyami.kiteplayer.TrackInfo
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/** What a track says about its format (#1777). */
class TrackFormatTest {
    private val folder: File = Files.createTempDirectory("kite-format").toFile()

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
    }

    private fun made(name: String, vararg options: String): File {
        val file = File(folder, name)
        val tool = try {
            ProcessBuilder(listOf("ffmpeg", "-v", "error", "-y") + options + file.path).redirectErrorStream(true).start()
        } catch (_: java.io.IOException) {
            null
        }
        requireTestMedia(tool != null, "no ffmpeg on PATH")
        val said = tool!!.inputStream.bufferedReader().readText()
        requireTestMedia(tool.waitFor() == 0, "ffmpeg made no $name: $said")
        return file
    }

    private fun <T> player(block: suspend (KitePlayer) -> T): T = runBlocking {
        KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput()))).use { withTimeout(60.seconds) { block(it) } }
    }

    private fun track(file: File): TrackInfo = player { it.inspect(MediaItem(file.path)).tracks.all.single() }

    private fun film(name: String, transfer: String?, format: String, vararg codec: String) = made(
        name, "-f", "lavfi", "-i", "testsrc2=s=128x72:r=10:d=2", "-pix_fmt", format,
        // A newer ffmpeg takes the colours from the pictures, not from the options.
        *(if (transfer == null) emptyArray() else arrayOf("-vf", "setparams=color_trc=$transfer:color_primaries=bt2020:colorspace=bt2020nc")), *codec,
        *(if (transfer == null) emptyArray() else arrayOf("-color_trc", transfer, "-color_primaries", "bt2020", "-colorspace", "bt2020nc")),
    )

    private val hevc = arrayOf("-c:v", "libx265", "-x265-params", "log-level=none:keyint=10")

    @Test
    fun aFilmSaysItsRangeAndItsBits() {
        val pq = track(film("pq.mkv", "smpte2084", "yuv420p10le", *hevc))
        assertEquals(listOf(TrackDynamicRange.Hdr10, 10, "Main 10"), listOf(pq.dynamicRange, pq.bitDepth, pq.codecProfileName))
        val hlg = track(film("hlg.mp4", "arib-std-b67", "yuv420p10le", *hevc))
        assertEquals(TrackDynamicRange.Hlg, hlg.dynamicRange)
        val usual = track(film("usual.mp4", "bt709", "yuv420p", "-c:v", "libx264"))
        assertEquals(listOf<Any?>(TrackDynamicRange.Standard, 8, null), listOf(usual.dynamicRange, usual.bitDepth, usual.objectAudio))
        assertNull(track(film("silent.mp4", null, "yuv420p", "-c:v", "libx264")).dynamicRange)
    }

    /** HDR10+ stands in the pictures and nowhere else, so an inspection reads the first and playback finds it on its way. */
    @Test
    fun hdr10PlusIsFoundInTheFirstPicture() {
        val stream = film("plain.hevc", "smpte2084", "yuv420p10le", *hevc).readBytes()
        val slice = (0 until stream.size - 4).first { at ->
            stream[at].toInt() == 0 && stream[at + 1].toInt() == 0 && stream[at + 2].toInt() == 1 && (stream[at + 3].toInt() shr 1 and 63) in 16..21
        }
        val message = intArrayOf(0xB5, 0x00, 0x3C, 0x00, 0x01, 0x04, 0x01, 0x40, 0x01, 0x90, 0x01, 0x10, 0x01, 0x10, 0x01, 0x10, 0x01, 0x10, 0x01, 0x10, 0x01, 0x10)
        val sei = intArrayOf(0, 0, 1, 0x4E, 0x01, 0x04, message.size) + message + intArrayOf(0x80)
        File(folder, "plus.hevc").writeBytes(stream.copyOf(slice) + ByteArray(sei.size) { sei[it].toByte() } + stream.copyOfRange(slice, stream.size))
        val file = made("plus.mp4", "-f", "hevc", "-framerate", "10", "-i", File(folder, "plus.hevc").path, "-c", "copy")
        assertEquals(TrackDynamicRange.Hdr10Plus, track(file).dynamicRange)
        player { player ->
            player.open(MediaItem(file.path))
            player.play()
            val _ = player.state.first { it.tracks.video.single().dynamicRange == TrackDynamicRange.Hdr10Plus }
        }
    }

    @Test
    fun aSongSaysItsBitsAndItsLayout() {
        val sound = arrayOf("-f", "lavfi", "-i", "sine=d=2:r=48000")
        val fine = track(made("fine.flac", *sound, "-c:a", "flac", "-sample_fmt", "s32", "-bits_per_raw_sample", "24", "-ac", "6"))
        assertEquals(24, fine.bitDepth)
        assertEquals("5.1", fine.channelLayout?.substringBefore('('))
        val usual = track(made("usual.wav", *sound, "-c:a", "pcm_s16le", "-ac", "2"))
        assertEquals(16, usual.bitDepth)
        val lossy = track(made("lossy.m4a", *sound, "-c:a", "aac", "-ac", "2"))
        assertEquals(listOf<Any?>(null, "stereo", "LC", null, null), listOf(lossy.bitDepth, lossy.channelLayout, lossy.codecProfileName, lossy.objectAudio, lossy.dynamicRange))
    }

    @Test
    fun theProfileTellsSoundWithObjects() {
        assertEquals(ObjectAudio.DolbyAtmos, objectAudioOf("eac3", 30))
        assertEquals(ObjectAudio.DolbyAtmos, objectAudioOf("truehd", 30))
        assertEquals(ObjectAudio.DtsX, objectAudioOf("dts", 61))
        assertEquals(ObjectAudio.DtsX, objectAudioOf("dts", 62))
        for ((codec, profile) in listOf("dts" to 30, "eac3" to null, "aac" to 30, "dts" to 60)) assertNull(objectAudioOf(codec, profile), "$codec $profile")
    }

    @Test
    fun theBitsOfAColourComeFromTheNameOfItsFormat() {
        val expected = mapOf(
            "yuv420p" to 8, "nv12" to 8, "rgb24" to 8, "pal8" to 8, "gray" to 8, "bgra" to 8, "yuvj420p" to 8, "monow" to 1,
            "yuv420p10le" to 10, "yuv422p12be" to 12, "yuva444p16le" to 16, "p010le" to 10, "p016le" to 16, "p416be" to 16, "y210le" to 10,
            "nv20le" to 10, "gray10le" to 10, "gray16be" to 16, "gbrp12le" to 12, "xyz12le" to 12, "rgb48le" to 16, "rgba64be" to 16,
            "x2rgb10le" to 10, "xv36le" to 12, "xv30le" to 10, "gbrpf32le" to null, "rgb565le" to null, "none" to null,
        )
        assertEquals(expected, expected.mapValues { colourBits(PixelFormat(it.key)) })
    }
}
