@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * "Resume where I was", handed out as one value. Every application rebuilt it by hand from the
 * queue, the index, the position, the speed, the volume and the track choices; the engine knows
 * all of it.
 */
class MementoTest {

    private fun script() = MediaScript(
        durationUs = 20_000_000,
        additionalAudioTracks = listOf(
            ScriptedAudioTrack(index = 3, marker = 0.25f, language = "jpn", title = "audio-B"),
        ),
    )

    @Test
    fun `restore on a fresh player reaches the memento's own state`() = runTest {
        val first = CoreHarness(this, script = script())
        val original = KitePlayer(first.core)
        first.attachRenderer()
        original.openQueue(listOf(MediaItem("scripted://one"), MediaItem("scripted://two")), startIndex = 1)
        original.seek(12.seconds)
        original.setSpeed(1.5)
        original.setVolume(0.4f)
        original.setMuted(true)
        original.setLoop(LoopMode.All)
        first.run(100.milliseconds)
        val japanese = original.state.value.tracks.audio.first { it.language == "jpn" }.id
        original.selectTrack(TrackKind.Audio, japanese)
        first.run(100.milliseconds)

        val memento = original.memento()
        assertEquals(1, memento.queueIndex)
        assertEquals(12.seconds, memento.position)
        assertEquals("jpn", memento.audioLanguage, "tracks are remembered by language, not by id")

        val second = CoreHarness(this, script = script())
        val restored = KitePlayer(second.core)
        second.attachRenderer()
        restored.restore(memento)
        second.run(100.milliseconds)

        val snapshot = restored.state.value
        assertEquals(PlaybackStatus.Paused, snapshot.status, "a restore ends paused, like every open")
        assertEquals(listOf("scripted://one", "scripted://two"), snapshot.queue.map { it.uri })
        assertEquals(1, snapshot.queueIndex)
        val landed = restored.position()
        assertTrue(
            (landed - 12.seconds).absoluteValue <= 40.milliseconds,
            "the position must come back within one frame, got $landed",
        )
        assertEquals(1.5, snapshot.speed)
        assertEquals(0.4f, snapshot.volume)
        assertTrue(snapshot.muted)
        assertEquals(LoopMode.All, snapshot.loop)
        val selected = snapshot.tracks.selectedAudio
        assertEquals("jpn", selected?.let { snapshot.tracks.find(it) }?.language, "the audio track was picked by language")
        assertEquals(12_000_000L, second.renderer!!.timestamps.first().micros, "nothing from before the saved place shows")
        first.close()
        second.close()
    }

    private fun memento(
        position: kotlin.time.Duration = kotlin.time.Duration.ZERO,
        speed: Double = 1.0,
        volume: Float = 1f,
        balance: Float = 0f,
        audioLanguage: String? = null,
        subtitleLanguage: String? = null,
    ) = PlayerMemento(
        queue = listOf(MediaItem("scripted://one")),
        queueIndex = 0,
        position = position,
        speed = speed,
        preservePitch = true,
        volume = volume,
        muted = false,
        loop = LoopMode.Off,
        shuffle = false,
        subtitleDelay = kotlin.time.Duration.ZERO,
        audioDelay = kotlin.time.Duration.ZERO,
        audioLanguage = audioLanguage,
        subtitleLanguage = subtitleLanguage,
        subtitlesOff = false,
        balance = balance,
    )

    /** The time before a skip and the links of an ad, one of which has none (#1594). */
    @Test
    fun theSkipTimeAndTheLinksOfABreakComeBack() {
        val ads = List(3) { MediaItem("scripted://ad") }
        val asked = Interstitial(3.seconds, ads, skipAfter = 5.seconds, assetSkipAfter = listOf(2.seconds, Duration.INFINITE), links = listOf(null, "https://shop.test/a?b=c"))
        val saved = memento().let { it.copy(queue = listOf(it.queue.single().copy(interstitials = listOf(asked)))) }
        assertEquals(listOf(asked), PlayerMemento.fromProperties(saved.asProperties()).queue.single().interstitials)
    }

    // A memento from a player that allowed a boost still restores, at this player's ceiling (#213).
    @Test
    fun `a volume above this player's ceiling restores at the ceiling`() = runTest {
        val harness = CoreHarness(this, script = script())
        val player = KitePlayer(harness.core)
        harness.attachRenderer()
        player.restore(memento(volume = 1.5f))
        harness.run(100.milliseconds)
        assertEquals(PlaybackStatus.Paused, player.state.value.status)
        assertEquals(1f, player.state.value.volume, "the volume must be clamped to the default ceiling of 1")
        harness.close()
    }

    // Japanese audio by default and a dub, a full English subtitle track and a forced signs track
    // in the dub's language. The restored dub makes the player choose the signs track (#506).
    private fun dubbed(dub: String) = MediaScript(
        durationUs = 20_000_000,
        hasAudio = false,
        additionalAudioTracks = listOf(
            ScriptedAudioTrack(index = 1, marker = 1f, language = "jpn", isDefault = true),
            ScriptedAudioTrack(index = 2, marker = 2f, language = dub),
        ),
        additionalSubtitleTracks = listOf(
            ScriptedSubtitleTrack(index = 3, cues = emptyList(), language = "eng", isDefault = true),
            ScriptedSubtitleTrack(index = 4, cues = emptyList(), language = dub, isForced = true),
        ),
    )

    @Test
    fun `the restored subtitle language wins over the track the player matched to the restored audio`() = runTest {
        val harness = CoreHarness(this, script = dubbed("fre"))
        val player = KitePlayer(harness.core)
        harness.attachRenderer()
        player.restore(memento(audioLanguage = "fre", subtitleLanguage = "eng"))
        harness.run(100.milliseconds)
        val tracks = player.state.value.tracks
        assertEquals(TrackId(2), tracks.selectedAudio)
        assertEquals(TrackId(3), tracks.selectedSubtitle, "the French signs track the audio brought replaced the saved English")
        harness.close()
    }

