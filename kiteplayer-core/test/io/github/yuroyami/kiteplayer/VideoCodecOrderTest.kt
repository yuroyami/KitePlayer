package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/** The codec of a stream follows what the device decodes in hardware (#1695). */
class VideoCodecOrderTest {

    private val names = listOf("avc1.640028,mp4a.40.2" to 10, "hvc1.1.6.L120.B0,mp4a.40.2" to 6, "av01.0.08M.08,mp4a.40.2" to 4)
    private val sizes = listOf(3840 to 2160, 1920 to 1080, 640 to 360)

    /** Three sizes in three codecs: 0 to 2 are H.264, 3 to 5 HEVC and 6 to 8 AV1, each from 2160 down to 360. */
    private val ladder = names.flatMapIndexed { codec, (name, cost) ->
        sizes.mapIndexed { size, (width, height) ->
            StreamVariant(codec * 3 + size, bitrate = cost * 200_000L * listOf(10, 4, 1)[size], width = width, height = height, codecs = name)
        }
    }

    private suspend fun TestScope.film(
        config: PlayerConfig = PlayerConfig(), variants: List<StreamVariant> = ladder, script: MediaScript? = null,
        demux: DemuxPolicy = DemuxPolicy(), chip: (String, Int?) -> Boolean?,
    ): CoreHarness {
        val stream = script ?: MediaScript(durationUs = 240_000_000, variants = variants, variantsMovedInPlace = variants.indices.toSet())
        val harness = CoreHarness(this, script = stream, config = config)
        harness.backend.chip = chip
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", demux = demux, io = if (script == null) null else ({ LinkIo(stream, harness.clock) })))
        return harness
    }

    private val CoreHarness.plays get() = core.snapshots.value.tracks.selectedVariant

    private suspend fun TestScope.startsOn(
        config: PlayerConfig = PlayerConfig(), variants: List<StreamVariant> = ladder, demux: DemuxPolicy = DemuxPolicy(), chip: (String, Int?) -> Boolean?,
    ): Int? = film(config, variants, demux = demux, chip = chip).let { harness -> harness.plays.also { harness.close() } }

    private fun decodes(vararg codecs: String): (String, Int?) -> Boolean? = { codec, _ -> codecs.any { codec.startsWith(it) } }

    @Test
    fun theNewestCodecWithAChipPlays() = runTest {
        assertEquals(6, startsOn(chip = decodes("avc", "hvc", "av01")))
        assertEquals(3, startsOn(chip = decodes("avc", "hvc")))
        assertEquals(0, startsOn(chip = decodes("avc")))
        assertEquals(6, startsOn(chip = decodes("av01")))
    }

    @Test
    fun withNoChipOrNoAnswerTheBitrateDecides() = runTest {
        assertEquals(0, startsOn(chip = decodes()))
        assertEquals(0, startsOn(chip = { _, _ -> null }))
        assertEquals(0, startsOn(chip = { _, _ -> error("the driver crashed") }))
    }

    @Test
    fun aSizeThatOnlyTheProcessorDecodesIsLeftForASmallerOne() = runTest {
        val only4kInAv1 = ladder.filter { it.index !in setOf(0, 3) }.mapIndexed { at, one -> StreamVariant(at, one.bitrate * if (one.height == 2160) 9 else 1, one.width, one.height, codecs = one.codecs) }
        val best = only4kInAv1.first { it.height == 2160 }.index
        assertEquals(1080, only4kInAv1[startsOn(variants = only4kInAv1, chip = decodes("avc", "hvc"))!!].height)
        assertEquals(best, startsOn(variants = only4kInAv1, chip = decodes("av01")))
        assertEquals(best, startsOn(variants = only4kInAv1, chip = decodes()), "nothing else is easier for the chip")
        assertEquals(best, startsOn(variants = only4kInAv1, demux = DemuxPolicy(variant = best), chip = decodes("avc", "hvc")), "the app asked for it")
    }

    @Test
    fun aChipThatStopsAtASizeCountsUpToIt() = runTest {
        assertEquals(0, startsOn(chip = { codec, height -> codec.startsWith("avc") || codec.startsWith("av01") && height!! <= 1080 }))
        assertEquals(7, startsOn(demux = DemuxPolicy(maxVideoHeight = 1080), chip = { codec, height -> codec.startsWith("avc") || codec.startsWith("av01") && height!! <= 1080 }))
    }

