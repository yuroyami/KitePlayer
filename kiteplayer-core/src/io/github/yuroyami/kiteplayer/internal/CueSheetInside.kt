@file:OptIn(ExperimentalObjCRefinement::class, KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaylistContents
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/**
 * The songs of an album in one file, from the cue sheet that a ripper wrote into the tag `CUESHEET` (#1882), as the
 * parts of [item]. Null for a file with no such tag, and for a sheet that says nothing of more than one song in this file:
 * the name of the file in the sheet does not matter, but a sheet that names several files was copied into each of them.
 */
internal fun songsInside(metadata: Map<String, String>, item: MediaItem): PlaylistContents? =
    cueSheetTag(metadata)?.let { PlaylistText.cueSheetInside(it, item) }

/** The songs of the tag `CUESHEET` in [metadata] as chapters, or null as [songsInside] answers it. */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun chaptersOfCueSheet(metadata: Map<String, String>): List<Chapter>? =
    songsInside(metadata, MediaItem("cue"))?.entries?.mapIndexed { index, entry ->
        Chapter(index = index, start = entry.item.clip!!.start, end = entry.item.clip!!.end, title = entry.item.title)
    }

/** The number of the song that starts where the clip of [item] does, by the sheet in the file itself. */
internal fun songNumberInside(metadata: Map<String, String>, item: MediaItem): Int? {
    val start = item.clip?.start ?: return null
    return cueSheetTag(metadata)?.let { PlaylistText.cueNumberAt(it, start) }
}

/** The tag, in whatever case a tagger wrote its name. */
private fun cueSheetTag(metadata: Map<String, String>): String? =
    metadata.entries.firstOrNull { it.key.equals("cuesheet", ignoreCase = true) }?.value
