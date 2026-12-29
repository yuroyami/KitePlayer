package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The public player, over a scripted session in virtual time.
 *
 * What is under test here is the outside of the engine: that the surface is the one the design fixes,
 * that every numeric input is checked at the boundary rather than deep inside a worker, that a refusal
 * is the right kind of refusal, and that the two groups of frame counters stay distinguishable. The
 * machine behind it has its own tests; this is about what an application can and cannot do with it.
 */
class KitePlayerTest {

    private fun player(harness: CoreHarness): KitePlayer = KitePlayer(harness.core)

    // ---------------------------------------------------------------------------------------------
    // Creation.
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `creating a player without backends fails typed and names what to pass`() {
        val noBackend = assertFailsWith<PlaybackException> { KitePlayer.create() }
        val backendError = noBackend.error
        assertTrue(
            backendError is PlaybackError.ConfigurationInvalid,
            "a missing backend is a configuration error and not a null pointer later: $backendError",
        )
        assertTrue(
            backendError.detail.contains("KiteFFmpegMediaBackend"),
            "the error names what to pass: ${backendError.detail}",
        )
        assertTrue(
            backendError.detail.contains("KitePlayer()"),
            "the error points at the default door: ${backendError.detail}",
        )

        val noOutput = assertFailsWith<PlaybackException> {
            KitePlayer.create(PlayerConfig(backends = Backends(backend = ScriptedBackend())))
        }
        val outputError = noOutput.error
        assertTrue(outputError is PlaybackError.ConfigurationInvalid, "and so is a missing output: $outputError")
        assertTrue(
            outputError.detail.contains("AppleOutputBackend"),
            "which also names what to pass: ${outputError.detail}",
        )
    }

    @Test
    fun `awaitClose returns when a close is asked for and not before`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        val waiter = async { player.awaitClose() }
        harness.run(200.milliseconds)
        assertFalse(waiter.isCompleted, "nothing has asked for a close yet")

