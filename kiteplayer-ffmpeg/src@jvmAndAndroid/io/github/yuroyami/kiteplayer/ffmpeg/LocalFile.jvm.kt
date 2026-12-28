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
