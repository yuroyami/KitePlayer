package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.SourceFailure
import io.github.yuroyami.kiteplayer.SourceFailureReason

/** A door could not open or read its bytes. The message names the file and the reason. */
public class MediaIoException internal constructor(
    message: String,
    cause: Throwable?,
    override val reason: SourceFailureReason = SourceFailureReason.Other,
) : Exception(message, cause), SourceFailure {
    public constructor(message: String) : this(message, null)
}
