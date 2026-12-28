@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.wcstr
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix._fseeki64
import platform.posix._ftelli64
import platform.posix._wfopen
import platform.posix.fclose
import platform.posix.fread

internal actual fun localFileFacts(path: String): LocalFileFacts? {
    val file = _wfopen(path.wcstr, "rb".wcstr) ?: return null
    try {
        if (_fseeki64(file, 0, SEEK_END) != 0) return null
        val size = _ftelli64(file)
        if (size < 0 || _fseeki64(file, 0, SEEK_SET) != 0) return null
        val head = ByteArray(FILE_HEAD_BYTES)
        val count = head.usePinned { fread(it.addressOf(0), 1.convert(), head.size.convert(), file) }.toInt()
        return LocalFileFacts(size, head.copyOf(count))
    } finally {
        fclose(file)
    }
}
