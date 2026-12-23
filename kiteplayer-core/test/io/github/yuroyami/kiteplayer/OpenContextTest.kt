package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The player's settings reach the backend at every open, the open of an external audio input
 * included, and a proxy that an item cannot go through fails the item before anything opens (#1005).
 */
class OpenContextTest {

    private val proxy = NetworkProxy("http://proxy.test:3128", username = "ana", password = "s3cret")

    private val store = object : SegmentStore {
        override val namespace: String = ""
        override val privateToOneAccount: Boolean = false
        override val sizeBytes: Long = 0
        override fun open(name: String): SegmentStoreEntry = error("unused")
        override fun remove(name: String) = Unit
        override fun clear() = Unit
        override fun close() = Unit
    }

    private val config = PlayerConfig(
        buffer = BufferPolicy(stallTimeout = 7.seconds),
        network = NetworkConfig(segmentStore = store, proxy = proxy),
        decoderTuning = DecoderTuning(lowDelayDecode = true),
    )

    private val expected = OpenContext(
        stallTimeout = 7.seconds, proxy = proxy, segmentStore = store, decoderTuning = DecoderTuning(lowDelayDecode = true),
    )

    @Test
    fun theBackendGetsThePlayersSettingsForTheItemAndEachAudioInput() = runTest {
        val harness = CoreHarness(this, config = config)
        harness.backend.scriptFor = { opened ->
            if (opened.uri == "scripted://media/dub.m4a") MediaScript(hasVideo = false, audioMarker = 0.5f) else null
        }
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", externalAudio = listOf(AudioSource("scripted://media/dub.m4a"))))
        assertEquals(listOf(expected, expected), harness.backend.openContexts)
        harness.close()
    }

    @Test
    fun inspectAndAnAudioScanPassTheSettingsToo() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 2_000_000, hasVideo = false), config = config)
        harness.core.inspect(MediaItem("scripted://media"))
        harness.core.scanAudio(MediaItem("scripted://media"), null, null) { _, _, _, _ -> }
        assertEquals(listOf(expected, expected), harness.backend.openContexts)
        harness.close()
    }

    @Test
    fun withAProxyAnItemTheProxyCannotCarryFailsBeforeTheBackendOpens() = runTest {
        for (uri in listOf("rtsp://camera.test/stream", "srt://sender.test:9000", "udp://239.0.0.1:1234")) {
            val harness = CoreHarness(this, config = config)
            harness.attachRenderer()
            val failure = assertFailsWith<PlaybackException> { harness.core.open(MediaItem(uri)) }
            assertIs<PlaybackError.ConfigurationInvalid>(failure.error, "$uri failed with ${failure.error}")
            assertEquals(0, harness.backend.openCalls, "the backend was asked to open $uri")
            harness.close()
        }
    }

    @Test
    fun withAProxyALocalFilePlays() = runTest {
        val harness = CoreHarness(this, config = config)
        harness.attachRenderer()
        harness.core.open(MediaItem("/media/film.mkv"))
        assertEquals(1, harness.backend.openCalls)
        assertEquals(listOf(expected), harness.backend.openContexts)
        harness.close()
    }

    /** In a browser the proxy changes nothing, and the player says so once (#703). */
    @Test
    fun inABrowserTheProxyIsLeftOutAndToldOnce() = runTest {
        val harness = CoreHarness(this, config = config, browserOwnsSockets = true)
        harness.attachRenderer()
        harness.core.open(MediaItem("rtsp://camera.test/stream"))
        harness.core.inspect(MediaItem("scripted://media"))
        val direct = expected.copy(proxy = null)
        assertEquals(listOf(direct, direct), harness.backend.openContexts)
        val told = harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.ProxyIgnored>()
        assertEquals(1, told.size, "told $told")
        harness.close()
    }

    @Test
    fun noTextOfTheSettingsHoldsTheProxyPassword() {
        listOf(proxy.toString(), expected.toString(), config.network.toString(), config.toString()).forEach { text ->
            assertFalse("s3cret" in text, text)
        }
        assertEquals("NetworkProxy(host=proxy.test, port=3128)", proxy.toString())
    }
}
