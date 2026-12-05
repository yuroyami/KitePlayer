package io.github.yuroyami.kiteplayer.sample.shared

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.session.LibraryLoad
import io.github.yuroyami.kiteplayer.session.LibraryNode
import io.github.yuroyami.kiteplayer.session.LibraryPick
import io.github.yuroyami.kiteplayer.session.LibraryRequest
import io.github.yuroyami.kiteplayer.session.LibraryStyle
import io.github.yuroyami.kiteplayer.session.MediaLibrary

/**
 * The sample's songs as a car shows them: a "Songs" folder with one row per song, and a
 * "Collections" folder whose "Everything" row plays them all or opens them. A pick plays every song
 * from the one picked.
 *
 * [tracks] runs off the main thread and may copy files.
 */
class SampleLibrary(private val tracks: suspend () -> List<SampleTrack>) : MediaLibrary() {

    override suspend fun children(parentId: String, request: LibraryRequest): LibraryLoad =
        sampleChildren(parentId, tracks())?.let { LibraryLoad.Loaded(it) } ?: LibraryLoad.Failed("No such folder")

    override suspend fun item(id: String): LibraryNode? = sampleItem(id, tracks())

    override suspend fun pick(id: String): LibraryPick = samplePick(id, tracks())

    companion object {
        const val SONGS: String = "songs"
        const val COLLECTIONS: String = "collections"
        const val EVERYTHING: String = "everything"
        const val SONG: String = "song:"
    }
}

/** The children of [parentId] for [tracks], or null for an unknown folder. */
fun sampleChildren(parentId: String, tracks: List<SampleTrack>): List<LibraryNode>? = when (parentId) {
    MediaLibrary.ROOT_ID -> listOf(songsFolder, collectionsFolder)
    SampleLibrary.SONGS, SampleLibrary.EVERYTHING -> tracks.indices.map { songNode(it, tracks[it]) }
    SampleLibrary.COLLECTIONS -> listOf(everything(tracks.size))
    else -> null
}

/** One node by [id], or null. */
fun sampleItem(id: String, tracks: List<SampleTrack>): LibraryNode? = when (id) {
    SampleLibrary.SONGS -> songsFolder
    SampleLibrary.COLLECTIONS -> collectionsFolder
    SampleLibrary.EVERYTHING -> everything(tracks.size)
    else -> songIndex(id, tracks)?.let { songNode(it, tracks[it]) }
}

/** What [id] plays: every song, from the one picked. */
fun samplePick(id: String, tracks: List<SampleTrack>): LibraryPick {
    if (tracks.isEmpty()) return LibraryPick.Refused("No songs")
    val start = if (id == SampleLibrary.EVERYTHING) 0 else songIndex(id, tracks) ?: return LibraryPick.Refused("No such song")
    val items = tracks.map { MediaItem(it.path, title = it.label) }
    return LibraryPick.Queue(items, start)
}

private val songsFolder = LibraryNode(id = SampleLibrary.SONGS, title = "Songs", browsable = true, childrenStyle = LibraryStyle.List)

private val collectionsFolder =
    LibraryNode(id = SampleLibrary.COLLECTIONS, title = "Collections", browsable = true, childrenStyle = LibraryStyle.Grid)

private fun everything(count: Int) = LibraryNode(
    id = SampleLibrary.EVERYTHING,
    title = "Everything",
    subtitle = "$count songs",
    playable = true,
    browsable = true,
)

private fun songNode(index: Int, track: SampleTrack) =
    LibraryNode(id = SampleLibrary.SONG + index, title = track.label, playable = true)

private fun songIndex(id: String, tracks: List<SampleTrack>): Int? =
    id.removePrefix(SampleLibrary.SONG).takeIf { id.startsWith(SampleLibrary.SONG) }?.toIntOrNull()?.takeIf { it in tracks.indices }
