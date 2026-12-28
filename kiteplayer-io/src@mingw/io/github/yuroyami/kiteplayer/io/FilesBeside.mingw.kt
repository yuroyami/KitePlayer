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
import platform.windows.GetFileAttributesW
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.WIN32_FIND_DATAW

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

internal actual fun isFolder(path: String): Boolean {
    val attributes = GetFileAttributesW(path)
    return attributes != INVALID_FILE_ATTRIBUTES && attributes and FILE_ATTRIBUTE_DIRECTORY.toUInt() != 0u
}
