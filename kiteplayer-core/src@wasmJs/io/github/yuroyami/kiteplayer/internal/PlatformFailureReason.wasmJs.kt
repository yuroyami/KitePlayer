package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.SourceFailureReason

// The readers of these platforms name the reason themselves.
internal actual fun platformFailureReason(failure: Throwable): SourceFailureReason? = null
