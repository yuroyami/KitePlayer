package io.github.yuroyami.kiteplayer.libass

import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride

/** The `KITE_STYLE_` bits of `kite_ass.h` for the fields this override sets, 0 for no override. */
internal val SubtitleStyleOverride?.overrideFields: Int
    get() = if (this == null) 0 else listOf(
        fontFamily, fontSizePx, primaryColor, outlineColor, shadowColor, outlineWidthPx, shadowOffsetPx,
        backgroundColor, bold, italic,
    ).foldIndexed(0) { bit, fields, value -> if (value == null) fields else fields or (1 shl bit) }
