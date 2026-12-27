// size_t, ssize_t and mode_t differ in width between these targets, and every use below converts them.
@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoFactory
import io.github.yuroyami.kiteplayer.SourceFailureReason
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.EACCES
import platform.posix.ENOENT
import platform.posix.ENOTDIR
import platform.posix.EPERM
import platform.posix.O_RDONLY
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.errno
import platform.posix.free
import platform.posix.fstat
import platform.posix.pread
import platform.posix.realpath
import platform.posix.stat
import platform.posix.strerror
import kotlin.concurrent.Volatile

/**
 * Plays the file at [path]. Each open opens the file itself and reads it by position, so two
 * sessions never share a position. `MediaItem(path)` also plays a plain path, through FFmpeg's own
 * file reader. This door is for code that wants every read to pass through Kotlin.
 *
 * An HLS or DASH stream reads the other files of its folder too, and of the folders in it. A file
 * anywhere else is refused, and the overload with a folder allows more.
 */
public fun MediaIo.Companion.ofPath(path: String): MediaIoFactory =
    ofPath(path, if ('/' in path) path.substringBeforeLast('/').ifEmpty { "/" } else ".")

/**
 * Plays the file at [path], an HLS or DASH stream whose files lie anywhere in [folder]. Name the
 * smallest folder that holds them all, because the stream can read every file in it.
 */
public fun MediaIo.Companion.ofPath(path: String, folder: String): MediaIoFactory =
    MediaIoFactory { FileInFolder(PosixFileMediaIo.open(path), path, folder, PosixDisk) }

private object PosixDisk : DiskFiles {
    override fun open(path: String): MediaIo = PosixFileMediaIo.open(path)

    override fun realPath(path: String): String? {
        val found = realpath(path, null) ?: return null
        return try {
            found.toKString()
        } finally {
            free(found)
        }
    }
}

/**
 * Positional reads with `pread` over a descriptor that this reader opened and owns. The size is the
 * file's as it stands at each call, so a file still being written reads on as it grows and says how
 * large it is now (#430), as FFmpeg's own file reader does.
 */
internal class PosixFileMediaIo private constructor(
    internal val descriptor: Int,
    private val sizeAtOpen: Long,
) : MediaIo {
    override val size: Long get() = memScoped {
        val status = alloc<stat>()
        if (fstat(descriptor, status.ptr) == 0) status.st_size.convert<Long>() else sizeAtOpen
    }

    override val seekable: Boolean get() = true

    private var position = 0L

    @Volatile
    private var closed = false

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        check(!closed) { "MediaIo is closed" }
        requireReadSlice(into, offset, length)
        if (length == 0) return 0
        val size = size
        if (position >= size) return -1
        val want = minOf(length.toLong(), size - position).toInt()
        val count: Long = into.usePinned { pinned ->
            pread(descriptor, pinned.addressOf(offset), want.convert(), position.convert()).convert()
        }
        if (count < 0) throw MediaIoException("Read failed at byte $position: ${lastError()}")
        if (count == 0L) return -1
        position += count
        return count.toInt()
    }

    override suspend fun seek(position: Long) {
        check(!closed) { "MediaIo is closed" }
        val size = size
        require(position in 0L..size) { "Seek position $position is outside 0..$size" }
        this.position = position
    }

    override fun close() {
        if (closed) return
        closed = true
        platform.posix.close(descriptor)
    }

    companion object {
        fun open(path: String): PosixFileMediaIo {
            val descriptor = platform.posix.open(path, O_RDONLY)
            if (descriptor < 0) {
                val reason = when (errno) {
                    ENOENT, ENOTDIR -> SourceFailureReason.NotFound
                    EACCES, EPERM -> SourceFailureReason.NoFileAccess
                    else -> SourceFailureReason.Other
                }
                throw MediaIoException("Cannot open $path: ${lastError()}", null, reason)
            }
            try {
                return memScoped {
                    val status = alloc<stat>()
                    if (fstat(descriptor, status.ptr) != 0) throw MediaIoException("Cannot read the size of $path: ${lastError()}")
                    // A directory opens read-only without an error, and fails only at the first read.
                    if ((status.st_mode.convert<Int>() and S_IFMT) != S_IFREG) throw MediaIoException("Not a regular file: $path")
                    PosixFileMediaIo(descriptor, status.st_size.convert())
                }
            } catch (failure: Throwable) {
                platform.posix.close(descriptor)
                throw failure
            }
        }

        private fun lastError(): String = strerror(errno)?.toKString() ?: "errno $errno"
    }
}
