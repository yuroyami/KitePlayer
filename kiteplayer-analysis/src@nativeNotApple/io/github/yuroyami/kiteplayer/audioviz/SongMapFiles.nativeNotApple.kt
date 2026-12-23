// size_t and long differ in width between these targets, and every use below converts them.
@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class, ExperimentalNativeApi::class)

package io.github.yuroyami.kiteplayer.audioviz

import kotlin.experimental.ExperimentalNativeApi
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import platform.posix.FILE
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.fclose
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.fwrite

/** Song map files on Linux, Windows and Android Native. A write lands through a temporary file and a rename. */
internal actual object SongMapFiles {
    actual fun read(path: String): ByteArray? {
        val file = openSongMap(path, "rb") ?: return null
        try {
            if (fseek(file, 0.convert(), SEEK_END) != 0) return null
            val size: Long = ftell(file).convert()
            // A file past the size any map has is not read into memory at all (#955).
            if (size <= 0L || size > MAX_SONG_MAP_BYTES) return null
            if (fseek(file, 0.convert(), SEEK_SET) != 0) return null
            val bytes = ByteArray(size.toInt())
            val read: Long = bytes.usePinned { pinned ->
                fread(pinned.addressOf(0), 1.convert(), size.convert(), file).convert()
            }
            return if (read == size) bytes else null
        } finally {
            fclose(file)
        }
    }

    actual fun write(path: String, bytes: ByteArray): Boolean {
        makeDirectories(path)
        val partial = "$path.part"
        val file = openSongMap(partial, "wb") ?: return false
        val written: Long = if (bytes.isEmpty()) 0L else bytes.usePinned { pinned ->
            fwrite(pinned.addressOf(0), 1.convert(), bytes.size.convert(), file).convert()
        }
        // The close flushes the last buffer, so a full disk shows up here. A short file must not replace a good one.
        val closed = fclose(file)
        if (written != bytes.size.toLong() || closed != 0 || !replaceSongMap(partial, path)) {
            removeSongMap(partial)
            return false
        }
        return true
    }

    actual fun delete(path: String): Unit = removeSongMap(path)

    actual fun oldestFirst(directory: String, suffix: String): List<String> =
        songMapsIn(directory, suffix).sortedBy { it.modified }.map { "$directory/${it.name}" }

    /** Creates every folder that [path] stands in. A folder that exists, or that may not be made, is left alone. */
    private fun makeDirectories(path: String) {
        var end = path.indexOfAny(songMapSeparators, startIndex = 1)
        while (end > 0) {
            makeSongMapFolder(path.substring(0, end))
            end = path.indexOfAny(songMapSeparators, end + 1)
        }
    }
}

/** One file of a folder. [modified] only orders the files, so its unit is the platform's own. */
internal class SongMapFile(val name: String, val modified: Long)

/** What stands between two folders of a path. */
internal expect val songMapSeparators: CharArray

/** [path] opened in [mode], or null when that fails. */
internal expect fun openSongMap(path: String, mode: String): CPointer<FILE>?

/** Renames [from] to [to], over a file that is there. */
internal expect fun replaceSongMap(from: String, to: String): Boolean

internal expect fun removeSongMap(path: String)

internal expect fun makeSongMapFolder(path: String)

/** The files directly in [directory] whose name ends with [suffix], in no order. */
internal expect fun songMapsIn(directory: String, suffix: String): List<SongMapFile>

/** Half the cores, at least one, so a scan never takes the machine away from playback. */
internal actual fun scanWorkerCount(): Int = (Platform.getAvailableProcessors() / 2).coerceAtLeast(1)

internal actual val songScanDispatcher: CoroutineDispatcher get() = Dispatchers.IO
