@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.internal

import kotlinx.cinterop.CPointer
import platform.posix.FILE
import platform.posix.fopen

internal actual fun openForReading(path: String): CPointer<FILE>? = fopen(path, "rb")
