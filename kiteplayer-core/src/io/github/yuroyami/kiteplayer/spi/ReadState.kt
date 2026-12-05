package io.github.yuroyami.kiteplayer.spi

/** Whether a [PlayerMediaSource] can read on, after a [PlayerMediaSource.cancelRead] or an interrupt. */
public enum class ReadState {

    /** Reads work. */
    Ready,

    /** A read was cancelled on a source that recovers from it. Every read fails until a seek succeeds. */
    NeedsSeek,

    /** The source was interrupted, or cancelled without recovery. This state is final. */
    Stopped,
}
