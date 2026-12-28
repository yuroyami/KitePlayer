@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.unsungColorOf
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride

/**
 * Applies the viewer's override to what is about to be rasterised. Pure, and null-cheap: with no
 * override the caller's list comes back as-is, so the steady state allocates nothing.
 */
internal fun applyOverride(
    cues: List<SubtitleCue>,
    override: SubtitleStyleOverride?,
): List<SubtitleCue> {
    if (override == null) return cues
    return cues.map { cue ->
        when (cue) {
            is SubtitleCue.Bitmap -> cue
            is SubtitleCue.Text -> cue.copy(
                spans = cue.spans.map { span -> span.copy(style = span.style.overridden(override)) },
            )
        }
    }
}

/**
 * [cues] with each value of [base] where the author states none (#1216). A style does not say what it
 * states, so a value that differs from the default counts as stated. The edge is one choice: an author
 * who sets any part of the outline or the shadow keeps both. An ASS script states a whole style.
 */
internal fun applyUnderAuthor(cues: List<SubtitleCue>, base: SubtitleStyleOverride?): List<SubtitleCue> {
    if (base == null) return cues
    return cues.map { cue ->
        if (cue !is SubtitleCue.Text || cue.layout.authoredHeight != null) return@map cue
        cue.copy(spans = cue.spans.map { span -> span.copy(style = span.style.over(base)) })
    }
}

private fun CueStyle.over(base: SubtitleStyleOverride): CueStyle {
    val statesEdge = outlineColor != NOTHING_STATED.outlineColor || outlineWidthPx != NOTHING_STATED.outlineWidthPx ||
        shadowColor != NOTHING_STATED.shadowColor || shadowOffsetPx != NOTHING_STATED.shadowOffsetPx
    return overridden(
        SubtitleStyleOverride(
            fontFamily = base.fontFamily.takeIf { fontFamily == null },
            primaryColor = base.primaryColor.takeIf { primaryColor == NOTHING_STATED.primaryColor },
            outlineColor = base.outlineColor.takeIf { !statesEdge },
            outlineWidthPx = base.outlineWidthPx.takeIf { !statesEdge },
            shadowColor = base.shadowColor.takeIf { !statesEdge },
            shadowOffsetPx = base.shadowOffsetPx.takeIf { !statesEdge },
            backgroundColor = base.backgroundColor.takeIf { backgroundColor == NOTHING_STATED.backgroundColor },
            backgroundPaddingPx = base.backgroundPaddingPx,
        ),
    )
}

private val NOTHING_STATED = CueStyle()

private fun CueStyle.overridden(o: SubtitleStyleOverride): CueStyle = copy(
    fontFamily = o.fontFamily ?: fontFamily,
    fontSizePx = o.fontSizePx ?: fontSizePx,
    primaryColor = o.primaryColor ?: primaryColor,
    // Words that are not sung yet stay apart from the sung ones in the viewer's colour.
    unsungColor = unsungColor?.let { own -> o.primaryColor?.let(::unsungColorOf) ?: own },
    outlineColor = o.outlineColor ?: outlineColor,
    outlineWidthPx = o.outlineWidthPx ?: outlineWidthPx,
    shadowColor = o.shadowColor ?: shadowColor,
    shadowOffsetPx = o.shadowOffsetPx ?: shadowOffsetPx,
    backgroundColor = o.backgroundColor ?: backgroundColor,
    backgroundPaddingPx = if (o.backgroundColor != null) o.backgroundPaddingPx else backgroundPaddingPx,
    bold = o.bold ?: bold,
    italic = o.italic ?: italic,
)