    @Test
    fun `a subtitle the player matched to the restored audio stays when it is in the saved language`() = runTest {
        // The memento names a language and nothing more, and the signs track the player chose for
        // the dub is in it, so it is the better guess at what was showing.
        val harness = CoreHarness(this, script = dubbed("eng"))
        val player = KitePlayer(harness.core)
        harness.attachRenderer()
        player.restore(memento(audioLanguage = "eng", subtitleLanguage = "eng"))
        harness.run(100.milliseconds)
        val tracks = player.state.value.tracks
        assertEquals(TrackId(2), tracks.selectedAudio)
        assertEquals(TrackId(4), tracks.selectedSubtitle, "the restore swapped the dub's signs track for the full track")
        harness.close()
    }

    @Test
    fun `a setting out of range is refused before anything opens`() = runTest {
        val harness = CoreHarness(this, script = script())
        val player = KitePlayer(harness.core)
        harness.attachRenderer()
        assertFailsWith<IllegalArgumentException> { player.restore(memento(balance = 2f)) }
        assertFailsWith<IllegalArgumentException> { player.restore(memento().copy(sphericalView = SphericalView(fieldOfView = 10f))) }
        harness.run(100.milliseconds)
        assertEquals(PlaybackStatus.Idle, player.state.value.status, "a refused restore opened the queue anyway")
        assertEquals(0, harness.backend.openCalls, "a refused restore reached the backend")
        harness.close()
    }

    /** A NaN pitch or dialogue level, as the text form reads "NaN", is refused before the playing item stops (#213). */
    @Test
    fun aNonFinitePitchOrDialogueLevelLeavesThePlayingItemAsItWas() = runTest {
        for (broken in listOf(
            memento(speed = 1.5, volume = 0.25f).copy(pitchSemitones = Double.NaN),
            memento(speed = 1.5, volume = 0.25f).copy(dialogueLevelDb = Float.NaN),
        )) {
            val harness = CoreHarness(this, script = script())
            val player = KitePlayer(harness.core)
            harness.attachRenderer()
            player.open(MediaItem("scripted://already-playing"))
            player.play()
            harness.run(200.milliseconds)

            assertFailsWith<IllegalArgumentException> { player.restore(broken) }
            // The same memento through the text form, which reads "NaN" as a number.
            assertFailsWith<IllegalArgumentException> { player.restore(PlayerMemento.fromProperties(broken.asProperties())) }
            harness.run(200.milliseconds)

            val snapshot = player.state.value
            assertEquals(PlaybackStatus.Playing, snapshot.status, "a refused restore stopped what was playing")
            assertEquals("scripted://already-playing", snapshot.media?.uri)
            assertEquals(1.0, snapshot.speed, "a refused restore applied its speed")
            assertEquals(1f, snapshot.volume, "a refused restore applied its volume")
            harness.close()
        }
    }

    @Test
    fun `an unseekable stream gets its speed and languages and skips its position with a warning`() = runTest {
        val unseekable = MediaScript(
            durationUs = 20_000_000,
            seekable = false,
            additionalAudioTracks = listOf(
                ScriptedAudioTrack(index = 3, marker = 0.25f, language = "jpn", title = "audio-B"),
            ),
        )
        val harness = CoreHarness(this, script = unseekable)
        val player = KitePlayer(harness.core)
        harness.attachRenderer()
        player.restore(memento(position = 5.seconds, speed = 1.5, audioLanguage = "jpn"))
        harness.run(300.milliseconds)

        val snapshot = player.state.value
        assertEquals(1.5, snapshot.speed, "the saved speed must reach a source that cannot seek")
        assertEquals("jpn", snapshot.tracks.selectedAudio?.let { snapshot.tracks.find(it) }?.language)
        assertTrue(
            harness.core.warningHistory().map { it.warning }.any { it is PlaybackWarning.StartPositionIgnored },
            "the skipped position must be reported",
        )
        harness.close()
    }

    // Every string an item carries travels in the text form, the three the lock screen shows too (#214).
    @OptIn(KitePlayerLowLevelApi::class)
    @Test
    fun `the text form carries every string field of an item`() {
        val item = MediaItem(
            uri = "https://host.test/a.mkv",
            headers = mapOf("Authorization" to "Bearer x"),
            startPosition = 3.seconds,
            formatHint = "matroska",
            openOptions = mapOf("probesize" to "100000"),
            title = "A title",
            artist = "An artist",
            album = "An album",
            audioContent = AudioContent.Speech,
            clip = MediaClip(start = 4.seconds, end = 61.seconds),
            runsIntoNext = true,
            externalSubtitles = listOf(
                SubtitleSource("https://host.test/a.srt", title = "Signs", language = "pol", selectImmediately = true, encoding = "windows-1250"),
                SubtitleSource("/films/a.ass"),
            ),
            thumbnails = ThumbnailSource("https://host.test/a-tiles.vtt"),
            drm = DrmConfig(mapOf("9eb4050d-e44b-4802-932e-27d75083e266" to "166634c675823c235a4a9446fad52e4d")),
        )
        // A clip with no end runs to the end of the file, and must not come back with one.
        val toTheEnd = MediaItem("album.flac", clip = MediaClip(start = 61.seconds))
        val memento = memento().copy(queue = listOf(item, toTheEnd))
        assertEquals(memento, PlayerMemento.fromProperties(memento.asProperties()))
    }

