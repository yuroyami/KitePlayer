package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.mp4.Fmp4UnsupportedException
import io.github.yuroyami.kiteplayer.subtitle.WebVttParser
import io.github.yuroyami.kiteplayer.subtitle.WebVttTrackParser

/** Runs [block], and states a fragment the MP4 reader refuses as this tier's own refusal. */
internal inline fun <T> dashFmp4(block: () -> T): T = try {
    block()
} catch (refused: Fmp4UnsupportedException) {
    throw DashUnsupportedException(refused.message ?: "the MP4 fragment cannot be read")
}

/**
 * The subtitle samples of a DASH presentation as cues (#402): TTML in MP4 (`stpp`) and WebVTT in
 * MP4 (`wvtt`), ISO/IEC 14496-30, whose segments FFmpeg's HLS reader cannot take, because it opens
 * every subtitle segment as WebVTT text.
 *
 * A sample holds the cues of its own span of the track's timeline. A `wvtt` sample holds one
 * `vttc` box for each cue it shows, or one `vtte` box when it shows none. In a `vttc`, the `payl` box
 * is the cue's text, `sttg` its settings and `iden` its identifier. A cue that goes on while another
 * comes or goes is in several samples one after the other, and becomes one again (#1585). An `stpp` sample holds a whole TTML document. The guidelines count that document's
 * times from the start of the track, and some packagers count them from the start of the sample,
 * so a document whose cues all miss its sample's span is moved to the sample's start. Each cue is
 * cut to its sample's span, because a cue that spans two segments is repeated in both.
 */
internal object DashSubtitles {

    /** The cues of the media segment [segment] of the subtitle track that [init] describes, in its own timeline. */
    fun mp4Cues(init: ByteArray, segment: ByteArray): List<TimedCue> {
        val track = Fmp4.tracks(init).firstOrNull() ?: throw DashUnsupportedException("the subtitle initialization has no track")
        val out = ArrayList<TimedCue>()
        val styles by lazy { WebVttParser.trackParser(vttHeader(track)) }
        for (sample in dashFmp4 { Fmp4.samples(segment, track) }) {
            val start = micros(sample.decodeTime + sample.compositionOffset, track.timescale)
            val end = micros(sample.decodeTime + sample.compositionOffset + sample.duration, track.timescale)
            val cues = when (track.sampleEntry) {
                "wvtt" -> wvttCues(sample.data, start, end, styles)
                else -> ttmlCues(sample.data, start, end)
            }
            for (cue in cues) {
                val from = maxOf(cue.startMicros, start)
                val until = minOf(cue.endMicros, end)
                if (until <= from) continue
                val before = if (track.sampleEntry == "wvtt") out.indexOfLast { it.endMicros == from && it.goesOnAs(cue) } else -1
                if (before >= 0) out[before] = out[before].at(out[before].startMicros, until) else out += cue.cutTo(from, until)
            }
        }
        return out
    }

    /** [cues] moved by [offsetMicros], from their track's timeline onto the picture's. */
    fun shift(cues: List<TimedCue>, offsetMicros: Long): List<TimedCue> =
        if (offsetMicros == 0L) cues else cues.map { it.at(it.startMicros + offsetMicros, it.endMicros + offsetMicros) }

    /**
     * A WebVTT document with every cue's start and end moved by [offsetMicros], which a WebVTT set
     * of a later Period needs to land on the presentation's timeline (#403). The rest of the text
     * stays as it is.
     */
    fun shiftWebVtt(text: String, offsetMicros: Long): String {
        if (offsetMicros == 0L) return text
        return text.lines().joinToString("\n") { line ->
            if ("-->" !in line) line else VTT_TIME.replace(line) { match ->
                val g = match.groupValues
                val micros = ((g[1].toLongOrNull() ?: 0L) * 3600 + g[2].toLong() * 60 + g[3].toLong()) * 1_000_000 + g[4].toLong() * 1000
                vttTimestamp(micros + offsetMicros)
            }
        }
    }

    /** Microseconds as a WebVTT timestamp, `hh:mm:ss.ttt`, never negative. */
    private fun vttTimestamp(micros: Long): String {
        val millis = micros.coerceAtLeast(0) / 1000
        return "${(millis / 3_600_000).toString().padStart(2, '0')}:${(millis / 60_000 % 60).toString().padStart(2, '0')}:" +
            "${(millis / 1000 % 60).toString().padStart(2, '0')}.${(millis % 1000).toString().padStart(3, '0')}"
    }

    // The hour has a limit, or a long run of digits would be read again from each of them.
    private val VTT_TIME = Regex("""(?:(\d{1,9}):)?(\d{2}):(\d{2})\.(\d{3})""")

    /** The TTML document of one `stpp` sample, from [start] to [end] of the track. */
    private fun ttmlCues(data: ByteArray, start: Long, end: Long): List<TimedCue> {
        // A sample may carry images after the document as subsamples; the document ends with </tt>.
        val all = data.decodeToString()
        val close = all.lastIndexOf("</tt>")
        val text = if (close >= 0) all.substring(0, close + 5) else all
        if (text.isBlank()) return emptyList()
        val cues = Ttml.cues(text)
        val ownSpan = cues.any { it.endMicros > start - TOLERANCE_MICROS && it.startMicros < end + TOLERANCE_MICROS }
        return if (ownSpan || cues.isEmpty()) cues else shift(cues, start)
    }

    /** The cues of one `wvtt` sample, each shown from [start] to [end]. */
    private fun wvttCues(data: ByteArray, start: Long, end: Long, styles: WebVttTrackParser): List<TimedCue> =
        Fmp4.boxes(data, 0, data.size).filter { it.type == "vttc" }.mapNotNull { cue ->
            val boxes = Fmp4.boxes(data, cue.dataStart, cue.end)
            fun textOf(type: String) = boxes.firstOrNull { it.type == type }?.let { data.decodeToString(it.dataStart, it.end).trim() }
            val text = textOf("payl")
            if (text.isNullOrEmpty()) return@mapNotNull null
            val settings = textOf("sttg")?.split(BLANKS)?.joinToString(" ").orEmpty()
            val id = textOf("iden")?.ifEmpty { null }
            TimedCue(start, end, text, settings, id, styles.parseCue(text, start, end, settings, id))
        }

    private fun TimedCue.goesOnAs(next: TimedCue): Boolean = text == next.text && settings == next.settings && id == next.id

    /** What stands before the first cue of the file that a `wvtt` [track] was made from, `STYLE` blocks included. */
    private fun vttHeader(track: Fmp4.Track): String {
        val entry = track.sampleEntryBytes ?: return ""
        // The entry's own header, then six reserved bytes and the number of a data reference.
        val from = 16
        if (entry.size <= from) return ""
        return Fmp4.boxes(entry, from, entry.size).firstOrNull { it.type == "vttC" }?.let { entry.decodeToString(it.dataStart, it.end) }.orEmpty()
    }

    private val BLANKS = Regex("\\s+")

    private fun micros(time: Long, timescale: Long): Long = time / timescale * 1_000_000 + time % timescale * 1_000_000 / timescale

    /** How far outside its sample's span a cue may start or end and still count as on the track's timeline. */
    private const val TOLERANCE_MICROS = 1_000_000L
}
