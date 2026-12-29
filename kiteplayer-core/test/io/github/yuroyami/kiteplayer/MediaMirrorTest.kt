@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** An item with more than one address (#1743). */
class MediaMirrorTest {
    private val film = MediaItem(
        "https://a.test/film.mp4?token=1",
        headers = mapOf("Authorization" to "of a"),
        mirrors = listOf(MediaMirror("https://b.test/film.mp4", headers = mapOf("X" to "of b")), MediaMirror("https://c.test/film.webm")),
    )

    private val length = 60_000_000L

    private fun TestScope.harness(faults: FaultPlan = FaultPlan(), config: PlayerConfig = PlayerConfig(network = NetworkConfig(autoResolve = false))) =
        CoreHarness(this, script = MediaScript(durationUs = length), config = config, faults = faults)

    private fun CoreHarness.failing(vararg hosts: String) {
        backend.openFailureFor = { item -> IllegalStateException("HTTP 404").takeIf { hosts.any { "//$it." in item.uri } } }
    }

    private val CoreHarness.now get() = core.snapshots.value

    private fun CoreHarness.failed() = core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.AddressFailed>()

    @Test
    fun aFilmStartsFromTheNextAddress() = runTest {
        val asked = mutableListOf<MediaItem>()
        val harness = harness()
        harness.backend.openFailureFor = { item ->
            asked += item
            IllegalStateException("HTTP 401").takeIf { "a.test" in item.uri }
        }
        harness.core.openQueue(listOf(film), 0)
        assertEquals(PlaybackStatus.Paused to 0, harness.now.status to harness.now.mirrorInUse)
        assertEquals(film.uri, harness.now.media?.uri, "the item keeps its own address")
        assertEquals("film.mp4", harness.failed().single().uri)
        assertIs<PlaybackError.SourceUnavailable>(harness.failed().single().error)
        // The login of the first server stays there.
        assertEquals(listOf(film.headers, mapOf("X" to "of b")), asked.map { it.headers })
        harness.close()
    }

    @Test
    fun theItemFailsAfterItsLastAddress() = runTest {
        val harness = harness()
        harness.failing("a", "b", "c")
        assertFailsWith<PlaybackException> { harness.core.openQueue(listOf(film), 0) }
        assertEquals(PlaybackStatus.Failed, harness.now.status)
        assertEquals(2, harness.failed().size)
        // The next try begins with the first again.
        harness.failing()
        harness.core.openQueue(listOf(film), 0)
        assertNull(harness.now.mirrorInUse)
        harness.close()
    }

    @Test
    fun aServerThatDiesInTheMiddleGivesWayToTheNext() = runTest {
        val faults = FaultPlan()
        val harness = harness(faults)
        harness.core.openQueue(listOf(film), 0)
        harness.core.play()
        harness.run(5.seconds)
        faults.readsFail = true
        harness.failing("a", "b")
        // The reads of the next session work.
        val opened = harness.backend.sessions.size
        val before = harness.backend.openFailureFor
        harness.backend.openFailureFor = { item -> before?.invoke(item).also { if (it == null) faults.readsFail = false } }
        var last = harness.core.position()
        repeat(600) {
            if (harness.backend.sessions.size > opened) return@repeat
            last = harness.core.position()
            harness.run(0.1.seconds)
        }
        harness.run(1.seconds)
        assertEquals(PlaybackStatus.Playing to 1, harness.now.status to harness.now.mirrorInUse, "${harness.now.error}")
        assertEquals(2, harness.failed().size)
        val at = harness.core.position()
        assertTrue(at >= last - 1.seconds && at <= last + 3.seconds, "went on at $at, and it was at $last")
        harness.run(5.seconds)
        assertTrue(harness.core.position() > at)
        harness.close()
    }

    /** The two servers list the same two qualities in another order. */
    @Test
    fun theQualityThatWasChosenComesBackByItsLikeness() = runTest {
        val small = StreamVariant(index = 0, bitrate = 800_000, width = 640, height = 360)
        val large = StreamVariant(index = 1, bitrate = 5_000_000, width = 1920, height = 1080)
        for (chosen in listOf(0, 1)) {
            val faults = FaultPlan()
            val harness = harness(faults)
            harness.backend.scriptFor = { item ->
                val turned = listOf(large.copy(index = 0), small.copy(index = 1))
                MediaScript(durationUs = length, variants = if ("//a." in item.uri) listOf(small, large) else turned)
            }
            harness.core.openQueue(listOf(film), 0)
            harness.core.play()
            harness.core.selectVariant(chosen)
            harness.run(5.seconds)
            faults.readsFail = true
            harness.backend.openFailureFor = { item -> IllegalStateException("HTTP 404").takeIf { "//a." in item.uri }.also { if (it == null) faults.readsFail = false } }
            harness.run(60.seconds)
            assertEquals(0, harness.now.mirrorInUse, "${harness.now.error}")
            assertEquals(1 - chosen, harness.now.tracks.selectedVariant)
            assertEquals(1 - chosen, harness.now.media?.demux?.variant, "it stays the choice of the viewer")
            harness.close()
        }
    }

    /** The queue holds the item without the quality that plays, and it is still the same item. */
    @Test
    fun whatIsAddedAfterAQualityStepStaysInTheQueue() = runTest {
        val variants = listOf(StreamVariant(index = 0, bitrate = 800_000, width = 640, height = 360), StreamVariant(index = 1, bitrate = 5_000_000, width = 1920, height = 1080))
        val harness = CoreHarness(this, script = MediaScript(durationUs = length, variants = variants), config = PlayerConfig(network = NetworkConfig(autoResolve = false)))
        val player = KitePlayer(harness.core)
        harness.core.openQueue(listOf(MediaItem("https://a.test/film.m3u8"), MediaItem("https://a.test/next.m3u8")), 0)
        harness.core.selectVariant(1)
        harness.core.selectVariant(0)
        harness.run(1.seconds)
        assertEquals(0, harness.now.media?.demux?.variant)
        player.setItemDetails("A title", null, null)
        val lines = MediaIo.ofBytes("1\n00:00:01,000 --> 00:00:02,000\nHello\n".encodeToByteArray())
        val _ = player.addExternalSubtitle(SubtitleSource("scripted://lines.srt", io = lines))
        harness.run(1.seconds)
        val queued = harness.now.queue.first()
        assertEquals("A title" to 1, queued.title to queued.externalSubtitles.size)
        assertNull(queued.demux.variant, "the quality is no part of the queue's item")
        harness.close()
    }

    @Test
    fun anAddressWithNoDecoderIsPassedOver() = runTest {
        val faults = FaultPlan()
        faults.videoDecodersRefuse = true
        val harness = harness(faults)
        harness.core.openQueue(listOf(film), 0)
        // The last one plays its sound alone.
        assertEquals(PlaybackStatus.Paused to 1, harness.now.status to harness.now.mirrorInUse)
        assertTrue(harness.failed().size == 2 && harness.failed().all { it.error is PlaybackError.DecoderFailed })
        harness.close()

        faults.videoDecodersRefuse = false
        val sound = harness(faults)
        sound.core.openQueue(listOf(film), 0)
        assertNull(sound.now.mirrorInUse)
        sound.close()
    }

    @Test
    fun anErrorOfThePlayerItselfAsksNoOtherAddress() = runTest {
        val harness = harness()
        harness.backend.openFailureFor = { PlaybackException(PlaybackError.ConfigurationInvalid("x")) }
        assertFailsWith<PlaybackException> { harness.core.openQueue(listOf(film), 0) }
        assertEquals(emptyList(), harness.failed())
        harness.close()
    }

    @Test
    fun theLookupIsAskedForEachAddress() = runTest {
        val asked = mutableListOf<String>()
        val resolver = MediaItemResolver { item ->
            asked += item.uri
            item.copy(uri = item.uri + "&signed")
        }
        val harness = harness(config = PlayerConfig(network = NetworkConfig(autoResolve = false), itemResolver = resolver))
        harness.failing("a")
        harness.core.openQueue(listOf(film), 0)
        assertEquals(listOf(film.uri, film.mirrors[0].uri), asked)
        assertEquals(0, harness.now.mirrorInUse)
        harness.close()
    }

    @Test
    fun aMementoKeepsTheAddresses() = runTest {
        val harness = harness()
        harness.core.openQueue(listOf(film), 0)
        val player = KitePlayer(harness.core)
        assertEquals(film.mirrors, PlayerMemento.fromProperties(player.memento().asProperties()).queue.single().mirrors)
        harness.close()
    }
}