    /** The text form can leave out what would be a leaked credential, for a store that is backed up (#915). */
    @Test
    fun theTextFormWithoutSecretsKeepsNoHeaderQueryOrLogin() {
        val item = MediaItem(
            uri = "https://user:secret@host.test/a.mkv?token=abc#t=10",
            headers = mapOf("Authorization" to "Bearer x"),
            externalAudio = listOf(AudioSource("https://host.test/dub.m4a?sig=1")),
            chaptersUri = "https://user:secret@host.test/ch.json?token=abc",
            drm = DrmConfig(mapOf("9eb4050de44b4802932e27d75083e266" to "166634c675823c235a4a9446fad52e4d")),
        )
        val text = memento().copy(queue = listOf(item)).asProperties(includeSecrets = false)
        assertEquals("https://host.test/a.mkv", text["queue.0.uri"])
        assertEquals("https://host.test/dub.m4a", text["queue.0.externalAudio.0.uri"])
        assertTrue(text.keys.none { "header" in it }, "a header was kept: ${text.keys}")
        assertTrue(text.keys.none { "drm" in it }, "a key was kept: ${text.keys}")
        assertTrue(text.values.none { "166634c6" in it }, "a key was kept: $text")
        assertTrue(text.values.none { "secret" in it || "token" in it || "Bearer" in it }, "a secret was kept: $text")
        assertEquals("https://user:secret@host.test/a.mkv?token=abc#t=10", memento().copy(queue = listOf(item)).asProperties()["queue.0.uri"])
        assertEquals("/music/a.flac", withoutSecrets("/music/a.flac"))
    }

    /** A header can be named like the place of a key, and an asset of an interstitial has keys of its own. */
    @Test
    fun theTextFormKeepsEachKeyWithItsOwnItem() {
        val film = DrmConfig(mapOf("9eb4050de44b4802932e27d75083e266" to "166634c675823c235a4a9446fad52e4d"))
        val advert = DrmConfig(mapOf("00000000000000000000000000000001" to "00000000000000000000000000000002"))
        val item = MediaItem(
            "film.mp4",
            headers = mapOf("x.drm.key.y" to "z"),
            interstitials = listOf(Interstitial(3.seconds, listOf(MediaItem("advert.mp4", drm = advert)))),
            drm = film,
        )
        val memento = memento().copy(queue = listOf(item, MediaItem("clear.mp4")))
        assertEquals(memento, PlayerMemento.fromProperties(memento.asProperties()))
    }

    @Test
    fun `a queue size larger than the text form can hold is refused rather than allocated`() {
        val forged = mapOf("version" to PlayerMemento.FORMAT_VERSION.toString(), "queue.size" to Int.MAX_VALUE.toString())
        assertFailsWith<IllegalArgumentException> { PlayerMemento.fromProperties(forged) }
    }

    @Test
    fun `a shuffled queue comes back in the order it was playing`() = runTest {
        val items = List(8) { MediaItem("scripted://item$it") }
        val first = CoreHarness(this, script = script())
        val original = KitePlayer(first.core)
        first.attachRenderer()
        original.openQueue(items, startIndex = 0)
        original.setShuffle(true, seed = 7L)
        first.run(100.milliseconds)
        original.next()
        original.next()
        first.run(100.milliseconds)
        val before = original.state.value
        val memento = PlayerMemento.fromProperties(original.memento().asProperties())
        assertEquals(before.queueOrder, memento.queueOrder, "the memento must keep the play order")

        val second = CoreHarness(this, script = script())
        val restored = KitePlayer(second.core)
        second.attachRenderer()
        restored.restore(memento)
        second.run(100.milliseconds)
        val after = restored.state.value
        assertEquals(before.queueOrder, after.queueOrder, "the restored queue was shuffled again")
        assertEquals(before.queueIndex, after.queueIndex)
        assertTrue(after.shuffle)
        first.close()
        second.close()
    }

    @Test
    fun `properties round trip for items that carry only strings`() {
        val memento = PlayerMemento(
            queue = listOf(
                MediaItem(
                    uri = "https://example.test/a.mp4",
                    headers = mapOf("Authorization" to "Bearer x", "X-Trace" to "1"),
                    formatHint = "mp4",
                    startPosition = 3.seconds,
                    openOptions = mapOf("probesize" to "1000000"),
                ),
                MediaItem("b.mkv", externalSubtitles = listOf(SubtitleSource("b.srt", timing = SubtitleTiming((-3).seconds, 1.25)))),
            ),
            queueIndex = 1,
            position = 12.seconds,
            speed = 1.5,
            preservePitch = false,
            volume = 0.4f,
            muted = true,
            loop = LoopMode.All,
            shuffle = true,
            subtitleDelay = 250.milliseconds,
            subtitleStretch = SubtitleRates.From25To23976.stretch,
            secondarySubtitleStretch = 0.96,
            audioDelay = (-40).milliseconds,
            audioLanguage = "jpn",
            subtitleLanguage = null,
            subtitlesOff = true,
        )

        val properties = memento.asProperties()
        assertEquals(PlayerMemento.FORMAT_VERSION.toString(), properties["version"])
        assertEquals("2", properties["queue.size"])
        assertEquals("Bearer x", properties["queue.0.header.Authorization"])
        assertEquals("1000000", properties["queue.0.option.probesize"])
        assertEquals(memento, PlayerMemento.fromProperties(properties))
    }

    @Test
    fun `a properties map from a newer format is refused`() {
        // Otherwise complete, so the only thing wrong with it is the version: a missing key would
        // trip the same exception and prove nothing about the check.
        val complete = PlayerMemento(
            queue = listOf(MediaItem("a.mp4")),
            queueIndex = 0,
            position = 0.seconds,
            speed = 1.0,
            preservePitch = true,
            volume = 1f,
            muted = false,
            loop = LoopMode.Off,
            shuffle = false,
            subtitleDelay = 0.seconds,
            audioDelay = 0.seconds,
            audioLanguage = null,
            subtitleLanguage = null,
            subtitlesOff = false,
        ).asProperties()
        val failure = assertFailsWith<IllegalArgumentException> {
            PlayerMemento.fromProperties(complete + ("version" to (PlayerMemento.FORMAT_VERSION + 1).toString()))
        }
        assertTrue("version" in failure.message.orEmpty(), "the refusal names the version: ${failure.message}")
    }

