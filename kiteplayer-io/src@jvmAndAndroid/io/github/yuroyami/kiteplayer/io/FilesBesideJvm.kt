package io.github.yuroyami.kiteplayer.io

import java.io.File

internal actual fun namesInFolder(path: String): List<String> = File(path).list().orEmpty().asList()

internal actual fun isFolder(path: String): Boolean = File(path).isDirectory
