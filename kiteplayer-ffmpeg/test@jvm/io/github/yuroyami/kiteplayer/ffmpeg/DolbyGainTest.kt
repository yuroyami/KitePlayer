@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.from
import io.github.yuroyami.kiteplayer.ofBytes
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The gains that Dolby Digital carries for each block and for late hours (#1820). */
class DolbyGainTest {

    private val tone = read("dolby-tone-ac3.mkv")
    private val toneE = read("dolby-tone-eac3.mkv")

    private fun read(name: String): ByteArray =
        listOfNotNull(System.getenv("KITEPLAYER_TESTMEDIA")?.let(::File), File("testmedia"), File("../testmedia"))
            .map { File(it, name) }.first { it.isFile }.readBytes()

    /**
     * [file] with a gain word in each frame, at the flag bit [at] that says whether one follows. What comes
     * after moves by eight bits, into the padding that the encoder left at the end.
     */
    private fun withWord(file: ByteArray, at: Int, word: Int): ByteArray {
        val out = file.copyOf()
        for (start in frames(file)) {
            val bits = file.slice(start until start + FRAME).flatMap { byte -> (7 downTo 0).map { byte.toInt() shr it and 1 } }
            assertEquals(0, bits[at], "a word is there already")
            val moved = bits.take(at) + 1 + (7 downTo 0).map { word shr it and 1 } + bits.subList(at + 1, bits.size - 8)
            moved.chunked(8).forEachIndexed { i, byte -> out[start + i] = byte.fold(0) { value, bit -> value * 2 + bit }.toByte() }
        }
        return out
    }

    /** Where the frames of [file] start. */
    private fun frames(file: ByteArray): List<Int> {
        val found = ArrayList<Int>()
        var at = 0
        while (at + FRAME <= file.size) {
            if (file[at] == 0x0B.toByte() && file[at + 1] == 0x77.toByte()) {
                found += at
                at += FRAME
            } else {
                at++
            }
        }
        assertEquals(94, found.size)
        return found
    }

    private class Heard(val samples: FloatArray, val narrowed: List<Boolean>) {
        /** The level of the second half, in decibels. */
        val db: Double get() {
            val half = samples.drop(samples.size / 2)
            return 20 * log10(sqrt(half.sumOf { it.toDouble() * it } / half.size))
        }
    }

    /** What [file] sounds like when [changes] tells the decoder something before the packet of each key. */
    private fun decode(file: ByteArray, name: String = "tone.mkv", vararg changes: Pair<Int, Pair<Float, Boolean>>): Heard = runBlocking {
        val source = openSource(MediaItem.from(MediaIo.ofBytes(file), label = name))
        val samples = ArrayList<Float>()
        val narrowed = ArrayList<Boolean>()
        try {
            val stream = source.streams.first()
            source.selectStreams(setOf(stream.index))
            val decoder = source.newAudioDecoder(stream)
            suspend fun take() {
                while (true) {
                    val buffer = decoder.receive() ?: break
                    val values = FloatArray(buffer.frameCount * buffer.format.channels)
                    buffer.copyInterleaved(values)
                    samples += values.asList()
                    narrowed += buffer.isNightCompressed
                    buffer.close()
                }
            }
            var count = 0
            while (true) {
                val packet = source.readPacket() ?: break
                changes.toMap()[count++]?.let { (strength, night) -> decoder.setDynamicRange(strength, night) }
                while (!decoder.send(packet)) take()
                packet.close()
                take()
            }
            decoder.send(null)
            take()
            assertTrue(decoder.isDrained)
            assertEquals(0, decoder.damagedInputs)
            decoder.close()
        } finally {
            source.close()
        }
        Heard(samples.toFloatArray(), narrowed)
    }

    @Test
    fun theStrengthScalesTheGainOfEachBlockInDecibels() {
        val none = decode(tone).db
        for ((word, gain) in listOf(MINUS_12_DB to -12.04, PLUS_6_DB to 6.02)) {
            val file = withWord(tone, AC3_BLOCK_GAIN, word)
            for (strength in listOf(0f, 0.5f, 1f)) {
                assertEquals(none + strength * gain, decode(file, changes = arrayOf(0 to (strength to false))).db, 0.1, "$gain dB at $strength")
            }
            assertEquals(none + gain, decode(file).db, 0.1, "a player that asks for nothing")
        }
    }

    @Test
    fun aChangeOnThePlayingSoundLeavesNoGapAndNoClick() {
        val whole = decode(tone)
        val changed = decode(tone, changes = arrayOf(40 to (0f to false), 60 to (0.5f to false), 80 to (1f to true)))
        assertEquals(whole.samples.size, changed.samples.size)
        val most = whole.samples.indices.maxOf { abs(whole.samples[it] - changed.samples[it]) }
        // The decoder rounds a little differently on arm64. A click is a hundred times this.
        assertTrue(most < 2e-4f, "the sound moved by $most")
        val loud = decode(withWord(tone, AC3_BLOCK_GAIN, MINUS_12_DB), changes = arrayOf(30 to (0f to false)))
        assertEquals(decode(tone).db, loud.db, 0.1, "after the change")
    }

    @Test
    fun theNightTakesTheLateGainAndNeverBoth() {
        val none = decode(tone).db
        val night = 0 to (1f to true)
        val late = withWord(tone, AC3_LATE_GAIN, LATE_MINUS_18_DB)
        assertEquals(none, decode(late).db, 0.1, "by day the late gain does nothing")
        assertFalse(decode(late).narrowed.any { it })

        // The gain of the blocks goes in behind the word of the late gain.
        val both = withWord(withWord(tone, AC3_BLOCK_GAIN, MINUS_12_DB), AC3_LATE_GAIN, LATE_MINUS_18_DB)
        for (file in listOf(late, both)) {
            val heard = decode(file, changes = arrayOf(night))
            assertEquals(none - 18.06, heard.db, 0.1)
            assertTrue(heard.narrowed.all { it }, "the player's own night mode stays out of it")
        }

        for (word in listOf(null, 0)) {
            val plain = withWord(tone, AC3_BLOCK_GAIN, MINUS_12_DB).let { if (word == null) it else withWord(it, AC3_LATE_GAIN, word) }
            val heard = decode(plain, changes = arrayOf(night))
            assertEquals(none, heard.db, 0.1, "the gain of the blocks and the player's night mode would add up")
            assertFalse(heard.narrowed.any { it }, "the player's own night mode has to do it")
        }
    }

    @Test
    fun theLateGainOfTheNewerFormatIsTakenToo() {
        val late = withWord(toneE, EAC3_LATE_GAIN, LATE_MINUS_18_DB)
        val heard = decode(late, changes = arrayOf(0 to (1f to true)))
        assertEquals(decode(toneE).db - 18.06, heard.db, 0.1)
        assertTrue(heard.narrowed.all { it }, "the player's own night mode stays out of it")
        assertEquals(LATE_MINUS_18_DB, lateGainWord(late.copyOfRange(frames(late)[0], late.size)))
        assertNull(lateGainWord(toneE.copyOfRange(frames(toneE)[0], toneE.size)))
        assertNull(lateGainWord(tone.copyOfRange(frames(tone)[0], tone.size)))
        assertNull(lateGainWord(ByteArray(16)))
        assertNull(lateGainWord(byteArrayOf(0x0B, 0x77)))
    }

    private companion object {
        /** Bytes of one frame at 192 kbit/s and 48 kHz. */
        const val FRAME = 768

        /** The flag bits of a stereo frame as FFmpeg writes it. */
        const val AC3_LATE_GAIN = 59
        const val AC3_BLOCK_GAIN = 71
        const val EAC3_LATE_GAIN = 50

        const val MINUS_12_DB = 0b110_00000
        const val PLUS_6_DB = 0b001_00000
        const val LATE_MINUS_18_DB = 0b1101_0000
    }
}
