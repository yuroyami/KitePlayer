@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.internal

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.convert
import platform.posix.EOF
import platform.posix.FILE
import platform.posix.SEEK_SET
import platform.posix.fclose
import platform.posix.fgetc
import platform.posix.fseek

internal actual fun readExternalRange(path: String, from: Long, length: Int): ByteArray? {
    val file = openForReading(path) ?: return null
    try {
        // The position is a C long, whose width differs by target, and this many bytes fit in each.
        if (from > Int.MAX_VALUE || fseek(file, from.convert(), SEEK_SET) != 0) return null
        val bytes = ByteArray(length)
        var read = 0
        while (read < length) {
            val value = fgetc(file)
            if (value == EOF) break
            bytes[read++] = value.toByte()
        }
        return if (read == length) bytes else bytes.copyOf(read)
    } finally {
        fclose(file)
    }
}

internal actual fun readExternalFile(path: String, limit: FileLimit): ExternalFile {
    // fgetc and nothing else, deliberately. fseek, ftell and fread all speak platform-width
    // numbers (long, size_t), and this file compiles in the intermediate nativeMain source set,
    // which spans 32-bit watch targets beside the 64-bit world; the compiler rightly refuses
    // width-varying signatures there. fgetc returns Int on every libc that exists, so the
    // portable spelling is a byte loop into a growing buffer. A subtitle file is small text and
    // is read once per selection; this is not a hot path.
    val file = openForReading(path) ?: return ExternalFile.Unreadable
    try {
        var buffer = ByteArray(INITIAL_CAPACITY)
        var length = 0
        var most = limit.bytes
        while (true) {
            val value = fgetc(file)
            if (value == EOF) break
            if (length == most) return ExternalFile.TooLarge
            if (length == buffer.size) buffer = buffer.copyOf((buffer.size * 2).coerceAtMost(most))
            buffer[length++] = value.toByte()
            if (length == SUBTITLE_HEAD_BYTES) most = limit.of(buffer, length)
        }
        return ExternalFile.Read(buffer.copyOf(length))
    } finally {
        fclose(file)
    }
}

private const val INITIAL_CAPACITY = 64 * 1024

/** One word per native family; the exact target is the build knows-better detail. */
@OptIn(kotlin.experimental.ExperimentalNativeApi::class)
internal actual val playerPlatformName: String = kotlin.native.Platform.osFamily.name.lowercase()

@OptIn(kotlin.experimental.ExperimentalNativeApi::class)
internal actual fun playerSystemDescription(): String =
    "${kotlin.native.Platform.osFamily.name} ${nativeSystemVersion()} ${kotlin.native.Platform.cpuArchitecture.name}"

/** The version of the system this runs on. */
internal expect fun nativeSystemVersion(): String

/** [path] opened for reading as bytes, or null when that fails. Windows needs a call of its own (#1307). */
internal expect fun openForReading(path: String): CPointer<FILE>?