    @Test
    fun `what cannot be written as text is dropped rather than half stored`() {
        val item = MediaItem(
            uri = "label",
            io = { error("never opened here") },
            externalSubtitles = listOf(SubtitleSource("/tmp/x.srt", io = { error("never opened here") })),
        )
        val memento = PlayerMemento(
            queue = listOf(item),
            queueIndex = 0,
            position = 0.seconds,
            speed = 1.0,
            preservePitch = true,
            volume = 1f,
            muted = false,
            loop = LoopMode.Off,
            shuffle = false,
            subtitleDelay = 0.seconds,
            audioDelay = 0.seconds,
            audioLanguage = null,
            subtitleLanguage = null,
            subtitlesOff = false,
        )
        val back = PlayerMemento.fromProperties(memento.asProperties()).queue.single()
        assertEquals("label", back.uri)
        assertNull(back.io, "a factory cannot be stored, so it must not come back as anything")
        assertEquals(listOf(SubtitleSource("/tmp/x.srt")), back.externalSubtitles, "its address travels, its reader cannot")
    }

    @Test
    fun `restore brings back the balance and the equaliser`() = runTest {
        val first = CoreHarness(this, script = script())
        val original = KitePlayer(first.core)
        first.attachRenderer()
        original.open(MediaItem("scripted://one"))
        original.setBalance(-1f)
        original.setEqualizer(EqualizerSettings(gainsDb = List(10) { 3f }, preampDb = -2f))
        first.run(100.milliseconds)

        val memento = original.memento()
        assertEquals(-1f, memento.balance, "the memento did not even record the balance")

        val second = CoreHarness(this, script = script())
        val restored = KitePlayer(second.core)
        second.attachRenderer()
        restored.restore(memento)
        second.run(100.milliseconds)

        val snapshot = restored.state.value
        assertEquals(-1f, snapshot.balance, "the restored player was back at centre")
        assertEquals(-2f, snapshot.equalizer.preampDb)
        assertEquals(List(10) { 3f }, snapshot.equalizer.gainsDb)
        first.close()
        second.close()
    }

    @Test
    fun `restore brings back every picture and subtitle setting`() = runTest {
        val first = CoreHarness(this, script = script())
        val original = KitePlayer(first.core)
        first.attachRenderer()
        original.open(MediaItem("scripted://one"))
        original.setVideoScale(VideoScale.Fill)
        original.setVideoTransform(VideoTransform(aspectOverride = 1.85f, zoom = 1.2f, panX = 0.1f, panY = -0.1f))
        original.setSphericalView(SphericalView(yaw = 120f, pitch = -30f, fieldOfView = 60f))
        original.setVideoAdjustments(VideoAdjustments(brightness = 0.2f, contrast = 1.1f))
        original.setRenderQuality(RenderQuality(dither = true, deband = true))
        original.setSubtitleScale(1.4f)
        original.setSubtitlePosition(0.8f)
        original.setForcedPicturesOnly(true)
        original.setSubtitleStyle(SubtitleStyleOverride(fontSizePx = 40f, bold = true))
        original.setVideoEnabled(false)
        first.run(100.milliseconds)

        val second = CoreHarness(this, script = script())
        val restored = KitePlayer(second.core)
        second.attachRenderer()
        restored.restore(original.memento())
        second.run(100.milliseconds)

        val snapshot = restored.state.value
        assertEquals(VideoScale.Fill, snapshot.videoScale)
        assertEquals(1.85f, snapshot.videoTransform.aspectOverride)
        assertEquals(1.2f, snapshot.videoTransform.zoom)
        assertEquals(SphericalView(yaw = 120f, pitch = -30f, fieldOfView = 60f), snapshot.sphericalView)
        assertEquals(0.2f, snapshot.videoAdjustments.brightness)
        assertTrue(snapshot.renderQuality.dither && snapshot.renderQuality.deband)
        assertEquals(1.4f, snapshot.subtitleScale)
        assertEquals(0.8f, snapshot.subtitlePosition)
        assertEquals(true, snapshot.forcedPicturesOnly)
        assertEquals(40f, snapshot.subtitleStyle?.fontSizePx)
        assertEquals(false, snapshot.videoEnabled)
        first.close()
        second.close()
    }

    @Test
    fun `the text form carries every new setting`() {
        val memento = PlayerMemento(
            queue = listOf(MediaItem("a.mp4")),
            queueIndex = 0,
            position = 3.seconds,
            speed = 1.0,
            preservePitch = true,
            volume = 1f,
            muted = false,
            loop = LoopMode.Off,
            shuffle = false,
            subtitleDelay = 0.seconds,
            audioDelay = 0.seconds,
            audioLanguage = null,
            subtitleLanguage = null,
            subtitlesOff = false,
            secondarySubtitleLanguage = "fra",
            balance = -0.5f,
            equalizer = EqualizerSettings(
                gainsDb = List(10) { it.toFloat() }, preampDb = 1.5f,
                filters = listOf(EqualizerFilter(EqualizerFilterKind.Peak, 1_234.5f, -2.5f, 3f), EqualizerFilter(EqualizerFilterKind.LowCut, 20f)),
            ),
            subtitleScale = 1.3f,
            subtitlePosition = 0.7f,
            forcedPicturesOnly = true,
            subtitleStyle = SubtitleStyleOverride(fontFamily = "Serif", bold = true, primaryColor = -1),
            videoScale = VideoScale.Stretch,
            videoTransform = VideoTransform(aspectOverride = 2.35f, zoom = 1.1f, rotationDegrees = 90, mirrorVertical = true),
            videoAdjustments = VideoAdjustments(saturation = 0.5f, gamma = 1.6f),
            renderQuality = RenderQuality(
                dither = true,
                scaler = VideoScaler.CatmullRom,
                animationUpscaler = AnimationUpscaler.Quality,
                smoothMotion = true,
            ),
            hdrPolicy = HdrPolicy.ToneMap,
            videoEnabled = false,
            stereoMode = StereoMode.RightOnly,
            nightMode = true,
            cutsBlackBars = true,
            cameraAngle = TrackMemento(1, "Bench"),
            keptTracks = KeptTracks(KeptTrack("fr", isCommentary = true), subtitlesOff = true),
            dialogueLevelDb = 6f,
            pitchSemitones = -3.0,
            skipSilence = true,
            pauseAtItemEnd = true,
            sphericalView = SphericalView(yaw = -45.5f, pitch = 12.25f, roll = 3f, fieldOfView = 95f, projected = false),
        )
        assertEquals(memento, PlayerMemento.fromProperties(memento.asProperties()))
    }

