package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.audio.LoudnessResult
import io.github.yuroyami.kiteplayer.ffmpeg.SnapshotFormat
import io.github.yuroyami.kiteplayer.ffmpeg.Thumbnail
import io.github.yuroyami.kiteplayer.ffmpeg.Waveform
import io.github.yuroyami.kiteplayer.network.DownloadProgress
import io.github.yuroyami.kiteplayer.network.DownloadSelection
import io.github.yuroyami.kiteplayer.network.DownloadedItem
import io.github.yuroyami.kiteplayer.network.HttpReaderPolicy
import io.github.yuroyami.kiteplayer.network.dash.DashAdaptationSet
import io.github.yuroyami.kiteplayer.network.dash.DashBaseUrl
import io.github.yuroyami.kiteplayer.network.dash.DashBaseUrls
import io.github.yuroyami.kiteplayer.network.dash.DashContentSteering
import io.github.yuroyami.kiteplayer.network.dash.DashManifest
import io.github.yuroyami.kiteplayer.network.dash.DashPeriod
import io.github.yuroyami.kiteplayer.network.dash.DashRepresentation
import io.github.yuroyami.kiteplayer.network.dash.DashSegmentBase
import io.github.yuroyami.kiteplayer.network.dash.DashSegmentList
import io.github.yuroyami.kiteplayer.network.dash.DashSegmentPlan
import io.github.yuroyami.kiteplayer.network.dash.DashSegmentTemplate
import io.github.yuroyami.kiteplayer.network.dash.DashSegmentUrl
import io.github.yuroyami.kiteplayer.network.dash.DashTiles
import io.github.yuroyami.kiteplayer.network.dash.DashUrlPolicy
import io.github.yuroyami.kiteplayer.session.InterruptionPolicy
import io.github.yuroyami.kiteplayer.session.MediaSessionPhase
import io.github.yuroyami.kiteplayer.session.MediaSessionState
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HdrStaticMetadata
import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import io.github.yuroyami.kiteplayer.spi.SourceEdition
import io.github.yuroyami.kiteplayer.spi.SourceEditionPart
import io.github.yuroyami.kiteplayer.spi.SourceRun
import io.github.yuroyami.kiteplayer.spi.SourceRuns
import io.github.yuroyami.kiteplayer.spi.StreamDivergence
import io.github.yuroyami.kiteplayer.spi.StreamReplayGain
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.TypesetFrame
import io.github.yuroyami.kiteplayer.spi.Vp9CodecConfiguration
import io.github.yuroyami.kiteplayer.subtitle.BitmapRegion
import io.github.yuroyami.kiteplayer.subtitle.CueLayout
import io.github.yuroyami.kiteplayer.subtitle.CueRegion
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

// Every value type that can grow, from the modules that kiteplayer depends on (#676).
class ValueTypeContractTest {
    private val bitmap = RgbaBitmap(1, 1, ByteArray(4))
    private val template = DashSegmentTemplate("init.mp4", "\$Number\$.m4s", 1, 1000, 2000, emptyList())
    private val representation = DashRepresentation(
        "v", 1000, "avc1", "video/mp4", 640, 360, "https://example.com/", template, emptyList(), null,
    )
    private val adaptationSet = DashAdaptationSet("video", "video/mp4", template, listOf(representation))
    private val period = DashPeriod("https://example.com/", 1_000_000, listOf(adaptationSet))
    private val chapter = Chapter(0, 0.seconds, 1.seconds, "one")
    private val part = SourceEditionPart(Pts(0), Pts(1), "part", false, null, null)

