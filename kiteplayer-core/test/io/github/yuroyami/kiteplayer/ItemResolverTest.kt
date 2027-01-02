package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.openedFor
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** An item whose address is looked up at the moment it opens (#1573). */
class ItemResolverTest {

    /** A service that gives each page a new address at each question, which works for [life]. */
    private class Service(private val life: Duration? = null, private val takes: Duration = Duration.ZERO) : MediaItemResolver {
        val asked = ArrayList<String>()
        var fails: (String) -> Throwable? = { null }

        override suspend fun resolve(item: MediaItem): MediaItem {
            delay(takes)
            asked += item.uri
            fails(item.uri)?.let { throw it }
            return item.copy(uri = "https://cdn.test/${item.uri.substringAfter("page://")}?token=${asked.size}", title = "Looked up")
        }

        override fun validFor(resolved: MediaItem): Duration? = life
    }

    private val pages = List(5) { MediaItem("page://$it", id = "video-$it") }
    private val short = MediaScript(durationUs = 3_000_000, hasVideo = false)
    private val long = MediaScript(durationUs = 60_000_000)

    private val CoreHarness.state get() = core.snapshots.value
    private val CoreHarness.openedUri get() = checkNotNull(backend.lastOpenedItem).uri

    private suspend fun CoreHarness.show(item: MediaItem) {
        attachRenderer()
        core.open(item)
    }

    private suspend fun CoreHarness.runUntil(limit: Duration, condition: () -> Boolean) {
        var waited = Duration.ZERO
        while (!condition()) {
            assertTrue(waited < limit, "still ${state.status} at item ${state.queueIndex} after $limit, error ${state.error}")
            run(20.milliseconds)
            waited += 20.milliseconds
        }
    }

    @Test
    fun aQueueOfPagesPlaysThroughWithAnAddressForEachOpen() = runTest {
        val service = Service(life = 2.seconds, takes = 300.milliseconds)
        val harness = CoreHarness(this, script = short, config = PlayerConfig(itemResolver = service))
        harness.core.openQueue(pages, 0)
        assertEquals("https://cdn.test/0?token=1", harness.openedUri)
        // The queue and the state keep the page, and the words found for it are filled in.
        assertEquals("page://0", harness.state.media?.uri)
        assertEquals("video-0", harness.state.media?.id)
        assertEquals("Looked up", harness.state.media?.title)
        assertEquals(harness.state.media, harness.state.queue[0])
        harness.core.play()
        harness.runUntil(30.seconds) { harness.state.status == PlaybackStatus.Ended }
        assertEquals(4, harness.state.queueIndex)
        assertEquals(pages.map { it.uri }, service.asked, "each open asks once, the one ahead of its turn too")
        assertEquals(pages.map { it.uri }, harness.state.queue.map { it.uri })
        assertTrue("token" !in PlayerMemento.fromProperties(KitePlayer(harness.core).memento().asProperties()).asProperties().toString())
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aPauseLongerThanTheAddressLivesGetsANewOneAtResume() = runTest {
        val service = Service(life = 2.minutes)
        val harness = CoreHarness(this, script = long, config = PlayerConfig(itemResolver = service))
        harness.show(pages[0])
        harness.core.play()
        harness.run(3.seconds)
        harness.core.pause()
        harness.run(1.minutes)
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(1, service.asked.size, "the address still works")
        harness.core.pause()
        harness.run(5.minutes)
        val held = harness.core.position()
        assertEquals(1, service.asked.size, "a paused player asks for nothing")
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(2, service.asked.size)
        assertEquals("https://cdn.test/0?token=2", harness.openedUri)
        assertEquals(PlaybackStatus.Playing, harness.state.status)
        val now = harness.core.position()
        assertTrue(now > held && now < held + 1500.milliseconds, "from $held to $now")
        harness.close()
    }

    @Test
    fun aFailedLookupFollowsTheRuleOfTheQueue() = runTest {
        for (rule in QueueItemFailure.entries) {
            val service = Service()
            service.fails = { if (it == "page://1") IllegalStateException("gone") else null }
            val harness = CoreHarness(
                this, script = short, config = PlayerConfig(itemResolver = service, queue = QueueConfig(onItemFailure = rule)),
            )
            harness.core.openQueue(pages.take(3), 0)
            harness.core.play()
            if (rule == QueueItemFailure.Skip) {
                harness.runUntil(20.seconds) { harness.state.queueIndex == 2 && harness.state.status == PlaybackStatus.Playing }
                assertEquals(setOf(1), harness.state.failedQueueItems)
            } else {
                harness.runUntil(20.seconds) { harness.state.status == PlaybackStatus.Failed }
                assertEquals(1, harness.state.queueIndex)
                val error = assertIs<PlaybackError.SourceUnavailable>(harness.state.error)
                assertTrue("gone" in error.message, error.message)
            }
            harness.close()
        }
    }

    @Test
    fun aTimeLimitInsideTheLookupIsAFailureAndOneThatNeverAnswersEnds() = runTest {
        val limited = MediaItemResolver { withTimeout(1.seconds) { delay(1.minutes); it } }
        val hangs = MediaItemResolver { delay(Duration.INFINITE); it }
        for (resolver in listOf(limited, hangs)) {
            val harness = CoreHarness(this, script = short, config = PlayerConfig(itemResolver = resolver))
            assertFailsWith<PlaybackException> { harness.core.open(pages[0]) }
            assertEquals(PlaybackStatus.Failed, harness.state.status)
            harness.close()
        }
    }

    @Test
    fun anAnswerThatIsOnlyAnAddressKeepsTheRestOfTheItem() = runTest {
        val item = MediaItem(
            "page://0", title = "Mine", startPosition = 5.seconds, headers = mapOf("Authorization" to "secret"),
            demux = DemuxPolicy(maxBitrate = 900_000),
        )
        val harness = CoreHarness(
            this, script = long, config = PlayerConfig(itemResolver = MediaItemResolver { MediaItem("https://cdn.test/a", title = "Theirs", artist = "Band") }),
        )
        harness.show(item)
        val opened = checkNotNull(harness.backend.lastOpenedItem)
        assertEquals("https://cdn.test/a", opened.uri)
        assertEquals(emptyMap(), opened.headers, "headers belong to an address")
        assertEquals(900_000, opened.demux.maxBitrate)
        assertTrue(harness.core.position() >= 5.seconds)
        assertEquals("Mine", harness.state.media?.title)
        assertEquals("Band", harness.state.media?.artist)
        harness.close()
    }

    @Test
    fun aRefusedAddressAndAnInspectionAskToo() = runTest {
        val service = Service()
        var refusal: SourceRefusal? = null
        val harness = CoreHarness(this, script = long, config = PlayerConfig(itemResolver = service))
        harness.show(pages[0].copy(io = MediaIoFactory { RefusingReader { refusal.also { refusal = null } } }))
        harness.core.play()
        harness.run(3.seconds)
        refusal = SourceRefusal("https://cdn.test/0?token=1", 403)
        harness.run(1.seconds)
        assertEquals(2, service.asked.size)
        assertEquals(PlaybackStatus.Playing, harness.state.status)
        val _ = harness.core.inspect(pages[1])
        assertEquals("page://1", service.asked.last())
        harness.close()
    }

    private class RefusingReader(private val take: () -> SourceRefusal?) : MediaIo {
        override val size: Long = 4096
        override val seekable: Boolean = true
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int = -1
        override suspend fun seek(position: Long) = Unit
        override fun takeRefusal(): SourceRefusal? = take()
        override fun close() {}
    }

    @Test
    fun theLinesOfASubtitleAreReadFromTheLookedUpAddress() = runTest {
        val service = Service()
        val cues = List(12) { SubtitleCue.Text(it * 4_000_000L, it * 4_000_000L + 1_000_000, listOf(StyledSpan("line $it"))) }
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, subtitleCues = cues), config = PlayerConfig(itemResolver = service))
        harness.show(pages[0])
        val track = checkNotNull(harness.state.tracks.selectedSubtitle)
        assertEquals(12, harness.core.readSubtitleLines(track).lines.size)
        assertTrue(harness.openedUri.startsWith("https://cdn.test/0?token="), "the lines were read from ${harness.openedUri}")
        harness.close()
    }

    @Test
    fun whatAStreamNamesBesideItIsReadFromTheLookedUpAddress() = runTest {
        val service = Service()
        val ad = HlsDateRange(
            1.seconds, "ad-1", InterstitialPlayback.CLASS, 1_791_000_001_000L, null, null, false,
            mapOf("ID" to "ad-1", "CLASS" to InterstitialPlayback.CLASS, "X-ASSET-URI" to "ads/one", "X-RESUME-OFFSET" to "0"),
        )
        val film = MediaScript(durationUs = 8_000_000, hasVideo = false, timedEvents = listOf(0L to listOf<TimedEvent>(ad)))
        val harness = CoreHarness(this, script = film, config = PlayerConfig(itemResolver = service))
        harness.backend.scriptFor = { item -> if ("ads/one" in item.uri) short else null }
        harness.show(pages[0])
        harness.core.play()
        harness.runUntil(5.seconds) { harness.core.interstitial.value != null }
        assertEquals("https://cdn.test/ads/one", harness.core.interstitial.value?.assetUri)
        assertEquals(setOf("page://0"), service.asked.toSet(), "an ad of the stream is no item to look up")
        harness.close()
    }

    @Test
    fun theCoverIsAskedForWithTheHeadersOfTheLookup() = runTest {
        val sent = ArrayList<Map<String, String>>()
        val service = MediaItemResolver { it.copy(uri = "https://cdn.test/film", headers = mapOf("X-Pass" to "one"), cover = CoverSource("https://cdn.test/cover.png")) }
        val network = NetworkConfig(
            ioResolver = object : MediaIoResolver {
                override suspend fun resolve(uri: String): MediaIo? = null
                override suspend fun resolve(uri: String, headers: Map<String, String>): MediaIo? {
                    if (uri.endsWith("cover.png")) sent += headers
                    return null
                }
            },
        )
        val harness = CoreHarness(this, script = long, config = PlayerConfig(itemResolver = service, network = network))
        harness.show(pages[0])
        harness.run(100.milliseconds)
        assertEquals(listOf(mapOf("X-Pass" to "one")), sent)
        harness.close()
    }

    /** Keeps the address of each read that the player asks its network for. */
    private class Reads(val into: MutableList<String>) : MediaIoResolver {
        override suspend fun resolve(uri: String): MediaIo? = null
        override suspend fun resolve(uri: String, headers: Map<String, String>): MediaIo? {
            into += uri
            return null
        }
    }

    @Test
    fun eachAnswerReplacesThePicturesOfTheOneBefore() = runTest {
        var asked = 0
        val given = mutableListOf<MediaItem>()
        val reads = mutableListOf<String>()
        val config = PlayerConfig(
            network = NetworkConfig(ioResolver = Reads(reads)),
            itemResolver = MediaItemResolver { item ->
                asked++
                given += item
                item.copy(
                    uri = "https://cdn.test/${item.id}?token=$asked", title = item.title ?: "Title $asked",
                    cover = CoverSource("https://cdn.test/cover.png?token=$asked"),
                    thumbnails = ThumbnailSource("https://cdn.test/t.vtt?token=$asked"),
                    chapters = listOf(Chapter(0, 0.seconds, null, "One", null, "https://cdn.test/c.png?token=$asked", null)),
                )
            },
        )
        val harness = CoreHarness(this, script = long, config = config)
        harness.attachRenderer()
        harness.core.openQueue(listOf(pages[0].copy(title = "The app's own"), pages[1]), 0)
        harness.run(500.milliseconds)
        KitePlayer(harness.core).next()
        harness.run(500.milliseconds)
        reads.clear()
        KitePlayer(harness.core).previous()
        harness.run(500.milliseconds)
        val item = checkNotNull(harness.state.media)
        val token = "token=$asked"
        assertEquals("https://cdn.test/cover.png?$token", item.cover?.uri)
        assertEquals("https://cdn.test/t.vtt?$token", item.thumbnails?.uri)
        assertEquals("https://cdn.test/c.png?$token", item.chapters.single().imageUri)
        assertEquals("The app's own", item.title)
        assertEquals("https://cdn.test/cover.png?$token", harness.backend.lastOpenedItem?.cover?.uri)
        assertEquals(emptyList(), reads.filter { token !in it }, "an address of an earlier answer was read")
        assertTrue(given.all { it.cover == null && it.chapters.isEmpty() && it.thumbnails == null }, "the service saw its own answers")
        harness.close()
    }

    @Test
    fun aMementoHoldsWhatTheAppGaveAndTheRestoreLooksUpTheRest() = runTest {
        val reads = mutableListOf<String>()
        val config = PlayerConfig(
            network = NetworkConfig(ioResolver = Reads(reads)),
            itemResolver = MediaItemResolver { it.copy(uri = "https://cdn.test/0?token=NEW", cover = CoverSource("https://cdn.test/cover.png?token=NEW")) },
        )
        val first = CoreHarness(this, script = short, config = config)
        first.core.open(MediaItem("page://0", artist = "The app's own"))
        first.run(200.milliseconds)
        val memento = KitePlayer(first.core).memento()
        assertEquals(null, memento.queue.single().cover)
        assertEquals("The app's own", memento.queue.single().artist)
        first.close()
        reads.clear()
        val second = CoreHarness(this, script = short, config = config)
        KitePlayer(second.core).restore(PlayerMemento.fromProperties(memento.asProperties(includeSecrets = false)))
        second.run(200.milliseconds)
        assertEquals(setOf("https://cdn.test/cover.png?token=NEW"), reads.filter { "cover" in it }.toSet())
        second.close()
    }

    @Test
    fun aLoopAsksAgainOnlyWhenTheAddressEnded() = runTest(timeout = 4.minutes) {
        for (section in listOf(false, true)) {
            for ((life, most) in listOf(60.minutes to 1, 20.seconds to 5)) {
                val service = Service(life = life)
                val harness = CoreHarness(this, script = if (section) MediaScript(durationUs = 60_000_000, hasVideo = false) else short, config = PlayerConfig(itemResolver = service))
                harness.core.open(pages[0])
                if (section) KitePlayer(harness.core).setAbLoop(1.seconds, 3.seconds) else harness.core.setLoop(LoopMode.One)
                harness.core.play()
                harness.run(60.seconds)
                assertEquals(PlaybackStatus.Playing, harness.state.status)
                assertTrue(service.asked.size in (if (most == 1) 1..1 else 2..most), "section $section, life $life: asked ${service.asked.size} times")
                harness.close()
            }
        }
    }

    @Test
    fun aLoopPlaysTheVariantOfNowAndNotTheOneItOpenedWith() = runTest {
        val variants = listOf(
            StreamVariant(index = 0, bitrate = 5_000_000, width = 1920, height = 1080),
            StreamVariant(index = 1, bitrate = 800_000, width = 640, height = 360),
        )
        val script = MediaScript(durationUs = 12_000_000, variants = variants, variantsMovedInPlace = setOf(0, 1), variantMoveUs = 100_000)
        val harness = CoreHarness(this, script = script, config = PlayerConfig(itemResolver = Service(life = 60.minutes)))
        harness.attachRenderer()
        harness.core.open(pages[0].copy(demux = DemuxPolicy(variant = 1)))
        harness.core.setLoop(LoopMode.One)
        harness.core.play()
        harness.run(1.seconds)
        harness.core.selectVariant(null)
        harness.run(15.seconds)
        assertEquals(null, harness.backend.lastOpenedItem?.demux?.variant)
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant)
        harness.close()
    }

    @Test
    fun anErrorNamesTheItemAndNotTheAddressThatWasLookedUp() = runTest {
        val harness = CoreHarness(this, script = long, config = PlayerConfig(itemResolver = Service()))
        val refused = PlaybackException(PlaybackError.NotMedia("https://cdn.test/0?token=1", "not a film"))
        harness.backend.openFailureFor = { refused }
        val thrown = assertFailsWith<PlaybackException> { harness.core.open(pages[0]) }
        assertEquals("page://0", assertIs<PlaybackError.NotMedia>(thrown.error).uri)
        assertEquals("page://0", assertIs<PlaybackError.NotMedia>(harness.state.error).uri)
        harness.close()
        val stalling = CoreHarness(this, script = long, config = PlayerConfig(itemResolver = Service()))
        val stalled = assertFailsWith<PlaybackException> { stalling.core.open(pages[0].copy(io = MediaIoFactory { awaitCancellation() })) }
        assertEquals("page://0", assertIs<PlaybackError.SourceStalled>(stalled.error).uri)
        stalling.close()
    }

    @Test
    fun aNetworkLostWhileAnAdPlaysIsWaitedForAsWithoutALookup() = runTest {
        for (looked in listOf(false, true)) {
            var hangs = false
            val config = PlayerConfig(
                interstitialWait = 5.seconds, buffer = BufferPolicy(softTarget = 500.milliseconds, totalDuration = 1.seconds),
                network = NetworkConfig(autoResolve = false, recovery = NetworkRecovery(60.seconds, null)),
                itemResolver = if (looked) MediaItemResolver { it.copy(uri = "https://cdn.test/film") } else null,
            )
            val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, hasVideo = false), config = config)
            harness.backend.scriptFor = { item ->
                if ("ad" !in item.uri) null else MediaScript(durationUs = 60_000_000, hasVideo = false, readDelayAt = { if (hangs) 12_000L else 0L })
            }
            val ad = Interstitial(3.seconds, listOf(MediaItem("https://cdn.test/ad0")))
            harness.core.open(MediaItem(if (looked) "page://film" else "https://cdn.test/film", interstitials = listOf(ad)))
            harness.core.play()
            harness.runUntil(10.seconds) { harness.core.interstitial.value != null }
            hangs = true
            harness.backend.openFailureFor = { IllegalStateException("no route to host") }
            harness.run(28.seconds)
            assertTrue(harness.state.reconnecting, "looked up $looked: ${harness.state.status} ${harness.state.error}")
            harness.backend.openFailureFor = null
            harness.run(15.seconds)
            assertEquals(PlaybackStatus.Playing, harness.state.status, "looked up $looked")
            harness.close()
        }
    }

    @Test
    fun aFilmThatEndedLongAgoStartsAgainAtANewAddress() = runTest {
        val service = Service(life = 1.minutes)
        val harness = CoreHarness(this, script = short, config = PlayerConfig(itemResolver = service))
        harness.core.open(pages[0])
        harness.core.play()
        harness.runUntil(10.seconds) { harness.state.status == PlaybackStatus.Ended }
        harness.run(10.minutes)
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(2, service.asked.size)
        assertEquals("https://cdn.test/0?token=2", harness.openedUri)
        assertEquals(PlaybackStatus.Playing, harness.state.status)
        assertTrue(harness.core.position() in 500.milliseconds..1100.milliseconds, "at ${harness.core.position()}")
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun anInspectionWaitsForAnAnswerOnlyAsLongAsAnOpenDoes() = runTest {
        var asker: Any? = null
        val harness = CoreHarness(this, script = short, config = PlayerConfig(itemResolver = MediaItemResolver {
            asker = currentCoroutineContext()[CoroutineName]?.name
            awaitCancellation()
        }))
        val failure = withTimeout(1.hours) { assertFailsWith<PlaybackException> { harness.core.inspect(pages[0]) } }
        assertEquals("page://0", assertIs<PlaybackError.SourceStalled>(failure.error).uri)
        assertEquals("kiteplayer-lookup", asker)
        harness.close()
    }

    @Test
    fun anAnswerWithItsOwnReadingRulesKeepsTheRunAndTheLowerCeiling() {
        val asked = MediaItem("page://0", demux = DemuxPolicy(streamRun = "r2", maxBitrate = 500_000))
        val opened = MediaItem("https://cdn.test/0", demux = DemuxPolicy(probe = ProbeDepth.Fast, maxBitrate = 900_000)).openedFor(asked)
        assertEquals(DemuxPolicy(probe = ProbeDepth.Fast, streamRun = "r2", maxBitrate = 500_000), opened.demux)
    }
}