    @Test
    fun `the text form carries every demux setting`() {
        val memento = PlayerMemento(
            queue = listOf(
                MediaItem(
                    "https://example.test/live.ts",
                    demux = DemuxPolicy(
                        probe = ProbeDepth.Custom(bytes = 2_000_000, duration = 1500.milliseconds),
                        corruptPackets = CorruptPackets.Drop,
                        generateTimestamps = true,
                        lowLatency = true,
                        skipInitialBytes = 188,
                        maxBitrate = 3_000_000,
                        maxVideoHeight = 720,
                        program = 202,
                        edition = 1,
                        tagEncoding = "windows-1251",
                        orderedEditions = false,
                    ),
                ),
                MediaItem("fast.mp4", demux = DemuxPolicy(probe = ProbeDepth.Fast)),
                MediaItem("thorough.mkv", demux = DemuxPolicy(probe = ProbeDepth.Thorough)),
                // A duration finer than a microsecond still comes back exactly.
                MediaItem("fine.mkv", demux = DemuxPolicy(probe = ProbeDepth.Custom(4096, 500.nanoseconds))),
                MediaItem("plain.mkv"),
            ),
            queueIndex = 0,
            position = 0.seconds,
            speed = 1.0,
            preservePitch = true,
            volume = 1f,
            muted = false,
            loop = LoopMode.Off,
            shuffle = false,
            subtitleDelay = 0.seconds,
            audioDelay = 0.seconds,
            audioLanguage = null,
            subtitleLanguage = null,
            subtitlesOff = false,
        )
        assertEquals(memento, PlayerMemento.fromProperties(memento.asProperties()))
    }

    @Test
    fun `the text form carries an items linked files without their readers`() {
        val memento = PlayerMemento(
            queue = listOf(
                MediaItem(
                    "https://example.test/episode.mkv",
                    linkedFiles = listOf(
                        LinkedFile("https://example.test/opening.mkv"),
                        LinkedFile("ending.mkv", io = MediaIoFactory { error("never opened") }),
                    ),
                ),
                MediaItem("plain.mkv", replayGainDb = -7.5f, parts = listOf(MediaPart("1.mkv", MediaClip(1.seconds, 2.seconds), "One"), MediaPart("2.mkv", MediaClip(3.seconds)))),
            ),
            queueIndex = 0,
            position = 0.seconds,
            speed = 1.0,
            preservePitch = true,
            volume = 1f,
            muted = false,
            loop = LoopMode.Off,
            shuffle = false,
            subtitleDelay = 0.seconds,
            audioDelay = 0.seconds,
            audioLanguage = null,
            subtitleLanguage = null,
            subtitlesOff = false,
        )
        val back = PlayerMemento.fromProperties(memento.asProperties())
        assertEquals(listOf(null, -7.5f), back.queue.map { it.replayGainDb }, "the gain of an item (#1267)")
        assertEquals(
            listOf(listOf("https://example.test/opening.mkv", "ending.mkv"), emptyList()),
            back.queue.map { item -> item.linkedFiles.map { it.uri } },
        )
        assertTrue(back.queue.flatMap { it.linkedFiles }.all { it.io == null }, "a reader travelled")
        assertEquals(memento.queue.map { it.parts }, back.queue.map { it.parts }, "the files of an item (#1686)")
    }

    @Test
    fun `a memento with no subtitle style keeps having none`() {
        val memento = PlayerMemento(
            queue = listOf(MediaItem("a.mp4")),
            queueIndex = 0,
            position = 0.seconds,
            speed = 1.0,
            preservePitch = true,
            volume = 1f,
            muted = false,
            loop = LoopMode.Off,
            shuffle = false,
            subtitleDelay = 0.seconds,
            audioDelay = 0.seconds,
            audioLanguage = null,
            subtitleLanguage = null,
            subtitlesOff = false,
        )
        assertEquals(null, PlayerMemento.fromProperties(memento.asProperties()).subtitleStyle)
    }

    @Test
    fun `an older memento reads back with the new settings at their defaults`() {
        // What an application stored before any of this existed. It must still open, not throw.
        val old = mapOf(
            "version" to "1",
            "queue.size" to "1",
            "queue.0.uri" to "a.mp4",
            "queueIndex" to "0",
            "position" to "0",
            "speed" to "1.0",
            "preservePitch" to "true",
            "volume" to "1.0",
            "muted" to "false",
            "loop" to "Off",
            "shuffle" to "false",
            "subtitleDelay" to "0",
            "audioDelay" to "0",
            "subtitlesOff" to "false",
        )
        val memento = PlayerMemento.fromProperties(old)
        assertEquals(0f, memento.balance)
        assertEquals(EqualizerSettings.Flat, memento.equalizer)
        assertEquals(VideoScale.Fit, memento.videoScale)
        assertEquals(RenderQuality.Off, memento.renderQuality)
        assertEquals(1f, memento.subtitleScale)
        assertTrue(memento.videoEnabled)
        assertEquals(SphericalView(), memento.sphericalView)
    }

