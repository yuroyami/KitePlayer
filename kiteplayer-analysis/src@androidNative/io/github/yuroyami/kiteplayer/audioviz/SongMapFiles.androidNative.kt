// mode_t and the parts of a time differ in width between the Android targets, and every use below converts them.
@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)

package io.github.yuroyami.kiteplayer.audioviz

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.FILE
import platform.posix.closedir
import platform.posix.fopen
import platform.posix.mkdir
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.rename
import platform.posix.stat
import platform.posix.unlink

// The same calls as src@linux, for the C library of Android, which declares opendir and the times of a file unlike it.

internal actual val songMapSeparators: CharArray = charArrayOf('/')

internal actual fun openSongMap(path: String, mode: String): CPointer<FILE>? = fopen(path, mode)

internal actual fun replaceSongMap(from: String, to: String): Boolean = rename(from, to) == 0

internal actual fun removeSongMap(path: String) {
    unlink(path)
}

internal actual fun makeSongMapFolder(path: String) {
    // 0777, cut down by the process umask, which is what an application's own directory wants.
    mkdir(path, 511.convert())
}

internal actual fun songMapsIn(directory: String, suffix: String): List<SongMapFile> {
    val handle = opendir(directory) ?: return emptyList()
    val found = ArrayList<SongMapFile>()
    try {
        while (true) {
            val entry = readdir(handle) ?: break
            val name = entry.pointed.d_name.toKString()
            if (!name.endsWith(suffix)) continue
            memScoped {
                val info = alloc<stat>()
                // Nanoseconds, so two maps written in one second are told apart.
                if (stat("$directory/$name", info.ptr) == 0) {
                    found += SongMapFile(name, info.st_mtim.tv_sec.toLong() * 1_000_000_000L + info.st_mtim.tv_nsec.toLong())
                }
            }
        }
    } finally {
        closedir(handle)
    }
    return found
}
