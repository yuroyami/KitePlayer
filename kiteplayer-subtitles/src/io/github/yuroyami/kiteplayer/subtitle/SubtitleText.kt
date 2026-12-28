package io.github.yuroyami.kiteplayer.subtitle

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.spi.SubtitleFileReading

/** The readers of this module as one, which a backend hands to the engine for external subtitle files. */
@OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)
@kotlin.native.HiddenFromObjC
@KitePlayerInternalApi
public object SubtitleText {

    /** The cues of the file [text], in the format that it shows itself to be in. [vttHint] is true for WebVTT. */
    public fun parse(text: String, vttHint: Boolean): List<SubtitleCue> = when {
        // A TTML or DFXP document is known by its root element, whatever its name (#492).
        TtmlParser.isTtml(text) -> TtmlParser.parse(text)
        // The files that a tool saved from YouTube (#1835).
        YouTubeCaptionParser.isYouTube(text) -> YouTubeCaptionParser.parse(text)
        // An ASS document announces itself; the hint flags are SRT/VTT's business.
        text.trimStart('\uFEFF', ' ', '\r', '\n').startsWith("[Script Info]", ignoreCase = true) -> AssParser.parse(text)
        vttHint -> WebVttParser.parse(text)
        // Synced lyrics open with a tag and stamp their lines (#443).
        LrcParser.isLrc(text) -> LrcParser.parse(text)
        else -> SubRipParser.parse(text)
    }

    /** The cues of a file that is no text, or null when this module does not read it. */
    public fun parseBytes(bytes: ByteArray): SubtitleFileReading? =
        // The name is not FFmpeg's `stl`, which is Spruce STL (#1647).
        if (EbuStlParser.isEbuStl(bytes)) SubtitleFileReading(EbuStlParser.parse(bytes), format = "ebustl") else null
}
