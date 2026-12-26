package io.github.yuroyami.kiteplayer.io

/** A door could not open or read its bytes. The message names the file and the reason. */
public class MediaIoException internal constructor(message: String, cause: Throwable?) : Exception(message, cause) {
    public constructor(message: String) : this(message, null)
}
