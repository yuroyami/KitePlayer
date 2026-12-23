package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioEncoding
import io.github.yuroyami.kiteplayer.AudioOutputMode
import io.github.yuroyami.kiteplayer.PassthroughConfig
import io.github.yuroyami.kiteplayer.spi.EncodedAudioFormat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The passthrough plan (#180): which codec and profile pass as which format, the fallback chain
 * when the output refuses, and the speed rule; and the decoded frames each encoded unit carries,
 * read from its bitstream. The header bytes are the first bytes of files FFmpeg 6.1 made, and
 * the frame counts are what `ffprobe -show_frames` reports for them.
 */
class PassthroughPlanTest {

    private fun plan(
        codec: String,
        profile: Int? = null,
        takes: Set<AudioEncoding> = AudioEncoding.entries.toSet(),
        mode: AudioOutputMode = AudioOutputMode.Passthrough,
        config: PassthroughConfig = PassthroughConfig.Everything,
        speed: Double = 1.0,
    ): PassthroughPlan = planPassthrough(mode, config, speed, codec, profile, 48_000, 6) { it.encoding in takes }

    @Test
    fun eachCodecAndProfileMapsToItsEncoding() {
        assertEquals(AudioEncoding.Ac3, encodingOf("ac3", null))
        assertEquals(AudioEncoding.EAc3, encodingOf("eac3", null))
        assertEquals(AudioEncoding.EAc3Joc, encodingOf("eac3", 30))
        assertEquals(AudioEncoding.Dts, encodingOf("dts", null))
        assertEquals(AudioEncoding.Dts, encodingOf("dts", 20))
        assertEquals(AudioEncoding.Dts, encodingOf("dts", 30))
        assertEquals(AudioEncoding.Dts, encodingOf("dts", 40))
        for (hd in listOf(50, 60, 61, 62)) assertEquals(AudioEncoding.DtsHd, encodingOf("dts", hd), "profile $hd")
        assertNull(encodingOf("dts", 70), "DTS Express is decoded")
        assertEquals(AudioEncoding.DolbyTrueHd, encodingOf("truehd", null))
        for (other in listOf("aac", "opus", "flac", "mlp", "pcm_s16le")) assertNull(encodingOf(other, null), other)
    }

    @Test
    fun aFormatTheOutputTakesPasses() {
        val pass = plan("eac3", 30) as PassthroughPlan.Pass
        assertEquals(EncodedAudioFormat(AudioEncoding.EAc3Joc, 48_000, 6, "eac3"), pass.format)
        assertEquals(false, pass.coreOnly)
    }

    @Test
    fun anotherModeOrAnUnlistedFormatOrAnotherSpeedDecodes() {
        assertEquals(PassthroughPlan.Decode(null), plan("ac3", mode = AudioOutputMode.Pcm))
        assertEquals(PassthroughPlan.Decode(null), plan("ac3", mode = AudioOutputMode.BitPerfect))
        assertTrue((plan("aac") as PassthroughPlan.Decode).reason!!.contains("aac"))
        val unlisted = plan("ac3", config = PassthroughConfig(setOf(AudioEncoding.Dts)))
        assertTrue((unlisted as PassthroughPlan.Decode).reason!!.contains("Ac3"))
        val fast = plan("ac3", speed = 1.25)
        assertTrue((fast as PassthroughPlan.Decode).reason!!.contains("speed"))
        assertTrue(plan("ac3", config = PassthroughConfig.Off) is PassthroughPlan.Decode)
    }

    @Test
    fun dtsHdFallsBackToItsCoreWhenAllowed() {
        val core = plan("dts", 60, takes = setOf(AudioEncoding.Dts)) as PassthroughPlan.Pass
        assertEquals(AudioEncoding.Dts, core.format.encoding)
        assertEquals(true, core.coreOnly)
        val refused = plan("dts", 60, takes = setOf(AudioEncoding.Dts), config = PassthroughConfig(dtsCoreFallback = false))
        assertTrue(refused is PassthroughPlan.Decode)
    }

    /** A core has at most six channels at 48 kHz, so that is what the receiver is asked for (#1169). */
    @Test
    fun aDtsCoreIsOfferedInTheFormACoreCanHave() {
        val coreOnly: (EncodedAudioFormat) -> Boolean =
            { it.encoding == AudioEncoding.Dts && it.sampleRate <= 48_000 && it.channels <= 6 }
        for ((rate, channels, core) in listOf(
            Triple(48_000, 8, 48_000), Triple(96_000, 6, 48_000), Triple(192_000, 8, 48_000),
            Triple(88_200, 2, 44_100), Triple(176_400, 8, 44_100), Triple(44_100, 6, 44_100),
        )) {
            val plan = planPassthrough(
                AudioOutputMode.Passthrough, PassthroughConfig.Everything, 1.0, "dts", 60, rate, channels, supports = coreOnly,
            )
            assertEquals(
                PassthroughPlan.Pass(EncodedAudioFormat(AudioEncoding.Dts, core, minOf(channels, 6), "dts"), coreOnly = true),
                plan, "$rate Hz in $channels channels",
            )
        }
    }

    @Test
    fun atmosFallsBackToPlainEAc3WithTheSameBytes() {
        val plain = plan("eac3", 30, takes = setOf(AudioEncoding.EAc3)) as PassthroughPlan.Pass
        assertEquals(AudioEncoding.EAc3, plain.format.encoding)
        assertEquals(false, plain.coreOnly)
    }

    @Test
    fun aFormatTheOutputRefusesDecodesAndSaysWhich() {
        val refused = plan("truehd", takes = setOf(AudioEncoding.Ac3)) as PassthroughPlan.Decode
        assertTrue(refused.reason!!.contains("DolbyTrueHd"), refused.reason)
    }

    // Frames per unit.

    private fun hex(s: String) = s.split(" ").filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun anAc3UnitCarries1536Frames() {
        val unit = hex("0b 77 b5 0b 1e 40 eb f8 40 3e ff 99 ff 08 41 fc")
        assertEquals(1536, encodedFrames(AudioEncoding.Ac3, unit, 0, unit.size, 48_000))
    }

    @Test
    fun anEAc3UnitCarries256FramesForEachBlock() {
        val six = hex("0b 77 03 7f 3f 87 c0 00")
        assertEquals(1536, encodedFrames(AudioEncoding.EAc3, six, 0, six.size, 48_000))
        // numblkscod 0, 1 and 2 are one, two and three blocks.
        for ((code, blocks) in listOf(0 to 1, 1 to 2, 2 to 3)) {
            val unit = six.copyOf().also { it[4] = ((0x00 shl 6) or (code shl 4) or 0x0F).toByte() }
            assertEquals(256 * blocks, encodedFrames(AudioEncoding.EAc3Joc, unit, 0, unit.size, 48_000), "code $code")
        }
        // fscod 3 is a reduced rate, which always has six blocks.
        val reduced = six.copyOf().also { it[4] = 0xC5.toByte() }
        assertEquals(1536, encodedFrames(AudioEncoding.EAc3, reduced, 0, reduced.size, 24_000))
    }

    @Test
    fun anEAc3UnitWithADependentSubstreamCountsTheIndependentOneOnly() {
        // Two frames of six bytes each (frmsiz 2, three words), both of six blocks: an independent
        // one, then a dependent one (strmtyp 1) that carries the same time again.
        val independent = hex("0b 77 00 02 3f 00")
        val dependent = hex("0b 77 40 02 3f 00")
        val unit = byteArrayOf(*independent, *dependent)
        assertEquals(1536, encodedFrames(AudioEncoding.EAc3, unit, 0, unit.size, 48_000))
    }

    /** DTS-HD decodes above the rate of its core, and its frames are counted there (#1169). */
    @Test
    fun aDtsHdUnitCountsItsFramesAtTheDecodedRate() {
        val header = hex("7f fe 80 01 fc 3c 75 b2 76 c0 05 38 00 09 ef 7b")
        for ((rate, frames) in listOf(48_000 to 512, 96_000 to 1024, 192_000 to 2048)) {
            assertEquals(frames, encodedFrames(AudioEncoding.DtsHd, header, 0, header.size, rate), "$rate Hz")
        }
    }

    @Test
    fun aDtsUnitCarries32FramesForEachBlock() {
        val unit = hex("7f fe 80 01 fc 3c 75 b2 76 c0 05 38 00 09 ef 7b")
        assertEquals(512, encodedFrames(AudioEncoding.Dts, unit, 0, unit.size, 48_000))
        assertEquals(1884, dtsCoreSize(unit, 0, unit.size))
    }

    @Test
    fun aTrueHdUnitCarriesFramesByItsRate() {
        val unit = hex("a0 3a ff d8 f8 72 6f ba 00 50 a0 01 b7 52 00 00")
        assertEquals(40, encodedFrames(AudioEncoding.DolbyTrueHd, unit, 0, unit.size, 48_000))
        assertEquals(40, encodedFrames(AudioEncoding.DolbyTrueHd, unit, 0, unit.size, 44_100))
        assertEquals(80, encodedFrames(AudioEncoding.DolbyTrueHd, unit, 0, unit.size, 96_000))
        assertEquals(160, encodedFrames(AudioEncoding.DolbyTrueHd, unit, 0, unit.size, 192_000))
    }

    @Test
    fun aUnitWithNoSyncWordCarriesNothingKnown() {
        val junk = ByteArray(16) { 0x55 }
        for (encoding in listOf(AudioEncoding.Ac3, AudioEncoding.EAc3, AudioEncoding.Dts, AudioEncoding.DtsHd)) {
            assertNull(encodedFrames(encoding, junk, 0, junk.size, 48_000), "$encoding")
        }
    }

    @Test
    fun theDtsCoreIsCutFromAnHdFrameAtItsOwnSize() {
        val core = hex("7f fe 80 01 fc 3c 75 b2 76 c0 05 38 00 09 ef 7b").copyOf(1884)
        val extension = byteArrayOf(0x64, 0x58, 0x20, 0x25, 1, 2, 3, 4)
        val hd = core + extension
        val cut = dtsCore(hd, 0, hd.size)
        assertContentEquals(core, cut)
        // A frame in another form (little-endian or 14-bit) has no core this can cut.
        val littleEndian = hex("fe 7f 01 80 3c fc b2 75")
        assertNull(dtsCore(littleEndian, 0, littleEndian.size))
    }
}
