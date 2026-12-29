@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.output.WebOutputBackend
import io.github.yuroyami.kiteplayer.spi.AudioResamplerFactory
import io.github.yuroyami.kiteplayer.spi.FrameShape
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.subtitle.SubtitleFont
import io.github.yuroyami.kiteplayer.subtitle.SubtitleSafeArea
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The messages between the page and a worker player (#100) come back as they went. Each message
 * is encoded to the JS object `postMessage` would copy and decoded from it, so a field that one
 * side writes under one name and the other reads under another fails here rather than in a browser.
 *
 * Every command, control, answer and failure is here, every event, warning and error, and a
 * snapshot, statistics and a player config with every field off its default.
 */
class WorkerProtocolTest {

    /** Every field of a summary, each off its default. */
    private val summary = PlaybackSummary(
        itemId = "film", queueIndex = 3, end = SummaryEnd.Failed, error = "SourceUnavailable", errorReason = SourceFailureReason.ServerBusy,
        openedAhead = true, timeToFirstPicture = 400.milliseconds, starting = 500.milliseconds, playing = 60.seconds, paused = 5.seconds,
        loading = 2.seconds, stops = 1, seeking = 300.milliseconds, seeks = 4, adBreaks = 15.seconds,
        qualities = listOf(QualityTime(1920, 1080, 5_000_000, 50.seconds), QualityTime(null, null, null, 10.seconds)),
        droppedPictures = 7, bytes = 5_000_000_000,
    )

    private val item = MediaItem(
        uri = "https://example.com/a b.mkv",
        headers = mapOf("Authorization" to "Bearer x", "X-Empty" to ""),
        externalSubtitles = listOf(
            SubtitleSource("https://example.com/a.srt", title = "English", language = "en", selectImmediately = true),
            SubtitleSource("https://example.com/b.vtt"),
        ),
        videoFilter = "hflip",
        startPosition = 90.seconds,
        formatHint = "matroska",
        openOptions = mapOf("probesize" to "32"),
        demux = DemuxPolicy(
            probe = ProbeDepth.Custom(1_000_000L, 2.seconds),
            corruptPackets = CorruptPackets.Drop,
            generateTimestamps = true,
            lowLatency = true,
            skipInitialBytes = 188L,
            maxBitrate = 5_000_000L,
            maxVideoHeight = 720,
            variant = 2,
            program = 202,
            edition = 1,
            orderedEditions = false,
            streamRun = "p20000000",
            tagEncoding = "windows-1251",
            liveStart = 10.minutes,
            // The page's own fit, which the protocol lost (#599).
            fit = VariantFit(1280, 720, showsHdr = true),
        ),
        title = "Title",
        artist = "Artist",
        album = "Album",
        audioFilter = "volume=0.5",
        audioContent = AudioContent.Speech,
        clip = MediaClip(start = 61.seconds, end = 3.minutes),
        growth = FileGrowth(endsAfter = 5.seconds),
        thumbnails = ThumbnailSource("https://example.com/thumbs.vtt"),
        runsIntoNext = true,
        replayGainDb = -7.5f,
        drm = DrmConfig(mapOf("9eb4050d-e44b-4802-932e-27d75083e266" to "166634c675823c235a4a9446fad52e4d")),
        externalAudio = listOf(
            AudioSource("https://example.com/dub.m4a", title = "Dub", language = "fr"),
            AudioSource("https://example.com/commentary.opus"),
        ),
        linkedFiles = listOf(LinkedFile("https://example.com/op.mkv"), LinkedFile("https://example.com/ed.mkv")),
        interstitials = listOf(
            Interstitial(
                20.minutes, listOf(MediaItem("https://example.com/ad.mp4", headers = mapOf("X-Ad" to "1")), MediaItem("https://example.com/ad2.mp4")),
                skippable = false, once = true, resumeOffset = null, playoutLimit = 30.seconds, skipAfter = 5.seconds, assetSkipAfter = listOf(Duration.INFINITE),
                links = listOf(null, "https://example.com/shop"),
            ),
            Interstitial(kotlin.time.Duration.INFINITE, listOf(MediaItem("https://example.com/after.mp4")), resumeOffset = 2.seconds),
        ),
        thumbnailsFromVideo = false,
        id = "film-7",
        chapters = listOf(Chapter(0, 5.seconds, null, "Theme", ChapterSkipType.OpeningCredits, "https://example.com/1.png", "https://example.com/1")),
        keepsFileChapters = true,
        chaptersUri = "https://example.com/chapters.json",
        parts = listOf(MediaPart("https://b.test/1.mkv", MediaClip(1.seconds, 9.seconds), "One"), MediaPart("2.mkv")),
        stillDuration = kotlin.time.Duration.INFINITE,
        viewerRules = ViewerRules(ViewerSeeking.UpToFurthest, fasterSpeed = false),
        loudness = MeasuredLoudness(-23.5f, 0.5f),
        mirrors = listOf(MediaMirror("https://b.test/a.mp4", mapOf("X" to "1"), "mp4", mapOf("o" to "2")), MediaMirror("/c.mkv")),
        isLive = false,
        cover = CoverSource("https://example.com/cover.png", preferFile = true),
        extras = mapOf("page" to "7", "drm.key.1" to ""),
    )

    private val tracks = Tracks(
        all = listOf(
            TrackInfo(
                TrackId(0), TrackKind.Video, "h264", language = "und", title = "Main", isDefault = true,
                bitrate = 4_000_000L, videoSize = VideoSize(1920, 1080, 4, 3), frameRate = 23.976,
                metadata = mapOf("handler" to "VideoHandler"),
                dolbyVision = DolbyVisionInfo(profile = 7, level = 6, baseLayerCompatibility = 6, hasEnhancementLayer = true),
                projection = VideoProjection(
                    ProjectionKind.EquirectangularTile(left = 0.25, top = 0.125, right = 0.25, bottom = 0.0625),
                    yaw = 30.5,
                    pitch = -12.25,
                    roll = 7.0,
                ),
                rotationDegrees = 270,
                mirrored = true,
                stereo3d = Stereo3dLayout(Stereo3dArrangement.TopBottom, inverted = true, primaryEye = StereoEye.Right),
            ),
            TrackInfo(
                TrackId(1), TrackKind.Audio, "aac", language = "jpn", isForced = true, isAccessibility = true,
                isCommentary = true, isHearingImpaired = true, isVisualImpaired = true, isKaraoke = true,
                dynamicRange = TrackDynamicRange.Hdr10Plus, bitDepth = 10, channelLayout = "5.1(side)", objectAudio = ObjectAudio.DtsX,
                codecProfileName = "Main 10",
                sampleRate = 48_000, channels = 6,
            ),
            TrackInfo(
                TrackId(2), TrackKind.Subtitle, "ass", language = "eng", isCoverArt = true,
                projection = VideoProjection(ProjectionKind.Other("parametric immersive")),
                stereo3d = Stereo3dLayout(Stereo3dArrangement.MultiView),
            ),
            TrackInfo(TrackId(-1), TrackKind.Subtitle, "subrip", title = "External"),
        ),
        selectedVideo = TrackId(0),
        selectedAudio = TrackId(1),
        selectedSubtitle = TrackId(2),
        selectedSecondarySubtitle = TrackId(-1),
        variants = listOf(StreamVariant(0, 800_000L, 640, 360, 30.0, "avc1.4d401e"), StreamVariant(1, 3_000_000L, hdr = true, supplementalCodecs = "dvh1.08.07/db4h", score = 1.5, videoLayout = "CH-STEREO", angle = 1)),
        streamAngles = listOf(CameraAngle(0), CameraAngle(1, "Behind the goal", "en", listOf("alternate"))),
        selectedVariant = 1,
        programs = listOf(
            MediaProgram(101, listOf(TrackId(0), TrackId(1)), "ChannelA", "Kite", mapOf("service_name" to "ChannelA")),
            MediaProgram(202, listOf(TrackId(2))),
        ),
        selectedProgram = 202,
        thumbnails = ThumbnailSet(width = 160, height = 90, interval = 10.seconds),
    )

    private val style = SubtitleStyleOverride(
        fontFamily = "Noto Sans",
        fontSizePx = 42f,
        primaryColor = 0xFFFFFF00.toInt(),
        outlineColor = 0xFF000000.toInt(),
        outlineWidthPx = 2f,
        shadowColor = 0x80000000.toInt(),
        shadowOffsetPx = 1.5f,
        backgroundColor = 0x40000000,
        backgroundPaddingPx = 6f,
        bold = true,
        italic = false,
    )

    private val snapshot = PlayerSnapshot(
        status = PlaybackStatus.Playing,
        media = item,
        duration = 600.seconds,
        seekable = true,
        videoSize = VideoSize(1920, 1080, 4, 3),
        tracks = tracks,
        chapters = listOf(Chapter(0, Duration.ZERO, 60.seconds, "Opening", ChapterSkipType.OpeningCredits), Chapter(1, 60.seconds, null, null)),
        editions = listOf(
            MediaEdition(0, "Theatrical", uid = -7_215_344_861_243_197_441L, isDefault = true, isHidden = false, isOrdered = true, duration = 95.minutes),
            MediaEdition(1, null, uid = null, isDefault = false, isHidden = true, isOrdered = false, duration = null),
        ),
        edition = 1,
        markers = listOf(Marker(30.seconds, "intro-end")),
        metadata = mapOf("title" to "Ünïcødé ✓"),
        speed = 1.5,
        volume = 0.25f,
        muted = true,
        loop = LoopMode.All,
        videoScale = VideoScale.Fill,
        videoAdjustments = VideoAdjustments(0.1f, 1.2f, 0.8f, -30f, 1.5f, VideoColorMatrix.Sepia),
        renderQuality = RenderQuality(true, true, 32f, 8f, 16f, VideoScaler.CatmullRom, true, AnimationUpscaler.Fast, true),
        videoTransform = VideoTransform(2.39f, 1.5f, -0.25f, 0.5f, rotationDegrees = 270, mirrorHorizontal = true, mirrorVertical = true),
        sphericalView = SphericalView(yaw = -135.5f, pitch = 45.25f, roll = 10f, fieldOfView = 100f, projected = false),
        subtitleDelay = (-1500).milliseconds,
        subtitleStretch = 1.0427,
        secondarySubtitleStretch = 0.96,
        container = MediaContainer.WebM,
        sizeBytes = 4_509_715_660L,
        subtitleScale = 1.25f,
        subtitleStyle = style,
        subtitlePosition = 0.9f,
        forcedPicturesOnly = true,
        subtitleTypesetter = "libass",
        audioDelay = 200.milliseconds,
        audioDelays = mapOf("bt" to 200.milliseconds),
        asksViewer = true, mirrorInUse = 1, cutsBlackBars = true,
        pictureCrop = PictureCrop(1, 2, 3, 4), cutEdges = PictureCrop(5, 6, 7, 8),
        audioRoute = AudioRoute("bt", "Speaker", AudioRouteKind.Bluetooth),
        abLoopA = 10.seconds,
        abLoopB = 20.seconds,
        preservePitch = false,
        error = PlaybackError.SourceStalled("https://example.com/x", 30.seconds),
        generation = Generation(42),
        queue = listOf(item, MediaItem("https://example.com/b.mp4")),
        queueIndex = 0,
        audioSessionId = 17,
        appliedReplayGainDb = -6.5f,
        balance = -0.5f,
        videoEnabled = false,
        sleepTimer = SleepTimer.After(15.minutes),
        equalizer = EqualizerSettings(
            listOf(1f, 2f, 3f, 4f, 5f, -1f, -2f, -3f, -4f, -5.5f), -3f,
            listOf(EqualizerFilter(EqualizerFilterKind.LowShelf, 105f, 6.5f, 0.7f), EqualizerFilter(EqualizerFilterKind.HighCut, 18_000f)),
        ),
        shuffle = true,
        queueOrder = listOf(1, 0),
        playRequested = true,
        preloadedIndex = 1,
        hdrPolicy = HdrPolicy.ToneMap,
        flashGuard = FlashGuard.On,
        videoDynamicRange = VideoDynamicRange.ToneMapped,
        failedQueueItems = setOf(1),
        durationIsEstimate = true,
        stereoMode = StereoMode.Swapped,
        nightMode = true,
        dialogueSource = DialogueSource.Calculated,
        dialogueLevelDb = 4.5f,
        pitchSemitones = -2.5,
        skipSilence = true,
        pauseAtItemEnd = true,
        keptTracks = KeptTracks(KeptTrack("ja", isCommentary = true), KeptTrack("en", isAccessibility = true, isForced = true)),
        stoppedAtMarker = Marker(31.seconds, "question", stops = true, resumeAfter = 5.seconds),
        loopRounds = LoopRounds(count = 5, pause = 2.seconds, speedStep = 0.25, endSpeed = 1.5, pausesAfterLast = true),
        loopRound = 3,
        pauseReason = PauseReason.Interruption,
        resumesByItself = true,
        sessionData = listOf(HlsSessionData("title", "A film", "en"), HlsSessionData("lyrics", uri = "https://example.com/l.json", format = "JSON")),
        reconnecting = true,
        lyrics = "A line\nAnother line",
        shownAspect = 0.5625f,
        protectedFrom = 10.seconds,
        audioOutput = AudioOutputState(AudioOutputMode.Passthrough, 6, 48_000, codec = "eac3", spatialized = true),
        stereo3dMode = Stereo3dMode.Anaglyph,
        audioSettings = AudioSettings(
            ReplayGainMode.Album, -3f, 1.5f, binauralDownmix = true, AudioOutputMode.Passthrough,
            PassthroughConfig(setOf(AudioEncoding.Ac3), dtsCoreFallback = false),
            outputDeviceId = "headphones", purpose = AudioPurpose.Alarm,
            crossfeed = 0.75f, crossfeedOnlyOnHeadphones = true, loudnessTargetLufs = -16.5f, vocalRemoval = 0.25f,
        ),
    )

    private val stats = PlaybackStats(
        decodedVideoFrames = 1L, submittedFrames = 2L, headlessFrames = 3L, droppedFramesLate = 4L,
        refusedFrames = 5L, droppedFramesDecode = 6L, repeatedFrames = 7L, audioUnderruns = 8L,
        rebuffers = 9L, droppedEvents = 10L, avDrift = (-12).milliseconds, videoDecodeFps = 29.97,
        videoQueueDepth = 500.milliseconds, audioQueueDepth = 250.milliseconds, audioLatency = 40.milliseconds,
        audioLatencyQuality = LatencyQuality.Estimated, hardwareDecode = HwdecStatus.HardwareWithDownload(HwdecKind.WebCodecs),
        ioBytesTotal = 123_456_789L, ioBytesPerSecond = 1_000_000L, decodeTimeP50 = 3_100.microseconds,
        decodeTimeP95 = 9_800.microseconds, presentLatenessP95 = (-2).milliseconds, containerBitrate = 4_500_000L,
        syncMode = SyncMode.AudioMaster, masterClock = MasterClock.Audio, audioLimitedFrames = 31L,
        lostFrames = 32L,
        damagedVideoInputs = 33L,
        damagedAudioInputs = 34L,
        transport = TransportStats(1L, 2L, 3L, 4L, 5L, 6.milliseconds, 7.milliseconds),
    )

    @Suppress("DEPRECATION")
    private val warnings = listOf(
        PlaybackWarning.RendererFailed("lost context"),
        PlaybackWarning.FrameNotDrawn("no pixels"),
        PlaybackWarning.OptionsUnused(listOf("probesize", "typo")),
        PlaybackWarning.DeinterlaceUnavailable("mpeg2video", "no filters"),
        PlaybackWarning.HardwareDecodeUnavailable("hevc", "no decoder"),
        PlaybackWarning.FrameDropping(12),
        PlaybackWarning.AudioDeviceChanged("device lost: headphones"),
        PlaybackWarning.AudioUnderrun(3L),
        PlaybackWarning.SourceReconnecting(1_048_576L, 2, "reset"),
        PlaybackWarning.AddressRenewed("https://cdn.test/seg-3.ts", 403),
        PlaybackWarning.GrowthUnavailable("recording.ts"),
        PlaybackWarning.AudioTapFailed("threw"),
        PlaybackWarning.AudioEffectFailed("threw too"),
        PlaybackWarning.AudioDeviceUnderrun("ran dry"),
        PlaybackWarning.AudioDrainIncomplete("bounded out"),
        PlaybackWarning.AudioLatencyUnreliable("counted"),
        PlaybackWarning.AudioOutputModeRefused(AudioOutputMode.BitPerfect, "no exclusive device"),
        PlaybackWarning.AudioSourceFormatChanged(48_000, 2, 44_100, 6),
        PlaybackWarning.HdrToneMapped("smpte2084", 0),
        PlaybackWarning.ColorApproximated("bt2020c"),
        PlaybackWarning.CropIgnored(1, "left 1920 of 1920 columns"),
        PlaybackWarning.TonemappingUnavailable("old"),
        PlaybackWarning.ChannelLayoutUnknown(3, "guessed"),
        PlaybackWarning.BadTimestamps("non monotonic"),
        PlaybackWarning.TrackDeselected(TrackId(-2), "unreadable"),
        PlaybackWarning.ContainerDeclarationDiverged(0, "width", "1920", "1440"),
        PlaybackWarning.SubtitleSourceUnreadable("https://example.com/a.srt", "404"),
        PlaybackWarning.CoverUnreadable("https://example.com/cover.png", "404"),
        PlaybackWarning.ChaptersUnreadable("https://example.com/chapters.json", "404"),
        PlaybackWarning.ThumbnailsUnreadable("https://example.com/thumbs.vtt", "404"),
        PlaybackWarning.AudioSourceUnreadable("https://example.com/dub.m4a", "404"),
        PlaybackWarning.EditionPartLeftOut("0e0e0e00000000000000000000000002", "Opening", "no file holds this segment"),
        PlaybackWarning.EditionPartLeftOut("ed0ed000000000000000000000000003", null, "loop"),
        PlaybackWarning.Stereo3dModeUnavailable(Stereo3dMode.Anaglyph, "the renderer draws no anaglyph"),
        PlaybackWarning.ProjectionUnavailable(ProjectionKind.Cubemap(16), "the renderer draws a view into an equirectangular picture"),
        PlaybackWarning.ProjectionUnavailable(ProjectionKind.Equirectangular, "the renderer draws only flat pictures"),
        PlaybackWarning.PictureControlsUnavailable("WebCanvasVideoRenderer"),
        PlaybackWarning.RenderQualityUnavailable("WebCanvasVideoRenderer"),
        PlaybackWarning.SubtitleCharsetGuessed("https://example.com/a.srt", "windows-1252", "Shift_JIS"),
        PlaybackWarning.SubtitleCharsetGuessed("https://example.com/b.srt", "windows-1252"),
        PlaybackWarning.TypesetterUnavailable("libass", "no module"),
        PlaybackWarning.SubtitlesNotDrawn("too many cues"),
        PlaybackWarning.ResamplerUnavailable("none on the web"),
        PlaybackWarning.FlashGuardUnavailable("the decoder keeps HDR"),
        PlaybackWarning.SegmentStoreFailed("the directory is gone"),
        PlaybackWarning.ProxyIgnored("the browser owns the connections"),
        PlaybackWarning.CommandRefused("setSpeed", "speed must be within 0.25..4.0, was 10.0"),
        PlaybackWarning.StartupIncomplete("slow"),
        PlaybackWarning.ResourcesNotReleased("decoder"),
        PlaybackWarning.StartPositionIgnored(90.seconds, "not seekable"),
        PlaybackWarning.PathologicalInterleaving(TrackId(1), 40),
        PlaybackWarning.NoRenderSurface("gone"),
        PlaybackWarning.RecordingStopped("/tmp/a.mkv", "a seek"),
        PlaybackWarning.RecordingTrackLeftOut("/tmp/a.mkv", TrackKind.Subtitle, "de", "dvb_teletext"),
        PlaybackWarning.SourceDamaged(41.seconds),
        PlaybackWarning.GaplessFallback(3, "different rate"),
        PlaybackWarning.SegmentSkipped("https://example.com/seg1.ts", "HTTP 500"),
        PlaybackWarning.StreamGap("https://example.com/seg2.ts"),
        PlaybackWarning.TrackUnavailable(TrackKind.Subtitle, "de", "https://example.com/de.m3u8", "HTTP 404"),
        PlaybackWarning.LiveStreamRestarted("https://example.com/live.m3u8"),
        PlaybackWarning.PlaylistMissing("https://example.com/live.m3u8", "HTTP 404"),
        PlaybackWarning.ExternalClockSilent("none set"),
        PlaybackWarning.VariantLowered(2, 1, "waited 3s"),
        PlaybackWarning.VariantUnavailable(0, PlaybackError.SourceUnavailable("https://example.com/4k.m3u8", null, "HTTP 403")),
        PlaybackWarning.AddressFailed("a.mp4", PlaybackError.NotMedia("https://example.com/a.mp4", "x")),
        PlaybackWarning.QueueItemSkipped(1, "https://example.com/gone.mp4", PlaybackError.SourceUnavailable("https://example.com/gone.mp4", null, "HTTP 404")),
        PlaybackWarning.StreamRunSkipped("https://example.com/live.mpd", 20.seconds, PlaybackError.NotMedia("https://example.com/live.mpd", "x")),
        PlaybackWarning.Reconnecting(PlaybackError.SourceStalled("https://example.com/live.m3u8", 30.seconds)),
    )

    private val errors = listOf(
        PlaybackError.SourceUnavailable("https://example.com/x", null, "HTTP 503", SourceFailureReason.ServerBusy, 503, 20_000),
        PlaybackError.SourceUnavailable("https://example.com/y", null),
        PlaybackError.SourceStalled("https://example.com/x", 30.seconds),
        PlaybackError.SchemeUnsupported("srt://example.com:9000", "srt", "SRT needs libsrt"),
        PlaybackError.SchemeUnsupported("rtsp://camera/stream", "rtsp"),
        PlaybackError.NotMedia("https://example.com/x", "no stream", "text/html"),
        PlaybackError.SourceNotSeekable("https://example.com/x"),
        PlaybackError.DrmUnsupported("https://example.com/drm.m3u8", "Widevine"),
        PlaybackError.DrmUnsupported("https://example.com/drm.m3u8"),
        PlaybackError.DrmKeyMissing("https://example.com/film.mp4", "9eb4050de44b4802932e27d75083e266"),
        PlaybackError.DrmKeyMissing("https://example.com/film.mp4", null),
        PlaybackError.DownloadRefused("https://example.com/news.m3u8", DownloadRefusal.ListOfItems),
        PlaybackError.StoreFailed("https://example.com/lesson.m3u8", null, "No space left on device"),
        PlaybackError.NotDownloaded("https://example.com/lesson.m3u8", "https://example.com/seg-3.ts"),
        PlaybackError.NoPlayableStream(tracks.all),
        PlaybackError.DecoderFailed("hevc", "no decoder"),
        PlaybackError.RuntimeCompromised("teardown"),
        PlaybackError.ConfigurationInvalid("a refused part"),
        PlaybackError.AudioDeviceUnavailable("speaker-2", "gone"),
        PlaybackError.RendererIncompatible("canvas", FrameShape.Surface(HwSurfaceKind.WebVideoFrame, PlayerPixelFormat.Opaque)),
        PlaybackError.RendererIncompatible("canvas", FrameShape.Memory(PlayerPixelFormat.Yuv420p10le)),
        PlaybackError.Internal("the worker stopped"),
    )

    /** Every plain-value field of a [PlayerConfig] off its default (#902). */
    private val config = PlayerConfig(
        renderQuality = snapshot.renderQuality,
        syncMode = SyncMode.VideoMaster,
        hardwareDecode = HwdecPolicy.Prefer(listOf(HwdecKind.WebCodecs, HwdecKind.Nvdec)),
        frameDrop = FrameDropPolicy.LateAndDecode,
        buffer = BufferPolicy(
            readyDuration = 2.seconds,
            readyPackets = 40,
            softTarget = 8.seconds,
            totalBytes = 64L * 1024 * 1024,
            totalDuration = 45.seconds,
            videoFrameQueue = 6,
            stallTimeout = 12.seconds,
            liveDelay = 7.seconds,
            decoderTimeout = 9.seconds,
        ),
        audio = AudioConfig(
            preferredLanguages = listOf("de", "fr"),
            preservePitch = false,
            downmix = DownmixConfig(normalize = true, includeLfe = true),
            volumeCeiling = 2f,
            equalizer = snapshot.equalizer,
            replayGain = ReplayGainMode.Album,
            replayGainPreampDb = 3.5f,
            replayGainFallbackDb = -6f,
            upmix = UpmixMode.Surround,
            matchOutputChannels = true,
            outputMode = AudioOutputMode.Passthrough,
            binauralDownmix = true,
            passthrough = PassthroughConfig(setOf(AudioEncoding.Ac3, AudioEncoding.DtsHd), dtsCoreFallback = false),
            purpose = AudioPurpose.Game,
            fades = AudioFades(500.milliseconds, 300.milliseconds, 80.milliseconds),
            dolbyCompression = 0.25f,
        ),
        subtitles = SubtitleConfig(
            preferredLanguages = listOf("ja"),
            autoSelectForced = false,
            autoSelect = false,
            delay = (-1500).milliseconds,
            fontScale = 1.5f,
            style = style,
            typesetting = false,
            // Every byte value, which a UTF-8 crossing would corrupt above 0x7F.
            fonts = listOf(SubtitleFont("Ramp", ByteArray(256) { it.toByte() })),
            hearingImpairedNotes = HearingImpairedNotes.HideStrict,
            fallbackEncoding = "windows-1250",
            withMatchingAudio = MatchingAudioSubtitles.ForcedOnly,
            forcedPicturesOnly = true,
            forcedPicturesWhenOff = true,
            assColorMatching = false,
            reduceMotion = true,
            secondaryLanguages = listOf("en"),
            secondaryPlacement = SecondarySubtitlePlacement.BelowPrimary,
        ),
        progressInterval = 100.milliseconds,
        statsInterval = 2.seconds,
        frameEvents = true,
        network = NetworkConfig(
            ioCache = IoCachePolicy(enabled = false, readChunkBytes = 64 * 1024, backWindowBytes = 1024, forwardWindowBytes = 4096, wholeFileBytes = 77),
            autoResolve = false,
            recovery = NetworkRecovery(maxWait = 90.seconds),
            proxy = NetworkProxy("http://proxy.example.com:3128", "user", "secret"),
            offline = true,
            retryOpenFor = 21.seconds,
            cmcd = CmcdConfig("film", true, "session", CmcdPlacement.Query, setOf(CmcdKey.BitRate, CmcdKey.SessionId)),
        ),
        videoEnabled = false,
        deinterlace = DeinterlacePolicy.Always,
        queue = QueueConfig(
            preloadNext = 9.seconds,
            gapless = false,
            reshuffleEachLap = true,
            onItemFailure = QueueItemFailure.Skip,
            crossfade = 3.seconds,
            shuffleRule = ShuffleRule.SpreadArtists,
            keepTrackChoice = true,
            gaplessAcrossFormats = true,
        ),
        hdrPolicy = HdrPolicy.ToneMap,
        externalClock = ExternalClockPolicy(maxTrim = 0.01),
        keyframeChoice = KeyframeChoice.Closest,
        flashGuard = FlashGuard.On,
        interstitials = false,
        interstitialWait = 9.seconds,
        stillDuration = 8.seconds,
        resumeRewind = listOf(ResumeRewind(60.seconds, 5.seconds), ResumeRewind(kotlin.time.Duration.INFINITE, 9.seconds)),
        viewerCheck = ViewerCheck(3.seconds, 4, 5.seconds, atItemEnd = true),
        meteredLimits = MeteredLimits(700_000, 480, 12.seconds, preloadNext = false),
        startQuality = StartQuality(700_001, 700_002, 700_003),
        videoCodecOrder = listOf("hevc", "avc"),
        savesMemory = false,
        maxBitrate = 2_000_000,
        maxVideoHeight = 480,
        decoderTuning = DecoderTuning(lowDelayDecode = true, options = mapOf("skip_frame" to "nokey")),
    )

    @Test
    fun theConfigComesBackAsItWent() {
        val messages = listOf(
            PageMessage.Init("./kite.mjs", 48_000, 2, null, config = config),
            PageMessage.Init("./kite.mjs", 48_000, 2, null, config = PlayerConfig()),
            PageMessage.Init("./kite.mjs", 48_000, 2, null, config = PlayerConfig(hardwareDecode = HwdecPolicy.Require)),
            PageMessage.Init("./kite.mjs", 48_000, 2, null, config = PlayerConfig(hardwareDecode = HwdecPolicy.Off)),
        )
        for (message in messages) assertEquals(message, message.roundTrip())
        val font = assertIs<PageMessage.Init>(messages[0].roundTrip()).config.subtitles.fonts.single()
        assertEquals((0..255).toList(), font.data.map { it.toInt() and 0xFF }, "a font's bytes crossed changed")
    }

    /**
     * Every field of a config is either carried or refused, so a field added to [PlayerConfig]
     * fails here until the protocol takes it. The names are read from the config's own text,
     * which names each field of each part.
     */
    @Test
    fun everyFieldOfTheConfigIsCarriedOrRefused() {
        val carried = setOf(
            "renderQuality", "dither", "deband", "debandThreshold", "debandRange", "debandGrain", "scaler",
            "linearLight", "animationUpscaler", "smoothMotion",
            "syncMode", "hardwareDecode", "order", "frameDrop",
            "buffer", "readyDuration", "readyPackets", "softTarget", "totalBytes", "totalDuration",
            "videoFrameQueue", "stallTimeout", "liveDelay", "decoderTimeout",
            "audio", "preferredLanguages", "preservePitch", "downmix", "normalize", "includeLfe", "volumeCeiling",
            "equalizer", "gainsDb", "preampDb", "filters", "kind", "frequencyHz", "gainDb", "q", "replayGain", "replayGainPreampDb", "replayGainFallbackDb", "upmix",
            "matchOutputChannels", "outputMode", "binauralDownmix", "passthrough", "encodings", "dtsCoreFallback", "purpose",
            "fades", "pause", "play", "seek", "dolbyCompression",
            "subtitles", "autoSelectForced", "autoSelect", "delay", "fontScale", "style", "typesetting", "fonts",
            "hearingImpairedNotes", "fallbackEncoding", "withMatchingAudio", "forcedPicturesOnly",
            "forcedPicturesWhenOff", "assColorMatching", "reduceMotion", "secondaryLanguages", "secondaryPlacement",
            "progressInterval", "statsInterval", "frameEvents",
            "network", "ioCache", "enabled", "readChunkBytes", "backWindowBytes", "forwardWindowBytes", "wholeFileBytes", "autoResolve",
            // A proxy's host and port are read from its address, which crosses.
            "recovery", "maxWait", "proxy", "address", "host", "port", "username", "password",
            "offline", "retryOpenFor", "cmcd", "contentId", "itemIdIsContentId", "sessionId", "placement", "keys",
            "videoEnabled", "deinterlace", "queue", "preloadNext", "gapless", "reshuffleEachLap", "onItemFailure",
            "crossfade", "keepTrackChoice", "gaplessAcrossFormats", "shuffleRule", "hdrPolicy", "externalClock", "maxTrim", "keyframeChoice", "flashGuard",
            "interstitials", "interstitialWait", "stillDuration", "resumeRewind", "after", "back", "viewerCheck", "meteredLimits", "readAhead",
            "startQuality", "videoCodecOrder", "savesMemory", "cautiousBitsPerSecond", "freeBitsPerSecond", "meteredBitsPerSecond", "items", "wait", "atItemEnd", "maxBitrate", "maxVideoHeight",
            // The last is the option that the test's own config sets.
            "decoderTuning", "lowDelayDecode", "options", "skip_frame",
        )
        // The style's own fields, which the controls already carry.
        val style = Regex("""(\w+)=""").findAll(this.style.toString()).map { it.groupValues[1] }.toSet()
        val refused = setOf("backends", "backend", "output", "ioResolver", "segmentStore", "downloadStore", "status", "resampler", "itemResolver", "variantPolicy", "watchHistory")
        val named = Regex("""(\w+)=""").findAll(config.toString()).map { it.groupValues[1] }.toSet()
        val unknown = named - carried - style - refused
        assertTrue(unknown.isEmpty(), "the worker protocol neither carries nor refuses $unknown")
        val decoded = assertIs<PageMessage.Init>(PageMessage.Init("./kite.mjs", 0, 0, null, config = config).roundTrip()).config
        assertEquals(config, decoded)
        val best = config.copy(startQuality = null)
        assertEquals(best, assertIs<PageMessage.Init>(PageMessage.Init("./kite.mjs", 0, 0, null, config = best).roundTrip()).config)
    }

    /**
     * A field added to [DemuxPolicy] fails here until [item] sets it off its default, and then the
     * round trip fails until the protocol carries it, as `liveStart` was not (#1174).
     */
    @Test
    fun everyFieldOfTheDemuxPolicyCrosses() {
        fun fields(policy: DemuxPolicy) = Regex("""(\w+)=([^,)]*)""").findAll(policy.toString()).associate { it.groupValues[1] to it.groupValues[2] }
        val set = fields(item.demux)
        val left = fields(DemuxPolicy()).filter { (name, value) -> set[name] == value }.keys
        assertEquals(emptySet(), left, "the test item leaves these at their defaults")
        val back = assertIs<PageMessage.Call>(PageMessage.Call(1, Command.Open(item)).roundTrip())
        assertEquals(item.demux, assertIs<Command.Open>(back.command).item.demux)
    }

    @Test
    fun aConfigThatHoldsCodeIsRefusedByName() {
        val refused = mapOf(
            "backends.output" to PlayerConfig(backends = Backends(output = WebOutputBackend)),
            "network.ioResolver" to PlayerConfig(network = NetworkConfig(ioResolver = MediaIoResolver { null })),
            "network.recovery.status" to PlayerConfig(
                network = NetworkConfig(recovery = NetworkRecovery(status = NetworkStatus { AutoCloseable {} })),
            ),
            "queue.shuffleRule" to PlayerConfig(queue = QueueConfig(shuffleRule = ShuffleRule { items, _, _, _ -> items.indices.toList() })),
            "itemResolver" to PlayerConfig(itemResolver = MediaItemResolver { it }),
            "watchHistory" to PlayerConfig(watchHistory = WatchHistory()),
            "variantPolicy" to PlayerConfig(variantPolicy = VariantPolicy { it.playerChoice }),
            "audio.resampler" to PlayerConfig(audio = AudioConfig(resampler = AudioResamplerFactory { _, _, _ -> error("unused") })),
        )
        for ((field, refusedConfig) in refused) {
            val error = assertIs<PlaybackError.ConfigurationInvalid>(crossingRefusal(refusedConfig)?.error)
            assertTrue(field in error.toString(), "the refusal does not name $field: $error")
        }
        assertNull(crossingRefusal(config), "a config of plain values crosses whole")
    }

    private fun PageMessage.roundTrip(): PageMessage? = decodePageMessage(encode())

    private fun WorkerMessage.roundTrip(): WorkerMessage? = decodeWorkerMessage(encode())

    @Test
    fun everyCommandComesBackAsItWent() {
        val commands = listOf(
            Command.Open(item),
            Command.Open(MediaItem("blob:https://example.com/0")),
            Command.OpenQueue(listOf(item, MediaItem("https://example.com/b.mp4", clip = MediaClip(start = 4.seconds))), 1),
            Command.Seek(9_007_199_254_740_991L.microseconds, SeekMode.Precise),
            Command.Seek(Duration.INFINITE, SeekMode.Keyframe),
            Command.Seek((-1).seconds, SeekMode.KeyframeThenRefine),
            Command.Stop,
            Command.SeekToLiveEdge,
            Command.Next,
            Command.Previous,
            Command.AddToQueue(listOf(item), null),
            Command.AddToQueue(listOf(MediaItem("https://example.com/c.mp4")), 0),
            Command.RemoveFromQueue(2),
            Command.MoveInQueue(0, 3),
            Command.SetQueueOrder(listOf(2, 0, 1)),
            Command.ClearQueue,
            Command.StepFrame(StepDirection.Backward),
            Command.SeekToChapter(4),
            Command.SelectEdition(1),
            Command.NextChapter,
            Command.PreviousChapter,
            Command.SelectTrack(TrackKind.Subtitle, TrackId(-1)),
            Command.SelectTrack(TrackKind.Audio, null),
            Command.SelectSecondarySubtitle(TrackId(3)),
            Command.SelectSecondarySubtitle(null),
            Command.SelectVariant(2),
            Command.SelectAngle(1),
            Command.SelectVariant(null),
            Command.SelectProgram(202),
            Command.SelectProgram(null),
            Command.AddExternalSubtitle(SubtitleSource("https://example.com/c.srt", "Commentary", "en", true)),
            Command.AddExternalAudio(AudioSource("https://example.com/dub.ac3", "Dub", "fr")),
            Command.AddExternalSubtitle(SubtitleSource("https://example.com/d.srt", encoding = "windows-1250", timing = SubtitleTiming((-2).seconds, 1.0427))),
            Command.ReloadExternalSubtitle(TrackId(-2), "windows-874"),
            Command.ReloadExternalSubtitle(TrackId(-1), null),
            Command.DiagnosticsDump,
            Command.SupportBundle,
            Command.WarningHistory,
            Command.Summary,
            Command.ReadPlaylist("https://example.com/list.m3u", mapOf("Authorization" to "Bearer x")),
            Command.ReadPlaylist("https://example.com/list.pls", emptyMap()),
            Command.SeekToSubtitleLine(-2),
            Command.StepSubtitleDelay(3),
            Command.SetItemDetails("Song", null, "Album"),
            Command.SetItemDetails(null, null, null),
            Command.SetItemCover(CoverSource("https://example.com/song.jpg")),
            Command.SetItemCover(null),
            Command.SetItemChapters(listOf(Chapter(3, 5.seconds, 9.seconds, "Bridge", null, "https://example.com/2.png", "https://example.com/2")), true),
            Command.Memento,
            Command.Restore(mapOf("version" to "3", "queue.size" to "1", "queue.0.uri" to "https://example.com/a b.mkv"), listOf(item)),
        )
        commands.forEachIndexed { id, command ->
            val message = PageMessage.Call(id, command)
            assertEquals(message, message.roundTrip(), "the call ${command.member} changed on the way")
        }
        assertEquals(37, commands.map { it.member }.distinct().size, "every command is here")
    }

    @Test
    fun everyControlComesBackAsItWent() {
        val controls = listOf(
            Control.Play,
            Control.Pause(),
            Control.Pause(PauseReason.Viewer),
            Control.SetViewport(640, 360, 2f),
            Control.SetOutputLatency(0.18),
            Control.SetOutputLatency(null),
            Control.RequestSeek(42.seconds, SeekMode.KeyframeThenRefine),
            Control.SetSpeed(1.5),
            Control.SetPreservePitch(false),
            Control.SetPreservePitch(true),
            Control.SetKeyframeChoice(KeyframeChoice.Closest),
            Control.SetVolume(0.5f),
            Control.SetVolume(0.2f, 2.seconds),
            Control.SetDuckLevel(0.2f),
            Control.SetBalance(-0.75f),
            Control.SetStereoMode(StereoMode.LeftOnly),
            Control.SetNightMode(true),
            Control.SetDialogueLevel(-3.5f),
            Control.SetReplayGain(ReplayGainMode.Track, 2f, -6f),
            Control.SetBinauralDownmix(true),
            Control.SetLoudnessTarget(-14f),
            Control.SetLoudnessTarget(null),
            Control.SetVocalRemoval(0.75f),
            Control.SetCrossfeed(0.5f, onlyOnHeadphones = true),
            Control.SetAudioPurpose(AudioPurpose.VoiceMessageAtEar),
            Control.SetOutputMode(AudioOutputMode.Passthrough, PassthroughConfig(setOf(AudioEncoding.Dts), dtsCoreFallback = false)),
            Control.SetPitch(7.0),
            Control.SetPauseAtItemEnd(true),
            Control.ReportViewerAct,
            Control.SetKeptTracks(KeptTracks(subtitlesOff = true)),
            Control.SetKeptTracks(null),
            Control.SetSkipSilence(true),
            Control.SetMuted(true),
            Control.SetVideoEnabled(false),
            Control.SetLoop(LoopMode.One),
            Control.SetShuffle(true, Long.MAX_VALUE - 1),
            Control.SetShuffle(false, null),
            Control.SetAbLoop(5.seconds, 7.seconds),
            Control.SetAbLoop(5.seconds, null),
            Control.SetAbLoop(null, null),
            Control.SetVideoScale(VideoScale.Stretch),
            Control.SetVideoAdjustments(snapshot.videoAdjustments),
            Control.SetRenderQuality(snapshot.renderQuality),
            Control.SetVideoTransform(snapshot.videoTransform),
            Control.SetVideoTransform(VideoTransform.Identity),
            Control.SetCutsBlackBars(true),
            Control.SetPictureCrop(PictureCrop(1, 2, 3, 4)),
            Control.SetPictureCrop(null),
            Control.SetSphericalView(snapshot.sphericalView),
            Control.SetStereo3dMode(Stereo3dMode.RightEye),
            Control.SetSphericalView(SphericalView()),
            Control.SetHdrPolicy(HdrPolicy.ToneMap),
            Control.SetFlashGuard(FlashGuard.On),
            Control.SetSubtitleDelay((-250).milliseconds),
            Control.SetSubtitleStretch(1.0427, secondary = false),
            Control.SetSubtitleStretch(0.96, secondary = true),
            Control.SetSubtitleScale(1.25f),
            Control.SetSubtitleStyle(style),
            Control.SetSubtitleStyle(SubtitleStyleOverride(bold = false)),
            Control.SetSubtitleStyle(null),
            Control.SetSubtitlePosition(0.85f),
            Control.SetForcedPicturesOnly(true),
            Control.SetForcedPicturesOnly(false),
            Control.SetSubtitleSafeArea(SubtitleSafeArea(0.05f, 0.1f, 0.15f, 0.2f)),
            Control.SetAudioDelay(Duration.INFINITE),
            Control.SetAudioDelays(mapOf("" to 40.milliseconds, "a b" to (-200).milliseconds)),
            Control.SetAudioDelays(emptyMap()),
            Control.SetAudioDelays(null),
            Control.SetSleepTimer(SleepTimer.After(30.minutes), 5.seconds),
            Control.SetSleepTimer(SleepTimer.At(90.seconds), Duration.ZERO),
            Control.SetSleepTimer(SleepTimer.EndOfItem, KitePlayer.DEFAULT_SLEEP_FADE),
            Control.SetSleepTimer(null, KitePlayer.DEFAULT_SLEEP_FADE),
            Control.SetEqualizer(snapshot.equalizer),
            Control.SetMarkers(listOf(Marker(1.seconds, "a"), Marker(2.seconds, "b", stops = true, resumeAfter = 3.seconds, showsOnSeekBar = true))),
            Control.SetMarkers(emptyList()),
            Control.SetFurthestPosition(95.seconds, 2),
            Control.SetFurthestPosition(95.seconds, null),
            Control.SetLoop(LoopMode.One, LoopRounds(count = 2)),
            Control.SetAbLoop(1.seconds, null, LoopRounds(pause = 1.seconds, speedStep = -0.5)),
        )
        for (control in controls) {
            val message = PageMessage.Send(control)
            assertEquals(message, message.roundTrip(), "the control ${control.member} changed on the way")
        }
        assertEquals(54, controls.map { it.member }.distinct().size, "every control is here")
    }

    @Test
    fun theOtherPageMessagesComeBackAsTheyWent() {
        val messages = listOf(
            PageMessage.Init("https://example.com/kite.mjs", 48_000, 2, 0.02, "https://example.com/kiteass.mjs"),
            PageMessage.Init("./kite.mjs", 0, 0, null),
            PageMessage.Init(
                "./kite.mjs",
                0,
                0,
                null,
                jspiUrl = "https://example.com/kite-jspi.mjs",
                asyncifyUrl = "https://example.com/kite-asyncify.mjs",
            ),
            PageMessage.Close(5),
            PageMessage.Cancel(7),
        )
        for (message in messages) assertEquals(message, message.roundTrip())
    }

    @Test
    fun everyAnswerAndFailureComesBackAsItWent() {
        val replies = listOf(
            WorkerMessage.Reply(1),
            WorkerMessage.Reply(2, answer = Answer.Change(TrackChange.Applied(TrackKind.Subtitle, TrackId(2)))),
            WorkerMessage.Reply(3, answer = Answer.Change(TrackChange.Applied(TrackKind.Audio, null))),
            WorkerMessage.Reply(4, answer = Answer.Change(TrackChange.Superseded(TrackKind.Video, TrackId(5)))),
            WorkerMessage.Reply(5, answer = Answer.Change(TrackChange.Discarded("a stop came first"))),
            WorkerMessage.Reply(6, answer = Answer.Track(TrackId(-3))),
            WorkerMessage.Reply(7, answer = Answer.Text("KitePlayer support bundle\nplatform wasmJs")),
            WorkerMessage.Reply(8, answer = Answer.Warnings(warnings.mapIndexed { i, w -> TimedWarning(Long.MAX_VALUE - i, w) })),
            WorkerMessage.Reply(9, answer = Answer.Warnings(emptyList())),
            WorkerMessage.Reply(9, answer = Answer.Summary(summary)),
            WorkerMessage.Reply(9, answer = Answer.Summary(null)),
            WorkerMessage.Reply(90, answer = Answer.Time(12_345_678L.microseconds)),
            WorkerMessage.Reply(91, answer = Answer.Time((-1500).milliseconds)),
            WorkerMessage.Reply(92, answer = Answer.Items(listOf(item, MediaItem("https://example.com/b.mp3")))),
            WorkerMessage.Reply(93, answer = Answer.Items(emptyList())),
            WorkerMessage.Reply(94, answer = Answer.Memento(mapOf("version" to "3", "speed" to "1.5"), listOf(item))),
            WorkerMessage.Reply(10, Failure.Playback(PlaybackError.NotMedia("https://example.com/x"))),
            WorkerMessage.Reply(11, Failure.Argument("speed must be within 0.25..4.0")),
            WorkerMessage.Reply(12, Failure.State("nothing is open")),
            WorkerMessage.Reply(13, Failure.Unsupported("the source is not seekable")),
        )
        for (reply in replies) assertEquals(reply, reply.roundTrip())
    }

    @Test
    fun everyEventComesBackAsItWent() {
        val interstitial = InterstitialPlayback(
            HlsDateRange(
                10.seconds, "break-1", InterstitialPlayback.CLASS, 1_791_000_000_000L, 15.seconds, null, false,
                mapOf("ID" to "break-1", "X-ASSET-URI" to "ad.m3u8", "X-RESTRICT" to "SKIP,JUMP"),
            ),
            "https://example.com/ad.m3u8", 1, 2, 15.seconds, 2.seconds, false,
        )
        val events = listOf(
            PlayerEvent.Opened(item, tracks),
            PlayerEvent.InterstitialStarted(
                InterstitialPlayback(null, "https://example.com/ad.mp4", 0, 2, 15.seconds, 0.seconds, false, item.interstitials.first(), 5.seconds, "https://example.com/shop"),
            ),
            PlayerEvent.SeekCompleted(Generation(7), 61_500.milliseconds),
            PlayerEvent.VideoSizeChanged(VideoSize(1280, 720, 1, 1)),
            PlayerEvent.AudioFormatChanged(44_100, 6),
            PlayerEvent.FirstFrameRendered(41.milliseconds),
            PlayerEvent.FramePresented(Pts(1_001_000L), Long.MAX_VALUE - 7, 3.milliseconds, true),
            PlayerEvent.FramePresented(Pts(1_001_000L), 5, 3.milliseconds, exact = false, latencyKnown = false),
            PlayerEvent.AudioOutputBecameNoisy(Long.MAX_VALUE - 11),
            PlayerEvent.Ended,
            PlayerEvent.Warning(warnings.first()),
            PlayerEvent.Failed(errors.first()),
            PlayerEvent.ChapterChanged(Chapter(2, 120.seconds, 180.seconds, "Middle")),
            PlayerEvent.ChapterChanged(null),
            PlayerEvent.MarkerReached(Marker(30.seconds, "intro-end")),
            PlayerEvent.TimedEventReached(
                HlsDateRange(
                    12.seconds, "ad-1", "com.example.ad", 1_791_000_000_123L, 30.seconds, 32.seconds, true,
                    mapOf("ID" to "ad-1", "X-AD-ID" to "a,b", "SCTE35-OUT" to "0xFC30"),
                ),
            ),
            PlayerEvent.TimedEventReached(
                DashEvent(4.seconds, null, "urn:scte:scte35:2014:xml+bin", "1", "7", ByteArray(256) { it.toByte() }, inband = true),
            ),
            PlayerEvent.TimedEventReached(TimedMetadata(9.seconds, 2.seconds, byteArrayOf(0x49, 0x44, 0x33, 4, 0, 0, 0, 0, 0, 0))),
            PlayerEvent.TimedEventReached(Scte35Splice(9.seconds, 15.seconds, Scte35Splice.SPLICE_INSERT, byteArrayOf(0xFC.toByte(), 0x30, 0, 0x80.toByte()))),
            PlayerEvent.TimedEventReached(PeriodStart(20.seconds, "ad", 20.seconds, 10.seconds)),
            PlayerEvent.InterstitialStarted(interstitial),
            PlayerEvent.InterstitialProgressed(interstitial, 75),
            PlayerEvent.InterstitialEnded(interstitial.copy(position = 4.seconds, duration = null), InterstitialEnd.Skipped),
            PlayerEvent.TracksAdded(tracks.all.takeLast(2)),
            PlayerEvent.TrackChosenByPlayer(TrackKind.Audio, TrackId(3)),
            PlayerEvent.TrackChosenByPlayer(TrackKind.Subtitle, null),
            PlayerEvent.ItemFinished(summary),
            PlayerEvent.ItemFinished(PlaybackSummary()),
            PlayerEvent.LoudnessMeasured(item, MeasuredLoudness(-9.5f, 1.25f)),
        )
        for (event in events) assertEquals(WorkerMessage.Event(event), WorkerMessage.Event(event).roundTrip())
        assertEquals(20, events.map { it::class }.distinct().size, "every kind of event is here")
    }

    @Test
    fun everyWarningComesBackOfTheSameKind() {
        for (warning in warnings) {
            val message = WorkerMessage.Event(PlayerEvent.Warning(warning))
            assertEquals(message, message.roundTrip(), "the warning $warning changed on the way")
        }
        assertEquals(65, warnings.map { it::class }.distinct().size, "every kind of warning is here")
    }

    @Test
    fun everyErrorComesBackOfTheSameKind() {
        for (error in errors) {
            val message = WorkerMessage.Event(PlayerEvent.Failed(error))
            assertEquals(message, message.roundTrip(), "the error $error changed on the way")
        }
        assertEquals(17, errors.map { it::class }.distinct().size, "every kind of error is here")
    }

    @Test
    fun theStateProgressAndStatsComeBackAsTheyWent() {
        val messages = listOf(
            WorkerMessage.Hello(WORKER_PROTOCOL),
            WorkerMessage.Hello(null),
            WorkerMessage.Ready,
            WorkerMessage.InitFailed("the codec module did not load"),
            WorkerMessage.State(snapshot),
            WorkerMessage.State(PlayerSnapshot()),
            WorkerMessage.Progressed(Progress(12_345_678L.microseconds, 2.seconds, listOf(0.seconds..30.seconds))),
            WorkerMessage.Progressed(
                Progress(
                    position = 7.seconds,
                    timeOfDayMillis = 1_791_408_847_123L,
                    firstTimeOfDayMillis = 1_791_408_840_000L,
                    lastTimeOfDayMillis = 1_791_408_870_000L,
                    liveWindow = LiveWindow(start = 4_321_987L.microseconds, edge = 64_321_987L.microseconds),
                    sleepTimeLeft = 90.seconds,
                    furthest = 95.seconds,
                ),
            ),
            WorkerMessage.Progressed(Progress()),
            WorkerMessage.Stats(stats),
            WorkerMessage.Stats(stats.copy(hardwareDecode = HwdecStatus.HardwareZeroCopy(HwdecKind.VideoToolbox), containerBitrate = null)),
            WorkerMessage.Stats(PlaybackStats()),
            WorkerMessage.Cover(CoverArt(ByteArray(256) { it.toByte() }, "image/png")),
            WorkerMessage.Cover(CoverArt(byteArrayOf(1), null)),
            WorkerMessage.Cover(null),
            WorkerMessage.Audio(true),
            WorkerMessage.Audio(false),
        )
        for (message in messages) assertEquals(message, message.roundTrip())
    }

    @Test
    fun aMessageOfAnotherKindIsIgnored() {
        assertNull(decodePageMessage(null))
        assertNull(decodeWorkerMessage(null))
        assertNull(decodePageMessage(WorkerMessage.Ready.encode()))
        assertNull(decodeWorkerMessage(PageMessage.Send(Control.Play).encode()))
        assertNull(decodeWorkerMessage(jsObject()))
        assertNull(decodePageMessage(unknownCommand()))
        assertNull(decodeWorkerMessage(unknownEvent()))
    }

    @Test
    fun aValueItsTypeRefusesMakesNoMessage() {
        assertNull(decodePageMessage(threeBandEqualizer()), "an equaliser has ten bands, and the decoder must not throw")
    }

    @Test
    fun aReplyThatCannotBeReadStillEndsItsCall() {
        val reply = assertIs<WorkerMessage.Reply>(decodeWorkerMessage(replyWithUnknownAnswer()))
        assertEquals(7, reply.id)
        val failure = assertIs<Failure.Playback>(reply.failure)
        assertIs<PlaybackError.Internal>(failure.error)
    }

    @Test
    fun aFailureIsThrownOnThePageAsTheKindKitePlayerThrows() {
        val error = PlaybackError.NotMedia("https://example.com/x")
        assertEquals(Failure.Playback(error), Failure.of(PlaybackException(error)))
        assertEquals(Failure.Argument("bad"), Failure.of(IllegalArgumentException("bad")))
        assertEquals(Failure.State("closed"), Failure.of(IllegalStateException("closed")))
        assertEquals(Failure.Unsupported("no"), Failure.of(UnsupportedOperationException("no")))
        assertEquals(Failure.Playback(PlaybackError.Internal("boom")), Failure.of(RuntimeException("boom")))

        assertEquals(error, assertIs<PlaybackException>(Failure.Playback(error).toException()).error)
        assertIs<IllegalArgumentException>(Failure.Argument("bad").toException())
        assertIs<UnsupportedOperationException>(Failure.Unsupported("no").toException())
        assertIs<IllegalStateException>(Failure.State("closed").toException())
    }

    @Test
    fun aCancellationInTheWorkerDoesNotCancelThePageCaller() {
        val failure = Failure.of(CancellationException("the worker's call was cancelled"))
        assertEquals(Failure.State("the worker's call was cancelled"), failure)
        val thrown = failure.toException()
        assertIs<IllegalStateException>(thrown)
        assertFalse(thrown is CancellationException, "a cancellation on the page would cancel the caller's coroutine")
    }

    @Test
    fun anItemWithAReaderOfItsOwnIsRefused() {
        val reader = MediaIo.ofBytes(ByteArray(1))
        val refused = listOf(
            MediaItem.from(reader, "bytes.mp4"),
            MediaItem("https://example.com/a.mp4", externalSubtitles = listOf(SubtitleSource("a.srt", io = reader))),
            MediaItem("https://example.com/a.mp4", externalAudio = listOf(AudioSource("a.m4a", io = reader))),
        )
        for (media in refused) {
            assertIs<PlaybackError.ConfigurationInvalid>(crossingRefusal(media)?.error, "$media must be refused")
        }
        assertIs<PlaybackError.ConfigurationInvalid>(crossingRefusal(SubtitleSource("a.srt", io = reader))?.error)
        assertNull(crossingRefusal(item), "an item with addresses only crosses whole")
        assertNull(crossingRefusal(SubtitleSource("a.srt")))
    }

    @Test
    fun aNumberPast2To53CrossesExactly() {
        val seed = Long.MAX_VALUE - 1
        assertTrue(seed.toDouble().toLong() != seed, "a JS number would round this seed")
        val crossed = assertIs<PageMessage.Send>(PageMessage.Send(Control.SetShuffle(true, seed)).roundTrip())
        assertEquals(seed, assertIs<Control.SetShuffle>(crossed.control).seed)
    }
}

@JsFun("() => ({ t: 'call', id: 3, command: { t: 'notAMember' } })")
private external fun unknownCommand(): JsAny

@JsFun("() => ({ t: 'event', event: { t: 'NotAnEvent' } })")
private external fun unknownEvent(): JsAny

@JsFun("() => ({ t: 'send', control: { t: 'setEqualizer', value: { gainsDb: [1, 2, 3], preampDb: 0 } } })")
private external fun threeBandEqualizer(): JsAny

@JsFun("() => ({ t: 'reply', id: 7, answer: { t: 'notAnAnswer' } })")
private external fun replyWithUnknownAnswer(): JsAny