    /** A growing item, the flash guard and the A-B loop travel through the text form (#914). */
    @Test
    fun theTextFormCarriesGrowthTheFlashGuardAndTheAbLoop() {
        val saved = memento().copy(
            queue = listOf(MediaItem("recording.ts", growth = FileGrowth(5.seconds))),
            flashGuard = FlashGuard.On,
            abLoopA = 3.seconds,
            abLoopB = 7.5.seconds,
        )
        val back = PlayerMemento.fromProperties(saved.asProperties())
        assertEquals(FileGrowth(5.seconds), back.queue.single().growth)
        assertEquals(FlashGuard.On, back.flashGuard)
        assertEquals(3.seconds, back.abLoopA)
        assertEquals(7.5.seconds, back.abLoopB)
        assertEquals(saved, back)
        val open = PlayerMemento.fromProperties(saved.copy(abLoopB = null).asProperties())
        assertEquals(3.seconds to null, open.abLoopA to open.abLoopB, "a loop to the end of the media")
    }

    @Test
    fun restoreBringsBackTheFlashGuardAndTheAbLoop() = runTest {
        val first = CoreHarness(this, script = script())
        val original = KitePlayer(first.core)
        first.attachRenderer()
        original.open(MediaItem("scripted://one"))
        original.setFlashGuard(FlashGuard.On)
        original.setAbLoop(2.seconds, 6.seconds)
        first.run(100.milliseconds)

        val second = CoreHarness(this, script = script())
        val restored = KitePlayer(second.core)
        second.attachRenderer()
        restored.restore(original.memento())
        second.run(100.milliseconds)

        val snapshot = restored.state.value
        assertEquals(FlashGuard.On, snapshot.flashGuard)
        assertEquals(2.seconds to 6.seconds, snapshot.abLoopA to snapshot.abLoopB)
        first.close()
        second.close()
    }

    @Test
    fun aMementoWithAnAbLoopOutOfOrderIsRefusedBeforeAnythingChanges() = runTest {
        val harness = CoreHarness(this, script = script())
        val player = KitePlayer(harness.core)
        assertFailsWith<IllegalArgumentException> { player.restore(memento().copy(abLoopA = 5.seconds, abLoopB = 2.seconds)) }
        assertFailsWith<IllegalArgumentException> { player.restore(memento().copy(abLoopB = 2.seconds)) }
        assertEquals(PlaybackStatus.Idle, player.state.value.status)
        harness.close()
    }

    /** The 3D mode is the viewer's setting, and a restore brought the default back (#1217). */
    @Test
    fun theStereo3dModeComesBack() = runTest {
        val first = CoreHarness(this, script = script())
        val original = KitePlayer(first.core)
        first.attachRenderer()
        original.open(MediaItem("scripted://film"))
        original.setStereo3dMode(Stereo3dMode.RightEye)
        first.run(50.milliseconds)
        val second = CoreHarness(this, script = script())
        val restored = KitePlayer(second.core)
        second.attachRenderer()
        restored.restore(PlayerMemento.fromProperties(original.memento().asProperties()))
        second.run(50.milliseconds)
        assertEquals(Stereo3dMode.RightEye, restored.state.value.stereo3dMode)
        first.close()
        second.close()
    }

    /** A subtitle file's address can hold a token, as an item's can (#1217). */
    @Test
    fun theSubtitleAndThumbnailAddressesLoseTheirSecretsToo() {
        val item = MediaItem(
            uri = "https://host.test/a.mkv",
            externalSubtitles = listOf(SubtitleSource("https://host.test/a.srt?sig=secret")),
            thumbnails = ThumbnailSource("https://u:secret@host.test/a.vtt"),
        )
        val text = memento().copy(queue = listOf(item)).asProperties(includeSecrets = false)
        assertEquals("https://host.test/a.srt", text["queue.0.externalSubtitle.0.uri"])
        assertEquals("https://host.test/a.vtt", text["queue.0.thumbnails.uri"])
    }

    /** Saves what [choose] left playing in [film], restores it in a new player and returns its tracks (#1160). */
    private suspend fun kotlinx.coroutines.test.TestScope.savedAndRestored(
        film: MediaScript,
        item: MediaItem = MediaItem("scripted://film"),
        choose: suspend (KitePlayer) -> Unit = {},
    ): Pair<Tracks, Pair<Tracks, kotlin.time.Duration>> {
        val first = CoreHarness(this, script = film)
        val original = KitePlayer(first.core)
        first.attachRenderer()
        original.open(item)
        choose(original)
        first.run(100.milliseconds)
        val before = original.state.value.tracks
        // Through the text, as an app stores it.
        val saved = PlayerMemento.fromProperties(original.memento().asProperties())
        first.close()
        val second = CoreHarness(this, script = film)
        val restored = KitePlayer(second.core)
        second.attachRenderer()
        restored.restore(saved)
        second.run(100.milliseconds)
        val after = restored.state.value.tracks to restored.position()
        second.close()
        return before to after
    }

    private fun twoEnglishDubs() = MediaScript(
        durationUs = 20_000_000, hasAudio = false,
        additionalAudioTracks = listOf(
            ScriptedAudioTrack(index = 1, marker = 1f, language = "eng", title = "Described", isAccessibility = true),
            ScriptedAudioTrack(index = 2, marker = 2f, language = "eng"),
            ScriptedAudioTrack(index = 3, marker = 3f, language = "eng", title = "Commentary"),
        ),
    )

    @Test
    fun theSoundTrackThatPlayedComesBackAmongOthersOfItsLanguage() = runTest {
        val (before, after) = savedAndRestored(twoEnglishDubs())
        assertEquals(TrackId(2), before.selectedAudio)
        assertEquals(TrackId(2), after.first.selectedAudio)
        val (_, chosen) = savedAndRestored(twoEnglishDubs()) { it.selectTrack(TrackKind.Audio, TrackId(3)) }
        assertEquals(TrackId(3), chosen.first.selectedAudio)
    }