        player.close()
        harness.run(200.milliseconds)
        assertTrue(waiter.isCompleted, "close() released the waiter")
        // A player that is already closing answers at once.
        player.awaitClose()
        harness.close()
    }

    @Test
    fun `awaitClose follows closeAndAwait too`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        val waiter = async { player.awaitClose() }
        harness.run(100.milliseconds)
        player.closeAndAwait()
        harness.run(100.milliseconds)
        assertTrue(waiter.isCompleted)
        harness.close()
    }

    // ---------------------------------------------------------------------------------------------
    // Input validation, D32.
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a uri open consults the resolver and the engine interposes its byte cache`() = runTest {
        var resolvedFor: String? = null
        val supplied = object : MediaIo {
            override val size: Long = 1_000L
            override val seekable: Boolean = true
            override suspend fun read(into: ByteArray, offset: Int, length: Int): Int = -1
            override suspend fun seek(position: Long) {}
            override fun close() {}
        }
        val harness = CoreHarness(
            this,
            config = PlayerConfig(
                network = NetworkConfig(
                    ioResolver = MediaIoResolver { uri ->
                        resolvedFor = uri
                        if (uri.startsWith("https://")) supplied else null
                    },
                ),
            ),
        )
        val player = player(harness)

        player.open(MediaItem("https://example.test/movie.mkv"))
        harness.run(200.milliseconds)
        assertEquals("https://example.test/movie.mkv", resolvedFor, "the resolver never saw the uri")
        val opened = harness.backend.lastOpenedItem
        // The item carries a FACTORY, and its first answer is the
        // reader the engine made for this session, which the scripted backend keeps for the test.
        val delivered = assertNotNull(harness.backend.lastReader, "the resolved reader never reached the backend")
        assertNotNull(opened?.io)
        assertNotSame(supplied, delivered, "the engine must interpose the M5 cache, not pass the reader raw")

        // A uri the resolver declines passes through untouched: local files stay on the
        // backend's own fast path.
        resolvedFor = null
        player.stop()
        harness.run(100.milliseconds)
        player.open(MediaItem("scripted://local-file"))
        harness.run(200.milliseconds)
        assertEquals("scripted://local-file", resolvedFor, "the resolver is consulted for every uri open")
        assertNull(harness.backend.lastOpenedItem?.io, "a declined uri must carry no reader")
        harness.close()
    }

    @Test
    fun `every numeric input is checked at the boundary`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        player.open(MediaItem("scripted://validation"))

        // A position. Infinity is the one a plain range check lets through, which is why it is explicit.
        assertFailsWith<IllegalArgumentException> { player.seek(Duration.INFINITE) }
        assertFailsWith<IllegalArgumentException> { player.seek((-1).seconds) }
        assertFailsWith<IllegalArgumentException> { player.requestSeek(Duration.INFINITE) }
        assertFailsWith<IllegalArgumentException> { player.requestSeek((-1).milliseconds) }

        // A rate. Zero is not a rate and infinity passes `value > 0`.
        assertFailsWith<IllegalArgumentException> { player.setSpeed(0.0) }
        assertFailsWith<IllegalArgumentException> { player.setSpeed(-1.0) }
        assertFailsWith<IllegalArgumentException> { player.setSpeed(Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { player.setSpeed(Double.NaN) }

        // A volume, whose documented range is 0 to 1. Above unity is amplification and is refused.
        assertFailsWith<IllegalArgumentException> { player.setVolume(1.5f) }
        assertFailsWith<IllegalArgumentException> { player.setVolume(-0.1f) }
        assertFailsWith<IllegalArgumentException> { player.setVolume(Float.NaN) }

        // And a value inside every range is taken and published.
        player.setVolume(0.25f)
        player.setMuted(true)
        harness.run(100.milliseconds)
        assertEquals(0.25f, player.state.value.volume)
        assertTrue(player.state.value.muted)
        harness.close()
    }

    @Test
    fun `LoopMode All is accepted and repeats the current item with no larger queue`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        player.open(MediaItem("scripted://loop"))

        // With a queue of one, or plain opened media, the whole queue IS the
        // current item, so the mode is accepted and repeats it rather than being refused.
        player.setLoop(LoopMode.All)
        harness.run(100.milliseconds)
        assertEquals(LoopMode.All, player.state.value.loop)

        player.setLoop(LoopMode.One)
        harness.run(100.milliseconds)
        assertEquals(LoopMode.One, player.state.value.loop, "the modes that exist are accepted")
        harness.close()
    }

    @Test
    fun `speed is real and the position runs at the published rate`() = runTest {
        // Long enough that four media seconds of advance sit nowhere near the end.
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        val player = player(harness)
        player.open(MediaItem("scripted://audio"))

        // A live change applies to the next audio the feeder converts; the window is generous.
        player.setSpeed(2.0)
        harness.run(3.seconds)
        assertEquals(2.0, player.state.value.speed, "an accepted rate is published")

        player.play()
        harness.run(500.milliseconds)
        val before = player.position()
        harness.run(2.seconds)
        val advanced = player.position() - before
        // Two wall seconds at 2x is four media seconds. The bound is loose on purpose: the
        // tempo stage holds splice lookahead and none of that belongs to this assertion. What
        // can never happen at a REAL 2x is 1x's advance.
        assertTrue(
            advanced >= 3.seconds,
            "two wall seconds at 2x advanced only $advanced of media",
        )
        harness.close()

        // Video-only runs at the rate too: with no audio to follow, the schedule itself paces at
        // the rate and the video clock extrapolates at it (the old build refused exactly this).
        val videoOnly = CoreHarness(
            this,
            script = MediaScript(hasAudio = false, durationUs = 30_000_000),
        )
        val silentPlayer = player(videoOnly)
        silentPlayer.open(MediaItem("scripted://video-only"))
        silentPlayer.setSpeed(2.0)
        videoOnly.run(3.seconds)
        silentPlayer.play()
        videoOnly.run(500.milliseconds)
        val silentBefore = silentPlayer.position()
        videoOnly.run(2.seconds)
        val silentAdvanced = silentPlayer.position() - silentBefore
        assertTrue(
            silentAdvanced >= 3.seconds,
            "video-only at 2x advanced only $silentAdvanced of media",
        )
        videoOnly.close()
    }

    @Test
    fun `the armed A-B loop wraps B back to A and keeps playing`() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        val player = player(harness)
        player.open(MediaItem("scripted://abloop"))

        // Arming is validated at the boundary like every other numeric input.
        assertFailsWith<IllegalArgumentException> { player.setAbLoop(a = null, b = 2.seconds) }
        assertFailsWith<IllegalArgumentException> { player.setAbLoop(a = (-1).seconds, b = 2.seconds) }
        assertFailsWith<IllegalArgumentException> { player.setAbLoop(a = 2.seconds, b = 2.seconds) }

        player.setAbLoop(a = 2.seconds, b = 4.seconds)
        harness.run(100.milliseconds)
        assertEquals(2.seconds, player.state.value.abLoopA, "the armed A is published")
        assertEquals(4.seconds, player.state.value.abLoopB, "the armed B is published")

        player.play()
        // Ten wall seconds against a two-second region. Without the loop the position sails to
        // ten; with it the position can never come to rest past B, wrap seeks included.
        var maxSeen = Duration.ZERO
        repeat(20) {
            harness.run(500.milliseconds)
            val at = player.position()
            if (at > maxSeen) maxSeen = at
        }
        assertTrue(
            maxSeen < 6.seconds,
            "the loop never wrapped: after ten wall seconds the position reached $maxSeen",
        )
        assertTrue(
            player.state.value.status.isActive,
            "the loop keeps playing; instead the player is ${player.state.value.status}",
        )
        harness.close()

        // A alone loops from A at the END of the media, which is what an armed A with no B means.
        val tail = CoreHarness(this)
        val tailPlayer = player(tail)
        tailPlayer.open(MediaItem("scripted://abloop-tail"))
        tailPlayer.setAbLoop(a = 1.seconds)
        tailPlayer.play()
        // Twelve wall seconds of four-second media: three wraps, and Ended can never hold.
        repeat(24) {
            tail.run(500.milliseconds)
            assertTrue(
                tailPlayer.state.value.status != PlaybackStatus.Ended,
                "an armed A-B loop owns the end of the media, and Ended means it let go",
            )
        }

        // Clearing gives the end of the media back to the ordinary loop mode, which is Off here.
        tailPlayer.setAbLoop(null)
        tail.run(6.seconds)
        assertEquals(
            PlaybackStatus.Ended,
            tailPlayer.state.value.status,
            "with the loop cleared the media ends like any other",
        )
        tail.close()
    }

    @Test
    fun `startPosition opens at the asked position and unseekable media warns typed`() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        val player = player(harness)
        player.open(MediaItem("scripted://start", startPosition = 12.seconds))
        // The exact landing rides the ordinary seek machine; give it its window.
        harness.run(3.seconds)
        val at = player.position()
        assertTrue(
            at >= 11.seconds && at <= 13.seconds,
            "an open with startPosition=12s must sit near 12s, sat at $at",
        )
        // And playing from there advances from there, not from zero.
        player.play()
        harness.run(1.seconds)
        assertTrue(player.position() >= 12.seconds, "playback continues from the start position")
        harness.close()

        // An unseekable source cannot start anywhere but where the container does, and says so.
        val fixed = CoreHarness(this, script = MediaScript(seekable = false))
        val fixedPlayer = player(fixed)
        fixedPlayer.open(MediaItem("scripted://start-unseekable", startPosition = 2.seconds))
        fixed.run(100.milliseconds)
        assertTrue(
            fixedPlayer.warningHistory().any { it.warning is PlaybackWarning.StartPositionIgnored },
            "ignoring the start position must be said, typed, not discovered by the position report",
        )
        assertTrue(fixedPlayer.position() < 1.seconds, "and playback stands at the container's own start")
        fixed.close()
    }

    /**
     * A finished HLS playlist that names a start point with EXT-X-START starts there (#627), and
     * the item's own start position wins over it. FFmpeg applies the tag only to a live playlist,
     * so the player started such a stream at zero.
     */
    @Test
    fun theMediaSuggestedStartIsWhereAnOpenStartsUnlessTheItemNamesOne() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000, suggestedStartUs = 12_000_000))
        val player = player(harness)
        player.open(MediaItem("scripted://suggested-start"))
        harness.run(3.seconds)
        val at = player.position()
        assertTrue(at >= 11.seconds && at <= 13.seconds, "the open must start near the 12 s the media asks for, sat at $at")
        assertTrue(player.warningHistory().none { it.warning is PlaybackWarning.StartPositionIgnored })
        harness.close()

        val own = CoreHarness(this, script = MediaScript(durationUs = 30_000_000, suggestedStartUs = 12_000_000))
        val ownPlayer = player(own)
        ownPlayer.open(MediaItem("scripted://own-start", startPosition = 4.seconds))
        own.run(3.seconds)
        val ownAt = ownPlayer.position()
        assertTrue(ownAt >= 3.seconds && ownAt <= 5.seconds, "the item's own start must win, sat at $ownAt")
        own.close()
    }

    @Test
    fun `picture controls are validated and published and reach the attached renderer`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        harness.attachRenderer()
        player.open(MediaItem("scripted://adjustments"))
        harness.run(100.milliseconds)
        assertEquals(VideoAdjustments.Identity, player.state.value.videoAdjustments, "neutral is the default")
        assertEquals(VideoAdjustments.Identity, harness.renderer?.adjustments, "told on attach, before any change")

        assertFailsWith<IllegalArgumentException> { player.setVideoAdjustments(VideoAdjustments(brightness = 1.5f)) }
        assertFailsWith<IllegalArgumentException> { player.setVideoAdjustments(VideoAdjustments(contrast = -0.1f)) }
        assertFailsWith<IllegalArgumentException> { player.setVideoAdjustments(VideoAdjustments(saturation = 3f)) }
        assertFailsWith<IllegalArgumentException> { player.setVideoAdjustments(VideoAdjustments(hueDegrees = 200f)) }

        val warm = VideoAdjustments(brightness = 0.1f, contrast = 1.2f, saturation = 0.8f, hueDegrees = -15f)
        player.setVideoAdjustments(warm)
        harness.run(100.milliseconds)
        assertEquals(warm, player.state.value.videoAdjustments, "the accepted value is published")
        assertEquals(warm, harness.renderer?.adjustments, "and the live renderer was told")

        // The framing controls travel the same road, so they are proven in the same breath.
        assertFailsWith<IllegalArgumentException> { player.setVideoTransform(VideoTransform(aspectOverride = 0f)) }
        assertFailsWith<IllegalArgumentException> { player.setVideoTransform(VideoTransform(zoom = 8f)) }
        assertFailsWith<IllegalArgumentException> { player.setVideoTransform(VideoTransform(panX = 2f)) }
        val framed = VideoTransform(aspectOverride = 16f / 9f, zoom = 1.5f, panX = 0.1f, panY = -0.1f)
        player.setVideoTransform(framed)
        harness.run(100.milliseconds)
        assertEquals(framed, player.state.value.videoTransform, "the accepted framing is published")
        assertEquals(framed, harness.renderer?.transform, "and the live renderer was told")
        harness.close()
    }

    @Test
    fun `the shown aspect follows the file's turn and keeps an override as given`() = runTest {
        // A 1920x1080 picture that the file turns a quarter shows portrait (#936).
        val harness = CoreHarness(this, script = MediaScript(videoRotationDegrees = 90))
        val player = player(harness)
        player.open(MediaItem("scripted://shown-aspect"))
        harness.run(100.milliseconds)
        assertEquals(90, player.state.value.tracks.selectedTrack(TrackKind.Video)?.rotationDegrees, "the track says its turn")
        assertEquals(9f / 16f, assertNotNull(player.state.value.shownAspect), 1e-4f, "a quarter turn shows the picture portrait")

        // Every renderer draws the override as the aspect after the turn, so it is not inverted.
        player.setVideoTransform(VideoTransform(aspectOverride = 2.35f))
        harness.run(100.milliseconds)
        assertEquals(2.35f, player.state.value.shownAspect, "the override is the shape on screen, as given")
        harness.close()
    }

    @Test
    fun `a viewer's quarter turn flips the shown aspect`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        player.open(MediaItem("scripted://viewer-turn"))
        harness.run(100.milliseconds)
        assertEquals(16f / 9f, assertNotNull(player.state.value.shownAspect), 1e-4f, "an upright picture shows at its own aspect")

        player.setVideoTransform(VideoTransform(rotationDegrees = 270))
        harness.run(100.milliseconds)
        assertEquals(9f / 16f, assertNotNull(player.state.value.shownAspect), 1e-4f, "the viewer's quarter turn shows it portrait")
        harness.close()
    }

    @Test
    fun `the pitch law is published and a live toggle is accepted on seekable media`() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        val player = player(harness)
        player.open(MediaItem("scripted://pitch"))
        harness.run(100.milliseconds)
        assertTrue(player.state.value.preservePitch, "pitch preservation is the default")

        // The toggle at speed applies live, like a speed change. The audible difference between
        // the two mechanisms is proven at the pipeline level; what belongs here is the surface:
        // the value is accepted and published.
        player.setSpeed(2.0)
        player.setPreservePitch(false)
        harness.run(3.seconds)
        assertTrue(!player.state.value.preservePitch, "the resampled law is published")
        assertEquals(2.0, player.state.value.speed, "and the rate it applies to is untouched")

        player.setPreservePitch(true)
        harness.run(3.seconds)
        assertTrue(player.state.value.preservePitch, "and the toggle comes back")
        harness.close()
    }

    @Test
    fun `the scale mode is published and reaches the attached renderer`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        harness.attachRenderer()
        player.open(MediaItem("scripted://scale"))
        harness.run(100.milliseconds)
        assertEquals(VideoScale.Fit, player.state.value.videoScale, "Fit is the default")
        assertEquals(VideoScale.Fit, harness.renderer?.scaleMode, "told on attach, before any change")

        player.setVideoScale(VideoScale.Fill)
        harness.run(100.milliseconds)
        assertEquals(VideoScale.Fill, player.state.value.videoScale)
        assertEquals(VideoScale.Fill, harness.renderer?.scaleMode, "the live renderer is told immediately")

        player.setVideoScale(VideoScale.Stretch)
        harness.run(100.milliseconds)
        assertEquals(VideoScale.Stretch, harness.renderer?.scaleMode)
        harness.close()
    }

    @Test
    fun `the render quality reaches the attached renderer while media plays`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        harness.attachRenderer()
        player.open(MediaItem("scripted://quality"))
        harness.run(100.milliseconds)
        assertEquals(RenderQuality.Off, harness.renderer?.renderQuality, "told on attach, before any change")

        val dithered = RenderQuality(dither = true)
        player.setRenderQuality(dithered)
        harness.run(100.milliseconds)
        assertEquals(dithered, player.state.value.renderQuality)
        assertEquals(dithered, harness.renderer?.renderQuality, "the live renderer is told immediately")
        harness.close()
    }

    @Test
    fun `the runtime subtitle and audio adjustments are published`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        player.open(MediaItem("scripted://adjust"))

        player.setSubtitleDelay(250.milliseconds)
        player.setSubtitleScale(1.5f)
        player.setSubtitlePosition(0.8f)
        player.setAudioDelay(80.milliseconds)
        harness.run(100.milliseconds)

        val state = player.state.value
        assertEquals(250.milliseconds, state.subtitleDelay)
        assertEquals(1.5f, state.subtitleScale)
        assertEquals(0.8f, state.subtitlePosition)
        assertEquals(80.milliseconds, state.audioDelay)

        assertFailsWith<IllegalArgumentException> { player.setSubtitleScale(0f) }
        assertFailsWith<IllegalArgumentException> { player.setSubtitleScale(Float.NaN) }
        assertFailsWith<IllegalArgumentException> { player.setSubtitlePosition(0f) }
        assertFailsWith<IllegalArgumentException> { player.setSubtitlePosition(1.2f) }
        harness.close()
    }

    @Test
    fun `KeyframeThenRefine shows the keyframe first and lands exactly`() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        val player = player(harness)
        harness.attachRenderer()
        player.open(MediaItem("scripted://two-phase"))
        harness.run(100.milliseconds)
        val before = harness.renderer!!.timestamps.size

        // 600 ms sits between the 400 ms keyframe and the 800 ms one. The two-phase promise:
        // the keyframe is PRESENTED first, then the exact frame lands, and the reported result
        // is the exact landing.
        player.seek(600.milliseconds, SeekMode.KeyframeThenRefine)
        harness.run(500.milliseconds)

        val presented = harness.renderer!!.timestamps.drop(before).map { it.micros }
        assertTrue(
            presented.contains(400_000L),
            "the keyframe at 400 ms must be shown first; presented $presented",
        )
        assertTrue(
            presented.contains(600_000L),
            "and the exact frame at 600 ms must land after it; presented $presented",
        )
        assertTrue(
            presented.indexOf(400_000L) < presented.indexOf(600_000L),
            "in that order; presented $presented",
        )
        val at = player.position()
        assertTrue(
            at >= 590.milliseconds && at <= 650.milliseconds,
            "the reported landing is the exact target, was $at",
        )
        harness.close()
    }

    @Test
    fun `speed outside the supported range is refused at the door`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        player.open(MediaItem("scripted://audio"))
        assertFailsWith<IllegalArgumentException> { player.setSpeed(0.1) }
        assertFailsWith<IllegalArgumentException> { player.setSpeed(4.5) }
        harness.run(100.milliseconds)
        assertEquals(1.0, player.state.value.speed, "a refused rate must not leak into published state")
        harness.close()
    }

    // ---------------------------------------------------------------------------------------------
    // Errors, and where they are readable from.
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a failed open throws the typed exception and the failure stays on the snapshot`() = runTest {
        val harness = CoreHarness(this)
        harness.backend.openFailure = IllegalStateException("the scripted container is corrupt")
        val player = player(harness)

        val failure = assertFailsWith<PlaybackException> { player.open(MediaItem("scripted://broken")) }
        assertTrue(
            failure.error is PlaybackError.SourceUnavailable,
            "the exception carries the typed error: ${failure.error}",
        )
        assertEquals(PlaybackStatus.Failed, player.state.value.status)
        assertSame(
            failure.error,
            player.state.value.error,
            "and the same error is retained on the snapshot, because the event stream replays nothing",
        )
        harness.close()
    }

    @Test
    fun `selectTrack reports a missing subtitle while audio can change without seeking`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        player.open(MediaItem("scripted://tracks"))

        val subtitles = assertFailsWith<UnsupportedOperationException> {
            player.selectTrack(TrackKind.Subtitle, TrackId(9))
        }
        assertTrue(
            subtitles.message?.contains("subtitle") == true,
            "the refusal names what is missing: ${subtitles.message}",
        )
        harness.close()

        val fixed = CoreHarness(this, script = MediaScript(seekable = false))
        val fixedPlayer = player(fixed)
        fixedPlayer.open(MediaItem("scripted://not-seekable"))
        assertIs<TrackChange.Applied>(fixedPlayer.selectTrack(TrackKind.Audio, null))
        assertNull(fixedPlayer.state.value.tracks.selectedAudio)
        assertEquals(1, fixed.backend.openCalls, "an audio change must not reopen a non-seekable source")
        // A real reposition still requires source seekability and remains a typed refusal.
        assertFailsWith<UnsupportedOperationException> { fixedPlayer.seek(1.seconds) }
        fixed.close()
    }

    @Test
    fun `commands after a close are refused rather than lost`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        player.open(MediaItem("scripted://closing"))
        harness.close()

        assertFailsWith<IllegalStateException> { player.play() }
        assertFailsWith<IllegalStateException> { player.pause() }
        assertFailsWith<IllegalStateException> { player.setVolume(0.5f) }
        assertFailsWith<IllegalStateException> { player.setMuted(true) }
        assertFailsWith<IllegalStateException> { player.detachRenderer() }
        // Close itself is idempotent and terminal, so it says nothing the second time.
        player.close()
    }

    @Test
    fun `awaited close returns only after teardown and publishes healthy idle`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        player.open(MediaItem("scripted://awaited-close"))

        assertEquals(0, harness.session.closeCount)
        assertTrue(!harness.sink.closed)

        player.closeAndAwait()

        assertEquals(1, harness.session.closeCount, "the backend session is closed before the facade returns")
        assertTrue(harness.sink.closed, "the audio sink is closed before the facade returns")
        assertEquals(PlaybackStatus.Idle, player.state.value.status)
        assertNull(player.state.value.error, "a healthy close must not manufacture an error")
        harness.close()
    }

    // ---------------------------------------------------------------------------------------------
    // What the flows report, D21.
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `stats keep what the schedule submitted apart from what nothing drew`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        player.attachRenderer(harness.renderer!!)
        player.open(MediaItem("scripted://stats"))
        player.play()
        harness.run(2.seconds)

        val stats = player.stats.value
        assertTrue(stats.decodedVideoFrames > 0, "frames were decoded")
        assertTrue(stats.submittedFrames > 0, "and a renderer accepted them")
        assertEquals(0, stats.headlessFrames, "with one attached, nothing was presented into the void")
        assertTrue(
            harness.renderer.count >= stats.submittedFrames,
            "the renderer's own count is the drawing truth and is never behind the engine's: " +
                "${harness.renderer.count} against ${stats.submittedFrames}",
        )
        assertEquals(MasterClock.Audio, stats.masterClock, "audio drives the clock when there is audio")
        assertEquals(0, stats.droppedFramesDecode, "nothing drops a packet before decoding it")
        // The scripted sink reports zero and says its measurement is unreliable, which is a real
        // answer rather than an unread field: a sink that cannot measure must not look like one
        // that measured zero.
        assertEquals(Duration.ZERO, stats.audioLatency)
        assertEquals(LatencyQuality.Estimated, stats.audioLatencyQuality)

        // Detached, the schedule keeps its pacing and counts the frames nothing drew, which is the whole
        // reason the two counters are separate numbers.
        val submittedBefore = stats.submittedFrames
        player.detachRenderer()
        harness.run(1_100.milliseconds)
        val after = player.stats.value
        assertTrue(after.headlessFrames > 0, "a detached player still paces frames: ${after.headlessFrames}")
        assertTrue(
            after.submittedFrames == submittedBefore || after.submittedFrames > submittedBefore,
            "and the submitted count never goes backwards",
        )
        harness.close()
    }

    @Test
    fun `stats read the renderer's lost frames and say unknown when it cannot tell`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        val recording = harness.renderer!!
        player.attachRenderer(recording)
        player.open(MediaItem("scripted://lost-frames"))
        player.play()
        harness.run(1.seconds)
        assertNull(player.stats.value.lostFrames, "a renderer with no report for each frame reads unknown, not 0")

        // Since Android 14 MediaCodec's native view reports each frame the display showed (#139).
        val reporting = object : io.github.yuroyami.kiteplayer.spi.VideoRenderer by recording {
            override val lostFrames: Long? get() = 7L
        }
        player.attachRenderer(reporting)
        harness.run(1.seconds)
        assertEquals(7L, player.stats.value.lostFrames, "the renderer's own count reaches the stats")
        harness.close()
    }

    @Test
    fun `stats publish current decoder hardware and change immediately after demotion`() = runTest {
        val harness = CoreHarness(this, config = PlayerConfig(statsInterval = 10.milliseconds))
        harness.backend.videoDecoderStatus.value = HwdecStatus.HardwareWithDownload(HwdecKind.MediaCodec)
        val player = player(harness)

        player.open(MediaItem("scripted://dynamic-hardware-status"))
        harness.run(50.milliseconds)
        assertEquals(
            HwdecStatus.HardwareWithDownload(HwdecKind.MediaCodec),
            player.stats.value.hardwareDecode,
            "stats read the live decoder path rather than assuming software",
        )

        // A real fallback changes this from the video-decode worker. The injected status uses the same
        // cross-thread-safe shape, so the actor must read it again instead of preserving the open value.
        harness.backend.videoDecoderStatus.value = HwdecStatus.Software
        harness.run(50.milliseconds)
        assertEquals(
            HwdecStatus.Software,
            player.stats.value.hardwareDecode,
            "the first stats publication after demotion must not retain a stale hardware claim",
        )
        harness.close()
    }

    @Test
    fun `position and progress come from the player and agree with each other`() = runTest {
        val harness = CoreHarness(this, config = PlayerConfig(progressInterval = 50.milliseconds))
        val player = player(harness)
        player.attachRenderer(harness.renderer!!)
        player.open(MediaItem("scripted://progress"))
        assertEquals(Duration.ZERO, player.position(), "an open lands at the start")
        assertNull(player.state.value.error)

        player.play()
        harness.run(1.seconds)
        val position = player.position()
        assertTrue(position > 500.milliseconds, "the position advanced with playback, was $position")
        val sampled = player.progress.value.position
        assertTrue(
            (position - sampled).inWholeMilliseconds in -200..200,
            "the sampled progress is the same reading one interval old: $sampled against $position",
        )

        player.pause()
        harness.run(200.milliseconds)
        val frozen = player.position()
        harness.run(1.seconds)
        assertEquals(frozen, player.position(), "a paused player's position does not move")
        harness.close()
    }

    @Test
    fun `a seek through the facade lands and the player reports where`() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        player.attachRenderer(harness.renderer!!)
        player.open(MediaItem("scripted://seek"))

        player.seek(2.seconds, SeekMode.Precise)
        val landed = player.position()
        assertTrue(
            (landed - 2.seconds).inWholeMilliseconds in -50..50,
            "a precise seek lands on its target, was $landed",
        )
        val completion = harness.events.filterIsInstance<PlayerEvent.SeekCompleted>().lastOrNull()
        assertTrue(completion != null, "and the player announced which seek completed")
        assertEquals(
            player.state.value.generation,
            completion.generation,
            "with the epoch the seek established",
        )
        harness.close()
    }

    /** The snapshot a close leaves is the one the player had, less what belongs to the item (#1225). */
    @Test
    fun aClosedPlayerKeepsEverySetting() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 3_000_000))
        val player = KitePlayer(harness.core)
        harness.openWithRenderer()
        player.setSpeed(1.5)
        player.setVolume(0.4f)
        player.setMuted(true)
        player.setBalance(-0.5f)
        player.setStereoMode(StereoMode.Mono)
        player.setNightMode(true)
        player.setCutsBlackBars(true)
        player.setPictureCrop(PictureCrop(top = 10))
        player.setDialogueLevel(3f)
        player.setPitch(2.0)
        player.setSkipSilence(true)
        player.setVideoEnabled(false)
        player.setEqualizer(EqualizerSettings(gainsDb = EqualizerSettings().gainsDb.map { 2f }))
        player.setSleepTimer(SleepTimer.EndOfItem)
        player.setLoop(LoopMode.One)
        player.setSubtitleDelay(200.milliseconds)
        player.setAudioDelay(100.milliseconds)
        harness.run(100.milliseconds)
        val open = player.state.value
        harness.close()
        val closed = player.state.value
        // What the item, its session or its generation owns goes with the close, and nothing else.
        val withoutItem = open.copy(
            status = closed.status, media = null, duration = null, durationIsEstimate = false, seekable = closed.seekable,
            videoSize = null, tracks = Tracks.Empty, chapters = emptyList(), editions = emptyList(), edition = null,
            metadata = emptyMap(), lyrics = null, audioSessionId = null, appliedReplayGainDb = null, audioOutput = null, audioRoute = null,
            shownAspect = null, subtitleTypesetter = null, generation = closed.generation, playRequested = false,
            preloadedIndex = null, reconnecting = false, dialogueSource = closed.dialogueSource,
        )
        assertEquals(withoutItem, closed)
        assertEquals(DialogueSource.None, closed.dialogueSource)
        assertEquals(-0.5f, closed.balance)
        assertEquals(SleepTimer.EndOfItem, closed.sleepTimer)
    }

    /** A point that playback never reaches makes a loop or a timer that never fires and says nothing (#1248). */
    @Test
    fun anInfiniteLoopPointOrTimerIsRefused() = runTest {
        val harness = CoreHarness(this)
        val player = player(harness)
        player.open(MediaItem("scripted://validation"))
        assertFailsWith<IllegalArgumentException> { player.setAbLoop(Duration.INFINITE, null) }
        assertFailsWith<IllegalArgumentException> { player.setAbLoop(1.seconds, Duration.INFINITE) }
        assertFailsWith<IllegalArgumentException> { player.setSleepTimer(SleepTimer.After(Duration.INFINITE)) }
        assertFailsWith<IllegalArgumentException> { player.setSleepTimer(SleepTimer.At(Duration.INFINITE)) }
        assertFailsWith<IllegalArgumentException> { player.setSleepTimer(SleepTimer.After(1.seconds), fade = Duration.INFINITE) }
        harness.close()
    }

    /** A value outside its range is refused where it is built, so no configuration can carry one (#1260). */
    @Test
    fun pictureSettingsCheckTheirValuesWhenTheyAreBuilt() {
        val refused = listOf(
            "deband range" to { RenderQuality(deband = true, debandRange = 0f) },
            "deband threshold" to { RenderQuality(debandThreshold = Float.NaN) },
            "deband grain" to { RenderQuality(debandGrain = -1f) },
            "brightness" to { VideoAdjustments(brightness = 1.01f) },
            "contrast" to { VideoAdjustments(contrast = 2.01f) },
            "hue" to { VideoAdjustments(hueDegrees = 181f) },
            "aspect" to { VideoTransform(aspectOverride = 0.05f) },
            "zoom" to { VideoTransform(zoom = 4.01f) },
            "turn" to { VideoTransform(rotationDegrees = 45) },
            "pitch" to { SphericalView(pitch = 91f) },
            "field of view" to { SphericalView(fieldOfView = 29f) },
            "yaw" to { SphericalView(yaw = Float.POSITIVE_INFINITY) },
        )
        for ((what, build) in refused) assertFailsWith<IllegalArgumentException>(what) { build() }
    }
}
