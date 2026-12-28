package io.github.yuroyami.kiteplayer

/**
 * Which kind of file or stream an item is (#1776). The player reads it from the content, so a file with the wrong
 * ending still says what it is. An entry never gets another meaning in a later release, but later releases can add
 * entries, so give a `when` over them an `else`.
 *
 * @property displayName the name to show to a viewer, for example `Matroska`. It is the same in every language.
 * @property mimeType the media type of such a file, for example `video/x-matroska`, or null when there is not one
 *   for all of them. A file with sound alone can also go by its audio type, as `audio/mp4` for [Mp4].
 */
public enum class MediaContainer(public val displayName: String, public val mimeType: String?) {
    Matroska("Matroska", "video/x-matroska"),
    WebM("WebM", "video/webm"),

    /** MP4 and what is built like it, such as M4A and 3GP. */
    Mp4("MP4", "video/mp4"),
    QuickTime("QuickTime", "video/quicktime"),
    MpegTs("MPEG-TS", "video/mp2t"),

    /** An MPEG programme stream, such as a VOB file of a DVD. */
    MpegPs("MPEG-PS", "video/mpeg"),
    Avi("AVI", "video/x-msvideo"),
    Flv("Flash Video", "video/x-flv"),

    /** The Windows Media files WMV, WMA and ASF. */
    Asf("Windows Media", "video/x-ms-asf"),
    Ogg("Ogg", "application/ogg"),
    Wav("WAV", "audio/wav"),
    Aiff("AIFF", "audio/aiff"),
    Flac("FLAC", "audio/flac"),
    Mp3("MP3", "audio/mpeg"),

    /** AAC with a header on each frame, which is ADTS, and in no other container. */
    Aac("AAC", "audio/aac"),

    /** A file that is one picture, or an animated one. */
    Picture("Picture", null),

    /** An HLS stream, whatever its segments are. */
    Hls("HLS", "application/vnd.apple.mpegurl"),

    /** A DASH stream, whatever its segments are. */
    Dash("DASH", "application/dash+xml"),
    SmoothStreaming("Smooth Streaming", "application/vnd.ms-sstr+xml"),

    /** An RTSP session, such as a security camera. */
    Rtsp("RTSP", null),

    /** Something else that the player can play. */
    Other("Other", null),
}