    @Test
    fun aMementoWithOnlyALanguageLeavesATrackThatPlaysInIt() = runTest {
        val harness = CoreHarness(this, script = twoEnglishDubs())
        val player = KitePlayer(harness.core)
        harness.attachRenderer()
        player.open(MediaItem("scripted://film"))
        player.restore(player.memento().copy(audioTrack = null))
        harness.run(100.milliseconds)
        assertEquals(TrackId(2), player.state.value.tracks.selectedAudio)
        harness.close()
    }

    @Test
    fun twoSubtitlesOfOneLanguageComeBackInTheirSlots() = runTest {
        val film = MediaScript(
            durationUs = 20_000_000,
            additionalSubtitleTracks = listOf(
                ScriptedSubtitleTrack(index = 5, cues = emptyList(), language = "chi", title = "Simplified"),
                ScriptedSubtitleTrack(index = 6, cues = emptyList(), language = "chi", title = "Traditional"),
            ),
        )
        for ((first, second) in listOf(5 to 6, 6 to 5)) {
            val (_, after) = savedAndRestored(film) {
                it.selectSecondarySubtitle(null)
                it.selectTrack(TrackKind.Subtitle, TrackId(first))
                it.selectSecondarySubtitle(TrackId(second))
            }
            assertEquals(TrackId(first), after.first.selectedSubtitle)
            assertEquals(TrackId(second), after.first.selectedSecondarySubtitle)
        }
    }

    @Test
    fun aViewerAtTheVeryStartComesBackThereAndNotToTheStartPosition() = runTest {
        val item = MediaItem("scripted://film", startPosition = 5.seconds)
        val (_, after) = savedAndRestored(MediaScript(durationUs = 20_000_000), item) {
            it.seek(kotlin.time.Duration.ZERO)
        }
        assertTrue(after.second < 100.milliseconds, "it came back at ${after.second}")
    }

    /** Reading a queue back walks its keys a few times in all, not once for each item (#1205). */
    @Test
    fun aLongQueueIsReadInOneWalkThroughItsKeys() = runTest {
        class CountedMap(private val of: Map<String, String>) : Map<String, String> by of {
            var walked = 0L
            override val entries: Set<Map.Entry<String, String>> get() = of.entries.also { walked += it.size }
        }
        val songs = List(500) { MediaItem("/music/$it.flac", headers = mapOf("a.b" to "$it"), openOptions = mapOf("k" to "$it"), title = "Song $it") }
        val text = CountedMap(memento().copy(queue = songs, queueIndex = 3).asProperties())
        val read = PlayerMemento.fromProperties(text)
        assertEquals(songs, read.queue)
        assertTrue(text.walked <= 10L * text.size, "${text.walked} entries walked for ${text.size} keys")
    }

    /** The limits of a data saver outlive the player (#1175). */
    @Test
    fun theVariantLimitsComeBack() = runTest {
        val first = CoreHarness(this, script = script())
        val original = KitePlayer(first.core)
        original.open(MediaItem("scripted://film"))
        original.setVariantLimits(maxBitrate = 2_000_000, maxVideoHeight = 480)
        val second = CoreHarness(this, script = script())
        val restored = KitePlayer(second.core)
        restored.restore(PlayerMemento.fromProperties(original.memento().asProperties()))
        assertEquals(2_000_000L to 480, restored.maxBitrate to restored.maxVideoHeight)
    }

    /** The system's caption look stands above the app's, and a memento holds the app's only (#1303). */
    @Test
    @OptIn(KitePlayerInternalApi::class)
    fun aFollowedSystemCaptionLookOutlivesARestoreAndIsNotSaved() = runTest {
        val system = io.github.yuroyami.kiteplayer.subtitle.SystemCaptionLook(SubtitleStyleOverride(bold = true), scale = 2f)
        val app = SubtitleStyleOverride(italic = true)
        val first = CoreHarness(this, script = script())
        val saver = KitePlayer(first.core)
        first.attachRenderer()
        saver.open(MediaItem("scripted://one"))
        saver.setSubtitleStyle(app)
        saver.setSubtitleScale(1.25f)
        saver.setSystemCaptionLook(io.github.yuroyami.kiteplayer.subtitle.SystemCaptionLook(null, scale = 0.5f))
        first.run(100.milliseconds)
        assertEquals(0.5f, saver.state.value.subtitleScale)
        assertNull(saver.state.value.subtitleStyle)
        val saved = saver.memento()
        assertEquals(1.25f, saved.subtitleScale)
        assertEquals(app, saved.subtitleStyle)

        val second = CoreHarness(this, script = script())
        val restored = KitePlayer(second.core)
        second.attachRenderer()
        restored.setSystemCaptionLook(system)
        restored.restore(saved)
        second.run(100.milliseconds)
        assertEquals(2f, restored.state.value.subtitleScale, "the restore put the old size over the system's")
        assertEquals(SubtitleStyleOverride(bold = true), restored.state.value.subtitleStyle)
        restored.setSystemCaptionLook(null)
        second.run(100.milliseconds)
        assertEquals(1.25f, restored.state.value.subtitleScale)
        assertEquals(app, restored.state.value.subtitleStyle)
        first.close()
        second.close()
    }

    /** A stop and an open during a restore were refused, or the restore moved the new item (#1851). */
    @Test
    fun aLaterOpenEndsARestoreAtEveryMoment() = runTest {
        var overtaken = 0
        for (steps in 0..70) {
            val harness = CoreHarness(this, script = script())
            harness.backend.openDelay = 5.milliseconds
            val player = KitePlayer(harness.core)
            harness.attachRenderer()
            val saved = memento(position = 12.seconds)
            val restore = async { runCatching { player.restore(saved) } }
            repeat(steps) { yield() }
            delay((steps / 10).milliseconds)
            val running = restore.isActive
            if (running) overtaken++
            player.stop()
            player.open(MediaItem("scripted://new"))
            val outcome = restore.await()
            harness.run(50.milliseconds)
            assertEquals("scripted://new", player.state.value.media?.uri, "after $steps steps")
            assertTrue(player.position() < 1.seconds, "the restore moved the new item to ${player.position()} after $steps steps")
            if (running) assertTrue(outcome.isFailure, "the restore said that it was done after $steps steps")
            harness.close()
        }
        assertTrue(overtaken > 30, "only $overtaken restores still ran")
    }

