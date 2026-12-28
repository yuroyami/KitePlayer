package io.github.yuroyami.kiteplayer.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FindClose
import platform.windows.FindFirstFileW
import platform.windows.FindNextFileW
import platform.windows.GetFileAttributesExW
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.WIN32_FILE_ATTRIBUTE_DATA
import platform.windows.WIN32_FIND_DATAW
import platform.windows._GET_FILEEX_INFO_LEVELS

@OptIn(ExperimentalForeignApi::class)
internal actual fun namesInFolder(path: String): List<String> = memScoped {
    val entry = alloc<WIN32_FIND_DATAW>()
    val search = FindFirstFileW(path.trimEnd('/', '\\') + "\\*", entry.ptr)
    if (search == INVALID_HANDLE_VALUE) return emptyList()
    val names = ArrayList<String>()
    try {
        do names += entry.cFileName.toKString() while (FindNextFileW(search, entry.ptr) != 0)
    } finally {
        FindClose(search)
    }
    names.filterNot { it == "." || it == ".." }
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun factsOf(path: String): FileFacts? = memScoped {
    val facts = alloc<WIN32_FILE_ATTRIBUTE_DATA>()
    if (GetFileAttributesExW(path, _GET_FILEEX_INFO_LEVELS.GetFileExInfoStandard, facts.ptr) == 0) return null
    fun joined(high: UInt, low: UInt): Long = (high.toLong() shl 32) or low.toLong()
    FileFacts(
        folder = facts.dwFileAttributes and FILE_ATTRIBUTE_DIRECTORY.toUInt() != 0u,
        size = joined(facts.nFileSizeHigh, facts.nFileSizeLow),
        // Windows counts tenths of a microsecond from 1601.
        modified = joined(facts.ftLastWriteTime.dwHighDateTime, facts.ftLastWriteTime.dwLowDateTime) / 10_000 - 11_644_473_600_000,
    )
}
