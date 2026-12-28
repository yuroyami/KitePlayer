@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.subtitle

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/** These parts for a cue whose start moved by [micros] while its words stay where they are on the timeline (#1639). */
@KitePlayerInternalApi
@HiddenFromObjC
@JvmSynthetic
public fun List<StyledSpan>.whenCueStartsLater(micros: Long): List<StyledSpan> =
    if (micros == 0L) this else mapWordOffsets { it - micros }

/** These parts with [change] made to the time of each word, never before the start of the cue. */
internal inline fun List<StyledSpan>.mapWordOffsets(change: (Long) -> Long): List<StyledSpan> =
    if (none { it.wordOffsetMicros != null }) this else map { span ->
        span.wordOffsetMicros?.let { span.copy(wordOffsetMicros = change(it).coerceAtLeast(0L)) } ?: span
    }

/** This colour as the player draws a word that was not sung yet when nothing names a colour for it. */
@KitePlayerInternalApi
@HiddenFromObjC
@JvmSynthetic
public fun unsungColorOf(color: Int): Int {
    fun dimmed(shift: Int) = ((color ushr shift and 0xFF) * 3 / 5) shl shift
    return (color and 0xFF000000.toInt()) or dimmed(16) or dimmed(8) or dimmed(0)
}

/** These cues as they look at [atMicros]: a part that is not sung yet in its colour for that. The same list when no part changes. */
internal fun List<SubtitleCue>.paintedAt(atMicros: Long): List<SubtitleCue> {
    if (none { it.unsungAt(atMicros) }) return this
    return map { cue ->
        if (!cue.unsungAt(atMicros)) return@map cue
        cue as SubtitleCue.Text
        cue.copy(spans = cue.spans.map { if (it.isUnsung(cue, atMicros)) it.copy(style = it.style.copy(primaryColor = it.style.unsungColor!!)) else it })
    }
}

/** When the next part of these cues changes its colour after [atMicros], or null when none does. */
internal fun List<SubtitleCue>.nextWordAfter(atMicros: Long): Long? {
    var next: Long? = null
    for (cue in this) {
        if (cue !is SubtitleCue.Text) continue
        for (span in cue.spans) {
            if (!span.isUnsung(cue, atMicros)) continue
            val at = cue.startMicros + span.wordOffsetMicros!!
            if (next == null || at < next) next = at
        }
    }
    return next
}

private fun SubtitleCue.unsungAt(atMicros: Long): Boolean = this is SubtitleCue.Text && spans.any { it.isUnsung(this, atMicros) }

private fun StyledSpan.isUnsung(cue: SubtitleCue, atMicros: Long): Boolean =
    wordOffsetMicros != null && style.unsungColor != null && cue.startMicros + wordOffsetMicros > atMicros
