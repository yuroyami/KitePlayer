package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.CueDisplayAlign
import io.github.yuroyami.kiteplayer.subtitle.CueRegion
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.TtmlParser
import kotlin.math.roundToInt

/**
 * One subtitle cue: its text, with `<i>`, `<b>` and `<u>` and line breaks, from [startMicros] until
 * [endMicros]. [settings] are its WebVTT cue settings, such as `line:10%,start`, or empty.
 */
internal class TimedCue(val startMicros: Long, val endMicros: Long, val text: String, val settings: String = "")

/**
 * TTML documents as cues (#402), for the subtitle sets of a DASH presentation that FFmpeg cannot
 * read: a sidecar TTML file, and the TTML document in each sample of an `stpp` track. The cues
 * reach the player as WebVTT, which the HLS path already plays.
 *
 * The document is read by kiteplayer-subtitles' [TtmlParser] (#492), which every TTML file the
 * player opens goes through. What is kept here is what a cue can carry through the player's packet
 * path: the text, its line breaks, italic, bold and underline, and the place of its region (#705).
 * FFmpeg's WebVTT reader hands a cue's settings beside its packet, and the decoder places the cue by
 * them (#890). A region's background, clipping and the other styles do not cross the conversion.
 */
internal object Ttml {

    /**
     * The cues of [xml], in time order, their times plus [offsetMicros]. Paragraphs of one region
     * shown for the same time become one cue, because two cues at the same place would overlap
     * where TTML flows them one under the other.
     */
    fun cues(xml: String, offsetMicros: Long = 0): List<TimedCue> {
        val out = ArrayList<TimedCue>()
        var lastRegion: CueRegion? = null
        for (cue in TtmlParser.read(xml)) {
            val text = webVttText(cue.spans)
            if (text.isEmpty()) continue
            val region = cue.layout.region
            val start = cue.startMicros + offsetMicros
            val end = cue.endMicros + offsetMicros
            val previous = out.lastOrNull()
            if (region != null && previous != null && region == lastRegion &&
                previous.startMicros == start && previous.endMicros == end
            ) {
                out[out.lastIndex] = TimedCue(start, end, previous.text + "\n" + text, previous.settings)
                continue
            }
            out += TimedCue(start, end, text, region?.let { settingsOf(it, cue.layout.alignment) }.orEmpty())
            lastRegion = region
        }
        return out
    }

    /**
     * WebVTT settings that put a cue where [region] puts its text (#705): the box inside the padding
     * as `position` and `size`, the text aligned in it as [alignment] says, and the line at the box's
     * top, middle or bottom as the region's display alignment says.
     */
    internal fun settingsOf(region: CueRegion, alignment: CueAlignment): String {
        val left = region.left + region.padding.left * region.width
        val width = region.width * (1f - region.padding.left - region.padding.right)
        val top = region.top + region.padding.top * region.height
        val height = region.height * (1f - region.padding.top - region.padding.bottom)
        val (align, anchor) = when (alignment) {
            CueAlignment.TopLeft, CueAlignment.MiddleLeft, CueAlignment.BottomLeft -> "left" to left
            CueAlignment.TopRight, CueAlignment.MiddleRight, CueAlignment.BottomRight -> "right" to left + width
            else -> "center" to left + width / 2f
        }
        val line = when (region.displayAlign) {
            CueDisplayAlign.Before -> "${percent(top)},start"
            CueDisplayAlign.Center -> "${percent(top + height / 2f)},center"
            CueDisplayAlign.After -> "${percent(top + height)},end"
        }
        return "line:$line position:${percent(anchor)} size:${percent(width)} align:$align"
    }

    /** A 0 to 1 fraction as a WebVTT percentage with at most two decimals. */
    private fun percent(fraction: Float): String {
        val hundredths = (fraction.coerceIn(0f, 1f) * 10_000f).roundToInt()
        val whole = hundredths / 100
        val rest = hundredths % 100
        return if (rest == 0) "$whole%" else "$whole.${rest.toString().padStart(2, '0').trimEnd('0')}%"
    }

    /**
     * [spans] as WebVTT cue text: each run escaped and inside its own tags, because WebVTT cannot
     * turn italic off inside `<i>`. Neighbouring runs in the same look share their tags.
     */
    private fun webVttText(spans: List<StyledSpan>): String = buildString {
        var tags = emptyList<String>()
        var open = false
        fun close() {
            if (open) tags.asReversed().forEach { append("</").append(it).append('>') }
            open = false
        }
        for (span in spans) {
            val look = tagsOf(span)
            span.text.split('\n').forEachIndexed { index, part ->
                if (index > 0) {
                    close()
                    append('\n')
                }
                if (part.isEmpty()) return@forEachIndexed
                if (!open || look != tags) {
                    close()
                    tags = look
                    tags.forEach { append('<').append(it).append('>') }
                    open = true
                }
                append(escape(part))
            }
        }
        close()
    }

    private fun tagsOf(span: StyledSpan): List<String> = buildList {
        if (span.style.italic) add("i")
        if (span.style.bold) add("b")
        if (span.style.underline) add("u")
    }

    private fun escape(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

/** [cues] as one WebVTT document, which FFmpeg's WebVTT reader takes as one subtitle segment. */
internal fun webVtt(cues: List<TimedCue>): String = buildString {
    append("WEBVTT\n\n")
    for (cue in cues) {
        // An empty line ends a cue block in WebVTT, and FFmpeg's reader then takes the next line
        // as an identifier, fails its timing and drops every later cue of the document. A TTML
        // `<br/><br/>` gives such a line, so a cue's blank lines are left out (#620).
        val lines = cue.text.lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) continue
        append(vttTime(cue.startMicros)).append(" --> ").append(vttTime(cue.endMicros))
        if (cue.settings.isNotEmpty()) append(' ').append(cue.settings)
        append('\n')
        lines.joinTo(this, "\n")
        append("\n\n")
    }
}

/** Microseconds as a WebVTT timestamp, `hh:mm:ss.ttt`, never negative. */
private fun vttTime(micros: Long): String {
    val millis = micros.coerceAtLeast(0) / 1000
    val hours = millis / 3_600_000
    val minutes = millis / 60_000 % 60
    val seconds = millis / 1000 % 60
    val fraction = millis % 1000
    return "${hours.toString().padStart(2, '0')}:${minutes.toString().padStart(2, '0')}:" +
        "${seconds.toString().padStart(2, '0')}.${fraction.toString().padStart(3, '0')}"
}
