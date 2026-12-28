package io.github.yuroyami.kiteplayer.subtitle

/** How long a new line takes to come up into its region, as WebVTT says it (#1641). */
private const val RISE_MICROS = 433_000L

/** The steps it takes there, about thirty a second. */
private const val RISE_STEPS = 13

/**
 * These cues as they stand at [atMicros]: a line that came to a [CueRegion.scrollsUp] region with a line in it
 * already is on its way up (#1641). The same list when none is.
 */
internal fun List<SubtitleCue>.scrolledAt(atMicros: Long): List<SubtitleCue> {
    if (none { rises(it, atMicros) }) return this
    return map { cue ->
        if (!rises(cue, atMicros)) return@map cue
        cue as SubtitleCue.Text
        val part = (stepAt(cue, atMicros) + 1).toFloat() / RISE_STEPS
        // Slow at both ends.
        cue.copy(layout = cue.layout.copy(regionRise = part * part * (3f - 2f * part)))
    }
}

/** When a line that is on its way up moves next after [atMicros], or null when none is. */
internal fun List<SubtitleCue>.nextScrollAfter(atMicros: Long): Long? =
    // Rounded up: a wait that ends short of its step would be asked for again without end.
    filter { rises(it, atMicros) }.minOfOrNull { it.startMicros + ((stepAt(it, atMicros) + 1) * RISE_MICROS + RISE_STEPS - 1) / RISE_STEPS }

private fun stepAt(cue: SubtitleCue, atMicros: Long): Long = (atMicros - cue.startMicros) * RISE_STEPS / RISE_MICROS

private fun List<SubtitleCue>.rises(cue: SubtitleCue, atMicros: Long): Boolean {
    val region = (cue as? SubtitleCue.Text)?.layout?.region ?: return false
    if (!region.scrollsUp || atMicros < cue.startMicros || stepAt(cue, atMicros) >= RISE_STEPS - 1) return false
    return any { it is SubtitleCue.Text && it.startMicros < cue.startMicros && it.layout.region == region }
}
