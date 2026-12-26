@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.spi.ResourceGone
import io.github.yuroyami.kiteplayer.uri.FileUri

/** The files of a disk, as [FileInFolder] asks for them. */
internal interface DiskFiles {
    fun open(path: String): MediaIo

    /** [path] with every link and every `..` in it followed, or null when nothing is there. */
    fun realPath(path: String): String?
}

/**
 * The reader [file] of the file at [path], which opens the other files of its folder too, for a playlist
 * that names them (#1901). [folder] is the folder and [disk] opens what is in it, at any depth. A playlist can
 * come from anywhere, so a file outside of the folder is refused, also behind a link inside of it.
 */
internal class FileInFolder(
    private val file: MediaIo,
    private val path: String,
    private val folder: String,
    private val disk: DiskFiles,
) : MediaIo by file {
    override val location: String get() = path

    override suspend fun openRelated(uri: String): MediaIo? {
        val named = FileUri.localPath(uri) ?: throw outside(uri)
        // A playlist writes an address, so a space is an escape there, and a name on disk can hold a percent sign.
        // The folders above this file were not written by the playlist.
        val above = path.commonPrefixWith(named).let { it.take(it.lastIndexOfAny(charArrayOf('/', '\\')) + 1) }
        val written = named.removePrefix(above)
        val real = listOf(written, FileUri.percentDecoded(written), FileUri.percentDecoded(written.substringBefore('?')))
            .distinct().map { above + it }.firstNotNullOfOrNull(disk::realPath)
            ?: throw MediaIoException("cannot open ${named.nameAlone()}: there is no such file", ResourceGone())
        val inside = checkNotNull(disk.realPath(folder)) { "the folder of ${path.nameAlone()} is gone" }.trimEnd('/', '\\')
        if (!real.startsWith(inside) || real.length == inside.length || real[inside.length] !in "/\\") {
            throw outside(named)
        }
        return FileInFolder(disk.open(real), named, folder, disk)
    }

    override suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? {
        val opened = openRelated(uri) ?: return null
        try {
            if (offset != 0L) opened.seek(offset)
        } catch (failure: Throwable) {
            opened.close()
            throw failure
        }
        return opened
    }

    private fun outside(named: String) =
        MediaIoException("cannot open ${named.substringBefore('?').nameAlone()}: it lies outside of the folder of ${path.nameAlone()}")

    private fun String.nameAlone(): String = substringAfterLast('/').substringAfterLast('\\')
}
