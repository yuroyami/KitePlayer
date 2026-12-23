package io.github.yuroyami.kiteplayer

/**
 * Where [KitePlayer.startRecording] writes when the place has no file path (#1328): a document the
 * user picked, an encrypted store, an upload that runs during the recording, or memory. The twin of
 * [MediaIo], which reads.
 *
 * The player calls [write] and [seek] one at a time, from a thread of its own, and [close] once,
 * when the recording ends. A member that throws ends the recording with
 * [PlaybackWarning.RecordingStopped], whose reason names the failure.
 */
public interface RecordingSink : AutoCloseable {
    /**
     * Whether [seek] works. The player goes back at the end to write the length and the index of
     * the file. A sink that cannot seek gets a file without them, which plays, and which not every
     * player can seek in.
     */
    public val seekable: Boolean

    /** What a warning calls this place, for example the name of the document. */
    public val name: String get() = "the recording sink"

    /** Writes [length] bytes of [from], from [offset] on, at the position, and moves the position past them. All or none. */
    public fun write(from: ByteArray, offset: Int, length: Int)

    /** Moves the position to [position] bytes from the start. Called only when [seekable] is true. */
    public fun seek(position: Long)

    /** Called once, after the last [write]. */
    override fun close()
}
