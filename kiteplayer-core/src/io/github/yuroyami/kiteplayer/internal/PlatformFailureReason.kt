package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.SourceFailureReason

/** What [failure], an exception of the platform itself, says of why a source failed, or null when it is none (#1802). */
internal expect fun platformFailureReason(failure: Throwable): SourceFailureReason?
