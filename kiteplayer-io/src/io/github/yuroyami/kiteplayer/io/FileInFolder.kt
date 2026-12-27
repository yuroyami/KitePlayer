@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.SourceFailureReason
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
 *
 * A name is compared as text before the disk is asked for it. On Windows a name such as `//host/share/a`
 * reaches another computer as soon as it is looked up, and sends it the user's sign-in.
 */
internal class FileInFolder(
    private val file: MediaIo,
    private val path: String,
    private val folder: String,
    private val disk: DiskFiles,
) : MediaIo by file {
    /** An address, when a `?` or a `#` in [path] would end the path of every address that is resolved against it. */
    override val location: String = if (path.none { it in "?#" }) path else {
        val escaped = path.replace("%", "%25").replace("?", "%3F").replace("#", "%23").replace('\\', '/')
        if (escaped.getOrNull(1) == ':') "file:///$escaped" else "file:$escaped"
    }

    override suspend fun openRelated(uri: String): MediaIo? {
        val named = FileUri.localPath(uri) ?: throw outside(uri)
        // A playlist writes an address, so a space is an escape there, and a name on disk can hold a percent sign.
        // The folders above this file were not written by the playlist.
        val above = path.commonPrefixWith(named).let { it.take(it.lastIndexOfAny(charArrayOf('/', '\\')) + 1) }
        val written = named.removePrefix(above)
        val inside = checkNotNull(disk.realPath(folder)) { "the folder of ${path.nameAlone()} is gone" }
        val names = listOf(written, FileUri.percentDecoded(written), FileUri.percentDecoded(written.substringBefore('?')))
            .distinct().map { above + it }.filter { liesInside(it, inside) }
        if (names.isEmpty()) throw outside(named)
        val real = names.firstNotNullOfOrNull(disk::realPath)
            ?: throw MediaIoException("cannot open ${named.nameAlone()}: there is no such file", ResourceGone(), SourceFailureReason.NotFound)
        // A link can lead out of the folder.
        if (!PathText.of(real).isIn(PathText.of(inside))) throw outside(named)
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

    /** Whether [name] lies in the folder as it is written, or, from where this file really is, in [inside]. */
    private fun liesInside(name: String, inside: String): Boolean {
        val asked = PathText.of(name)
        val real = PathText.of(inside)
        val here = PathText.of(path).parent
        if (asked.isIn(PathText.of(folder)) || asked.isIn(real) || asked.isIn(here) && !here.stepsOut) return true
        // The folder can be written in another way than the path of this file.
        val from = asked.from(here) ?: return false
        val realHere = disk.realPath(path)?.let { PathText.of(it).parent } ?: return false
        return realHere.then(from).isIn(real)
    }

    private fun outside(named: String) =
        MediaIoException("cannot open ${named.substringBefore('?').nameAlone()}: it lies outside of the folder of ${path.nameAlone()}")

    private fun String.nameAlone(): String = substringAfterLast('/').substringAfterLast('\\')
}

/** A path as text: its [root] and the names below it, with every `.` and `..` taken away that can be. */
private class PathText private constructor(private val root: String, private val names: List<String>) {
    val parent: PathText get() = PathText(root, names.dropLast(1))

    /** A relative path that leads above where it starts. */
    val stepsOut: Boolean get() = names.firstOrNull() == ".."

    fun isIn(folder: PathText): Boolean =
        root == folder.root && names.size > folder.names.size && names.subList(0, folder.names.size) == folder.names &&
            ".." !in names.drop(folder.names.size)

    /** The way from [folder] to this path, or null when there is none. */
    fun from(folder: PathText): List<String>? {
        if (root != folder.root) return null
        val shared = names.zip(folder.names).takeWhile { (one, other) -> one == other }.size
        val left = folder.names.drop(shared)
        return if (".." in left) null else left.map { ".." } + names.drop(shared)
    }

    fun then(way: List<String>): PathText = PathText(root, joined(root, names + way))

    companion object {
        fun of(path: String): PathText {
            // A backslash separates on Windows. Elsewhere it can stand in a name, where this only refuses more.
            val text = path.replace('\\', '/')
            val drive = text.length >= 2 && text[0].isLetter() && text[1] == ':'
            // Windows takes no `..` out of a share, so the computer and the share are its root.
            val share = if (text.startsWith("//")) text.split('/').filter { it.isNotEmpty() } else emptyList()
            if (share.isNotEmpty()) {
                val root = share.take(2).joinToString("/", "//", "/")
                // After `//?/` and `//./` Windows reads the rest in ways of its own, and a `..` there is left to refuse.
                return PathText(root, if (share[0] in "?.") share.drop(2) else joined(root, share.drop(2)))
            }
            val root = when {
                text.startsWith("//") -> "//"
                drive -> text.substring(0, 2).uppercase() + if (text.length > 2 && text[2] == '/') "/" else ""
                text.startsWith("/") -> "/"
                else -> ""
            }
            return PathText(root, joined(root, text.drop(root.length).split('/')))
        }

        private fun joined(root: String, parts: List<String>): List<String> {
            val names = ArrayList<String>()
            for (part in parts) when {
                part.isEmpty() || part == "." -> Unit
                part != ".." -> names += part
                names.isNotEmpty() && names.last() != ".." -> names.removeLast()
                root.isEmpty() -> names += part
            }
            return names
        }
    }
}
