package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.parseChapterText

/**
 * Chapter lists read into the chapters of an item (#1682), for [MediaItem.chapters] and
 * [KitePlayer.setItemChapters]:
 *
 * - The podcast chapters file, `application/json+chapters`: each entry with its start, end, title,
 *   picture and link. An entry with `"toc": false` is meant to stay out of a list, and is left out.
 * - A WebVTT file, whose cues are the chapters.
 * - Lines that begin with a time, as people write them in a description: `02:15 The bridge`,
 *   `1:02:03 - Credits`, `[00:00] Intro` or `00:00 - 02:15 Intro`. Every other line is left out.
 *
 * ```kotlin
 * val chapters = Chapters.parse(text, base = chaptersAddress)
 * if (chapters != null) player.setItemChapters(chapters)
 * ```
 */
public object Chapters {

    /**
     * The chapters that [text] lists, sorted and numbered from 0, or null when it is none of these
     * lists. A chapter with no end ends where the next one starts, and the last one has none. A
     * relative address of a picture or a link is resolved against [base], the list's own address.
     */
    public fun parse(text: String, base: String = ""): List<Chapter>? = parseChapterText(text, base)
}
