@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.audioviz

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.wcstr
import platform.posix.FILE
import platform.posix._wfopen
import platform.posix._wmkdir
import platform.posix._wremove
import platform.windows.FindClose
import platform.windows.FindFirstFileW
import platform.windows.FindNextFileW
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.MOVEFILE_REPLACE_EXISTING
import platform.windows.MoveFileExW
import platform.windows.WIN32_FIND_DATAW

// The calls that take UTF-16. The others read a path in the code page of the system, which is seldom
// UTF-8, so a folder with a letter outside ASCII would not be found (#1307).

internal actual val songMapSeparators: CharArray = charArrayOf('/', '\\')

internal actual fun openSongMap(path: String, mode: String): CPointer<FILE>? = _wfopen(path.wcstr, mode.wcstr)

// rename refuses a target that exists here, and a stored map is often written again.
internal actual fun replaceSongMap(from: String, to: String): Boolean =
    MoveFileExW(from, to, MOVEFILE_REPLACE_EXISTING.convert()) != 0

internal actual fun removeSongMap(path: String) {
    _wremove(path.wcstr)
}

internal actual fun makeSongMapFolder(path: String) {
    _wmkdir(path.wcstr)
}

internal actual fun songMapsIn(directory: String, suffix: String): List<SongMapFile> = memScoped {
    val entry = alloc<WIN32_FIND_DATAW>()
    val handle = FindFirstFileW("$directory/*$suffix", entry.ptr)
    if (handle == INVALID_HANDLE_VALUE) return emptyList()
    val found = ArrayList<SongMapFile>()
    try {
        do {
            val name = entry.cFileName.toKString()
            // The pattern also matches the short name of a file, so the ending is checked again.
            if (!name.endsWith(suffix)) continue
            val written = entry.ftLastWriteTime
            found += SongMapFile(name, (written.dwHighDateTime.toLong() shl 32) or written.dwLowDateTime.toLong())
        } while (FindNextFileW(handle, entry.ptr) != 0)
    } finally {
        FindClose(handle)
    }
    found
}
