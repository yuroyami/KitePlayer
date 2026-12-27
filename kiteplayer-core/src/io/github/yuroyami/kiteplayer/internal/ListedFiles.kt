@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.PlaylistEntry
import io.github.yuroyami.kiteplayer.uri.FileUri

/**
 * The entries of a list on disk, matched to the files that are there (#1879).
 *
 * Lists are older than the files beside them: an album was compressed after its cue sheet was written, a list came
 * from Windows, or a program wrote its names as an address. An entry whose file is there as written is never
 * changed, and one with no match stays, so that it fails with its own name when it opens.
 *
 * [names] gives the names in a folder, or null for one that cannot be read. Each folder is read once. [isThere] opens
 * a file, which is asked only before an entry changes: a folder that does not show its names can still hold the file.
 */
internal class ListedFiles(
    list: String,
    private val isThere: (String) -> Boolean = { readExternalRange(it, 0, 0) != null },
    private val names: (String) -> List<String>?,
) {

    private class Folder(names: List<String>) {
        val exact = names.toHashSet()
        /** The names as a file system reads them that sees no difference between large and small letters. */
        val folded: Map<String, String> by lazy { names.associateBy { it.lowercase() } }
        /** The names without their ending. */
        val stems: Map<String, List<String>> by lazy { names.groupBy { it.substringBeforeLast('.').lowercase() } }
    }

    private val path = FileUri.localPath(list)?.takeIf { it.isNotEmpty() }
    private val separator = if (path != null && '\\' in path && '/' !in path) '\\' else '/'
    private val home = path?.let(::folderOf).orEmpty()
    private val isSheet = path?.endsWith(".cue", ignoreCase = true) == true
    private val folders = HashMap<String, Folder?>()
    private val found = HashMap<String, String>()
    /** Folders that show no names and did not hold the first file asked for, such as those of another computer. */
    private val gone = HashSet<String>()

    fun match(entries: List<PlaylistEntry>): List<PlaylistEntry> {
        if (path == null) return entries
        return entries.map { entry ->
            val written = FileUri.localPath(entry.item.uri) ?: return@map entry
            // The tracks of a sheet share one address, and they join only when it stays one.
            val file = found.getOrPut(written) { matchOf(written)?.takeUnless { opens(written) } ?: written }
            if (file == written) entry else entry.copy(item = entry.item.copy(uri = file))
        }
    }

    private fun opens(written: String): Boolean {
        val folder = folderOf(written)
        // A server that is gone answers each of these only after a long wait.
        if (folder in gone) return false
        return isThere(written).also { if (!it && folder(folder) == null) gone += folder }
    }

    private fun matchOf(written: String): String? {
        if (named(written, exact = true) != null) return null
        val parts = written.split('/', '\\').filter { it.isNotEmpty() && !it.endsWith(':') }
        val places = buildList {
            add(written)
            for (count in 1..minOf(3, parts.size)) add(if (home.isEmpty()) tail(parts, count) else home.trimEnd(separator) + separator + tail(parts, count))
        }
        for (place in places) {
            named(place)?.let { return it }
            if ('%' in place) named(FileUri.percentDecoded(place))?.let { return it }
        }
        if (isSheet) for (place in places) sameSound(place)?.let { return it }
        return null
    }

    private fun tail(parts: List<String>, count: Int): String = parts.takeLast(count).joinToString(separator.toString())

    /** [path] when that file is there, or the file whose name differs only in large and small letters. */
    private fun named(path: String, exact: Boolean = false): String? {
        val folder = folder(folderOf(path)) ?: return null
        val name = nameOf(path)
        if (name in folder.exact) return path
        return if (exact) null else folder.folded[name.lowercase()]?.let { path.dropLast(name.length) + it }
    }

    /** The file beside [path] with its name and the ending of another sound file. */
    private fun sameSound(path: String): String? {
        val name = nameOf(path)
        val beside = folder(folderOf(path))?.stems?.get(name.substringBeforeLast('.').lowercase()) ?: return null
        return beside.filter { it.substringAfterLast('.', "").lowercase() in SOUNDS }
            .minByOrNull { SOUNDS.indexOf(it.substringAfterLast('.').lowercase()) }?.let { path.dropLast(name.length) + it }
    }

    private fun folder(path: String): Folder? {
        // One that cannot be read is remembered too.
        if (path !in folders) folders[path] = names(path.ifEmpty { "." })?.let(::Folder)
        return folders[path]
    }

    /** Up to the last separator. The root keeps it, because without it that is no folder. */
    private fun folderOf(path: String): String {
        val end = endOfFolder(path)
        return if (end < 0) "" else path.substring(0, end).ifEmpty { path.substring(0, 1) }.let { if (it.endsWith(':')) it + path[end] else it }
    }

    private fun nameOf(path: String): String = path.substring(endOfFolder(path) + 1)

    /** A backslash is part of a name on a disk whose paths have slashes. */
    private fun endOfFolder(path: String): Int = path.lastIndexOf('/').let { if (it >= 0) it else path.lastIndexOf('\\') }

    private companion object {
        /** Lossless first: of an album in two forms, the better one. */
        val SOUNDS = listOf("flac", "wv", "ape", "tak", "tta", "alac", "wav", "aiff", "aif", "m4a", "mka", "opus", "ogg", "mp3", "aac", "wma")
    }
}
