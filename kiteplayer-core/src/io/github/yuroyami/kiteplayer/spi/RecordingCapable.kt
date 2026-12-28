package io.github.yuroyami.kiteplayer.spi

/**
 * A [PlayerMediaSource] that can copy the packets it reads into a file while it plays.
 *
 * Optional. The engine looks for it on the source, and a source without it makes
 * [io.github.yuroyami.kiteplayer.KitePlayer.startRecording] throw.
 *
 * The engine calls these members from its own thread while another thread reads packets, so an
 * implementation guards its recording state itself. The engine ends a recording before it seeks
 * or retires the session, so an implementation never has to put a jump into a file. The seeks back that
 * [recordUpTo] tells of are no jump.
 */
public interface RecordingCapable {
    /**
     * The file a recording is being written to now, or null when no recording runs. A recording to
     * a sink answers with [io.github.yuroyami.kiteplayer.RecordingSink.name].
     */
    public val recordingPath: String?

    /**
     * Starts copying the packets of the streams this source reads into a Matroska file at [path],
     * with no re-encode.
     *
     * A file already at [path] may be the media this source reads, so an implementation leaves it
     * whole until it knows otherwise, and refuses to write over the media it reads.
     *
     * @throws IllegalStateException when a recording already runs.
     * @throws IllegalArgumentException when the file at [path] cannot be created.
     * @throws UnsupportedOperationException when this platform cannot write the file.
     */
    public fun startRecording(path: String)

    /**
     * Starts copying as the path form does, into [sink], which this source closes when the
     * recording ends (#1328). When this throws, the caller still owns [sink]. The default refuses.
     *
     * @throws IllegalStateException when a recording already runs.
     * @throws UnsupportedOperationException when this source records to files only, or not at all.
     */
    public fun startRecording(sink: io.github.yuroyami.kiteplayer.RecordingSink): Unit =
        throw UnsupportedOperationException("this backend records to a file path only")

    /**
     * Has the recording go on in a new file at [path], with no picture and no sound lost between the two (#1537). The
     * new file begins at the next keyframe of the picture, or at the next packet when no picture is read, and has every
     * stream the source has by then. The file before it is finished then, and [recordingPath] answers [path] from there
     * on. When the new file cannot be written, the recording ends with
     * [io.github.yuroyami.kiteplayer.PlaybackWarning.RecordingStopped]. The default refuses.
     *
     * @throws IllegalStateException when no recording runs.
     * @throws UnsupportedOperationException when this source cannot go on in another file.
     */
    public fun splitRecording(path: String): Unit =
        throw UnsupportedOperationException("this backend cannot split a recording")

    /** The same, into the sink that [next] opens when the new file begins. This source closes that sink. */
    public fun splitRecording(next: () -> io.github.yuroyami.kiteplayer.RecordingSink): Unit =
        throw UnsupportedOperationException("this backend cannot split a recording")

    /**
     * Has the recording hold what the viewer watches, not what is read (#1842). [position] is what the
     * screen shows now, on this source's timeline.
     *
     * The first call comes right after the start, on a source that can seek. The engine then seeks back
     * to [position] with [PlayerMediaSource.seekToKeyframe] and reads again from there: the file starts
     * at the last keyframe at or before [position], and packets read before that seek do not belong to
     * it. Each later call says how far the viewer got. A packet past that waits, and one that never comes
     * into reach is not written. The engine seeks back within the recording more than once, so a packet
     * that comes again is written once. It ends the recording before a jump of the viewer's own.
     *
     * @return true when this source records so. The default answers false: the engine then seeks nothing
     *   back, and the file holds what is read from the start call on.
     */
    public fun recordUpTo(position: io.github.yuroyami.kiteplayer.Pts): Boolean = false

    /**
     * Stops the recording and finishes the file. Does nothing when no recording runs. Closing the
     * source does the same.
     *
     * An exception means the file could not be finished, or that it held nothing and is gone. The recording has ended
     * either way.
     */
    public fun stopRecording()
}
