@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.subtitle

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.native.HiddenFromObjC

/**
 * A whole cue as one word that fits in the settings of a WebVTT cue (#1585, #1704).
 *
 * A stream's TTML, and WebVTT in MP4, reach the player as WebVTT text through FFmpeg, which keeps the settings of a cue
 * and nothing of its colours, sizes and regions. This word goes there beside the settings, so the decoder has the cue
 * that the parser of a file gives. A reader that does not know it skips it, as WebVTT says of an unknown setting. The
 * times are left out, because the packet has them.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public object CarriedCue {

    /** [cue] as one word of ASCII with no space in it. */
    public fun write(cue: SubtitleCue.Text): String {
        val out = Writer()
        out.number(cue.layer)
        out.text(cue.voice)
        layout(out, cue.layout)
        out.number(cue.spans.size)
        for (span in cue.spans) {
            out.text(span.text)
            style(out, span.style)
            out.number(span.wordOffsetMicros)
        }
        return PREFIX + out.fields.joinToString(";")
    }

    /** The cue that [settings] carry, shown from [startMicros] to [endMicros], or null when they carry none that reads. */
    public fun read(settings: String, startMicros: Long, endMicros: Long): SubtitleCue.Text? {
        val at = settings.indexOf(PREFIX)
        if (at < 0) return null
        val end = settings.indexOfAny(BLANKS, at).let { if (it < 0) settings.length else it }
        val fields = Reader(settings.substring(at + PREFIX.length, end).split(';'))
        return try {
            val layer = fields.int()
            val voice = fields.text()
            val layout = layout(fields)
            val spans = List(fields.int().also { require(it in 0..MAX_SPANS) }) { StyledSpan(requireNotNull(fields.text()), style(fields), fields.longOrNull()) }
            SubtitleCue.Text(startMicros, endMicros, spans, layout, layer, voice)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun style(out: Writer, style: CueStyle) {
        out.text(style.fontFamily)
        out.number(style.fontSizePx)
        out.number((if (style.bold) 1 else 0) or (if (style.italic) 2 else 0) or (if (style.underline) 4 else 0) or (if (style.strikeThrough) 8 else 0))
        out.number(style.primaryColor)
        out.number(style.outlineColor)
        out.number(style.shadowColor)
        out.number(style.outlineWidthPx)
        out.number(style.shadowOffsetPx)
        out.number(style.backgroundColor)
        out.number(style.backgroundPaddingPx)
        out.number(style.relativeSize)
        out.number(style.unsungColor)
    }

    private fun style(fields: Reader): CueStyle {
        val family = fields.text()
        val size = fields.floatOrNull()
        val faces = fields.int()
        return CueStyle(
            fontFamily = family,
            fontSizePx = size,
            bold = faces and 1 != 0,
            italic = faces and 2 != 0,
            underline = faces and 4 != 0,
            strikeThrough = faces and 8 != 0,
            primaryColor = fields.int(),
            outlineColor = fields.int(),
            shadowColor = fields.int(),
            outlineWidthPx = fields.float(),
            shadowOffsetPx = fields.float(),
            backgroundColor = fields.int(),
            backgroundPaddingPx = fields.float(),
            relativeSize = fields.float(),
            unsungColor = fields.intOrNull(),
        )
    }

    private fun layout(out: Writer, layout: CueLayout) {
        out.number(layout.alignment.ordinal)
        out.number(layout.marginLeft)
        out.number(layout.marginRight)
        out.number(layout.marginVertical)
        out.number(layout.positionX)
        out.number(layout.positionY)
        out.number(layout.authoredHeight)
        out.number(layout.wrap.ordinal)
        out.number(layout.stacking.ordinal)
        out.number(layout.fadeInMicros)
        out.number(layout.fadeOutMicros)
        out.number(layout.scriptColorMatrix?.ordinal)
        out.number(layout.regionOrder)
        out.number(layout.lineNumber)
        val region = layout.region
        out.text(region?.id)
        if (region == null) return
        out.number(region.left)
        out.number(region.top)
        out.number(region.width)
        out.number(region.height)
        out.number(region.padding.left)
        out.number(region.padding.top)
        out.number(region.padding.right)
        out.number(region.padding.bottom)
        out.number(region.displayAlign.ordinal)
        out.number(region.backgroundColor)
        out.number(region.showBackground.ordinal)
        out.number(if (region.clip) 1 else 0)
        out.number(region.lines)
        out.number(region.anchorY)
        out.number(if (region.scrollsUp) 1 else 0)
    }

    private fun layout(fields: Reader): CueLayout = CueLayout(
        alignment = fields.of(CueAlignment.entries),
        marginLeft = fields.float(),
        marginRight = fields.float(),
        marginVertical = fields.float(),
        positionX = fields.floatOrNull(),
        positionY = fields.floatOrNull(),
        authoredHeight = fields.intOrNull(),
        wrap = fields.of(CueWrap.entries),
        stacking = fields.of(CueStacking.entries),
        fadeInMicros = fields.long(),
        fadeOutMicros = fields.long(),
        scriptColorMatrix = fields.intOrNull()?.let { ScriptColorMatrix.entries.getOrNull(it) },
        regionOrder = fields.int(),
        lineNumber = fields.intOrNull(),
        region = fields.text()?.let { id ->
            CueRegion(
                id = id,
                left = fields.float(),
                top = fields.float(),
                width = fields.float(),
                height = fields.float(),
                padding = CueInsets(fields.float(), fields.float(), fields.float(), fields.float()),
                displayAlign = fields.of(CueDisplayAlign.entries),
                backgroundColor = fields.int(),
                showBackground = fields.of(CueShowBackground.entries),
                clip = fields.int() != 0,
                lines = fields.int(),
                anchorY = fields.float(),
                scrollsUp = fields.int() != 0,
            )
        },
    )

    private class Writer {
        val fields = ArrayList<String>()

        fun number(value: Int?) {
            fields += value?.toString() ?: ""
        }

        fun number(value: Long?) {
            fields += value?.toString() ?: ""
        }

        /**
         * A float goes as its bits, because its text differs from platform to platform. It has a function of its own,
         * because JavaScript cannot tell a whole float from an integer.
         */
        fun number(value: Float?) {
            fields += value?.toRawBits()?.toString() ?: ""
        }

        /** Letters and digits as they are, and every other character as `_` and four digits. Null has a mark of its own. */
        fun text(value: String?) {
            fields += if (value == null) "" else buildString {
                append('t')
                for (char in value) {
                    if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9') append(char) else append('_').append(char.code.toString(16).padStart(4, '0'))
                }
            }
        }
    }

    /** Reads what [Writer] wrote. Anything else is an [IllegalArgumentException]. */
    private class Reader(private val fields: List<String>) {
        private var at = 0

        private fun next(): String = requireNotNull(fields.getOrNull(at++)) { "the word is too short" }

        fun intOrNull(): Int? = next().ifEmpty { null }?.toInt()

        fun int(): Int = next().toInt()

        fun long(): Long = next().toLong()

        fun longOrNull(): Long? = next().ifEmpty { null }?.toLong()

        fun floatOrNull(): Float? = intOrNull()?.let { Float.fromBits(it) }

        fun float(): Float = Float.fromBits(int()).also { require(it.isFinite()) }

        fun <T> of(entries: List<T>): T = requireNotNull(entries.getOrNull(int()))

        fun text(): String? {
            val field = next()
            if (field.isEmpty()) return null
            return buildString(field.length) {
                var i = 1
                while (i < field.length) {
                    if (field[i] == '_') {
                        require(i + 5 <= field.length)
                        append(field.substring(i + 1, i + 5).toInt(16).toChar())
                        i += 5
                    } else {
                        append(field[i++])
                    }
                }
            }
        }
    }

    private const val PREFIX = "kitecue="
    private const val MAX_SPANS = 10_000
    private val BLANKS = charArrayOf(' ', '\t', '\n', '\r', '\u000C')
}
