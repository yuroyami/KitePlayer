package io.github.yuroyami.kiteplayer.internal

internal actual fun readExternalRange(path: String, from: Long, length: Int): ByteArray? {
    val file = java.io.File(path)
    if (!file.isFile || !file.canRead()) return null
    return runCatching {
        java.io.RandomAccessFile(file, "r").use { input ->
            val bytes = ByteArray(minOf(length.toLong(), (input.length() - from).coerceAtLeast(0L)).toInt())
            input.seek(from)
            input.readFully(bytes)
            bytes
        }
    }.getOrNull()
}

internal actual fun readExternalFile(path: String, limit: FileLimit): ExternalFile {
    val file = java.io.File(path)
    if (!file.isFile || !file.canRead()) return ExternalFile.Unreadable
    return runCatching {
        file.inputStream().use { input ->
            val head = ByteArray(SUBTITLE_HEAD_BYTES)
            var length = 0
            while (length < head.size) {
                val read = input.read(head, length, head.size - length)
                if (read < 0) break
                length += read
            }
            val most = limit.of(head, length)
            // The length first, then a bounded read, because the file can grow between the two.
            val declared = file.length()
            if (declared > most) return@use ExternalFile.TooLarge
            var buffer = head.copyOf(maxOf(declared.toInt(), length))
            while (true) {
                if (length == buffer.size) {
                    val more = input.read()
                    if (more < 0) break
                    if (length == most) return@use ExternalFile.TooLarge
                    buffer = buffer.copyOf(minOf(most.toLong(), buffer.size * 2L).toInt())
                    buffer[length++] = more.toByte()
                    continue
                }
                val read = input.read(buffer, length, buffer.size - length)
                if (read < 0) break
                length += read
            }
            ExternalFile.Read(if (length == buffer.size) buffer else buffer.copyOf(length))
        }
    }.getOrElse { ExternalFile.Unreadable }
}

internal actual val playerPlatformName: String = "android"

internal actual fun playerSystemDescription(): String =
    "Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}) " +
        android.os.Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()
