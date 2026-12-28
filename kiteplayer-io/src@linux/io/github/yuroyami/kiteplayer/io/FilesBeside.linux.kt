package io.github.yuroyami.kiteplayer.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.S_IFDIR
import platform.posix.S_IFMT
import platform.posix.closedir
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.stat

// Each C library declares opendir in its own way, so src@linux, src@apple and src@androidNative hold the same calls.

@OptIn(ExperimentalForeignApi::class)
internal actual fun namesInFolder(path: String): List<String> {
    val folder = opendir(path) ?: return emptyList()
    val names = ArrayList<String>()
    try {
        while (true) names += (readdir(folder) ?: break).pointed.d_name.toKString()
    } finally {
        closedir(folder)
    }
    return names.filterNot { it == "." || it == ".." }
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun factsOf(path: String): FileFacts? = memScoped {
    val facts = alloc<stat>()
    if (stat(path, facts.ptr) != 0) return null
    val folder = facts.st_mode.toInt() and S_IFMT == S_IFDIR
    val changed = facts.st_mtim
    FileFacts(folder, facts.st_size, changed.tv_sec * 1000 + changed.tv_nsec / 1_000_000)
}
