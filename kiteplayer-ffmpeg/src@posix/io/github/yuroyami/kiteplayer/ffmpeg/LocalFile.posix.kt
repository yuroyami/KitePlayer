// off_t, size_t, ssize_t and mode_t differ in width between these targets, and every use below converts them.
@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import platform.posix.O_NONBLOCK
import platform.posix.O_RDONLY
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.close
import platform.posix.fstat
import platform.posix.open
import platform.posix.pread
import platform.posix.stat

internal actual fun localFileFacts(path: String): LocalFileFacts? {
    // Without the flag, opening a pipe waits for its other end.
    val file = open(path, O_RDONLY or O_NONBLOCK)
    if (file < 0) return null
    try {
        val size: Long = memScoped {
            val status = alloc<stat>()
            val regular = fstat(file, status.ptr) == 0 && (status.st_mode.convert<Int>() and S_IFMT) == S_IFREG
            if (regular) status.st_size.convert<Long>() else return null
        }
        val head = ByteArray(FILE_HEAD_BYTES)
        val count: Long = head.usePinned { pread(file, it.addressOf(0), head.size.convert(), 0L.convert()).convert() }
        return LocalFileFacts(size, head.copyOf(count.toInt().coerceAtLeast(0)))
    } finally {
        close(file)
    }
}

internal actual fun openPlainFile(path: String): PlainFile? {
    val file = open(path, O_RDONLY or O_NONBLOCK)
    if (file < 0) return null
    val length: Long = memScoped {
        val status = alloc<stat>()
        val regular = fstat(file, status.ptr) == 0 && (status.st_mode.convert<Int>() and S_IFMT) == S_IFREG
        if (regular) status.st_size.convert<Long>() else -1L
    }
    if (length < 0) {
        close(file)
        return null
    }
    return object : PlainFile {
        private val closed = kotlinx.atomicfu.atomic(false)
        override val size: Long = length

        override fun readAt(position: Long, into: ByteArray, offset: Int, length: Int): Int {
            val count: Long = into.usePinned { pread(file, it.addressOf(offset), length.convert(), position.convert()).convert() }
            return count.toInt().coerceAtLeast(0)
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) platform.posix.close(file)
        }
    }
}