    @Test
    fun theOrderOfTheAppWins() = runTest {
        val all = decodes("avc", "hvc", "av01")
        assertEquals(3, startsOn(PlayerConfig(videoCodecOrder = listOf("hevc", "avc")), chip = all))
        assertEquals(0, startsOn(PlayerConfig(videoCodecOrder = listOf("h264")), chip = all))
        assertEquals(0, startsOn(PlayerConfig(videoCodecOrder = listOf("hevc", "avc")), chip = decodes("avc", "av01")))
        assertEquals(0, startsOn(PlayerConfig(videoCodecOrder = emptyList()), chip = decodes("av01")))
        assertEquals(0, startsOn(PlayerConfig(hardwareDecode = HwdecPolicy.Off), chip = decodes("av01")))
        assertFailsWith<IllegalArgumentException> { PlayerConfig(videoCodecOrder = listOf("theora")) }
    }

    @Test
    fun theScoresOfTheServiceAndDolbyVisionGoFirst() = runTest {
        val scored = ladder.map { StreamVariant(it.index, it.bitrate, it.width, it.height, codecs = it.codecs, score = if (it.index == 0) 9.0 else 1.0) }
        assertEquals(0, startsOn(variants = scored, chip = decodes("avc", "av01")))
        assertEquals(6, startsOn(variants = scored, chip = decodes("av01")))
        val dolby = ladder.map { StreamVariant(it.index, it.bitrate, it.width, it.height, codecs = it.codecs, supplementalCodecs = if (it.index == 0) "dvh1.08.07/db4h" else null) }
        assertEquals(0, startsOn(variants = dolby, chip = decodes("avc", "av01")))
    }

    @Test
    fun theDeviceIsAskedOnceForEachCodec() = runTest {
        val harness = film(chip = decodes("avc", "hvc", "av01"))
        assertEquals(3, harness.backend.chipQuestions.size, "${harness.backend.chipQuestions}")
        harness.core.stop()
        harness.core.open(MediaItem("scripted://media"))
        assertEquals(3, harness.backend.chipQuestions.size, "${harness.backend.chipQuestions}")
        harness.close()
    }

    @Test
    fun aStepUpStaysInTheCodec() = runTest {
        val script = MediaScript(durationUs = 240_000_000, variants = ladder, variantsMovedInPlace = ladder.indices.toSet(), linkBitsPerSecond = { 90_000_000 })
        val harness = film(script = script, demux = DemuxPolicy(maxBitrate = 1_300_000), chip = decodes("avc", "hvc"))
        assertEquals(5, harness.plays, "HEVC in 360 lines")
        harness.close()

        val free = CoreHarness(this, script = script)
        free.backend.chip = decodes("avc", "hvc")
        free.attachRenderer()
        free.core.open(MediaItem("https://films.test/a.m3u8", io = { LinkIo(script, free.clock) }))
        assertEquals(5, free.plays, "the start is low and in HEVC")
        free.core.play()
        val seen = mutableSetOf(free.plays)
        repeat(300) {
            free.run(0.1.seconds)
            seen += free.plays
        }
        assertEquals(3, free.plays)
        assertEquals(emptySet(), seen.filterNotNull().filter { it !in 3..5 }.toSet(), "it left HEVC: $seen")
        free.close()
    }

    @Test
    fun aStepDownStaysInTheCodec() = runTest {
        var link = 90_000_000L
        val script = MediaScript(durationUs = 240_000_000, variants = ladder, variantsMovedInPlace = ladder.indices.toSet(), linkBitsPerSecond = { link })
        val harness = film(PlayerConfig(startQuality = null), script = script, chip = decodes("avc", "hvc"))
        assertEquals(3, harness.plays)
        harness.core.play()
        harness.run(5.seconds)
        link = 6_000_000L
        val seen = mutableSetOf(harness.plays)
        repeat(900) {
            harness.run(0.1.seconds)
            seen += harness.plays
        }
        assertEquals(setOf<Int?>(3, 4), seen)
        harness.close()
    }
}
