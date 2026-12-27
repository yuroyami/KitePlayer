package io.github.yuroyami.kiteplayer.network

import java.nio.file.Files

internal actual fun temporaryDirectory(): String = Files.createTempDirectory("kite-segments").toString()

/** The client of this platform stops at a full buffer, so a film is never taken whole. */
internal actual val takesResponsesWhole: Boolean = false
