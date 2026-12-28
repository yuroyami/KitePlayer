package io.github.yuroyami.kiteplayer.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import platform.posix.closedir
import platform.posix.opendir
import platform.posix.readdir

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
internal actual fun isFolder(path: String): Boolean {
    closedir(opendir(path) ?: return false)
    return true
}
