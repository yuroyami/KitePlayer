package io.github.yuroyami.kiteplayer.ffmpeg

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

internal actual fun localFileFacts(path: String): LocalFileFacts? {
    // Opening a pipe waits for its other end.
    if (!File(path).isFile) return null
    return try {
        RandomAccessFile(path, "r").use { file ->
            val head = ByteArray(minOf(file.length(), FILE_HEAD_BYTES.toLong()).toInt())
            file.readFully(head)
            LocalFileFacts(file.length(), head)
        }
    } catch (_: IOException) {
        null
    }
}

internal actual fun openPlainFile(path: String): PlainFile? {
    if (!File(path).isFile) return null
    val file = try {
        RandomAccessFile(path, "r")
    } catch (_: IOException) {
        return null
    }
    return object : PlainFile {
        override val size: Long = file.length()

        override fun readAt(position: Long, into: ByteArray, offset: Int, length: Int): Int {
            file.seek(position)
            return file.read(into, offset, length).coerceAtLeast(0)
        }

        override fun close() = file.close()
    }
}
