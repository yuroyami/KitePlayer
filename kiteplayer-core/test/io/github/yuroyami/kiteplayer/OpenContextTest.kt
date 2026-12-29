@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.ItemKeys
import io.github.yuroyami.kiteplayer.spi.currentItemKeys
import io.github.yuroyami.kiteplayer.spi.OpenContext
import io.github.yuroyami.kiteplayer.spi.itemKeysOf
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
        network = NetworkConfig(segmentStore = store, proxy = proxy, retryOpenFor = 9.seconds),
        decoderTuning = DecoderTuning(lowDelayDecode = true),
        // With an order the engine chooses the codec, and hands the backend a choice of the first variant.
        videoCodecOrder = emptyList(),
    )

    private val expected = OpenContext(
        stallTimeout = 7.seconds, proxy = proxy, segmentStore = store, decoderTuning = DecoderTuning(lowDelayDecode = true),
        retryOpenFor = 9.seconds,
    )

    @Test
    fun theBackendGetsThePlayersSettingsForTheItemAndEachAudioInput() = runTest {
        val harness = CoreHarness(this, config = config)
        harness.backend.scriptFor = { opened ->
            if (opened.uri == "scripted://media/dub.m4a") MediaScript(hasVideo = false, audioMarker = 0.5f) else null
        }
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", externalAudio = listOf(AudioSource("scripted://media/dub.m4a"))))
        assertEquals(listOf(expected, expected.copy(playsRuns = false)), harness.backend.openContexts)
        harness.close()
    }

    @Test
    fun inspectAndAnAudioScanPassTheSettingsToo() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 2_000_000, hasVideo = false), config = config)
        harness.core.inspect(MediaItem("scripted://media"))
        harness.core.scanAudio(MediaItem("scripted://media"), null, null) { _, _, _, _ -> }
        assertEquals(listOf(expected.copy(readsPackets = false), expected), harness.backend.openContexts)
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

    /** A resolver of the player's own modules needs the keys to know what a protected manifest offers (#1514). */
    @Test
    fun aConfiguredResolverThatTakesKeysGetsThem() = runTest {
        val asked = mutableListOf<ItemKeys?>()
        val resolver = object : MediaIoResolver {
            override suspend fun resolve(uri: String): MediaIo? = null.also { asked += currentItemKeys() }
        }
        // An app that signs its requests wraps the resolver. Both its headers and the keys arrive.
        val sent = mutableListOf<Map<String, String>>()
        val signed = object : MediaIoResolver by resolver {
            override suspend fun resolve(uri: String, headers: Map<String, String>): MediaIo? {
                sent += headers
                return resolver.resolve(uri, headers)
            }
        }
        val drm = DrmConfig(mapOf("9eb4050d-e44b-4802-932e-27d75083e266" to "166634c675823c235a4a9446fad52e4d"))
        for (given in listOf(drm, null)) {
            val harness = CoreHarness(this, config = PlayerConfig(network = NetworkConfig(ioResolver = signed)))
            harness.attachRenderer()
            harness.core.open(MediaItem("scripted://media", drm = given))
            harness.close()
        }
        assertEquals(listOf(itemKeysOf(drm), null), asked)
        assertEquals(2, sent.size, "the app's own resolver was passed over")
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
        assertEquals(listOf(direct, direct.copy(readsPackets = false)), harness.backend.openContexts)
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

    private val keyId = "9eb4050de44b4802932e27d75083e266"
    private val drm = DrmConfig(keys = mapOf("9EB4050D-E44B-4802-932E-27D75083E266" to "166634C675823C235A4A9446FAD52E4D"))

    @Test
    fun everyOpenOfAnItemGetsItsKeys() = runTest {
        val harness = CoreHarness(this, config = config)
        harness.backend.scriptFor = { opened ->
            if (opened.uri == "scripted://media/dub.m4a") MediaScript(hasVideo = false, audioMarker = 0.5f) else null
        }
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", externalAudio = listOf(AudioSource("scripted://media/dub.m4a")), drm = drm))
        harness.core.inspect(MediaItem("scripted://media", drm = drm))
        harness.core.scanAudio(MediaItem("scripted://media", drm = drm), null, null) { _, _, _, _ -> }
        val keyed = expected.copy(itemKeys = itemKeysOf(drm))
        // The sound file beside the item is a medium of its own, and the item's keys are not for it.
        assertEquals(listOf(keyed, expected.copy(playsRuns = false), keyed.copy(readsPackets = false), keyed), harness.backend.openContexts)
        harness.close()
    }

    @Test
    fun theKeysAnswerInOneSpellingAndOnlyForTheIdsAskedFor() = runTest {
        val keys = checkNotNull(itemKeysOf(drm))
        assertEquals(mapOf(keyId to "166634c675823c235a4a9446fad52e4d"), keys.known)
        assertEquals(keys.known, keys.keysFor(listOf(keyId, "0".repeat(32))))
        assertEquals(emptyMap(), keys.keysFor(listOf("0".repeat(32))))
        assertEquals(null, itemKeysOf(null))
        assertEquals(null, itemKeysOf(DrmConfig()))
    }

    @Test
    fun noTextOfTheSettingsHoldsAKey() {
        val text = expected.copy(itemKeys = itemKeysOf(drm)).toString()
        assertFalse("166634c6" in text.lowercase() || "9eb4050d" in text.lowercase(), text)
        assertEquals(true, "ItemKeys(1)" in text, text)
    }
}
