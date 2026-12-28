package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.atomicfu.atomic

/**
 * Tells the marks of a joint from the marks of real damage in an HLS stream.
 *
 * The packets of an MPEG-TS file are counted. FFmpeg marks a picture or a sound as damaged when the
 * count jumps, and so also where a healthy stream goes from one file to the next: at a quality
 * change, at an advertisement, or at every segment of a packager that starts the count anew. FFmpeg
 * reads the first packet of the new file before it gives the marked one out, so the mark comes among
 * the first packets of a stream after a segment started.
 */
internal class SegmentJoints(
    /** The segments whose bytes started to arrive so far, or null when nobody counts them. */
    private val segments: () -> Int?,
) {
    private class Stream(var segments: Int, var left: Int, var credits: Int) {
        var excusing = false
    }

    private val streams = HashMap<Int, Stream>()

    /** The joints inside what the open read, whose packets FFmpeg kept for the first reads. */
    private val jointsInTheOpen = ((segments() ?: 0) - 1).coerceAtLeast(0)

    /** Whether the mark of the next packet of [stream] is a joint's. Call it for every packet, [marked] or not. */
    fun excuses(stream: Int, marked: Boolean): Boolean {
        val started = segments() ?: return marked
        val state = streams.getOrPut(stream) { Stream(started, PACKETS_NEAR_A_JOINT, jointsInTheOpen) }
        if (state.segments != started) {
            state.segments = started
            state.left = PACKETS_NEAR_A_JOINT
        }
        if (!marked) {
            // One joint marks one run of packets, so the marks after its end are not its own.
            if (state.excusing) state.left = 0
            state.excusing = false
        } else if (!state.excusing) {
            state.excusing = when {
                state.left > 0 -> true
                state.credits > 0 -> true.also { state.credits-- }
                else -> false
            }
        }
        if (state.left > 0) state.left--
        return marked && state.excusing
    }

    private companion object {
        /** The packets of a stream after the start of a segment that can begin the marks of the joint. */
        const val PACKETS_NEAR_A_JOINT = 3
    }
}

/** The damage one decoder met, without the marks of joints ([SourcePacket.isAtJoint]). Any thread may read [count]. */
internal class DecoderDamage {
    private val shown = atomic(0L)
    private var joints = 0L
    private var last = 0L

    val count: Long get() = shown.value

    /**
     * Takes the decoder's own count [skipped], after each packet it took and each frame it gave. What
     * the count rose by with a packet [atJoint] is left out.
     */
    fun update(skipped: Long, atJoint: Boolean = false) {
        if (atJoint) joints += skipped - last
        last = skipped
        shown.value = skipped - joints
    }

    /** For another decoder that goes on with the same stream, whose own count is at [skipped] and is not new damage. */
    fun restart(skipped: Long) {
        joints = skipped - shown.value
        last = skipped
    }

    /** For a decoder that was flushed, whose own count starts again. */
    fun reset() {
        joints = 0
        last = 0
        shown.value = 0
    }
}
