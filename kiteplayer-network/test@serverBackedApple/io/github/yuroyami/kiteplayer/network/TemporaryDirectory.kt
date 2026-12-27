package io.github.yuroyami.kiteplayer.network

import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

internal actual fun temporaryDirectory(): String = NSTemporaryDirectory().trimEnd('/') + "/kite-segments-" + NSUUID().UUIDString

/** The system reads a response from a fast server to its end, whatever the reader takes of it (#1919). */
internal actual val takesResponsesWhole: Boolean = true
