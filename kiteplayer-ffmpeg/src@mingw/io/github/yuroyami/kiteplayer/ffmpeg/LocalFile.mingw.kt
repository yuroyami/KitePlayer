@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.wcstr
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix._fileno
import platform.posix._fseeki64
import platform.posix._fstat64
import platform.posix._ftelli64
import platform.posix._stat64
import platform.posix._wfopen
import platform.posix.fclose
import platform.posix.fread

internal actual fun localFileFacts(path: String): LocalFileFacts? {
    val file = _wfopen(path.wcstr, "rb".wcstr) ?: return null
    try {
        // A pipe and a device open as a file does, and have no size and no first bytes to look at.
        val regular = memScoped {
            val status = alloc<_stat64>()
            _fstat64(_fileno(file), status.ptr) == 0 && (status.st_mode.toInt() and S_IFMT) == S_IFREG
        }
        if (!regular || _fseeki64(file, 0, SEEK_END) != 0) return null
        val size = _ftelli64(file)
        if (size < 0 || _fseeki64(file, 0, SEEK_SET) != 0) return null
        val head = ByteArray(FILE_HEAD_BYTES)
        val count = head.usePinned { fread(it.addressOf(0), 1.convert(), head.size.convert(), file) }.toInt()
        return LocalFileFacts(size, head.copyOf(count))
    } finally {
        fclose(file)
    }
}

internal actual fun openPlainFile(path: String): PlainFile? {
    val file = _wfopen(path.wcstr, "rb".wcstr) ?: return null
    val regular = memScoped {
        val status = alloc<_stat64>()
        _fstat64(_fileno(file), status.ptr) == 0 && (status.st_mode.toInt() and S_IFMT) == S_IFREG
    }
    val length = if (regular && _fseeki64(file, 0, SEEK_END) == 0) _ftelli64(file) else -1L
    if (length < 0) {
        fclose(file)
        return null
    }
    return object : PlainFile {
        private val closed = kotlinx.atomicfu.atomic(false)
        override val size: Long = length

        override fun readAt(position: Long, into: ByteArray, offset: Int, length: Int): Int {
            if (_fseeki64(file, position, SEEK_SET) != 0) return 0
            return into.usePinned { fread(it.addressOf(offset), 1.convert(), length.convert(), file) }.toInt()
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) fclose(file)
        }
    }
}
