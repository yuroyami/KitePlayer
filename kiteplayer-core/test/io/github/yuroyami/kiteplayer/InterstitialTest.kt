@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An HLS interstitial (#1010): the main content stops at the date range's start, the asset plays
 * there through the gapless handoff, and the main content resumes by the rule in
 * `docs/interstitials.md`.
 */
class InterstitialTest {

    private val main = MediaScript(durationUs = 8_000_000, hasVideo = false)
    private val ad = MediaScript(durationUs = 2_000_000, hasVideo = false)

    private fun range(vararg extra: Pair<String, String>) = HlsDateRange(
        3.seconds, "ad-1", InterstitialPlayback.CLASS, 1_791_000_003_000L, null, null, false,
        mapOf("ID" to "ad-1", "CLASS" to InterstitialPlayback.CLASS, "X-ASSET-URI" to "scripted://ad", *extra),
    )

    private fun harness(scope: TestScope, range: HlsDateRange, config: PlayerConfig = PlayerConfig()): CoreHarness {
        val harness = CoreHarness(scope, script = MediaScript(durationUs = main.durationUs, hasVideo = false, timedEvents = listOf(0L to listOf<TimedEvent>(range))), config = config)
        harness.backend.scriptFor = { item -> if (item.uri == "scripted://ad") ad else null }
        return harness
    }

    /** What the device had played, and where the player stood, when each interstitial event came. */
    private class Seen(val event: PlayerEvent, val framesPlayed: Long, val position: Duration)

    private fun TestScope.watch(harness: CoreHarness): MutableList<Seen> {
        val seen = mutableListOf<Seen>()
        backgroundScope.launch {
            harness.core.events.collect { event ->
                if (event is PlayerEvent.InterstitialStarted || event is PlayerEvent.InterstitialEnded ||
                    event is PlayerEvent.TimedEventReached
                ) {
                    seen += Seen(event, harness.sink.framesPlayed, harness.core.position())
                }
            }
        }
        return seen
    }

    /** Frames one scripted item delivers: whole decoder buffers covering its duration. */
    private fun framesOf(script: MediaScript): Long {
        val buffers = (script.durationUs + script.audioBufferDurationUs - 1) / script.audioBufferDurationUs
        return buffers * script.audioBufferFrames
    }

    /**
     * Frames the device plays from a precise seek to [at] to the end of [script], which starts from
     * the keyframe the seek lands on, as the pass that resumes the main content does.
     */
    private suspend fun TestScope.framesFromSeekTo(script: MediaScript, at: Duration): Long {
        val harness = CoreHarness(this, script = script)
        harness.open()
        harness.core.seek(Pts(at.inWholeMicroseconds), SeekMode.Precise)
        harness.run(100.milliseconds)
        val before = harness.sink.framesPlayed
        harness.core.play()
        check(harness.runUntil(10.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended })
        val played = harness.sink.framesPlayed - before
        harness.close()
        return played
    }

    /** Frames of [script] before [us], in whole decoder buffers. */
    private fun framesBefore(script: MediaScript, us: Long): Long = us / script.audioBufferDurationUs * script.audioBufferFrames

    private suspend fun CoreHarness.runUntil(limit: Duration, condition: () -> Boolean): Boolean {
        var waited = Duration.ZERO
        while (!condition()) {
            if (waited >= limit) return false
            run(5.milliseconds)
            waited += 5.milliseconds
        }
        return true
    }

    @Test
    fun theAssetPlaysAtItsTimeAndTheMainContentResumesWhereItStopped() = runTest {
        val range = range("X-RESUME-OFFSET" to "0")
        val harness = harness(this, range)
        val seen = watch(harness)
        harness.open()
        harness.core.play()

        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
        val playing = assertNotNull(harness.core.interstitial.value)
        assertEquals("scripted://ad", playing.assetUri)
        assertEquals(2.seconds, playing.duration)
        assertEquals(3.seconds, harness.core.position(), "the main content holds at the range's start")
        assertEquals("scripted://media", harness.core.snapshots.value.media?.uri, "the item stays the main content")
        assertEquals(8.seconds, harness.core.snapshots.value.duration, "the duration stays the main content's")

        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null }, "the asset ended")
        assertTrue(harness.runUntil(1.seconds) { harness.core.position() > 3.seconds }, "the main content plays on")
        assertTrue(harness.core.position() < 3.5.seconds, "it resumed at the range's start: ${harness.core.position()}")
        assertEquals(listOf("open", "resume", "start"), harness.sink.calls, "one device, never stopped across either join")
        assertEquals(0L, harness.core.stats.value.audioUnderruns, "the device never ran dry")

        assertTrue(harness.runUntil(8.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended }, "the item ends")
        val kinds = seen.map { it.event::class }
        assertEquals(
            listOf(PlayerEvent.TimedEventReached::class, PlayerEvent.InterstitialStarted::class, PlayerEvent.InterstitialEnded::class),
            kinds,
            "the range once, then the asset's start and end once each",
        )
        // Heard to the frame: the main content's sound before the start, then the asset's.
        val frame = main.audioBufferFrames.toLong()
        val started = seen[1]
        val atStart = framesBefore(main, 3_000_000)
        assertTrue(started.framesPlayed in atStart..atStart + 2 * frame, "the asset began after ${started.framesPlayed} frames, at $atStart")
        val ended = seen[2]
        assertEquals(InterstitialEnd.Finished, (ended.event as PlayerEvent.InterstitialEnded).reason)
        val atEnd = atStart + framesOf(ad)
        assertTrue(ended.framesPlayed in atEnd..atEnd + 2 * frame, "the main content came back after ${ended.framesPlayed} frames, at $atEnd")
        val expected = 3 * 48_000L + framesOf(ad) + framesFromSeekTo(main, 3.seconds)
        assertTrue(
            abs(harness.sink.framesPlayed - expected) <= 16,
            "every sample was heard once, cut and resumed at the range's start to within a few samples: " +
                "${harness.sink.framesPlayed} frames against $expected",
        )
        assertFalse(harness.events.any { it is PlayerEvent.Opened && it.media.uri == "scripted://ad" }, "the asset is not an item")
        harness.close()
        assertEquals(0, harness.ledger.liveCount, "nothing leaked")
    }

    /** The headers that the asset of [range] opens with, when the film at films.example.test has a login. */
    private suspend fun TestScope.headersOfTheAsset(range: HlsDateRange, config: PlayerConfig = PlayerConfig()): Map<String, String> {
        val harness = harness(this, range, config)
        var asset: MediaItem? = null
        harness.backend.scriptFor = { item -> if ("/ad.m3u8" in item.uri) ad.also { asset = item } else null }
        harness.core.open(MediaItem("https://films.example.test/film.m3u8", headers = mapOf("Authorization" to "Bearer film")))
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
        harness.close()
        return assertNotNull(asset).headers
    }

    @Test
    fun anAssetGetsTheHeadersOfTheItemOnlyOnTheServerOfTheItem() = runTest {
        val login = mapOf("Authorization" to "Bearer film")
        for ((server, expected) in listOf("films.example.test" to login, "ads.example.test" to emptyMap())) {
            assertEquals(expected, headersOfTheAsset(range("X-ASSET-URI" to "https://$server/ad.m3u8")), server)
            // The list itself stands on the item's server, and names an asset on either.
            val list = "{\"ASSETS\":[{\"URI\":\"https://$server/ad.m3u8\",\"DURATION\":2}]}"
            val resolver = MediaIoResolver { uri -> if ("ads.json" in uri) MediaIo.ofBytes(list.encodeToByteArray()).open() else null }
            val listed = range("X-ASSET-LIST" to "https://films.example.test/ads.json").let { it.copy(attributes = it.attributes - "X-ASSET-URI") }
            assertEquals(expected, headersOfTheAsset(listed, PlayerConfig(network = NetworkConfig(ioResolver = resolver))), "$server from a list")
        }
    }

    @Test
    fun withNoResumeOffsetTheMainContentResumesAfterTheTimeTheAssetPlayed() = runTest {
        val harness = harness(this, range())
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
        assertTrue(harness.runUntil(4.seconds) { harness.core.interstitial.value == null }, "the asset ended")
        assertTrue(harness.runUntil(1.seconds) { harness.core.position() >= 5.seconds }, "the main content plays on")
        assertTrue(harness.core.position() < 5.5.seconds, "it resumed two seconds on: ${harness.core.position()}")
        assertTrue(harness.runUntil(5.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended }, "the item ends")
        val expected = 3 * 48_000L + framesOf(ad) + framesFromSeekTo(main, 5.seconds)
        assertTrue(abs(harness.sink.framesPlayed - expected) <= 16, "${harness.sink.framesPlayed} frames against $expected")
        harness.close()
    }

    @Test
    fun aSkipEndsTheAssetAndASeekBackPlaysItAgain() = runTest {
        val range = range("X-RESUME-OFFSET" to "0")
        val harness = harness(this, range)
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
        harness.run(500.milliseconds)
        // The main content opens again after a skip, and the position never reads that open's zero.
        val lowest = async {
            var least = harness.core.position()
            repeat(200) {
                least = minOf(least, harness.core.position())
                kotlinx.coroutines.delay(5)
            }
            least
        }
        assertTrue(harness.core.skipInterstitial(), "the asset may be skipped")
        assertTrue(lowest.await() > 1.seconds, "the position went back to ${lowest.await()}")
        assertNull(harness.core.interstitial.value)
        assertTrue(harness.runUntil(2.seconds) { harness.core.position() > 3.seconds && harness.core.snapshots.value.status == PlaybackStatus.Playing }, "the main content plays on")
        val skipped = seen.map { it.event }.filterIsInstance<PlayerEvent.InterstitialEnded>().single()
        assertEquals(InterstitialEnd.Skipped, skipped.reason)

        harness.core.seek(Pts(1_000_000), SeekMode.Precise)
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset plays again on the next pass")
        harness.close()
    }

    @Test
    fun aSeekDuringTheAssetGoesToTheMainContentUnlessTheRangeForbidsIt() = runTest {
        val harness = harness(this, range("X-RESUME-OFFSET" to "0"))
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.interstitial.value != null }, "the asset started")
        harness.core.seek(Pts(6_000_000), SeekMode.Precise)
        assertNull(harness.core.interstitial.value)
        assertTrue(harness.runUntil(2.seconds) { harness.core.position() >= 6.seconds }, "the main content plays from the target")
        val ended = harness.events.filterIsInstance<PlayerEvent.InterstitialEnded>().single()
        assertEquals(InterstitialEnd.Sought, ended.reason)
        harness.close()

        val locked = harness(this, range("X-RESUME-OFFSET" to "0", "X-RESTRICT" to "SKIP,JUMP"))
        locked.open()
        locked.core.play()
        assertTrue(locked.runUntil(5.seconds) { locked.core.interstitial.value != null }, "the asset started")
        assertFalse(locked.core.interstitial.value!!.skippable)
        assertFalse(locked.core.skipInterstitial(), "a skip is refused")
        assertTrue(runCatching { locked.core.seek(Pts(6_000_000), SeekMode.Precise) }.isFailure, "a seek is refused")
        assertNotNull(locked.core.interstitial.value, "the asset plays on")
        locked.close()
    }

    @Test
    fun withInterstitialsOffTheMainContentPlaysStraightThrough() = runTest {
        val harness = harness(this, range(), PlayerConfig(interstitials = false))
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(10.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Ended }, "the item ends")
        assertFalse(harness.events.any { it is PlayerEvent.InterstitialStarted })
        assertEquals(framesOf(main), harness.sink.framesPlayed)
        harness.close()
    }

    /** An asset whose server stops answering counts for as long as it played (#1206). */
    @Test
    fun anAssetThatFailsHalfwayCountsForTheTimeItPlayed() = runTest {
        val faults = FaultPlan()
        val harness = CoreHarness(
            this,
            script = MediaScript(durationUs = 60_000_000, hasVideo = false, timedEvents = listOf(0L to listOf<TimedEvent>(range()))),
            faults = faults,
        )
        harness.backend.scriptFor = { item -> if (item.uri == "scripted://ad") MediaScript(durationUs = 60_000_000, hasVideo = false) else null }
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(10.seconds) { harness.core.interstitial.value != null }, "the asset started")
        harness.run(3.seconds)
        faults.readsFail = true
        assertTrue(harness.runUntil(60.seconds) { seen.any { it.event is PlayerEvent.InterstitialEnded } }, "the asset ended")
        val ended = seen.map { it.event }.filterIsInstance<PlayerEvent.InterstitialEnded>().first()
        assertEquals(InterstitialEnd.Failed, ended.reason)
        assertTrue(ended.playback.position >= 2.5.seconds, "it counted ${ended.playback.position}")
        harness.close()
    }

    /**
     * An asset at another sample rate cannot join the main content, which then opens again, and
     * comes back as the viewer left it all the same (#1194).
     */
    @Test
    fun theMainContentComesBackWithTheTracksItPlayed() = runTest {
        for (rate in listOf(48_000, 44_100)) {
            val harness = CoreHarness(
                this,
                script = MediaScript(
                    durationUs = 8_000_000, hasVideo = false, timedEvents = listOf(0L to listOf<TimedEvent>(range())),
                    additionalAudioTracks = listOf(ScriptedAudioTrack(index = 2, marker = 0.5f)),
                ),
            )
            harness.backend.scriptFor = { item ->
                if (item.uri == "scripted://ad") MediaScript(durationUs = 2_000_000, hasVideo = false, sampleRate = rate) else null
            }
            val seen = watch(harness)
            harness.open()
            assertTrue(harness.core.selectTrack(TrackKind.Audio, TrackId(2)) is TrackChange.Applied)
            harness.core.play()
            assertTrue(harness.runUntil(20.seconds) { seen.any { it.event is PlayerEvent.InterstitialEnded } }, "the asset ended")
            harness.run(1.seconds)
            assertNull(harness.core.interstitial.value)
            assertEquals(TrackId(2), harness.core.snapshots.value.tracks.selectedAudio, "at $rate Hz")
            harness.close()
        }
    }

    /** A reader whose address a server refused, so the player opens the item again. */
    private class Refusing : MediaIo {
        override val size: Long = 4096
        override val seekable: Boolean = true
        var refusal: SourceRefusal? = null

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int = -1

        override suspend fun seek(position: Long) = Unit

        override fun takeRefusal(): SourceRefusal? = refusal.also { refusal = null }

        override fun close() = Unit
    }

    /** A pre-roll plays once for an open of the item, however often the player opens its file (#1199). */
    @Test
    fun aPreRollPlaysOnceThroughARebuild() = runTest {
        val harness = CoreHarness(
            this,
            script = MediaScript(
                durationUs = 30_000_000, timedEvents = listOf(0L to listOf<TimedEvent>(range("CUE" to "PRE"))),
                additionalAudioTracks = listOf(ScriptedAudioTrack(index = 2, marker = 0.5f)),
            ),
        )
        harness.backend.scriptFor = { item -> if (item.uri == "scripted://ad") ad else null }
        val seen = watch(harness)
        fun started() = seen.count { it.event is PlayerEvent.InterstitialStarted }
        val made = mutableListOf<Refusing>()
        harness.openThroughIo { Refusing().also { made += it } }
        harness.core.play()
        assertTrue(harness.runUntil(20.seconds) { seen.any { it.event is PlayerEvent.InterstitialEnded } }, "the pre-roll ended")
        harness.run(3.seconds)
        val opened = made.size
        made.last().refusal = SourceRefusal("https://cdn.test/seg-3.ts?token=old", 403)
        harness.run(3.seconds)
        assertEquals(opened + 1, made.size, "the item was not opened again")
        assertEquals(1, harness.core.timedEvents.value.size)
        assertEquals(1, started(), "the pre-roll played again")
        harness.close()
    }

    /** A track change of the film is no new open of it, so its pre-roll is not due again (#1199). */
    @Test
    fun aPreRollPlaysOnceThroughATrackChange() = runTest {
        val harness = CoreHarness(
            this,
            script = MediaScript(
                durationUs = 30_000_000, timedEvents = listOf(0L to listOf<TimedEvent>(range("CUE" to "PRE"))),
                additionalAudioTracks = listOf(ScriptedAudioTrack(index = 2, marker = 0.5f)),
            ),
        )
        harness.backend.scriptFor = { item -> if (item.uri == "scripted://ad") ad else null }
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(20.seconds) { seen.any { it.event is PlayerEvent.InterstitialEnded } }, "the pre-roll ended")
        harness.run(2.seconds)
        assertTrue(harness.core.selectTrack(TrackKind.Audio, TrackId(2)) is TrackChange.Applied)
        harness.run(3.seconds)
        assertEquals(1, seen.count { it.event is PlayerEvent.InterstitialStarted }, "the pre-roll played again")
        assertTrue(harness.core.position() > 3.seconds, "${harness.core.position()}")
        harness.close()
    }

    /** The range allows three seconds. The second asset gets what the failed first one left (#1206). */
    @Test
    fun anAssetThatFailedCountsAgainstTheLimitOfTheBreak() = runTest {
        val range = range("X-ASSET-LIST" to "https://cdn.test/ads.json", "X-PLAYOUT-LIMIT" to "3").let {
            it.copy(attributes = it.attributes - "X-ASSET-URI")
        }
        val list = """{"ASSETS": [{"URI": "scripted://first", "DURATION": 60}, {"URI": "scripted://second", "DURATION": 60}]}"""
        val harness = CoreHarness(
            this,
            script = MediaScript(durationUs = 60_000_000, hasVideo = false, timedEvents = listOf(0L to listOf<TimedEvent>(range))),
            config = PlayerConfig(
                network = NetworkConfig(
                    ioResolver = MediaIoResolver { uri ->
                        if (uri.startsWith("https://cdn.test/ads.json")) MediaIo.ofBytes(list.encodeToByteArray()).open() else null
                    },
                ),
                // Little is read ahead, so the failure is heard before the break's three seconds are over.
                buffer = BufferPolicy(softTarget = 500.milliseconds, totalDuration = 1.seconds),
            ),
        )
        harness.backend.scriptFor = { item ->
            if (item.uri == "scripted://media") null else MediaScript(durationUs = 60_000_000, hasVideo = false)
        }
        val seen = watch(harness)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(10.seconds) { harness.core.interstitial.value?.assetUri == "scripted://first" }, "the first asset started")
        harness.run(1.seconds)
        // The second session opened is the first asset. The next asset may be open already.
        harness.backend.sessions[1].scriptedSource.readFailure = IllegalStateException("the server went away")
        assertTrue(harness.runUntil(90.seconds) { seen.count { it.event is PlayerEvent.InterstitialEnded } == 2 }, "both assets ended: ${seen.map { it.event }}")
        val ends = seen.map { it.event }.filterIsInstance<PlayerEvent.InterstitialEnded>()
        assertEquals(InterstitialEnd.Failed, ends[0].reason)
        val total = ends[0].playback.position + ends[1].playback.position
        assertTrue(total >= 2.8.seconds && total <= 3.3.seconds, "the break played $total")
        harness.close()
    }

    /** The film's own subtitle file and the quality the viewer chose come back too (#1194). */
    @Test
    fun theMainContentComesBackWithItsSubtitleFileAndItsQuality() = runTest {
        val variants = listOf(
            StreamVariant(index = 0, bitrate = 5_000_000, width = 1920, height = 1080),
            StreamVariant(index = 1, bitrate = 800_000, width = 640, height = 360),
        )
        for (rate in listOf(48_000, 44_100)) {
            val harness = CoreHarness(
                this,
                script = MediaScript(
                    durationUs = 12_000_000, hasVideo = false, variants = variants, timedEvents = listOf(0L to listOf<TimedEvent>(range())),
                ),
            )
            harness.backend.scriptFor = { item ->
                if (item.uri == "scripted://ad") MediaScript(durationUs = 2_000_000, hasVideo = false, sampleRate = rate) else null
            }
            val seen = watch(harness)
            harness.open()
            harness.core.selectVariant(1)
            val file = harness.core.addExternalSubtitle(
                SubtitleSource("memory://file.srt", io = MediaIo.ofBytes("1\n00:00:00,000 --> 00:00:11,000\nfile line\n".encodeToByteArray())),
            )
            harness.core.play()
            assertTrue(harness.runUntil(20.seconds) { seen.any { it.event is PlayerEvent.InterstitialEnded } }, "the asset ended")
            harness.run(1.seconds)
            val tracks = harness.core.snapshots.value.tracks
            assertEquals(1, tracks.selectedVariant, "at $rate Hz")
            assertEquals(file, tracks.selectedSubtitle, "at $rate Hz")
            assertEquals(1, harness.core.subtitleCues.value.size, "at $rate Hz the line shows")
            harness.close()
        }
    }
}