    /** The restore then chose its tracks on the item that the viewer went on to (#1851). */
    @Test
    fun aMoveInTheQueueEndsARestoreAtEveryMoment() = runTest {
        var overtaken = 0
        for (steps in 0..70) {
            val harness = CoreHarness(this, script = script())
            harness.backend.openDelay = 5.milliseconds
            val player = KitePlayer(harness.core)
            harness.attachRenderer()
            val queue = listOf(MediaItem("scripted://one"), MediaItem("scripted://two"))
            val restore = async { runCatching { player.restore(memento(position = 12.seconds).copy(queue = queue, queueIndex = 0)) } }
            repeat(steps) { yield() }
            delay((steps / 10).milliseconds)
            val running = restore.isActive
            val moved = runCatching { player.next() }.isSuccess
            val outcome = restore.await()
            harness.run(50.milliseconds)
            if (moved) {
                assertEquals("scripted://two", player.state.value.media?.uri, "after $steps steps")
                assertTrue(player.position() < 1.seconds, "the restore moved the next item to ${player.position()} after $steps steps")
            }
            if (running && moved) {
                overtaken++
                assertTrue(outcome.isFailure, "the restore said that it was done after $steps steps")
            }
            harness.close()
        }
        assertTrue(overtaken > 30, "only $overtaken restores still ran")
    }

    /** The second picture of a film came back as the first (#1848). */
    @Test
    fun theChosenPictureComesBack() = runTest {
        val film = MediaScript(durationUs = 20_000_000, otherAngleIndex = 7)
        val (before, after) = savedAndRestored(film) { player ->
            player.selectTrack(TrackKind.Video, player.state.value.tracks.video[1].id)
        }
        assertEquals(before.video[1].id, before.selectedVideo)
        assertEquals(after.first.video[1].id, after.first.selectedVideo)
    }

    /** A memento of a player whose film was given a subtitle file has the file (#1847). */
    @Test
    fun aMementoKnowsWhetherAnAddedSubtitleShows() = runTest {
        for (shows in listOf(true, false)) {
            val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
            val player = KitePlayer(harness.core)
            harness.attachRenderer()
            player.openQueue(listOf(MediaItem("scripted://one"), MediaItem("scripted://two")))
            // Its name says no language, so only the choice itself can bring it back.
            player.addExternalSubtitle(SubtitleSource("memory://lines", io = { TextIo("1\n00:00:01,000 --> 00:00:03,000\nHello\n\n") }))
            if (!shows) player.selectTrack(TrackKind.Subtitle, null)
            val memento = player.memento()
            assertEquals(shows, memento.queue[0].externalSubtitles.single().selectImmediately)
            assertTrue(PlayerMemento.fromProperties(memento.asProperties()).queue[0].externalSubtitles.single().isAdded)
            player.restore(memento)
            assertEquals(shows, player.state.value.tracks.selectedSubtitle != null)
            harness.close()
        }
    }

    @Test
    fun aFileOfTheAppKeepsItsFlagBesideAnAddedOne() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        val player = KitePlayer(harness.core)
        harness.attachRenderer()
        val lines = SubtitleSource("memory://lines", io = { TextIo("1\n00:00:01,000 --> 00:00:03,000\nHello\n\n") })
        player.openQueue(listOf(MediaItem("scripted://one"), MediaItem("scripted://two", externalSubtitles = listOf(lines.copy(selectImmediately = true)))))
        player.addExternalSubtitle(lines)
        player.next()
        player.selectTrack(TrackKind.Subtitle, null)
        assertTrue(player.memento().queue[1].externalSubtitles.single().selectImmediately)
        harness.close()
    }

    @Test
    fun anAddedSubtitleFileComesBackWithItsItem() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        val player = KitePlayer(harness.core)
        harness.attachRenderer()
        player.openQueue(listOf(MediaItem("scripted://one"), MediaItem("scripted://two")))
        val file = SubtitleSource("memory://one.en.srt", io = { TextIo("1\n00:00:01,000 --> 00:00:03,000\nHello\n\n") })
        assertFailsWith<IllegalArgumentException> {
            player.addExternalSubtitle(SubtitleSource("memory://empty.srt", io = { TextIo("") }))
        }
        player.addExternalSubtitle(file)
        assertEquals(listOf(file.uri), player.memento().queue[0].externalSubtitles.map { it.uri })
        player.next()
        assertEquals(emptyList(), player.state.value.tracks.subtitles)
        player.previous()
        val back = player.state.value.tracks
        assertEquals(1, back.subtitles.size)
        assertEquals(back.subtitles.single().id, back.selectedSubtitle)
        player.selectTrack(TrackKind.Subtitle, null)
        player.next()
        player.previous()
        assertEquals(1, player.state.value.tracks.subtitles.size)
        assertNull(player.state.value.tracks.selectedSubtitle, "a file that was off came back on")
        harness.close()
    }
}

internal class TextIo(text: String) : MediaIo {
    private val bytes = text.encodeToByteArray()
    private var at = 0
    override val size: Long = bytes.size.toLong()
    override val seekable: Boolean = true
    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (at >= bytes.size) return -1
        val count = minOf(length, bytes.size - at)
        bytes.copyInto(into, offset, at, at + count)
        at += count
        return count
    }
    override suspend fun seek(position: Long) { at = position.toInt() }
    override fun close() = Unit
}
