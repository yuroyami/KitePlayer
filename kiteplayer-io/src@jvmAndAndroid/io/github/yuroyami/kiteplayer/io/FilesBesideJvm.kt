package io.github.yuroyami.kiteplayer.io

import java.io.File

internal actual fun namesInFolder(path: String): List<String> = File(path).list().orEmpty().asList()

internal actual fun factsOf(path: String): FileFacts? =
    File(path).let { file -> if (file.exists()) FileFacts(file.isDirectory, file.length(), file.lastModified()) else null }
