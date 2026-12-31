package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Where files of several recordings are cut (#1824), in files too large to be read through at an open. */
class FindJoinsTest {
    private val folder: File = Files.createTempDirectory("kite-joins").toFile()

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

    private fun joined(vararg parts: File): File = File(folder, "joined-${parts[0].name}").also { whole ->
        whole.outputStream().use { out -> parts.forEach { part -> part.inputStream().use { it.copyTo(out) } } }
    }

    private class Counted(val file: PlainFile) : PlainFile by file {
        var read = 0L
        override fun readAt(position: Long, into: ByteArray, offset: Int, length: Int) = file.readAt(position, into, offset, length).also { read += it }
    }

    /** The cuts found with few reads, which are those that reading the whole file finds. */
    private fun cuts(file: File, reads: Long = file.length()): List<Long>? = runBlocking {
        Counted(assertNotNull(openPlainFile(file.path))).use { counted ->
            assertTrue(file.length() > 9 shl 20, "${file.name} has only ${file.length()} bytes")
            val found = findJoins(counted)
            assertTrue(counted.read < reads, "${file.name}: ${counted.read} of ${file.length()} bytes read")
            openPlainFile(file.path)!!.use { assertEquals(findJoins(it, wholeBytes = Int.MAX_VALUE), found, file.name) }
            found
        }
    }

    /** The Vorbis encoder of the ffmpeg here. Homebrew's has only the built-in one. */
    private val vorbis: Array<String> by lazy {
        val encoders = ProcessBuilder("ffmpeg", "-hide_banner", "-encoders").redirectErrorStream(true).start().inputStream.bufferedReader().readText()
        if (" libvorbis " in encoders) arrayOf("-c:a", "libvorbis") else arrayOf("-c:a", "vorbis", "-strict", "-2")
    }

    private val noise = arrayOf("-f", "lavfi", "-i", "nullsrc=s=320x240:r=25,geq=random(1)*255:128:128")
    private fun sound(seconds: Int) = arrayOf("-f", "lavfi", "-i", "anoisesrc=d=$seconds:r=48000:seed=$seconds", "-ac", "2")

    @Test
    fun aLargeTransportStreamIsCutWhereEachPartBegins() {
        fun part(name: String, seconds: Int, vararg more: String) = made(
            name, *noise, "-f", "lavfi", "-i", "sine=d=$seconds", "-t", "$seconds", "-c:v", "mpeg2video", "-q:v", "2", "-c:a", "mp2", *more,
        )
        val a = part("a.ts", 20)
        val b = part("b.ts", 9)
        for (whole in listOf(joined(a, b, a), joined(b, part("c.ts", 20, "-output_ts_offset", "500")))) {
            val found = assertNotNull(cuts(whole), whole.name)
            val expected = if (found.size == 3) listOf(0, a.length(), a.length() + b.length()) else listOf(0, b.length())
            // The first packet of a part names the station, and is not needed.
            found.zip(expected).forEach { (cut, at) -> assertTrue(cut - at in 0..564, "$found and not $expected") }
        }
        assertNull(cuts(joined(a)))
    }

    @Test
    fun aLargeProgramStreamIsCutToo() {
        fun part(name: String, seconds: Int) = made(name, *noise, "-t", "$seconds", "-c:v", "mpeg2video", "-q:v", "2", "-maxrate", "20M", "-bufsize", "4M", "-f", "vob")
        val a = part("a.mpg", 14)
        val b = part("b.mpg", 9)
        assertEquals(listOf(0, b.length(), b.length() + a.length()), cuts(joined(b, a, b)))
        assertNull(cuts(joined(a)))
    }

    @Test
    fun largeSongsAreCutToo() {
        val a = made("a.flac", *sound(80))
        val b = made("b.flac", *sound(30))
        assertEquals(listOf(0, a.length(), a.length() * 2, a.length() * 2 + b.length()), cuts(joined(a, a, b, a), reads = 15L shl 20))
        assertNull(cuts(joined(a)))
        val c = made("a.ogg", *sound(300), *vorbis, "-q:a", "9")
        val d = made("b.ogg", *sound(90), *vorbis, "-q:a", "9")
        assertEquals(listOf(0, c.length(), c.length() + d.length()), cuts(joined(c, d, c)))
        assertNull(cuts(joined(c)))
    }

    /** Silence takes a thousandth of the bytes that noise takes. */
    @Test
    fun aRecordingWithLoudAndSilentStretchesIsNotCut() {
        val filter = "volume='if(lt(mod(t,60),30),1,0)':eval=frame"
        assertNull(cuts(made("uneven.flac", *sound(180), "-af", filter)))
        val still = arrayOf("-f", "lavfi", "-i", "nullsrc=s=320x240:r=25,geq='if(lt(mod(T,40),10),random(1)*255,16)':128:128")
        assertNull(cuts(made("uneven.ts", *still, "-t", "120", "-c:v", "mpeg2video", "-q:v", "2")))
        assertNull(cuts(made("uneven.mpg", *still, "-t", "120", "-c:v", "mpeg2video", "-q:v", "2", "-maxrate", "20M", "-bufsize", "4M", "-f", "vob")))
    }

    @Test
    fun aFileWithSeveralProgramsIsNotCut() {
        val file = made(
            "programs.ts", *noise, *noise, "-t", "14", "-map", "0:v", "-map", "1:v", "-c:v", "mpeg2video", "-q:v", "2",
            "-program", "title=one:st=0", "-program", "title=two:st=1",
        )
        assertNull(cuts(joined(file, file)))
    }
}
