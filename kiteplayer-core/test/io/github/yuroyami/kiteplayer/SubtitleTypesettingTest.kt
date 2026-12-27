@file:OptIn(KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.fittedMargins
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.MediaAttachment
import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.SubtitleTypesetter
import io.github.yuroyami.kiteplayer.spi.SubtitleTypesetterProvider
import io.github.yuroyami.kiteplayer.spi.SubtitleTypesetters
import io.github.yuroyami.kiteplayer.spi.TypesetFrame
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.SubtitleFont
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The typesetting lane in virtual time, against a recording fake of the engine: an ASS track is
 * routed to the installed typesetter and the snapshot says so, the Kotlin tier stays in charge when
 * typesetting is off or the engine cannot start, an animated cue re-renders as time advances, a
 * seek keeps the events and re-feeds, fonts arrive before the header, and deselecting withdraws the images.
 */
class SubtitleTypesettingTest {

    /** Records every call and answers a render whose pixels change every [animationStepMillis]. */
    private class FakeTypesetter(private val animationStepMillis: Long = Long.MAX_VALUE) : SubtitleTypesetter {
        val headers = mutableListOf<ByteArray>()
        val documents = mutableListOf<ByteArray>()
        val events = mutableListOf<String>()
        val fonts = mutableListOf<String>()
        val order = mutableListOf<String>()
        var clears = 0
        var renders = 0
        var lastFrame: TypesetFrame? = null
        var closed = false
        private var lastKey: Long = Long.MIN_VALUE

        override fun openTrack(header: ByteArray) {
            headers += header
            order += "header"
        }

        override fun openDocument(script: ByteArray) {
            documents += script
            order += "document"
        }

        override fun addEvent(payload: ByteArray, startMillis: Long, durationMillis: Long) {
            events += "${payload.decodeToString()}@$startMillis+$durationMillis"
        }

        override fun clearEvents() {
            clears++
            lastKey = Long.MIN_VALUE
        }

        override fun addFont(name: String, data: ByteArray) {
            fonts += name
            order += "font:$name"
        }

        val styles = mutableListOf<io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride?>()

        override fun setStyleOverride(style: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride?) {
            styles += style
        }

        override fun render(timeMillis: Long, frame: TypesetFrame): List<OverlayImage>? {
            renders++
            lastFrame = frame
            // Visible from 1 s to 3 s of media, like the scripted cue; the key changes with time
            // only when animating, so a static line answers "unchanged" after its first frame.
            val visible = timeMillis in 1_000 until 3_000
            val key = if (!visible) -1L else if (animationStepMillis == Long.MAX_VALUE) 1L else timeMillis / animationStepMillis
            if (key == lastKey) return null
            lastKey = key
            if (!visible) return emptyList()
            val pixels = ByteArray(2 * 2 * 4) { (key and 0x7F).toByte() }
            return listOf(OverlayImage(x = frame.marginLeft, y = frame.height - frame.marginBottom - 2, bitmap = RgbaBitmap(2, 2, pixels)))
        }

        override fun close() {
            closed = true
        }
    }

    private class FakeProvider(
        override val id: String = "test.typesetter",
        private val factory: () -> SubtitleTypesetter?,
    ) : SubtitleTypesetterProvider {
        var created = 0
        val instances = mutableListOf<SubtitleTypesetter>()
        override fun create(): SubtitleTypesetter? {
            created++
            return factory()?.also { instances += it }
        }
    }

    private fun cue(startMs: Long, endMs: Long, text: String) = SubtitleCue.Text(
        startMicros = startMs * 1000,
        endMicros = endMs * 1000,
        spans = listOf(StyledSpan(text)),
    )

    private val header = "[Script Info]\nScriptType: v4.00+\nPlayResX: 640\nPlayResY: 360\n".encodeToByteArray()

    private fun assScript(
        cues: List<SubtitleCue> = listOf(cue(1_000, 3_000, "typeset me")),
        attachments: List<MediaAttachment> = emptyList(),
        videoColor: ColorSpaceInfo? = null,
        size: VideoSize? = null,
        turn: Int = 0,
    ) = MediaScript(
        // The scripted stream says 1920x1080, so the size changes while it plays.
        videoFrameSize = size?.let { { at -> if (at < 500_000) VideoSize(1920, 1080) else it } },
        videoRotationDegrees = turn,
        durationUs = 6_000_000,
        videoColor = videoColor,
        subtitleCues = cues,
        subtitleCodec = "ass",
        subtitleHeader = header,
        attachments = attachments,
    )

    private fun config(
        typesetting: Boolean = true,
        fonts: List<SubtitleFont> = emptyList(),
        assColorMatching: Boolean = true,
    ) = PlayerConfig(
        subtitles = SubtitleConfig(
            preferredLanguages = listOf("eng"),
            typesetting = typesetting,
            fonts = fonts,
            assColorMatching = assColorMatching,
        ),
        progressInterval = 50.milliseconds,
    )

    @BeforeTest
    fun clearRegistry() = SubtitleTypesetters.resetForTesting()

    @AfterTest
    fun clearRegistryAfter() = SubtitleTypesetters.resetForTesting()

    @Test
    fun anAssTrackIsTypesetAndTheSnapshotNamesTheEngine() = runTest {
        val fake = FakeTypesetter()
        SubtitleTypesetters.register(FakeProvider { fake })
        val harness = CoreHarness(this, script = assScript(), config = config())
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1500.milliseconds)

        assertEquals("test.typesetter", harness.core.snapshots.value.subtitleTypesetter)
        assertEquals(1, fake.headers.size, "the track header never reached the typesetter")
        assertContentEquals(header, fake.headers.single())
        assertEquals(listOf("0,0,Default,,0,0,0,,typeset me@1000+2000"), fake.events)
        val shown = harness.renderer!!.overlays.filterNotNull().filter { it.images.isNotEmpty() }
        assertTrue(shown.isNotEmpty(), "the typeset image never reached the renderer")
        assertEquals(2, shown.first().images.single().bitmap.width, "the image on the glass is not the typesetter's")
        assertTrue(harness.output.rasterizedCueTexts.isEmpty(), "the rasterizer drew a track the typesetter owns")
        assertTrue(harness.core.snapshots.value.tracks.selectedSubtitle != null)

        harness.run(2.seconds)
        val last = harness.renderer!!.overlays.filterNotNull().last()
        assertTrue(last.images.isEmpty(), "the typeset image did not clear after its cue ended")
        harness.close()
        assertTrue(fake.closed, "closing the player did not close the typesetter")
    }

    // An app's filter changes the lines that libass draws too, also when it answers late (#1638).
    @Test
    fun theTypesetterGetsTheLinesThatAFilterMade() = runTest {
        for (late in listOf(false, true)) {
            val fake = FakeTypesetter()
            SubtitleTypesetters.resetForTesting()
            SubtitleTypesetters.register(FakeProvider { fake })
            val harness = CoreHarness(this, script = assScript(listOf(cue(1_000, 3_000, "typeset me"), cue(4_000, 5_000, "hide me"))), config = config())
            val player = KitePlayer(harness.core)
            player.setSubtitleLineFilter { _, line ->
                if (late) kotlinx.coroutines.delay(1_500)
                if (line.plainText == "hide me") emptyList() else listOf(line.withText("changed"), line.withText("and more"))
            }
            harness.openWithRenderer()
            player.play()
            harness.run(1_200.milliseconds)
            val changed = listOf("0,0,Default,,0,0,0,,changed@1000+2000", "1,0,Default,,0,0,0,,and more@1000+2000")
            if (late) {
                assertEquals(listOf("0,0,Default,,0,0,0,,typeset me@1000+2000"), fake.events)
                harness.run(800.milliseconds)
                assertTrue(fake.clears > 0, "the typesetter still has the line that the answer replaced")
                assertEquals(changed, fake.events.takeLast(2))
            } else {
                assertEquals(changed, fake.events)
            }
            harness.run(3.seconds)
            assertTrue(fake.events.none { "hide me" in it })
            // Without the filter the rest of the track is the author's again.
            player.setSubtitleLineFilter(null)
            harness.run(100.milliseconds)
            assertTrue(fake.events.any { "hide me" in it })
            harness.close()
        }
    }

    // The tags of the event would hold such a line where it was, so the typesetter does not get it (#1638).
    @Test
    fun aLineThatAFilterPlacesElsewhereIsDrawnBesideTheTypesetter() = runTest {
        val fake = FakeTypesetter()
        SubtitleTypesetters.register(FakeProvider { fake })
        val harness = CoreHarness(this, script = assScript(), config = config())
        val player = KitePlayer(harness.core)
        val top = io.github.yuroyami.kiteplayer.subtitle.CueLayout(alignment = io.github.yuroyami.kiteplayer.subtitle.CueAlignment.TopCenter)
        player.setSubtitleLineFilter { _, line -> listOf(line, line.withText("above").copy(layout = top)) }
        harness.openWithRenderer()
        player.play()
        harness.run(1_500.milliseconds)
        assertEquals(listOf("0,0,Default,,0,0,0,,typeset me@1000+2000"), fake.events)
        assertEquals(listOf("above"), harness.output.rasterizedCueTexts.last())
        harness.run(2.seconds)
        assertTrue(harness.renderer!!.overlays.filterNotNull().last().images.isEmpty(), "the line did not end")
        harness.close()
    }

    // Reading an external script again in another encoding hands the typesetter the new text (#515).
    @Test
    fun aReloadedExternalScriptReachesTheTypesetterAgain() = runTest {
        val fake = FakeTypesetter()
        SubtitleTypesetters.register(FakeProvider { fake })
        val harness = CoreHarness(this, script = MediaScript(durationUs = 6_000_000), config = config())
        harness.openWithRenderer()
        harness.core.play()
        harness.run(300.milliseconds)
        // "Dzień dobry" in windows-1250, whose ń the guess reads as the ñ of windows-1252.
        val file = "[Script Info]\nScriptType: v4.00+\n\n[Events]\nDialogue: 0,0:00:00.50,0:00:02.00,Default,,0,0,0,,Dzie"
            .encodeToByteArray() + byteArrayOf(0xF1.toByte()) + " dobry\n".encodeToByteArray()
        val io = object : MediaIo {
            private var at = 0
            override val size: Long = file.size.toLong()
            override val seekable: Boolean = true
            override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
                if (at >= file.size) return -1
                val n = minOf(length, file.size - at)
                file.copyInto(into, offset, at, at + n)
                at += n
                return n
            }
            override suspend fun seek(position: Long) {
                at = position.toInt()
            }
            override fun close() = Unit
        }
        val id = harness.core.addExternalSubtitle(SubtitleSource(uri = "memory://pl.ass", io = { io.also { it.seek(0) } }))
        harness.run(200.milliseconds)
        assertTrue("Dzie\u00F1 dobry" in fake.documents.last().decodeToString(), "the first reading is the guess")

        harness.core.reloadExternalSubtitle(id, "windows-1250")
        harness.run(200.milliseconds)
        assertEquals(2, fake.documents.size, "the typesetter never had the new reading")
        assertTrue("Dzie\u0144 dobry" in fake.documents.last().decodeToString())
        harness.close()
    }

    // A hardware decoder recovery rebuilds the session and must start a lane on it again (#212).
    @Test
    fun aDecoderRecoveryKeepsTheTypesetter() = runTest {
        val provider = FakeProvider { FakeTypesetter() }
        SubtitleTypesetters.register(provider)
        val harness = CoreHarness(
            this,
            script = assScript(),
            faults = FaultPlan().apply { videoDecodeFailsAfterFrames = 12 },
            config = config().copy(hardwareDecode = HwdecPolicy.Auto),
        )
        harness.backend.videoDecoderStatus.value = HwdecStatus.HardwareWithDownload(HwdecKind.VideoToolbox)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1500.milliseconds)

        assertEquals(2, harness.backend.openCalls, "the decoder never failed, so this proves nothing")
        assertEquals("test.typesetter", harness.core.snapshots.value.subtitleTypesetter)
        assertEquals(2, provider.created, "the recovered session has no typesetting lane")
        assertTrue(
            harness.output.rasterizedCueTexts.none { it.contains("typeset me") },
            "the Kotlin tier drew a track the typesetter owns",
        )
        harness.close()
    }

    @Test
    fun typesettingOffKeepsTheKotlinTier() = runTest {
        val provider = FakeProvider { FakeTypesetter() }
        SubtitleTypesetters.register(provider)
        val harness = CoreHarness(this, script = assScript(), config = config(typesetting = false))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1500.milliseconds)
        assertNull(harness.core.snapshots.value.subtitleTypesetter)
        assertEquals(0, provider.created, "typesetting is off and the provider was still asked")
        assertTrue(
            harness.output.rasterizedCueTexts.any { it.contains("typeset me") },
            "the Kotlin tier did not draw the cue: ${harness.output.rasterizedCueTexts}",
        )
        harness.close()
    }

    @Test
    fun aNonAssTrackNeverMeetsTheTypesetter() = runTest {
        val provider = FakeProvider { FakeTypesetter() }
        SubtitleTypesetters.register(provider)
        val harness = CoreHarness(
            this,
            script = MediaScript(durationUs = 6_000_000, subtitleCues = listOf(cue(1_000, 3_000, "plain"))),
            config = config(),
        )
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1500.milliseconds)
        assertNull(harness.core.snapshots.value.subtitleTypesetter)
        assertEquals(0, provider.created)
        assertTrue(harness.output.rasterizedCueTexts.any { it.contains("plain") })
        harness.close()
    }

    @Test
    fun anAnimatedCueRerendersWhileTimeAdvancesAndAStaticOneDoesNot() = runTest {
        val animated = FakeTypesetter(animationStepMillis = 200)
        SubtitleTypesetters.register(FakeProvider { animated })
        val harness = CoreHarness(this, script = assScript(), config = config())
        harness.openWithRenderer()
        harness.core.play()
        harness.run(2900.milliseconds)
        val shown = harness.renderer!!.overlays.filterNotNull().filter { it.images.isNotEmpty() }
        val distinct = shown.map { it.images.single().bitmap.pixels[0] }.distinct()
        // Two seconds of a cue stepping every 200 ms is ten pictures. Nine allows the sampling edges.
        assertTrue(distinct.size >= 9, "an animated cue published ${distinct.size} distinct pictures, expected about ten")
        // The cadence is bounded: one render per 40 ms video frame over about 2.9 s, plus slack for
        // the cue edges and the geometry change of the first pass.
        assertTrue(animated.renders <= 2900 / 40 + 20, "rendered ${animated.renders} times in 2.9 s")
        assertTrue(animated.renders >= 2000 / 40 / 2, "rendered only ${animated.renders} times in 2.9 s")
        harness.close()

        SubtitleTypesetters.resetForTesting()
        val still = FakeTypesetter()
        SubtitleTypesetters.register(FakeProvider { still })
        val second = CoreHarness(this, script = assScript(), config = config())
        second.openWithRenderer()
        second.core.play()
        second.run(2900.milliseconds)
        val published = second.renderer!!.overlays.filterNotNull().filter { it.images.isNotEmpty() }
        // One appearance, and no republication while the picture is unchanged: contentHash would
        // differ on every publish, so counting publications counts republications.
        assertEquals(1, published.size, "a static cue was republished ${published.size} times")
        second.close()
    }

    /**
     * Reaching an item's clip end withdraws the overlay and cancels the render job, and keeps the
     * lane. A job cancelled before it ran, here because the raster lane was held, left the lane
     * marked as running, so after a seek back no request started a render again (#884).
     */
    @Test
    fun typesettingGoesOnAfterAClipEndCancelsARenderThatHadNotStarted() = runTest {
        val animated = FakeTypesetter(animationStepMillis = 40)
        SubtitleTypesetters.register(FakeProvider { animated })
        val raster = GatedDispatcher(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        val harness = CoreHarness(this, script = assScript(), config = config(), rasterDispatcher = raster)
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://media", clip = MediaClip(Duration.ZERO, 2_000.milliseconds)))
        harness.core.play()
        harness.run(1_800.milliseconds)
        assertTrue(animated.renders > 0, "nothing was typeset before the clip's end")
        raster.held = true
        harness.run(400.milliseconds)
        raster.held = false
        harness.run(50.milliseconds)
        harness.core.seek(Pts(1_200_000L), SeekMode.Precise)
        harness.core.play()
        val before = animated.renders
        harness.run(600.milliseconds)
        assertTrue(animated.renders > before, "no render ran after the seek back: ${animated.renders} renders in all")
        harness.close()
    }

    @Test
    fun aSeekKeepsTheEventsAndTheDemuxerRefeedsThem() = runTest {
        val fake = FakeTypesetter()
        SubtitleTypesetters.register(FakeProvider { fake })
        val harness = CoreHarness(this, script = assScript(), config = config())
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1500.milliseconds)
        assertEquals(1, fake.events.size)
        harness.core.seek(Pts(200_000), SeekMode.Precise)
        harness.run(1500.milliseconds)
        assertEquals(0, fake.clears, "a line that began before the landing was thrown away (#1387)")
        assertEquals(2, fake.events.size, "the seek did not re-feed the cue: ${fake.events}")
        assertTrue(fake.events.all { it == "0,0,Default,,0,0,0,,typeset me@1000+2000" })
        harness.close()
    }

    /** A line that began before the keyframe of a seek to a new place reaches the typesetter too (#1387). */
    @Test
    fun aLineBeforeTheLandingOfASeekIsTypeset() = runTest {
        val fake = FakeTypesetter()
        SubtitleTypesetters.register(FakeProvider { fake })
        val script = MediaScript(
            durationUs = 120_000_000,
            keyframeIntervalUs = 10_000_000,
            subtitleCues = listOf(cue(70_500, 79_000, "over"), cue(78_000, 86_000, "running")),
            subtitleCodec = "ass",
            subtitleHeader = header,
            subtitlesStoredOnce = true,
        )
        val harness = CoreHarness(this, script = script, config = config())
        harness.openWithRenderer()
        harness.core.seek(Pts(82_000_000), SeekMode.Precise)
        harness.run(300.milliseconds)
        assertEquals(listOf("0,0,Default,,0,0,0,,running@78000+8000"), fake.events.toList())
        harness.close()
    }

    @Test
    fun deselectingTheTrackWithdrawsTheTypesetImagesAndClosesTheEngine() = runTest {
        val fake = FakeTypesetter()
        SubtitleTypesetters.register(FakeProvider { fake })
        val harness = CoreHarness(this, script = assScript(), config = config())
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1500.milliseconds)
        assertTrue(harness.renderer!!.overlays.filterNotNull().any { it.images.isNotEmpty() })

        val change = harness.core.selectTrack(TrackKind.Subtitle, null)
        assertIs<TrackChange.Applied>(change)
        harness.run(300.milliseconds)
        assertTrue(fake.closed, "the typesetter outlived its track")
        assertNull(harness.core.snapshots.value.subtitleTypesetter)
        val after = harness.renderer!!.overlays.filterNotNull().last()
        assertTrue(after.images.isEmpty(), "the typeset image stayed on the glass after the track was deselected")
        harness.close()
    }

    /** The first typesetter of a process loads a native library, which belongs off the actor (#1870). */
    @Test
    fun theTypesetterIsMadeOnTheRasterLane() = runTest {
        val raster = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler, "raster")
        val lane = object : kotlinx.coroutines.CoroutineDispatcher() {
            val running = kotlinx.atomicfu.atomic(false)
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: kotlinx.coroutines.Runnable) {
                raster.dispatch(context, kotlinx.coroutines.Runnable {
                    running.value = true
                    try {
                        block.run()
                    } finally {
                        running.value = false
                    }
                })
            }
        }
        val madeOnTheLane = mutableListOf<Boolean>()
        SubtitleTypesetters.register(FakeProvider { madeOnTheLane += lane.running.value; FakeTypesetter() })
        val harness = CoreHarness(this, script = assScript(), config = config(), rasterDispatcher = lane)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1500.milliseconds)
        assertEquals(listOf(true), madeOnTheLane)
        assertTrue(harness.renderer!!.overlays.filterNotNull().any { it.images.isNotEmpty() })
        harness.close()
    }

    /** A paused player makes no pass of its own, so the failure has to ask for one. */
    @Test
    fun aProviderThatCannotStartIsReportedToAPausedPlayer() = runTest {
        SubtitleTypesetters.register(FakeProvider { null })
        val harness = CoreHarness(this, script = assScript(), config = config())
        harness.openWithRenderer()
        harness.run(300.milliseconds)
        assertNull(harness.core.snapshots.value.subtitleTypesetter)
        harness.close()
    }

    @Test
    fun aProviderThatCannotStartWarnsOnceAndTheKotlinTierDraws() = runTest {
        val provider = FakeProvider { null }
        SubtitleTypesetters.register(provider)
        val harness = CoreHarness(this, script = assScript(), config = config())
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1500.milliseconds)
        val warnings = harness.events.filterIsInstance<PlayerEvent.Warning>().map { it.warning }
            .filterIsInstance<PlaybackWarning.TypesetterUnavailable>()
        assertEquals(1, warnings.size, "expected one typesetter warning, got $warnings")
        assertEquals("test.typesetter", warnings.single().provider)
        assertNull(harness.core.snapshots.value.subtitleTypesetter)
        assertTrue(harness.output.rasterizedCueTexts.any { it.contains("typeset me") }, "the fallback did not draw")
        // Reselecting the same track must not ask the broken provider again.
        val id = assertNotNull(harness.core.snapshots.value.tracks.selectedSubtitle)
        harness.core.selectTrack(TrackKind.Subtitle, null)
        harness.run(100.milliseconds)
        harness.core.selectTrack(TrackKind.Subtitle, id)
        harness.run(500.milliseconds)
        assertEquals(1, provider.created, "a refused provider was asked again")
        harness.close()
    }

    @Test
    fun configuredAndAttachedFontsReachTheTypesetterBeforeTheHeader() = runTest {
        val fake = FakeTypesetter()
        SubtitleTypesetters.register(FakeProvider { fake })
        val harness = CoreHarness(
            this,
            script = assScript(
                attachments = listOf(
                    MediaAttachment("Sign.otf", "application/vnd.ms-opentype", ByteArray(8)),
                    MediaAttachment("cover.jpg", "image/jpeg", ByteArray(8)),
                    MediaAttachment("Body.ttf", null, ByteArray(8)),
                ),
            ),
            config = config(fonts = listOf(SubtitleFont("App.ttf", ByteArray(4)))),
        )
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1200.milliseconds)
        assertEquals(listOf("font:App.ttf", "font:Sign.otf", "font:Body.ttf", "header"), fake.order)
        harness.close()
    }

    @Test
    fun theSecondaryLaneStillDrawsThroughTheRasterizerBesideTheTypesetImages() = runTest {
        val fake = FakeTypesetter()
        SubtitleTypesetters.register(FakeProvider { fake })
        val second = ScriptedSubtitleTrack(index = 7, cues = listOf(cue(1_000, 3_000, "second lane")), language = "fra")
        val script = MediaScript(
            durationUs = 6_000_000,
            subtitleCues = listOf(cue(1_000, 3_000, "typeset me")),
            subtitleCodec = "ass",
            subtitleHeader = header,
            additionalSubtitleTracks = listOf(second),
        )
        val harness = CoreHarness(this, script = script, config = config())
        harness.openWithRenderer()
        harness.core.selectSecondarySubtitle(TrackId(7))
        harness.core.play()
        harness.run(1500.milliseconds)
        val shown = harness.renderer!!.overlays.filterNotNull().filter { it.images.isNotEmpty() }
        assertTrue(shown.isNotEmpty())
        assertEquals(2, shown.last().images.size, "expected the typeset image plus the rasterized secondary cue")
        assertTrue(harness.output.rasterizedCueTexts.flatten().contains("second lane"))
        assertTrue(harness.output.rasterizedCueTexts.flatten().none { it == "typeset me" })
        harness.close()
    }

    @Test
    fun theSafeAreaMovesTheSecondaryLaneButNotTheTypesetImages() = runTest {
        // Rule 3 of docs/subtitle-placement.md: a typeset track keeps its author's placement, and
        // the cues the Kotlin tier draws beside it move inside the safe area, at once.
        val fake = FakeTypesetter()
        SubtitleTypesetters.register(FakeProvider { fake })
        val second = ScriptedSubtitleTrack(index = 7, cues = listOf(cue(1_000, 3_000, "second lane")), language = "fra")
        val script = MediaScript(
            durationUs = 6_000_000,
            subtitleCues = listOf(cue(1_000, 3_000, "typeset me")),
            subtitleCodec = "ass",
            subtitleHeader = header,
            additionalSubtitleTracks = listOf(second),
        )
        val harness = CoreHarness(this, script = script, config = config())
        harness.renderer!!.outputSizeOverride = VideoSize(1000, 500)
        harness.openWithRenderer()
        harness.core.selectSecondarySubtitle(TrackId(7))
        harness.core.play()
        harness.run(1500.milliseconds)
        val before = harness.renderer.overlays.filterNotNull().last { it.images.size == 2 }
        assertEquals(0 to 499, before.images[1].let { it.x to it.y }, "no safe area, so the whole output")

        harness.core.post(
            io.github.yuroyami.kiteplayer.internal.CoreCommand.SetSubtitleSafeArea(
                io.github.yuroyami.kiteplayer.subtitle.SubtitleSafeArea(left = 0.1f, top = 0.05f, right = 0.1f, bottom = 0.2f),
                kotlinx.coroutines.CompletableDeferred(),
            ),
        )
        harness.run(300.milliseconds)
        val after = harness.renderer.overlays.filterNotNull().last { it.images.size == 2 }
        assertEquals(
            before.images[0].let { it.x to it.y },
            after.images[0].let { it.x to it.y },
            "the typeset image must keep its author's place",
        )
        assertEquals(100 to 399, after.images[1].let { it.x to it.y }, "the secondary lane must move inside the safe area")
        harness.close()
    }

    @Test
    fun fittedMarginsFollowTheScaleMode() {
        // A 4:3 picture on a 16:9 surface sits between two pillars.
        assertContentEquals(intArrayOf(0, 0, 160, 160), fittedMargins(1280, 720, 640, 480, VideoScale.Fit))
        // A 2.39:1 picture on 16:9 sits between two bars.
        assertContentEquals(intArrayOf(138, 139, 0, 0), fittedMargins(1920, 1080, 1920, 803, VideoScale.Fit))
        // Same shape, no bars; and an odd remainder goes to the far edge.
        assertContentEquals(intArrayOf(0, 0, 0, 0), fittedMargins(1280, 720, 1920, 1080, VideoScale.Fit))
        assertContentEquals(intArrayOf(0, 0, 0, 1), fittedMargins(641, 480, 640, 480, VideoScale.Fit))
        // Fill crops the picture, and a negative margin is what it cuts off (#1343).
        assertContentEquals(intArrayOf(-120, -120, 0, 0), fittedMargins(1280, 720, 640, 480, VideoScale.Fill))
        assertContentEquals(intArrayOf(0, 0, -1593, -1593), fittedMargins(1080, 2400, 1920, 1080, VideoScale.Fill))
        assertContentEquals(intArrayOf(0, 0, 0, 0), fittedMargins(1280, 720, 1920, 1080, VideoScale.Fill))
        // Stretch pulls the script with the picture.
        assertContentEquals(intArrayOf(0, 0, 0, 0), fittedMargins(1280, 720, 640, 480, VideoScale.Stretch))
    }

    /** The colour the typesetter is told it draws over, for a stream stating [videoColor] (#499). */
    private suspend fun kotlinx.coroutines.test.TestScope.typesetColorFor(
        videoColor: ColorSpaceInfo?,
        assColorMatching: Boolean = true,
    ): ColorSpaceInfo? {
        val fake = FakeTypesetter()
        SubtitleTypesetters.register(FakeProvider { fake })
        val harness = CoreHarness(this, script = assScript(videoColor = videoColor), config = config(assColorMatching = assColorMatching))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1500.milliseconds)
        val frame = assertNotNull(fake.lastFrame, "the typesetter was never asked to render")
        harness.core.close()
        SubtitleTypesetters.resetForTesting()
        return frame.videoColor
    }

    @Test
    fun theTypesetterIsToldTheColourOfTheVideoItDrawsOver() = runTest {
        val bt709 = ColorSpaceInfo(ColorMatrix.Bt709, ColorPrimaries.Bt709, ColorTransfer.Bt709, fullRange = false)
        assertEquals(bt709, typesetColorFor(bt709))
        val fullRange601 = ColorSpaceInfo(ColorMatrix.Smpte170m, ColorPrimaries.Smpte170m, ColorTransfer.Bt709, fullRange = true)
        assertEquals(fullRange601, typesetColorFor(fullRange601))
        val sdr2020 = ColorSpaceInfo(ColorMatrix.Bt2020Ncl, ColorPrimaries.Bt2020, ColorTransfer.Bt2020Ten)
        assertEquals(sdr2020, typesetColorFor(sdr2020))
    }

    @Test
    fun aMatrixTheStreamLeavesUnstatedIsGuessedFromItsHeight() = runTest {
        // The scripted picture is 1080 lines, so the guess is BT.709.
        assertEquals(ColorMatrix.Bt709, typesetColorFor(ColorSpaceInfo.Unspecified)?.matrix)
        assertEquals(ColorMatrix.Bt709, typesetColorFor(null)?.matrix)
    }

    @Test
    fun nothingIsMatchedOverHdrOrRgbVideoOrWithTheSettingOff() = runTest {
        assertNull(typesetColorFor(ColorSpaceInfo(ColorMatrix.Bt2020Ncl, ColorPrimaries.Bt2020, ColorTransfer.Pq)))
        assertNull(typesetColorFor(ColorSpaceInfo(ColorMatrix.Bt2020Ncl, ColorPrimaries.Bt2020, ColorTransfer.Hlg)))
        assertNull(typesetColorFor(ColorSpaceInfo(ColorMatrix.Identity, fullRange = true)))
        assertNull(typesetColorFor(ColorSpaceInfo(ColorMatrix.Bt709), assColorMatching = false))
    }

    /** libass takes the shape of the pixels from the stored and the shown size (#1344). */
    @Test
    fun theTypesetterIsToldTheStoredSizeOfAnAnamorphicVideo() = runTest {
        for ((turn, expected) in listOf(0 to listOf(1024, 576, 720, 576), 90 to listOf(576, 1024, 576, 720))) {
            val fake = FakeTypesetter()
            SubtitleTypesetters.register(FakeProvider { fake })
            val script = assScript(size = VideoSize(720, 576, 64, 45), turn = turn)
            val harness = CoreHarness(this, script = script, config = config())
            harness.openWithRenderer()
            harness.core.play()
            harness.run(1500.milliseconds)
            val frame = assertNotNull(fake.lastFrame)
            assertEquals(expected, listOf(frame.videoWidth, frame.videoHeight, frame.storageWidth, frame.storageHeight), "turned by $turn")
            harness.core.close()
            SubtitleTypesetters.resetForTesting()
        }
    }

    /** The style reaches the second track while libass reports an unchanged picture, playing or paused (#1346). */
    @Test
    fun aNewStyleReachesTheSecondTrackBesideATypesetOne() = runTest {
        for (paused in listOf(false, true)) {
            SubtitleTypesetters.register(FakeProvider { FakeTypesetter() })
            val second = ScriptedSubtitleTrack(index = 7, cues = listOf(cue(1_000, 3_000, "second lane")), language = "fra")
            val script = MediaScript(
                durationUs = 6_000_000,
                subtitleCues = listOf(cue(1_000, 3_000, "typeset me")),
                subtitleCodec = "ass",
                subtitleHeader = header,
                additionalSubtitleTracks = listOf(second),
            )
            val harness = CoreHarness(this, script = script, config = config())
            harness.openWithRenderer()
            harness.core.selectSecondarySubtitle(TrackId(7))
            harness.core.play()
            harness.run(1500.milliseconds)
            if (paused) {
                harness.core.pause()
                harness.run(200.milliseconds)
            }
            val red = 0xFFFF0000.toInt()
            harness.core.post(
                io.github.yuroyami.kiteplayer.internal.CoreCommand.SetSubtitleStyle(
                    io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride(primaryColor = red),
                    kotlinx.coroutines.CompletableDeferred(),
                ),
            )
            harness.run(300.milliseconds)
            val last = harness.output.rasterizedCueStyles.last { it.isNotEmpty() }
            assertTrue(last.all { it.primaryColor == red }, "the second line kept its old style, paused $paused: $last")
            harness.close()
            SubtitleTypesetters.resetForTesting()
        }
    }

    /** A screenshot takes the picture of the typesetter, on the size of the frame, and leaves the screen as it was (#1349). */
    @Test
    fun aCaptureCarriesTheTypesetSubtitles() = runTest {
        val fake = FakeTypesetter()
        SubtitleTypesetters.register(FakeProvider { fake })
        val harness = CoreHarness(this, script = assScript(), config = config())
        harness.renderer!!.outputSizeOverride = VideoSize(1000, 500)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1500.milliseconds)

        val captured = harness.core.captureFrame(withSubtitles = true)
        val overlay = assertNotNull(captured.overlay, "the capture lost the typeset line")
        assertEquals(1, overlay.images.size)
        assertEquals(captured.size.displayWidth to captured.size.height, overlay.viewportWidth to overlay.viewportHeight)
        assertTrue(harness.output.rasterizedCueTexts.flatten().isEmpty(), "the typeset line was drawn twice")

        harness.run(300.milliseconds)
        assertEquals(1000 to 500, fake.lastFrame!!.let { it.width to it.height }, "the screen was not laid out again")
        assertTrue(harness.renderer!!.overlays.filterNotNull().last().images.isNotEmpty(), "the capture took the line off the screen")
        harness.close()
    }

    /** The viewer's style reaches the typesetter with the open, and while paused (#1350). */
    @Test
    fun theTypesetterIsToldTheViewersStyle() = runTest {
        val fake = FakeTypesetter()
        SubtitleTypesetters.register(FakeProvider { fake })
        val white = io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride(primaryColor = -1)
        val harness = CoreHarness(this, script = assScript(), config = config())
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1500.milliseconds)
        assertEquals(emptyList(), fake.styles)
        harness.core.pause()
        harness.run(200.milliseconds)
        for (style in listOf(white, null)) {
            harness.core.post(
                io.github.yuroyami.kiteplayer.internal.CoreCommand.SetSubtitleStyle(style, kotlinx.coroutines.CompletableDeferred()),
            )
            harness.run(200.milliseconds)
        }
        assertEquals(listOf(white, null), fake.styles)
        harness.close()
    }

    /** A track the typesetter gives back goes to the Kotlin tier alone, and the next one is asked for (#1363). */
    @Test
    fun aTrackTheTypesetterGivesBackIsDrawnByTheKotlinTierWithOneWarning() = runTest {
        val fake = FakeTypesetter()
        val provider = FakeProvider {
            object : SubtitleTypesetter by fake {
                override fun openTrack(header: ByteArray): Unit =
                    throw io.github.yuroyami.kiteplayer.spi.TypesetTrackRefused("no font")
            }
        }
        SubtitleTypesetters.register(provider)
        val harness = CoreHarness(this, script = assScript(), config = config())
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1500.milliseconds)
        assertTrue(harness.output.rasterizedCueTexts.any { it.contains("typeset me") }, "the fallback did not draw")
        assertNull(harness.core.snapshots.value.subtitleTypesetter)
        val id = assertNotNull(harness.core.snapshots.value.tracks.selectedSubtitle)
        harness.core.selectTrack(TrackKind.Subtitle, null)
        harness.run(100.milliseconds)
        harness.core.selectTrack(TrackKind.Subtitle, id)
        harness.run(300.milliseconds)
        assertEquals(1, provider.created, "the same track was offered twice")
        val warnings = harness.events.filterIsInstance<PlayerEvent.Warning>().map { it.warning }
            .filterIsInstance<PlaybackWarning.TypesetterUnavailable>()
        assertEquals(listOf("no font"), warnings.map { it.detail })

        val script = "[Script Info]\n[Events]\nFormat: Start, End, Text\nDialogue: 0:00:01.00,0:00:03.00,own\n"
        harness.core.addExternalSubtitle(io.github.yuroyami.kiteplayer.SubtitleSource("test://b.ass", io = MediaIo.ofBytes(script.encodeToByteArray())))
        harness.run(300.milliseconds)
        assertEquals(2, provider.created, "a second track was not offered to the typesetter")
        assertEquals("test.typesetter", harness.core.snapshots.value.subtitleTypesetter)
        harness.close()
    }
}
