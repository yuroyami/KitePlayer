package io.github.yuroyami.kiteplayer.test

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.minutes

/**
 * What a [TestPlayer] finds at an address: made-up media, described by what an app can see of it.
 *
 * ```kotlin
 * TestMedia(duration = 20.minutes, tracks = listOf(TestTrack.video(), TestTrack.audio("en"), TestTrack.audio("fr")))
 * TestMedia(failsToOpen = SourceFailureReason.NotFound)
 * TestMedia(failsAt = 5.seconds)
 * ```
 */
public class TestMedia(
    /** How long it is, or null for a live stream, which has no end and cannot be sought into. */
    public val duration: Duration? = 10.minutes,
    /** Its tracks, in order. */
    public val tracks: List<TestTrack> = listOf(TestTrack.video(), TestTrack.audio()),
    /** Whether it can be sought into. */
    public val seekable: Boolean = duration != null,
    public val chapters: List<Chapter> = emptyList(),
    /** The tags of the file, such as `title` and `artist`. */
    public val tags: Map<String, String> = emptyMap(),
    /** How long the open takes, for a screen that shows it is loading. */
    public val openTakes: Duration = ZERO,
    /** Why it cannot be opened, or null when it can. The player fails with [PlaybackError.SourceUnavailable]. */
    public val failsToOpen: SourceFailureReason? = null,
    /** Where reading it fails, or null when it is whole. The player plays what lies before and then fails. */
    public val failsAt: Duration? = null,
    /** Why reading fails at [failsAt]. */
    public val failsWith: SourceFailureReason = SourceFailureReason.NoAnswer,
) {
    init {
        require(tracks.any { it.kind != TrackKind.Subtitle }) { "media needs a sound or a picture" }
        require(duration == null || duration > ZERO) { "media needs a length, or null for a live stream" }
        require(!seekable || duration != null) { "a live stream of a test cannot be sought into" }
    }
}

/** One track of a [TestMedia]. */
public class TestTrack private constructor(
    public val kind: TrackKind,
    public val language: String?,
    public val title: String?,
    public val isDefault: Boolean,
    internal val size: VideoSize?,
    internal val cues: List<SubtitleCue>,
) {
    public companion object {
        /** Pictures of [width] by [height], 25 in a second. */
        public fun video(width: Int = 1920, height: Int = 1080, title: String? = null, isDefault: Boolean = false): TestTrack =
            TestTrack(TrackKind.Video, null, title, isDefault, VideoSize(width, height), emptyList())

        /** A stereo sound, which is silent. */
        public fun audio(language: String? = null, title: String? = null, isDefault: Boolean = false): TestTrack =
            TestTrack(TrackKind.Audio, language, title, isDefault, null, emptyList())

        /** Subtitles with [cues]. [line] makes one of plain text. */
        public fun subtitles(cues: List<SubtitleCue>, language: String? = null, title: String? = null, isDefault: Boolean = false): TestTrack =
            TestTrack(TrackKind.Subtitle, language, title, isDefault, null, cues.sortedBy { it.startMicros })

        /** A subtitle of plain [text], shown from [start] to [end]. */
        public fun line(start: Duration, end: Duration, text: String): SubtitleCue =
            SubtitleCue.Text(start.inWholeMicroseconds, end.inWholeMicroseconds, listOf(StyledSpan(text)))
    }
}
