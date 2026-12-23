@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.SourceRun
import io.github.yuroyami.kiteplayer.spi.SourceRuns
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A stream whose codec changes along it plays as stream runs of one item (#706): each run is an
 * open of its own, the next one is built ahead and joins in the ring, the position runs on, and
 * Ended comes once, after the last run.
 */
class StreamRunsTest {

    /** The runs the scripted stream lists, each [lengthUs] long as the stream states it. */
    private class Stream(val lengthsUs: List<Long>, val playedUs: List<Long> = lengthsUs) {
        val listed: List<SourceRun> = lengthsUs.mapIndexed { index, length -> SourceRun("r$index", Pts(length)) }

        /** The key each open asked for, null for an open that asked for none. */
        val asked = mutableListOf<String?>()

        fun runs(playing: Int): SourceRuns = SourceRuns(listed, playing, Pts(lengthsUs[playing]), live = false)
    }

    private fun TestScope.harness(stream: Stream, script: (Int) -> MediaScript = { MediaScript() }): CoreHarness {
        fun scriptOf(index: Int): MediaScript {
            val base = script(index)
            return MediaScript(
                durationUs = stream.playedUs[index],
                hasVideo = base.hasVideo,
                videoCodec = "codec-$index",
                sampleRate = base.sampleRate,
                additionalAudioTracks = base.additionalAudioTracks,
                streamRuns = { stream.runs(index) },
            )
        }
        val first = scriptOf(0)
        val harness = CoreHarness(this, script = first)
        harness.backend.scriptFor = { media ->
            val key = media.demux.streamRun
            stream.asked += key
            scriptOf(stream.listed.indexOfFirst { it.key == key }.takeIf { it >= 0 } ?: 0)
        }
        return harness
    }

    /** Lets virtual time pass in small steps until [condition] holds, or [limit] has passed. */
    private suspend fun CoreHarness.runUntil(limit: Duration, condition: () -> Boolean): Boolean {
        var waited = Duration.ZERO
        while (!condition()) {
            if (waited >= limit) return false
            run(10.milliseconds)
            waited += 10.milliseconds
        }
        return true
    }

    private fun CoreHarness.status(): PlaybackStatus = core.snapshots.value.status

    private fun CoreHarness.skipped(): List<PlaybackWarning.StreamRunSkipped> =
        core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.StreamRunSkipped>()

    private val twentySeconds = 20_000_000L

    @Test
    fun aStreamRunInAnotherCodecPlaysOnAsARunOfTheItem() = runTest {
        val stream = Stream(listOf(twentySeconds, twentySeconds, twentySeconds))
        val harness = harness(stream)
        harness.openWithRenderer()
        assertEquals(60.seconds, harness.core.snapshots.value.duration, "the item is as long as its runs")
        harness.core.play()
        var last = Duration.ZERO
        var backwards = 0
        val ended = harness.runUntil(70.seconds) {
            val now = harness.core.position()
            if (now < last - 50.milliseconds) backwards++
            last = maxOf(last, now)
            harness.status() == PlaybackStatus.Ended
        }
        assertTrue(ended, "the item ends after its last run: ${harness.core.statusHistory}")
        assertEquals(0, backwards, "the position only moves forward")
        assertTrue(last >= 59.seconds, "the position runs on to the end of the last run, was $last")
        assertEquals(1, harness.events.count { it is PlayerEvent.Ended }, "one Ended, after the last run")
        assertEquals(listOf(null, "r1", "r2"), stream.asked, "one open for each run, each asked for by its key")
        assertEquals(emptyList(), harness.skipped())
        val played = harness.core.statusHistory.dropWhile { it != PlaybackStatus.Playing }.dropLastWhile { it == PlaybackStatus.Ended }
        assertTrue(played.all { it == PlaybackStatus.Playing }, "the status stays Playing across both joins: ${harness.core.statusHistory}")
        harness.close()
        assertEquals(0, harness.ledger.liveCount, "nothing leaked")
    }

    @Test
    fun theNextStreamRunIsBuiltAheadAndJoinsInTheRing() = runTest {
        val stream = Stream(listOf(4_000_000L, 4_000_000L))
        val harness = harness(stream) { MediaScript(hasVideo = false) }
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(12.seconds) { harness.status() == PlaybackStatus.Ended })
        assertEquals(listOf(null, "r1"), stream.asked, "the second run opened ahead, by its key")
        assertEquals(1, harness.events.count { it is PlayerEvent.Opened }, "as a run of the item, not an item of its own")
        assertEquals(listOf("open", "resume", "start", "drain"), harness.sink.calls.take(4), "one device open, and no stop or pause at the join")
        assertEquals(0L, harness.core.stats.value.audioUnderruns, "the device never ran dry across the join")
        harness.close()
    }

    @Test
    fun aStreamRunEndsWhereItsOpenEnds() = runTest {
        // Each run states a length 30 ms short of what its open plays.
        val stream = Stream(listOf(3_970_000L, 3_970_000L), playedUs = listOf(4_000_000L, 4_000_000L))
        val harness = harness(stream) { MediaScript(hasVideo = false) }
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(12.seconds) { harness.status() == PlaybackStatus.Ended })
        val script = MediaScript(durationUs = 4_000_000L, hasVideo = false)
        val buffers = (script.durationUs + script.audioBufferDurationUs - 1) / script.audioBufferDurationUs
        assertEquals(2 * buffers * script.audioBufferFrames, harness.sink.framesPlayed, "every sample of both opens was heard")
        harness.close()
    }

    @Test
    fun aSeekIntoALaterStreamRunOpensThatRun() = runTest {
        val stream = Stream(listOf(twentySeconds, twentySeconds, twentySeconds))
        val harness = harness(stream)
        harness.openWithRenderer()
        harness.core.seek(Pts(45_000_000L), SeekMode.Precise)
        harness.run(500.milliseconds)
        assertEquals("r2", stream.asked.last(), "the seek opened the run that holds 45 s")
        val at = harness.core.position()
        assertTrue(at in 44_900.milliseconds..45_100.milliseconds, "the seek lands at 45 s, was $at")
        harness.close()
    }

    @Test
    fun aStartPositionInALaterStreamRunOpensThatRun() = runTest {
        val stream = Stream(listOf(twentySeconds, twentySeconds, twentySeconds))
        val harness = harness(stream)
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", startPosition = 25.seconds))
        assertEquals(listOf(null, "r1"), stream.asked, "one extra open, of the run that holds the start")
        val at = harness.core.position()
        assertTrue(at in 24_900.milliseconds..25_100.milliseconds, "the item starts at 25 s, was $at")
        harness.close()
    }

    @Test
    fun theTrackListFollowsTheStreamRunThatPlays() = runTest {
        val stream = Stream(listOf(4_000_000L, 4_000_000L))
        val harness = harness(stream) { index ->
            MediaScript(
                hasVideo = false,
                additionalAudioTracks = if (index == 0) emptyList() else listOf(
                    ScriptedAudioTrack(index = 5, marker = 0.5f, language = "fre"),
                    ScriptedAudioTrack(index = 6, marker = 0.25f, language = "deu"),
                ),
            )
        }
        harness.open()
        assertEquals(1, harness.core.snapshots.value.tracks.audio.size, "a one-sound pre-roll lists one")
        harness.core.play()
        assertTrue(harness.runUntil(6.seconds) { harness.core.snapshots.value.tracks.audio.size == 3 }, "the next run lists its own three")
        harness.close()
    }

    @Test
    fun theAudioTheViewerChoseComesBackAfterARunWithoutIt() = runTest {
        val stream = Stream(listOf(12_000_000L, 12_000_000L, 12_000_000L))
        val french = listOf(ScriptedAudioTrack(index = 5, marker = 0.5f, language = "fre"))
        val harness = harness(stream) { index -> MediaScript(hasVideo = false, additionalAudioTracks = if (index == 1) emptyList() else french) }
        harness.open()
        harness.core.selectTrack(TrackKind.Audio, TrackId(5))
        harness.core.play()
        fun language(): String? = harness.core.snapshots.value.tracks.let { tracks -> tracks.audio.firstOrNull { it.id == tracks.selectedAudio }?.language }
        assertTrue(harness.runUntil(15.seconds) { harness.core.position() > 13.seconds }, "the second run plays")
        assertEquals("eng", language(), "a run without French plays its own sound")
        assertTrue(harness.runUntil(15.seconds) { harness.core.position() > 25.seconds }, "the third run plays")
        assertEquals("fre", language(), "French comes back in the run that has it")
        harness.close()
    }

    @Test
    fun aStreamRunWhoseSoundHasAnotherRateJoinsByReopening() = runTest {
        val stream = Stream(listOf(4_000_000L, 4_000_000L))
        val harness = harness(stream) { index -> MediaScript(hasVideo = false, sampleRate = if (index == 0) 48_000 else 44_100) }
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(12.seconds) { harness.status() == PlaybackStatus.Ended }, "the item plays both runs: ${harness.core.statusHistory}")
        assertEquals(listOf(null, "r1"), stream.asked.distinct())
        assertEquals(1, harness.events.count { it is PlayerEvent.Ended })
        harness.close()
    }

    @Test
    fun aStreamRunThatCannotOpenIsSkippedWithAWarning() = runTest {
        val stream = Stream(listOf(4_000_000L, 4_000_000L, 4_000_000L))
        val harness = harness(stream) { MediaScript(hasVideo = false) }
        harness.backend.openFailureFor = { media ->
            if (media.demux.streamRun == "r1") PlaybackException(PlaybackError.NotMedia(media.uri, "an initialization the demuxer refuses")) else null
        }
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(14.seconds) { harness.status() == PlaybackStatus.Ended }, "the item plays on past the run: ${harness.core.statusHistory}")
        val warning = harness.skipped().single()
        assertEquals(4.seconds, warning.at, "the warning names where the run starts")
        assertTrue(warning.error is PlaybackError.NotMedia, "${warning.error}")
        assertEquals("r2", stream.asked.last(), "the run after it played")
        assertEquals(1, harness.events.count { it is PlayerEvent.Ended })
        harness.close()
    }

    @Test
    fun aStreamRunThatFailsOnTheNetworkIsNotSkipped() = runTest {
        val stream = Stream(listOf(4_000_000L, 4_000_000L, 4_000_000L))
        val harness = harness(stream) { MediaScript(hasVideo = false) }
        harness.backend.openFailureFor = { media ->
            if (media.demux.streamRun == "r1") PlaybackException(PlaybackError.SourceUnavailable(media.uri, null, "HTTP 503")) else null
        }
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(10.seconds) { harness.status() == PlaybackStatus.Failed }, "the item fails as before: ${harness.core.statusHistory}")
        assertEquals(emptyList(), harness.skipped(), "a network failure is no reason to leave the run out")
        assertTrue("r2" !in stream.asked, "and no later run opened")
        harness.close()
    }

    @Test
    fun inspectReportsTheLengthOfEveryStreamRun() = runTest {
        val stream = Stream(listOf(twentySeconds, 10_000_000L))
        val harness = harness(stream)
        assertEquals(30.seconds, harness.core.inspect(MediaItem("scripted://media")).duration)
        harness.close()
    }

    /** A clip over stream runs is a stretch of the item's timeline, and plays on into the next run (#1019). */
    @Test
    fun aClipOverStreamRunsPlaysEveryRunItSpans() = runTest {
        val stream = Stream(listOf(4_000_000L, 4_000_000L))
        val harness = harness(stream) { MediaScript(hasVideo = false) }
        harness.core.open(MediaItem("scripted://media", clip = MediaClip(end = 6.seconds)))
        assertEquals(6.seconds, harness.core.snapshots.value.duration, "the item is as long as its clip")
        harness.core.play()
        assertTrue(harness.runUntil(8.seconds) { harness.status() == PlaybackStatus.Ended })
        assertEquals(listOf(null, "r1"), stream.asked, "the clip plays on into the second run")
        assertEquals(emptyList(), harness.skipped(), "no run was left out")
        harness.close()
    }

    /**
     * A clip over a live stream in runs plays only the run its open plays, since the runs grow from
     * that one, and once the stream lists a run after it the player says so, once, with the place
     * that run starts (#1019).
     */
    @Test
    fun aClipOverALiveStreamInRunsSaysTheRunsAfterAreLeftOut() = runTest {
        val stream = LiveStream(listOf(4_000_000L, 4_000_000L, 4_000_000L))
        stream.listed = 2
        val harness = liveHarness(stream)
        harness.core.open(MediaItem("scripted://media", clip = MediaClip(end = 30.seconds)))
        harness.run(500.milliseconds)
        assertEquals(emptyList(), harness.skipped(), "no run after the one that plays is listed yet")
        stream.listed = 3
        harness.run(1.seconds)
        val skipped = harness.skipped()
        assertEquals(1, skipped.size, "one warning: ${harness.core.warningHistory()}")
        assertEquals(4.seconds, skipped.single().at, "where the next run starts")
        assertTrue(skipped.single().error is PlaybackError.ConfigurationInvalid, "${skipped.single().error}")
        harness.close()
    }

    /**
     * A live stream whose runs a refresh of its manifest lists, one after another. Each open plays
     * its run for [playedUs] before its playlists end. The stream lists the runs before [listed],
     * from [windowFrom] on: the runs before that have left its window.
     */
    private class LiveStream(val playedUs: List<Long>) {
        val keys: List<String> = playedUs.indices.map { "r$it" }
        var listed = 1
        var windowFrom = 0

        /** The key each open asked for, null for an open that asked for none. */
        val asked = mutableListOf<String?>()

        /** What the open of run [playing] lists now: a run is stated only once the stream lists what follows it. */
        fun runs(playing: Int): SourceRuns? {
            val window = (windowFrom until listed).toList()
            if (window.size < 2 || playing !in window) return null
            return SourceRuns(
                window.map { SourceRun(keys[it], if (it + 1 < listed) Pts(playedUs[it]) else null) },
                playing = window.indexOf(playing),
                endsAt = if (playing + 1 < listed) Pts(playedUs[playing]) else null,
                live = true,
            )
        }
    }

    private fun TestScope.liveHarness(stream: LiveStream, faults: FaultPlan = FaultPlan.None, config: PlayerConfig = PlayerConfig()): CoreHarness {
        fun scriptOf(index: Int) = MediaScript(
            durationUs = stream.playedUs[index],
            hasVideo = false,
            live = true,
            seekable = false,
            streamRuns = { stream.runs(index) },
        )
        val harness = CoreHarness(this, script = scriptOf(0), faults = faults, config = config)
        harness.backend.scriptFor = { media ->
            val key = media.demux.streamRun
            stream.asked += key
            // An open that asks for no run plays the last one listed, at the live edge.
            scriptOf(stream.keys.indexOf(key).takeIf { it >= 0 } ?: (stream.listed - 1))
        }
        return harness
    }

    @Test
    fun aLiveStreamPlaysOnIntoARunThatARefreshAdds() = runTest {
        val stream = LiveStream(listOf(6_000_000L, 4_000_000L))
        val harness = liveHarness(stream)
        harness.open()
        harness.core.play()
        harness.run(2.seconds)
        // A refresh lists the next run, in another codec, so the playing run's playlists end.
        stream.listed = 2
        var last = Duration.ZERO
        var backwards = 0
        val ended = harness.runUntil(20.seconds) {
            val now = harness.core.position()
            if (now < last - 50.milliseconds) backwards++
            last = maxOf(last, now)
            harness.status() == PlaybackStatus.Ended
        }
        assertTrue(ended, "the stream ends after the run that the refresh added: ${harness.core.statusHistory}")
        assertEquals(listOf(null, "r1"), stream.asked, "the next run opened by its key")
        assertEquals(0, backwards, "the position only moves forward")
        assertTrue(last >= 9_500.milliseconds, "the position runs on into the second run, was $last")
        assertEquals(1, harness.events.count { it is PlayerEvent.Ended }, "one Ended, after the last run")
        assertEquals(1, harness.events.count { it is PlayerEvent.Opened }, "as a run of the item, not an item of its own")
        assertEquals(null, harness.core.snapshots.value.duration, "a live stream states no length")
        assertEquals(emptyList(), harness.skipped())
        harness.close()
    }

    @Test
    fun aRunThatTheNextOpenListsPlaysOnToo() = runTest {
        val stream = LiveStream(listOf(5_000_000L, 4_000_000L, 4_000_000L))
        val harness = liveHarness(stream)
        harness.open()
        harness.core.play()
        harness.run(1.seconds)
        stream.listed = 2
        // The third run is listed while the second plays, and the first leaves the window.
        assertTrue(harness.runUntil(10.seconds) { stream.asked.size == 2 })
        harness.run(1.seconds)
        stream.windowFrom = 1
        stream.listed = 3
        var last = Duration.ZERO
        assertTrue(
            harness.runUntil(20.seconds) {
                last = maxOf(last, harness.core.position())
                harness.status() == PlaybackStatus.Ended
            },
            "${harness.core.statusHistory}",
        )
        assertEquals(listOf(null, "r1", "r2"), stream.asked)
        assertTrue(last >= 12_500.milliseconds, "the position runs on through the three runs, was $last")
        assertEquals(1, harness.events.count { it is PlayerEvent.Ended })
        harness.close()
    }

    @Test
    fun aLiveStreamWithOnlyAnEarlierRunPlaysAsBefore() = runTest {
        // Opened at the live edge, in the second run, with the first one still in the window.
        val stream = LiveStream(listOf(6_000_000L, 4_000_000L)).apply { listed = 2 }
        val harness = liveHarness(stream)
        harness.open()
        harness.core.play()
        assertTrue(harness.runUntil(10.seconds) { harness.status() == PlaybackStatus.Ended }, "${harness.core.statusHistory}")
        assertEquals(listOf<String?>(null), stream.asked, "one open, of the run at the live edge")
        assertEquals(1, harness.events.count { it is PlayerEvent.Ended })
        assertEquals(emptyList(), harness.skipped())
        harness.close()
    }

    @Test
    fun theEndOfAnOpenRunReadsTheRunsAgainBeforeEnding() = runTest {
        val stream = LiveStream(listOf(6_000_000L, 4_000_000L))
        val harness = liveHarness(stream)
        harness.open()
        harness.core.play()
        // Listed only once the open has read its last packet, while its sound still plays out.
        assertTrue(harness.runUntil(10.seconds) { harness.core.position() >= 5_500.milliseconds })
        stream.listed = 2
        assertTrue(harness.runUntil(10.seconds) { harness.status() == PlaybackStatus.Ended }, "${harness.core.statusHistory}")
        // A run listed this late may open ahead and not be ready in time, and the end then opens it again.
        assertEquals("r1", stream.asked.last(), "the end of the open read the runs again and played on: ${stream.asked}")
        assertTrue(stream.asked.drop(1).all { it == "r1" }, "${stream.asked}")
        assertEquals(1, harness.events.count { it is PlayerEvent.Ended })
        harness.close()
    }

    @Test
    fun aLiveRebuildOpensAtTheLiveEdgeWithoutAKey() = runTest {
        val faults = FaultPlan()
        val config = PlayerConfig(
            network = NetworkConfig(autoResolve = false, recovery = NetworkRecovery(maxWait = 2.minutes)),
            buffer = BufferPolicy(stallTimeout = 30.seconds),
        )
        val stream = LiveStream(listOf(4_000_000L, 30_000_000L))
        val harness = liveHarness(stream, faults, config)
        harness.open("https://live.test/stream.mpd")
        harness.core.play()
        harness.run(1.seconds)
        stream.listed = 2
        assertTrue(harness.runUntil(10.seconds) { stream.asked.size == 2 && harness.core.position() > 6.seconds }, "the second run plays")
        // The network goes and comes back: the stream opens again at its live edge, by no key.
        faults.readsFail = true
        assertTrue(harness.runUntil(5.seconds) { harness.core.snapshots.value.reconnecting }, "the read did not fail")
        faults.readsFail = false
        assertTrue(harness.runUntil(30.seconds) { stream.asked.size == 3 && harness.status() == PlaybackStatus.Playing }, "${harness.core.statusHistory}")
        assertEquals(listOf(null, "r1", null), stream.asked, "a live rebuild asks for no run")
        harness.close()
    }

    @Test
    fun aLiveStreamBuildsTheNextRunAheadOnceItsEndIsKnown() = runTest {
        val stream = LiveStream(listOf(8_000_000L, 4_000_000L))
        val harness = liveHarness(stream)
        harness.open()
        harness.core.play()
        harness.run(1.seconds)
        stream.listed = 2
        // Opened ahead, while the first run still plays, as a run of a finished stream is.
        assertTrue(harness.runUntil(10.seconds) { stream.asked.size == 2 }, "the next run did not open")
        val openedAt = harness.core.position()
        assertTrue(openedAt < 7.seconds, "the next run opened at $openedAt, only once the first one ended")
        assertTrue(harness.runUntil(20.seconds) { harness.status() == PlaybackStatus.Ended }, "${harness.core.statusHistory}")
        assertEquals(listOf(null, "r1"), stream.asked)
        assertEquals(1, harness.events.count { it is PlayerEvent.Opened })
        assertEquals(listOf("open", "resume", "start", "drain"), harness.sink.calls.take(4), "one device open, and no stop or pause at the join")
        assertEquals(0L, harness.core.stats.value.audioUnderruns, "the device never ran dry across the join")
        harness.close()
    }

    /** A new title changes no time, so the position stays where the runs of the item put it (#1102). */
    @Test
    fun aNewTitleInALaterRunLeavesThePositionAlone() = runTest {
        val harness = harness(Stream(listOf(twentySeconds, twentySeconds)))
        harness.openWithRenderer()
        harness.core.play()
        harness.core.seek(Pts(25_000_000), SeekMode.Precise)
        harness.run(500.milliseconds)
        val before = harness.core.position()
        harness.core.setItemDetails("a new title", null, null)
        val after = harness.core.position()
        assertTrue((after - before).absoluteValue < 1.seconds, "the position moved from $before to $after")
        harness.close()
    }
}
