package io.github.yuroyami.kiteplayer.output

import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

internal actual fun keepSystemDisplayAwake() {
    dispatch_async(dispatch_get_main_queue()) { MacDisplayAwake.framePresented() }
}
