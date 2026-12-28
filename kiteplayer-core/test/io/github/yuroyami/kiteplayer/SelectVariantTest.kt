package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Choosing another variant of the media (#376): the item opens again on it at the position where
 * it was, and keeps playing, and the track table says which variant plays.
 */
class SelectVariantTest {

    private val variants = listOf(
        StreamVariant(index = 0, bitrate = 5_000_000, width = 1920, height = 1080),
        StreamVariant(index = 1, bitrate = 800_000, width = 640, height = 360),
    )

    @Test
    fun aVariantChangeReopensAtThePositionAndKeepsPlaying() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000, variants = variants))
        harness.openWithRenderer()
        assertEquals(variants, harness.core.snapshots.value.tracks.variants)
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant)
        harness.core.play()
        harness.run(3.seconds)
        val before = harness.core.position()
        val opensBefore = harness.backend.openCalls

        harness.core.selectVariant(1)
        harness.run(500.milliseconds)

        assertEquals(opensBefore + 1, harness.backend.openCalls, "the item opened again")
        assertEquals(1, harness.backend.lastOpenedItem?.demux?.variant, "on the chosen variant")
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant)
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        val after = harness.core.position()
        assertTrue(abs((after - before).inWholeMilliseconds) < 1_500, "it went on near $before, not from $after")
        harness.close()
    }

    /** A step down into a variant that answers 404 leaves the film on the variant it had (#1459). */
    @Test
    fun aStepToAVariantThatDoesNotOpenIsNotMade() = runTest {
        val slow = MediaScript(durationUs = 60_000_000, variants = variants, readDelayUsByVariant = mapOf(0 to 200_000L))
        val harness = CoreHarness(this, script = slow, config = PlayerConfig(startQuality = null))
        harness.backend.openFailureFor = { if (it.demux.variant == 1) IllegalStateException("404 Not Found") else null }
        harness.openWithRenderer("https://cdn.test/film.m3u8")
        harness.core.play()
        harness.run(15.seconds)
        val snapshot = harness.core.snapshots.value
        assertTrue(snapshot.status == PlaybackStatus.Playing || snapshot.status == PlaybackStatus.Buffering, "${snapshot.status}: ${snapshot.error}")
        assertEquals(0, snapshot.tracks.selectedVariant)
        val failed = harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.VariantUnavailable>()
        assertEquals(listOf<Int?>(1), failed.map { it.index }, "warned once, and left out for a minute")
        val opens = harness.backend.openCalls
        harness.run(20.seconds)
        assertEquals(opens, harness.backend.openCalls)
        harness.close()
    }

    /** The network goes while a step down is due: the player waits for it, and plays on after it (#1459). */
    @Test
    fun aStepWithNoNetworkWaitsForIt() = runTest {
        val slow = MediaScript(durationUs = 60_000_000, variants = variants, readDelayUsByVariant = mapOf(0 to 200_000L))
        val config = PlayerConfig(network = NetworkConfig(autoResolve = false, recovery = NetworkRecovery(maxWait = 2.minutes, status = null)), startQuality = null)
        val harness = CoreHarness(this, script = slow, config = config)
        harness.openWithRenderer("https://cdn.test/film.m3u8")
        var online = false
        harness.backend.openFailureFor = { if (online) null else IllegalStateException("no route to host") }
        harness.core.play()
        harness.run(15.seconds)
        assertEquals(PlaybackStatus.Buffering, harness.core.snapshots.value.status, "${harness.core.snapshots.value.error}")
        assertTrue(harness.core.warningHistory().any { it.warning is PlaybackWarning.Reconnecting })
        val at = harness.core.position()
        online = true
        // The waits between two attempts grow, so the next one may be half a minute away.
        harness.run(40.seconds)
        assertTrue(harness.core.position() > at, "it plays on from $at, and stands at ${harness.core.position()}")
        assertEquals(null, harness.core.snapshots.value.error)
        harness.close()
    }

    /** A source that cannot read the variant it is asked to move to goes on as it is (#1459). */
    @Test
    fun aVariantTheSourceCannotReadChangesNothing() = runTest {
        val script = MediaScript(durationUs = 30_000_000, variants = variants, variantsMovedInPlace = setOf(0), unreadableVariants = setOf(1))
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(3.seconds)
        val opens = harness.backend.openCalls
        val change = async { runCatching { harness.core.selectVariant(1) } }
        harness.run(1.seconds)
        assertIs<PlaybackException>(change.await().exceptionOrNull())
        assertEquals(opens, harness.backend.openCalls)
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant)
        harness.close()
    }

    @Test
    fun aVariantTheSourceMovesToInPlaceDoesNotOpenAgain() = runTest {
        val script = MediaScript(durationUs = 30_000_000, variants = variants, variantsMovedInPlace = setOf(0, 1), variantMoveUs = 200_000)
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(3.seconds)
        val opensBefore = harness.backend.openCalls
        val presentedBefore = harness.renderer!!.presentations.size

        val change = async { harness.core.selectVariant(1) }
        harness.run(100.milliseconds)
        assertTrue(change.isActive, "the source has not answered yet")
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status, "playback goes on while it is asked")
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant)
        harness.run(400.milliseconds)
        change.await()

        assertEquals(opensBefore, harness.backend.openCalls, "the item did not open again")
        assertEquals(listOf<Int?>(1), harness.source.variantMoves)
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant)
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        assertTrue(harness.renderer!!.presentations.size - presentedBefore >= 12, "pictures kept coming through the change")

        // Back to the player's own choice: the source is asked for that too, and moves.
        harness.core.selectVariant(null)
        harness.run(500.milliseconds)
        assertEquals(opensBefore, harness.backend.openCalls)
        assertEquals(listOf(1, null), harness.source.variantMoves)
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant)
        harness.close()
    }

    @Test
    fun aStreamThatCannotSeekChangesVariantInPlaceAndRefusesTheOneItCannotMoveTo() = runTest {
        val three = variants + StreamVariant(index = 2, bitrate = 300_000, width = 320, height = 180)
        val script = MediaScript(durationUs = 30_000_000, seekable = false, variants = three, variantsMovedInPlace = setOf(0, 1))
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(2.seconds)
        val opensBefore = harness.backend.openCalls

        harness.core.selectVariant(1)
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant, "a live stream moves in place")

        val refused = async { runCatching { harness.core.selectVariant(2) } }
        harness.run(500.milliseconds)
        assertIs<UnsupportedOperationException>(refused.await().exceptionOrNull(), "it cannot open again and seek back")
        assertEquals(opensBefore, harness.backend.openCalls, "and it did not open again")
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant)
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
    }

    @Test
    fun aPictureThatChangesSizeWhileItPlaysIsReportedAtItsNewSize() = runTest {
        val small = VideoSize(640, 360)
        val script = MediaScript(
            durationUs = 30_000_000,
            variants = variants,
            videoFrameSize = { at -> if (at < 4_000_000) VideoSize(1920, 1080) else small },
        )
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        val sizes = mutableListOf<VideoSize>()
        val events = launch { harness.core.events.collect { if (it is PlayerEvent.VideoSizeChanged) sizes += it.size } }
        harness.core.play()
        harness.run(3.seconds)
        assertEquals(VideoSize(1920, 1080), harness.core.snapshots.value.videoSize)
        assertEquals(emptyList(), sizes, "the first frame is the size the open reported")
        harness.run(2.seconds)
        assertEquals(small, harness.core.snapshots.value.videoSize, "the snapshot follows the frames")
        assertEquals(listOf(small), sizes, "one event for the one change")
        events.cancel()
        harness.close()
    }

    @Test
    fun aVariantTheSourceCannotMoveToOpensAgainAfterItSaidSo() = runTest {
        val script = MediaScript(durationUs = 30_000_000, variants = variants, variantsMovedInPlace = setOf(0), variantMoveUs = 200_000)
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(3.seconds)
        val first = harness.source
        val opensBefore = harness.backend.openCalls

        harness.core.selectVariant(1)
        harness.run(700.milliseconds)

        assertEquals(listOf<Int?>(1), first.variantMoves, "the source was asked once")
        assertEquals(opensBefore + 1, harness.backend.openCalls, "and the item opened again when it refused")
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant)
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
    }

    @Test
    fun aLaterChoiceReplacesOneTheSourceIsStillAskedFor() = runTest {
        val three = variants + StreamVariant(index = 2, bitrate = 300_000, width = 320, height = 180)
        val script = MediaScript(durationUs = 30_000_000, variants = three, variantsMovedInPlace = setOf(0, 1, 2), variantMoveUs = 200_000)
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(3.seconds)
        val opensBefore = harness.backend.openCalls

        val first = async { runCatching { harness.core.selectVariant(1) } }
        harness.run(50.milliseconds)
        val second = async { harness.core.selectVariant(2) }
        harness.run(1.seconds)

        assertTrue(first.await().isFailure, "the first choice is told it was replaced")
        second.await()
        assertEquals(opensBefore, harness.backend.openCalls)
        assertEquals(2, harness.core.snapshots.value.tracks.selectedVariant)
        harness.close()
    }

    /** A later call for automatic, the item's current choice, still replaces a change on its way (#792). */
    @Test
    fun aLaterCallForAutomaticReplacesAChangeOnItsWay() = runTest {
        val script = MediaScript(durationUs = 30_000_000, variants = variants, variantsMovedInPlace = setOf(0, 1), variantMoveUs = 200_000)
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(3.seconds)

        val first = async { runCatching { harness.core.selectVariant(1) } }
        harness.run(50.milliseconds)
        val second = async { harness.core.selectVariant(null) }
        harness.run(1.seconds)

        assertTrue(first.await().isFailure, "the first choice is told it was replaced")
        second.await()
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant, "the last call won")
        assertEquals(null, harness.backend.lastOpenedItem?.demux?.variant, "and automatic adaptation is back")
        harness.close()
    }

    @Test
    fun aStreamTooSlowForItsVariantStepsDownByItselfAndKeepsPlaying() = runTest {
        // The high variant reads far slower than real time, the low one keeps up.
        val script = MediaScript(durationUs = 60_000_000, variants = variants, readDelayUsByVariant = mapOf(0 to 200_000L))
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(15.seconds)

        val lowered = harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.VariantLowered>()
        assertEquals(listOf(0 to 1), lowered.map { it.from to it.to }, "one step down: $lowered")
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant)
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        val before = harness.core.position()
        harness.run(2.seconds)
        assertTrue(harness.core.position() - before >= 1500.milliseconds, "the lower variant keeps up")
        harness.close()
    }

    @Test
    fun aVariantTheCallerChoseIsNotLowered() = runTest {
        val script = MediaScript(durationUs = 60_000_000, variants = variants, readDelayUsByVariant = mapOf(0 to 200_000L))
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.selectVariant(0)
        harness.core.play()
        harness.run(15.seconds)
        assertTrue(
            harness.core.warningHistory().none { it.warning is PlaybackWarning.VariantLowered },
            "a chosen variant stays",
        )
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant)
        harness.close()
    }

    @Test
    fun aVariantTheMediaDoesNotHaveIsRefused() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000, variants = variants))
        harness.openWithRenderer()
        assertFailsWith<IllegalArgumentException> { harness.core.selectVariant(7) }
        val plain = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        plain.openWithRenderer()
        assertTrue(plain.core.snapshots.value.tracks.variants.isEmpty(), "media with one version lists no variants")
        assertFailsWith<IllegalArgumentException> { plain.core.selectVariant(0) }
        harness.close()
        plain.close()
    }

    @Test
    fun aStopWhileTheVariantRefillsAnswersTheChange() = runTest {
        // The chosen variant reads far slower than real time, so its refill is still waiting when
        // the stop arrives (#525).
        val script = MediaScript(durationUs = 30_000_000, variants = variants, readDelayUsByVariant = mapOf(1 to 200_000L))
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)

        val change = async { runCatching { harness.core.selectVariant(1) } }
        harness.run(300.milliseconds)
        assertEquals(1, harness.backend.lastOpenedItem?.demux?.variant, "the reopen on the variant is under way")
        assertTrue(!change.isCompleted, "the change waits for its refill")
        harness.core.stop()
        harness.run(500.milliseconds)

        assertTrue(change.isCompleted, "the stop answered the variant change")
        assertIs<IllegalStateException>(change.await().exceptionOrNull(), "as not applied")
        harness.close()
    }

    /** A link that runs at [slow] bits per second until [until] of the test's clock has passed, then at [fast]. */
    private fun linkThatChanges(slow: Long, fast: Long, until: kotlin.time.Duration): (Long) -> Long {
        var startUs: Long? = null
        return { nowUs ->
            val start = startUs ?: nowUs.also { startUs = it }
            if (nowUs - start < until.inWholeMicroseconds) slow else fast
        }
    }

    @Test
    fun aLinkThatRecoversStepsBackUpAfterTheWait() = runTest {
        // 2 Mbit/s cannot carry the 5 Mbit/s variant. From 30 s on the link carries 20 Mbit/s.
        val script = MediaScript(
            durationUs = 180_000_000,
            variants = variants,
            linkBitsPerSecond = linkThatChanges(slow = 2_000_000, fast = 20_000_000, until = 30.seconds),
        )
        val harness = CoreHarness(this, script = script)
        harness.openThroughIo { LinkIo(script, harness.clock) }
        harness.core.play()
        harness.run(25.seconds)
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant, "the slow link stepped down")

        harness.run(75.seconds)
        val lowered = harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.VariantLowered>()
        assertEquals(1, lowered.size, "one step down and no more: $lowered")
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant, "the fast link stepped back up")
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
    }

    @Test
    fun aStepUpWaitsAfterAStepDown() = runTest {
        // The link is fast again from 10 s on, long before the wait after the step down ends.
        val script = MediaScript(
            durationUs = 180_000_000,
            variants = variants,
            linkBitsPerSecond = linkThatChanges(slow = 2_000_000, fast = 20_000_000, until = 10.seconds),
        )
        val harness = CoreHarness(this, script = script)
        harness.openThroughIo { LinkIo(script, harness.clock) }
        harness.core.play()
        var steppedUpAtNanos: Long? = null
        repeat(100) {
            harness.run(1.seconds)
            val lowered = harness.core.warningHistory().any { it.warning is PlaybackWarning.VariantLowered }
            if (lowered && steppedUpAtNanos == null && harness.core.snapshots.value.tracks.selectedVariant == 0) {
                steppedUpAtNanos = harness.clock.nanos()
            }
        }
        val down = harness.core.warningHistory().single { it.warning is PlaybackWarning.VariantLowered }
        val up = assertNotNull(steppedUpAtNanos, "the fast link stepped back up")
        assertTrue((up - down.atNanos).nanoseconds >= 30.seconds, "the step up came ${(up - down.atNanos).nanoseconds} after the step down")
        harness.close()
    }

    @Test
    fun aReaderThatMeasuresNothingNeverStepsUp() = runTest {
        // The same recovering link, but the item has no reader to measure it.
        val script = MediaScript(
            durationUs = 180_000_000,
            variants = variants,
            linkBitsPerSecond = linkThatChanges(slow = 2_000_000, fast = 20_000_000, until = 30.seconds),
        )
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(100.seconds)
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant, "no measure, no step up")
        harness.close()
    }

    @Test
    fun aLinkWithoutRoomToSpareStaysOnTheLowerVariant() = runTest {
        // 4 Mbit/s is too slow for 5 Mbit/s and five times the 800 kbit/s variant, which is not the
        // one and a half times 5 Mbit/s that a step up needs.
        val script = MediaScript(durationUs = 180_000_000, variants = variants, linkBitsPerSecond = { 4_000_000 })
        val harness = CoreHarness(this, script = script)
        harness.openThroughIo { LinkIo(script, harness.clock) }
        harness.core.play()
        harness.run(100.seconds)

        val lowered = harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.VariantLowered>()
        assertEquals(1, lowered.size, "one step down: $lowered")
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant, "no step up without room to spare")
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
    }

    /** Media that is still being made comes no faster than it plays, over the fastest link (#1406). */
    @Test
    fun aLowLatencyStreamStepsDownForItsLinkAndNotForItsPace() = runTest {
        suspend fun chosen(measured: Long, holdBack: Duration?): Int? {
            val script = MediaScript(
                durationUs = 180_000_000,
                variants = variants,
                linkBitsPerSecond = { 4_950_000 },
                measuredBitsPerSecond = measured,
                liveHoldBack = holdBack,
            )
            val harness = CoreHarness(this, script = script)
            harness.openThroughIo { LinkIo(script, harness.clock) }
            harness.core.play()
            harness.run(25.seconds)
            return harness.core.snapshots.value.tracks.selectedVariant.also { harness.close() }
        }
        assertEquals(0, chosen(measured = 7_000_000, holdBack = 3.seconds), "the link carries the variant")
        assertEquals(1, chosen(measured = 2_000_000, holdBack = 3.seconds), "the link does not")
        assertEquals(1, chosen(measured = 7_000_000, holdBack = null), "any other stream is judged by what it reads")
    }

    @Test
    fun aStepUpNeverPassesTheItemsCap() = runTest {
        val script = MediaScript(durationUs = 120_000_000, variants = variants, linkBitsPerSecond = { 50_000_000 })
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.open(
            MediaItem("scripted://media", io = { LinkIo(script, harness.clock) }, demux = DemuxPolicy(maxBitrate = 1_000_000)),
        )
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant, "the cap chose the lower variant")
        harness.core.play()
        harness.run(70.seconds)
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant, "the fast link did not pass the cap")
        assertEquals(1, harness.backend.openCalls, "nothing opened the stream again")
        harness.close()
    }

    private val ladder = listOf(
        StreamVariant(index = 0, bitrate = 800_000, width = 640, height = 360),
        StreamVariant(index = 1, bitrate = 2_500_000, width = 1280, height = 720),
        StreamVariant(index = 2, bitrate = 5_000_000, width = 1920, height = 1080),
    )

    /** The open hands the source what the renderer draws into, unless the item says itself (#447). */
    @Test
    fun theOpenTellsTheSourceWhatTheRendererDrawsInto() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000, variants = ladder))
        val renderer = assertNotNull(harness.renderer)
        renderer.outputSizeOverride = VideoSize(1280, 720)
        renderer.showsHdrOverride = true
        harness.openWithRenderer()
        assertEquals(VariantFit(drawnWidth = 1280, drawnHeight = 720, showsHdr = true), harness.backend.lastOpenedItem?.demux?.fit)
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant, "the 720p view did not get the 720p variant")
        harness.close()

        val toneMapped = CoreHarness(this, config = PlayerConfig(hdrPolicy = HdrPolicy.ToneMap), script = MediaScript(durationUs = 30_000_000, variants = ladder))
        assertNotNull(toneMapped.renderer).showsHdrOverride = true
        toneMapped.openWithRenderer()
        assertEquals(false, toneMapped.backend.lastOpenedItem?.demux?.fit?.showsHdr, "a player that tone maps asked for HDR")
        toneMapped.close()

        val own = CoreHarness(this, script = MediaScript(durationUs = 30_000_000, variants = ladder))
        assertNotNull(own.renderer).outputSizeOverride = VideoSize(640, 360)
        own.attachRenderer()
        own.core.open(MediaItem("scripted://media", demux = DemuxPolicy(fit = VariantFit())))
        assertEquals(VariantFit(), own.backend.lastOpenedItem?.demux?.fit, "the item's own fit was replaced")
        assertEquals(2, own.core.snapshots.value.tracks.selectedVariant)
        own.close()
    }

    /**
     * A stream opened before its view had a size takes the top rung, and steps down to the view
     * once it has one (#600). Nothing corrected it before, so a phone played 2160p for good.
     */
    @Test
    fun aViewThatGetsItsSizeAfterTheOpenStepsTheVariantDownToIt() = runTest {
        val script = MediaScript(durationUs = 240_000_000, variants = ladder, linkBitsPerSecond = { 50_000_000 })
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", io = { LinkIo(script, harness.clock) }))
        assertEquals(2, harness.core.snapshots.value.tracks.selectedVariant, "with no size the open took the top rung")
        harness.core.play()
        harness.run(5.seconds)

        assertNotNull(harness.renderer).outputSizeOverride = VideoSize(640, 360)
        harness.run(70.seconds)
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant, "the variant did not follow the view down to 360p")
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
    }

    /**
     * With the picture off nobody sees the video, so the stream moves to its cheapest variant, and
     * back to the one before when the picture is on again (#595). A parked picture kept the top
     * rung downloading.
     */
    @Test
    fun aParkedPictureMovesTheStreamToItsCheapestVariantAndBack() = runTest {
        val script = MediaScript(durationUs = 240_000_000, variants = ladder, linkBitsPerSecond = { 50_000_000 })
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        assertNotNull(harness.renderer).outputSizeOverride = VideoSize(1920, 1080)
        harness.core.open(MediaItem("scripted://media", io = { LinkIo(script, harness.clock) }))
        assertEquals(2, harness.core.snapshots.value.tracks.selectedVariant)
        harness.core.play()
        harness.run(5.seconds)

        harness.core.post(io.github.yuroyami.kiteplayer.internal.CoreCommand.SetVideoEnabled(false, kotlinx.coroutines.CompletableDeferred()))
        harness.run(10.seconds)
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant, "the parked picture kept its 1080p rung")
        harness.run(70.seconds)
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant, "the stream climbed while nobody saw it")

        harness.core.post(io.github.yuroyami.kiteplayer.internal.CoreCommand.SetVideoEnabled(true, kotlinx.coroutines.CompletableDeferred()))
        harness.run(10.seconds)
        assertEquals(2, harness.core.snapshots.value.tracks.selectedVariant, "the picture came back on the cheapest rung")
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
    }

    /**
     * A quality step skips a variant this build cannot decode (#625), such as the E-AC-3 copy of a
     * tier on the web, which played the picture in silence.
     */
    @Test
    fun aStepDownPassesOverAVariantThatDoesNotDecode() = runTest {
        val three = listOf(
            StreamVariant(index = 0, bitrate = 5_000_000, width = 1920, height = 1080),
            StreamVariant(index = 1, bitrate = 2_500_000, width = 1280, height = 720),
            StreamVariant(index = 2, bitrate = 800_000, width = 640, height = 360),
        )
        val script = MediaScript(
            durationUs = 60_000_000,
            variants = three,
            undecodableVariants = setOf(1),
            readDelayUsByVariant = mapOf(0 to 200_000L),
        )
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(15.seconds)
        val lowered = harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.VariantLowered>()
        assertEquals(listOf(0 to 2), lowered.map { it.from to it.to }, "the step went onto a variant that does not decode: $lowered")
        assertEquals(2, harness.core.snapshots.value.tracks.selectedVariant)
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
    }

    /** A fast link steps up only as far as the view, and further once the view grows (#447). */
    @Test
    fun aStepUpStopsAtTheDrawnSizeAndRisesWithTheView() = runTest {
        val script = MediaScript(durationUs = 240_000_000, variants = ladder, linkBitsPerSecond = { 50_000_000 })
        val harness = CoreHarness(this, script = script)
        val renderer = assertNotNull(harness.renderer)
        // Below 360p, so the open takes it, and a lower step than the view would allow.
        renderer.outputSizeOverride = VideoSize(640, 360)
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", io = { LinkIo(script, harness.clock) }))
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant)
        harness.core.play()
        harness.run(70.seconds)
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant, "the step up passed the 360p view")

        renderer.outputSizeOverride = VideoSize(1920, 1080)
        harness.run(120.seconds)
        assertEquals(2, harness.core.snapshots.value.tracks.selectedVariant, "the step up did not follow the view to 1080p")
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
    }

    /** A step stays in the range that plays, so an SDR stream never steps up into the HDR ladder (#447). */
    @Test
    fun aStepUpStaysWithinTheDynamicRangeThatPlays() = runTest {
        val mixed = listOf(
            StreamVariant(index = 0, bitrate = 800_000, width = 640, height = 360),
            StreamVariant(index = 1, bitrate = 5_000_000, width = 1920, height = 1080),
            StreamVariant(index = 2, bitrate = 9_000_000, width = 1920, height = 1080, hdr = true),
        )
        val script = MediaScript(durationUs = 240_000_000, variants = mixed, linkBitsPerSecond = { 50_000_000 })
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", io = { LinkIo(script, harness.clock) }))
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant, "a renderer that tone maps did not get SDR")
        harness.core.play()
        harness.run(150.seconds)
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant, "the SDR stream stepped into the HDR ladder")
        harness.close()
    }

    /**
     * A display that reports HDR after the open moves the stream to its HDR rung, and back to SDR
     * when it stops (#600). The open ran before the view described its display, took the SDR rung,
     * and no step ever changed the range.
     */
    @Test
    fun aDisplayThatReportsHdrAfterTheOpenMovesTheStreamToItsHdrRung() = runTest {
        val mixed = listOf(
            StreamVariant(index = 0, bitrate = 800_000, width = 640, height = 360),
            StreamVariant(index = 1, bitrate = 5_000_000, width = 1920, height = 1080),
            StreamVariant(index = 2, bitrate = 9_000_000, width = 1920, height = 1080, hdr = true),
        )
        val script = MediaScript(durationUs = 240_000_000, variants = mixed, linkBitsPerSecond = { 50_000_000 })
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", io = { LinkIo(script, harness.clock) }))
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant, "with no HDR answer the open took SDR")
        harness.core.play()
        harness.run(5.seconds)

        assertNotNull(harness.renderer).showsHdrOverride = true
        harness.run(30.seconds)
        assertEquals(2, harness.core.snapshots.value.tracks.selectedVariant, "the stream stayed SDR on an HDR display")

        assertNotNull(harness.renderer).showsHdrOverride = false
        harness.run(30.seconds)
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant, "the stream stayed HDR on a display that stopped showing it")
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
    }

    /** The guard on Android's view draws in standard range, so the SDR variant is the one to play (#1402). */
    @Test
    fun aFlashGuardThatNeedsStandardRangeMovesTheStreamToSdr() = runTest {
        val mixed = listOf(
            StreamVariant(index = 0, bitrate = 5_000_000, width = 1920, height = 1080),
            StreamVariant(index = 1, bitrate = 9_000_000, width = 1920, height = 1080, hdr = true),
        )
        val script = MediaScript(durationUs = 240_000_000, variants = mixed, linkBitsPerSecond = { 50_000_000 })
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        val renderer = assertNotNull(harness.renderer)
        renderer.showsHdrOverride = true
        renderer.guardWantsStandardRange = true
        harness.core.open(MediaItem("scripted://media", io = { LinkIo(script, harness.clock) }))
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant)
        harness.core.play()
        harness.run(5.seconds)

        KitePlayer(harness.core).setFlashGuard(FlashGuard.On)
        harness.run(30.seconds)
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant, "the stream stayed HDR under the guard")
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
    }

    @Test
    fun aVariantTheCallerChoseIsNotRaised() = runTest {
        val script = MediaScript(durationUs = 120_000_000, variants = variants, linkBitsPerSecond = { 50_000_000 })
        val harness = CoreHarness(this, script = script)
        harness.openThroughIo { LinkIo(script, harness.clock) }
        harness.core.selectVariant(1)
        harness.core.play()
        harness.run(70.seconds)
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant, "a chosen variant stays")
        harness.close()
    }

    /** A quality step moves the stream and not the time: the position in a later run stays (#1102). */
    @Test
    fun aVariantChangedInPlaceLeavesThePositionInALaterRun() = runTest {
        val runs = listOf(
            io.github.yuroyami.kiteplayer.spi.SourceRun("r0", Pts(20_000_000)),
            io.github.yuroyami.kiteplayer.spi.SourceRun("r1", Pts(20_000_000)),
        )
        fun scriptOf(index: Int) = MediaScript(
            durationUs = 20_000_000, videoCodec = "codec-$index", variants = variants, variantsMovedInPlace = setOf(0, 1),
            streamRuns = { io.github.yuroyami.kiteplayer.spi.SourceRuns(runs, index, Pts(20_000_000), live = false) },
        )
        val harness = CoreHarness(this, script = scriptOf(0))
        harness.backend.scriptFor = { scriptOf(if (it.demux.streamRun == "r1") 1 else 0) }
        harness.openWithRenderer()
        harness.core.play()
        harness.core.seek(Pts(25_000_000), SeekMode.Precise)
        harness.run(500.milliseconds)
        val before = harness.core.position()
        harness.core.selectVariant(1)
        val after = harness.core.position()
        assertTrue((after - before).inWholeMilliseconds in 0L..1_000L, "the position moved from $before to $after")
        harness.close()
    }

    private fun CoreHarness.lowered() =
        core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.VariantLowered>().map { it.from to it.to }

    /** A step in place starts the measure of the link again, so one slow link makes one step (#1168). */
    @Test
    fun oneSlowLinkMakesOneStepWithAChangeInPlaceAndWithAReopen() = runTest {
        for (inPlace in listOf(setOf(0, 1, 2, 3), emptySet())) {
            val script = MediaScript(
                durationUs = 120_000_000,
                variants = listOf(5_000_000L, 3_000_000L, 1_500_000L, 600_000L)
                    .mapIndexed { index, bits -> StreamVariant(index = index, bitrate = bits) },
                variantsMovedInPlace = inPlace,
                linkBitsPerSecond = { 4_500_000 },
            )
            val harness = CoreHarness(this, script = script)
            harness.openThroughIo { LinkIo(script, harness.clock) }
            harness.core.play()
            harness.run(20.seconds)
            assertEquals(listOf(0 to 1), harness.lowered(), "with $inPlace moved in place")
            harness.close()
        }
    }

    /** A stream with sound only steps down on a slow link as one with a picture does (#1173). */
    @Test
    fun aRadioStreamStepsDownOnASlowLink() = runTest {
        // One audio packet is about 21 ms of sound, so 60 ms for each read is about three times too slow.
        val script = MediaScript(
            durationUs = 60_000_000,
            hasVideo = false,
            variants = listOf(StreamVariant(index = 0, bitrate = 320_000), StreamVariant(index = 1, bitrate = 64_000)),
            readDelayUsByVariant = mapOf(0 to 60_000L),
        )
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(30.seconds)
        assertEquals(listOf(0 to 1), harness.lowered())
        harness.close()
    }

    @Test
    fun aRadioStreamStepsUpOnAFastLink() = runTest {
        val script = MediaScript(
            durationUs = 60_000_000,
            hasVideo = false,
            variants = listOf(StreamVariant(index = 0, bitrate = 64_000), StreamVariant(index = 1, bitrate = 320_000)),
            linkBitsPerSecond = { 5_000_000 },
        )
        val harness = CoreHarness(this, script = script)
        harness.openThroughIo { LinkIo(script, harness.clock) }
        harness.core.play()
        harness.run(30.seconds)
        assertEquals(1, harness.core.snapshots.value.tracks.selectedVariant)
        harness.close()
    }

    /** The quality steps of one queue item say nothing of the next, with or without a gap (#1467). */
    @Test
    fun aVariantPinnedForTheNextItemStaysAfterTheItemBeforeWasLowered() = runTest {
        for (gapless in listOf(true, false)) {
            val script = MediaScript(
                durationUs = 30_000_000,
                variants = listOf(StreamVariant(index = 0, bitrate = 5_000_000), StreamVariant(index = 1, bitrate = 800_000)),
                readDelayUsByVariant = mapOf(0 to 20_000L),
            )
            val harness = CoreHarness(this, script = script, config = PlayerConfig(queue = QueueConfig(gapless = gapless)))
            harness.attachRenderer()
            val pinned = MediaItem("scripted://second", demux = DemuxPolicy(variant = 0))
            harness.core.openQueue(listOf(MediaItem("scripted://first"), pinned), 0)
            harness.core.play()
            harness.run(70.seconds)
            assertEquals(1, harness.core.snapshots.value.queueIndex)
            assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant, "gapless $gapless")
            harness.close()
        }
    }

    /** The player's limits change under a playing item, with the automatic choice still on (#1175). */
    @Test
    fun theVariantLimitsChangeWhileTheItemPlays() = runTest {
        val script = MediaScript(durationUs = 200_000_000, variants = ladder, linkBitsPerSecond = { 50_000_000 })
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", io = { LinkIo(script, harness.clock) }))
        harness.core.play()
        harness.run(2.seconds)
        val selected = { harness.core.snapshots.value.tracks.selectedVariant }
        assertEquals(2, selected(), "no limit yet")
        harness.core.setVariantLimits(maxBitrate = null, maxVideoHeight = 480)
        harness.run(5.seconds)
        assertEquals(0, selected(), "the largest variant inside the limit")
        harness.core.setVariantLimits(null, null)
        harness.run(90.seconds)
        assertEquals(2, selected(), "the fast link takes it up again")

        harness.core.pause()
        harness.run(1.seconds)
        harness.core.setVariantLimits(maxBitrate = 100_000, maxVideoHeight = null)
        harness.run(1.seconds)
        harness.core.play()
        harness.run(5.seconds)
        assertEquals(0, selected(), "none is inside, so the lowest one plays")
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    /** The steps climb by the score of the service, and never into a 3D version (#1709). */
    @Test
    fun theStepsFollowTheScoreAndKeepTheLayout() = runTest {
        val scored = listOf(
            StreamVariant(0, 1_000_000, 640, 360, score = 1.0),
            StreamVariant(1, 9_000_000, 1920, 1080, score = 2.0),
            StreamVariant(2, 6_000_000, 1920, 1080, score = 3.0),
            StreamVariant(3, 5_000_000, 1920, 1080, score = 4.0, videoLayout = "CH-STEREO"),
        )
        val script = MediaScript(durationUs = 240_000_000, variants = scored, linkBitsPerSecond = { 50_000_000 })
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", io = { LinkIo(script, harness.clock) }))
        harness.core.play()
        harness.run(100.seconds)
        assertEquals(2, harness.core.snapshots.value.tracks.selectedVariant)
        harness.close()
    }

    /** The next version by score can be a heavy one in an older codec, with a better and lighter one behind it (#1709). */
    @Test
    fun aStepPassesAVersionThatTheLinkDoesNotCarry() = runTest {
        val scored = listOf(
            StreamVariant(0, 1_000_000, 640, 360, score = 1.0),
            StreamVariant(1, 9_000_000, 1920, 1080, codecs = "avc1.640028", score = 2.0),
            StreamVariant(2, 5_000_000, 1920, 1080, codecs = "hvc1.2.4.L123", score = 3.0),
        )
        val script = MediaScript(durationUs = 240_000_000, variants = scored, linkBitsPerSecond = { 8_000_000 })
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", io = { LinkIo(script, harness.clock) }))
        harness.core.play()
        // From the bottom, as after a stretch on a slow link.
        harness.core.setVariantLimits(maxBitrate = 2_000_000, maxVideoHeight = null)
        harness.run(30.seconds)
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant)
        harness.core.setVariantLimits(maxBitrate = null, maxVideoHeight = null)
        harness.run(100.seconds)
        assertEquals(2, harness.core.snapshots.value.tracks.selectedVariant)
        harness.close()
    }

    /** The open takes the version with Dolby Vision on top of the same picture, and so does a display that turns to HDR later (#1709). */
    @Test
    fun aDisplayThatTurnsToHdrGetsTheVersionWithDolbyVisionOnTop() = runTest {
        val mixed = listOf(
            StreamVariant(0, 5_000_000, 1920, 1080),
            StreamVariant(1, 9_000_000, 1920, 1080, hdr = true),
            StreamVariant(2, 8_500_000, 1920, 1080, hdr = true, supplementalCodecs = "dvh1.08.07/db4h"),
            StreamVariant(3, 3_000_000, 1280, 720, hdr = true, supplementalCodecs = "dvh1.08.07/db4h"),
        )
        val script = MediaScript(durationUs = 240_000_000, variants = mixed, linkBitsPerSecond = { 50_000_000 })
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", io = { LinkIo(script, harness.clock) }))
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant)
        harness.core.play()
        harness.run(5.seconds)
        assertNotNull(harness.renderer).showsHdrOverride = true
        harness.run(60.seconds)
        assertEquals(2, harness.core.snapshots.value.tracks.selectedVariant)
        harness.close()
    }

    /** The same picture without the Dolby Vision that plays is no step up, also where the service ranks only some versions (#1709). */
    @Test
    fun noStepLosesTheDolbyVisionThatPlays() = runTest {
        for (score in listOf(null, 1.0)) {
            val mixed = listOf(
                StreamVariant(0, 8_500_000, 1920, 1080, hdr = true, supplementalCodecs = "dvh1.08.07/db4h"),
                StreamVariant(1, 9_000_000, 1920, 1080, hdr = true, score = score),
            )
            val script = MediaScript(durationUs = 240_000_000, variants = mixed, linkBitsPerSecond = { 50_000_000 })
            val harness = CoreHarness(this, script = script)
            harness.attachRenderer()
            assertNotNull(harness.renderer).showsHdrOverride = true
            harness.core.setVariantLimits(maxBitrate = 8_600_000, maxVideoHeight = null)
            harness.core.open(MediaItem("scripted://media", io = { LinkIo(script, harness.clock) }))
            assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant)
            harness.core.play()
            harness.core.setVariantLimits(maxBitrate = null, maxVideoHeight = null)
            harness.run(100.seconds)
            assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant, "score $score")
            harness.close()
        }
    }

    /** Sound alone has no layout, so what comes after it is the flat picture that an open would take (#1709). */
    @Test
    fun theStepUpFromSoundAloneTakesTheFlatPicture() = runTest {
        val ladder = listOf(
            StreamVariant(0, 64_000, codecs = "mp4a.40.2"),
            StreamVariant(1, 2_000_000, 1280, 720, videoLayout = "CH-STEREO"),
            StreamVariant(2, 3_000_000, 1280, 720),
        )
        val script = MediaScript(durationUs = 240_000_000, variants = ladder, linkBitsPerSecond = { 50_000_000 })
        val harness = CoreHarness(this, script = script)
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", io = { LinkIo(script, harness.clock) }))
        harness.core.play()
        harness.core.setVariantLimits(maxBitrate = 100_000, maxVideoHeight = null)
        harness.run(60.seconds)
        assertEquals(0, harness.core.snapshots.value.tracks.selectedVariant)
        harness.core.setVariantLimits(maxBitrate = null, maxVideoHeight = null)
        harness.run(100.seconds)
        assertEquals(2, harness.core.snapshots.value.tracks.selectedVariant)
        harness.close()
    }

    @Test
    fun aVariantTellsItsLayout() {
        val half = StreamVariant(0, 1, videoLayout = "CH-STEREO/PROJ-HEQU,CH-MONO")
        assertEquals(true to 180, half.isStereo3d to half.degrees)
        assertEquals(360, half.copy(videoLayout = "PROJ-EQUI").degrees)
        val flat = StreamVariant(0, 1)
        assertEquals(false to null, flat.isStereo3d to flat.degrees)
    }
}