    private val samples: List<Any> = listOf(
        AudioConfig(),
        AudioSettings(),
        AudioOutputDevice("id", "Speakers", true),
        AudioRoute("id", "Speakers", AudioRouteKind.Bluetooth),
        AudioOutputState(AudioOutputMode.Pcm, 2, 48_000),
        AudioSource("file:///a.m4a"),
        Backends(),
        BufferPolicy(),
        chapter,
        DemuxPolicy(),
        ViewerRules(),
        io.github.yuroyami.kiteplayer.spi.LiveLimits(),
        io.github.yuroyami.kiteplayer.spi.CaptionServiceInfo(true, 1),
        RecordingOptions(),
        DownmixConfig(),
        DrmConfig(mapOf("9eb4050de44b4802932e27d75083e266" to "166634c675823c235a4a9446fad52e4d")),
        EqualizerSettings(),
        EqualizerFilter(EqualizerFilterKind.Peak, 1_000f),
        ExternalClockPolicy(),
        FileGrowth(),
        IoCachePolicy(),
        LinkedFile("file:///a.idx"),
        Marker(1.seconds, "m"),
        LoopRounds(),
        ViewerCheck(items = 2),
        MeteredLimits(),
        StartQuality(),
        WatchEntry("a", 1.seconds, 2.seconds, 3L),
        WatchHistoryRules(),
        MediaMirror("https://b.test/a.mp4"),
        MediaPart("https://b.test/cd1.mp4"),
        MediaFingerprint("8e245d9679d31e12", 12_909_756),
        SubtitleQuery(),
        SubtitleChoice(SubtitleSource("film.srt")),
        AudioFades(),
        MediaEdition(0, "Main", 7L, true, false, true, 2.seconds),
        MediaInspection(3.seconds, Tracks(), mapOf("title" to "t"), listOf(chapter), true),
        InspectedRun(20.seconds, 20.seconds, Tracks(), listOf(chapter)),
        MediaItem("file:///a.mkv"),
        MediaProgram(1, listOf(TrackId(0))),
        CameraAngle(1, "Behind the goal", "en", listOf("alternate")),
        NetworkConfig(),
        NetworkRecovery(),
        CmcdConfig(),
        PlaybackStats(),
        TransportStats(),
        PlayerConfig(),
        PlayerMemento(
            listOf(MediaItem("file:///a.mkv")), 0, 1.seconds, 1.0, true, 1f, false, LoopMode.Off, false,
            0.seconds, 0.seconds, "en", "fr", false,
        ),
        PlayerSnapshot(),
        Progress(),
        KeptTracks(),
        KeptTrack(),
        LiveWindow(1.seconds, 61.seconds),
        QueueConfig(),
        RenderQuality(),
        SourceRefusal("https://example.com/a", 403),
        SphericalView(),
        StreamVariant(0, 1_000_000),
        HlsSessionData("com.example.title", "A film"),
        SubtitleConfig(),
        SubtitleSource("file:///a.srt"),
        SubtitleTiming(),
        ThumbnailSet(),
        ThumbnailSource("file:///a.vtt"),
        CoverSource("file:///a.png"),
        TrackInfo(TrackId(1), TrackKind.Audio, "aac"),
        Tracks(),
        VariantFit(),
        VideoAdjustments(),
        VideoColorMatrix.Sepia,
        MeasuredLoudness(-14f, 0.9f),
        VideoProjection(ProjectionKind.Equirectangular),
        Stereo3dLayout(Stereo3dArrangement.SideBySide),
        VideoTransform(),
        LoudnessResult(-23.0, 0.5f, 10),
        Thumbnail(1.seconds, 1, 1, ByteArray(1), SnapshotFormat.Png),
        Waveform(1.seconds, FloatArray(1), FloatArray(1)),
        HttpReaderPolicy(),
        DownloadSelection(maxVideoHeight = 720),
        DownloadProgress(3, 10, 4096),
        DownloadedItem(MediaItem("https://example.com/film.mp4"), DownloadProgress(3, 10, 4096), 5.seconds),
        adaptationSet,
        DashBaseUrl("https://example.com/"),
        DashBaseUrls("https://example.com/", listOf(DashBaseUrl("https://example.com/"))),
        DashManifest(false, 1_000_000, listOf(period), "https://example.com/"),
        DashContentSteering("https://example.com/steering", listOf("a")),
        period,
        representation,
        DashSegmentBase(1000, 0L..99L, "init.mp4", 0L..9L),
        DashSegmentList(1000, 2000, 1, emptyList(), "init.mp4", null, listOf(DashSegmentUrl("1.m4s", null))),
        DashSegmentPlan("init.mp4", listOf("1.m4s")),
        template,
        DashSegmentUrl("1.m4s", 0L..9L),
        DashUrlPolicy(),
        InterruptionPolicy(),
        MediaSessionState(
            MediaSessionPhase.Playing, 1.seconds, 2.seconds, 1.0, true, true, "t", "a", "b", false, false,
        ),
        AudioFormat(48_000, 2, SampleFormat.entries.first()),
        ColorSpaceInfo(),
        PlayerStreamInfo(0, TrackKind.Video, "h264"),
        StreamReplayGain(),
        SourceEdition(1L, "Main", true, false, true, listOf(chapter), listOf(part)),
        part,
        SourceRun("p0", Pts(1)),
        SourceRuns(listOf(SourceRun("p0", Pts(1)), SourceRun("p1", null)), 0, Pts(1), false),
        StreamDivergence(0, "width", "640", "720"),
        SubtitleOverlay(listOf(OverlayImage(0, 0, bitmap)), 640, 360, 1L),
        TypesetFrame(640, 360, 640, 360),
        BitmapRegion(0, 0, 1, 1, 640, 360, bitmap),
        CueLayout(),
        CueRegion("r", 0f, 0f, 1f, 1f),
        CueStyle(),
        SubtitleCue.Text(0, 1, listOf(StyledSpan("hi"))),
        SubtitleCue.Bitmap(0, 1, listOf(BitmapRegion(0, 0, 1, 1, 640, 360, bitmap))),
        SubtitleStyleOverride(),
    )

    // Types that are not value types of their own but appear as a property of one.
    private val extras: List<Any> = listOf(
        WatchHistory(),
        0L..1L, bitmap, ProjectionKind.Cubemap(1), MediaClip(1.seconds), VideoSize(2, 2),
        PlaybackError.Internal("x"), DolbyVisionInfo(8, 6, 1), DashTiles(2, 2),
        Vp9CodecConfiguration(null, null, null, null), HdrStaticMetadata(maxContentLightNits = 1000),
        PictureCrop(top = 2), NetworkProxy("http://proxy.test:8080"), CoverArt(byteArrayOf(1), "image/png"),
        TrackMemento(1, "Commentary", 2),
    )

    @Test
    fun everyValueTypeKeepsTheContractOfADataClass() {
        val donors = samples + extras
        val failures = samples.mapNotNull { sample ->
            runCatching { ValueTypeContract.check(sample, donors, hidesText = sample is MediaItem || sample is WatchEntry || sample is MediaMirror || sample is MediaPart) }
                .exceptionOrNull()?.let { "${sample.javaClass.simpleName}: ${it.message}" }
        }
        assertEquals(emptyList(), failures)
    }

    @Test
    fun theTableNamesEveryTypeOnce() {
        assertEquals(samples.size, samples.map { it.javaClass }.toSet().size)
        assertEquals(114, samples.size)
    }
}
