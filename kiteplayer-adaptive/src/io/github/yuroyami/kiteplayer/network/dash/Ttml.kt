@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.subtitle.CarriedCue
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.CueDisplayAlign
import io.github.yuroyami.kiteplayer.subtitle.CueRegion
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.whenCueStartsLater
import io.github.yuroyami.kiteplayer.subtitle.TtmlParser
import kotlin.math.roundToInt

/**
 * One subtitle cue: its text, with `<i>`, `<b>` and `<u>` and line breaks, from [startMicros] until
 * [endMicros]. [settings] are its WebVTT cue settings, such as `line:10%,start`, or empty, and [id] is its identifier.
 * [whole] is the cue with every style and its region, as the parser of a file gives it.
 */
internal class TimedCue(
    val startMicros: Long,
    val endMicros: Long,
    val text: String,
    val settings: String = "",
    val id: String? = null,
    val whole: SubtitleCue.Text? = null,
) {
    fun at(startMicros: Long, endMicros: Long): TimedCue = TimedCue(startMicros, endMicros, text, settings, id, whole)

    /** The part of this cue from [from] to [until], whose words are sung when they were (#1639). */
    fun cutTo(from: Long, until: Long): TimedCue =
        TimedCue(from, until, text, settings, id, whole?.let { it.copy(spans = it.spans.whenCueStartsLater(from - startMicros)) })
}

/**
 * TTML documents as cues (#402), for the subtitle sets of a DASH presentation that FFmpeg cannot
 * read: a sidecar TTML file, and the TTML document in each sample of an `stpp` track. The cues
 * reach the player as WebVTT, which the HLS path already plays.
 *
 * The document is read by kiteplayer-subtitles' [TtmlParser] (#492), which every TTML file the
 * player opens goes through. FFmpeg's WebVTT reader keeps the text of a cue and its settings (#890), so a
 * cue goes there twice: as WebVTT text with the place of its region (#705), which any reader takes, and
 * whole, as a [CarriedCue] beside the settings, which the player's decoder takes (#1704).
 */
internal object Ttml {

    /**
     * The cues of [xml], in time order, their times plus [offsetMicros], one for each cue of the document. Two
     * paragraphs of one region stay two cues, which the region stacks as it does for a file.
     */
    fun cues(xml: String, offsetMicros: Long = 0): List<TimedCue> = TtmlParser.read(xml).mapNotNull { cue ->
        val region = cue.layout.region
        val text = webVttText(cue.spans).ifEmpty {
            // The background of a region that stands without text. One with no end of its own is not worth a
            // cue of hours in each segment.
            val stands = region != null && region.backgroundColor ushr 24 != 0 && cue.spans.all { it.text.isEmpty() } &&
                cue.endMicros - cue.startMicros <= LONGEST_BOX_MICROS
            if (stands) EMPTY_TEXT else return@mapNotNull null
        }
        TimedCue(
            startMicros = cue.startMicros + offsetMicros,
            endMicros = cue.endMicros + offsetMicros,
            text = text,
            settings = region?.let { settingsOf(it, cue.layout.alignment) }.orEmpty(),
            whole = cue,
        )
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

    /** What stands for a cue with no text, because an empty line ends a cue of WebVTT. */
    private const val EMPTY_TEXT = "&nbsp;"
    private const val LONGEST_BOX_MICROS = 3_600_000_000L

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
        cue.id?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() && "-->" !in it }?.let { append(it).append('\n') }
        append(vttTime(cue.startMicros)).append(" --> ").append(vttTime(cue.endMicros))
        if (cue.settings.isNotEmpty()) append(' ').append(cue.settings)
        if (cue.whole != null) append(' ').append(CarriedCue.write(cue.whole))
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
