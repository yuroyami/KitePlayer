package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A film goes on through a change of the player's configuration (#1246). */
class ReconfigureTest {

    private val marker = Marker(20.seconds, "ad")

    private suspend fun TestScope.playing(script: MediaScript = MediaScript(durationUs = 60_000_000)): CoreHarness {
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.openQueue(listOf(MediaItem("scripted://one"), MediaItem("scripted://two")), startIndex = 0)
        harness.core.setVolume(0.5f)
        harness.core.setMarkers(listOf(marker))
        harness.core.play()
        harness.run(3.seconds)
        return harness
    }

    private fun CoreHarness.keepsWhatPlays() {
        val snapshot = core.snapshots.value
        assertEquals(PlaybackStatus.Playing, snapshot.status)
        assertTrue(core.position() in 2.9.seconds..4.seconds, "at ${core.position()}")
        assertEquals(listOf("scripted://one", "scripted://two"), snapshot.queue.map { it.uri })
        assertEquals(0.5f, snapshot.volume)
        assertEquals(listOf(marker), snapshot.markers)
    }

    @Test
    fun aSettingTheItemWasBuiltWithOpensItAgainAtItsPosition() = runTest {
        val harness = playing()
        val opens = harness.backend.sessions.size
        harness.core.reconfigure {
            decoderTuning = DecoderTuning(lowDelayDecode = true)
            audio { upmix = UpmixMode.Surround }
        }
        assertEquals(opens + 1, harness.backend.sessions.size, "one open for both settings")
        assertTrue(harness.backend.openContexts.last().decoderTuning.lowDelayDecode)
        harness.run(500.milliseconds)
        harness.keepsWhatPlays()
        harness.close()
    }

    @Test
    fun aSettingWithASetterChangesAtOnceWithNoNewOpen() = runTest {
        val harness = playing()
        val opens = harness.backend.sessions.size
        harness.core.reconfigure {
            renderQuality = RenderQuality.Standard
            maxVideoHeight = 480
            progressInterval = 50.milliseconds
            queue { crossfade = 2.seconds }
            network { offline = true }
            audio { preferredLanguages = listOf("jpn") }
        }
        assertEquals(opens, harness.backend.sessions.size)
        assertEquals(RenderQuality.Standard, harness.core.snapshots.value.renderQuality)
        assertEquals(480, harness.core.variantLimits.maxVideoHeight)
        harness.run(500.milliseconds)
        harness.keepsWhatPlays()
        harness.close()
    }

    @Test
    fun theDolbyCompressionReachesTheDecoderThatPlays() = runTest {
        val harness = playing()
        val opens = harness.backend.sessions.size
        val decoder = harness.backend.sessions.last().audioDecoderInstances.single()
        harness.core.reconfigure { audio { dolbyCompression = 0.5f } }
        harness.core.post(io.github.yuroyami.kiteplayer.internal.CoreCommand.SetNightMode(true, kotlinx.coroutines.CompletableDeferred()))
        harness.run(500.milliseconds)
        assertEquals(opens, harness.backend.sessions.size)
        assertEquals(listOf(1f to false, 0.5f to true), decoder.dynamicRanges)
        harness.keepsWhatPlays()
        harness.close()
    }

    /** The block starts from what the setters left, so a change of one field does not take the others back. */
    @Test
    fun theBlockStartsFromTheSettingsInForce() = runTest {
        val harness = playing()
        harness.core.setVariantLimits(null, 720)
        harness.core.reconfigure { audio { equalizer = EqualizerSettings(List(10) { 1f }) } }
        var seen: PlayerConfig? = null
        harness.core.reconfigure { seen = build() }
        assertEquals(720, seen?.maxVideoHeight)
        assertEquals(1f, seen?.audio?.equalizer?.gainsDb?.first())
        harness.close()
    }

    @Test
    fun aBackendAndABadValueAreRefusedAndChangeNothing() = runTest {
        val harness = playing()
        val opens = harness.backend.sessions.size
        val refused = assertFailsWith<UnsupportedOperationException> {
            harness.core.reconfigure {
                backends = Backends(output = harness.output)
                maxVideoHeight = 480
            }
        }
        assertTrue("backends.output" in refused.message.orEmpty(), refused.message)
        assertFailsWith<IllegalArgumentException> {
            harness.core.reconfigure {
                maxVideoHeight = 480
                progressInterval = 0.seconds
            }
        }
        assertEquals(null, harness.core.variantLimits.maxVideoHeight)
        assertEquals(opens, harness.backend.sessions.size)
        harness.keepsWhatPlays()
        harness.close()
    }

    @Test
    fun aSourceThatCannotSeekKeepsItsSettings() = runTest {
        val harness = playing(MediaScript(durationUs = 60_000_000, seekable = false))
        assertFailsWith<UnsupportedOperationException> { harness.core.reconfigure { hardwareDecode = HwdecPolicy.Off } }
        harness.core.reconfigure { renderQuality = RenderQuality.Standard }
        harness.keepsWhatPlays()
        harness.close()
    }

    @Test
    fun aPlayerWithNothingOpenTakesTheSettingsForItsNextItem() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 5_000_000))
        harness.attachRenderer()
        harness.core.reconfigure { decoderTuning = DecoderTuning(lowDelayDecode = true) }
        harness.core.open(MediaItem("scripted://media"))
        assertTrue(harness.backend.openContexts.single().decoderTuning.lowDelayDecode)
        harness.close()
    }
}
