package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.math.abs

/**
 * Dates each open of one live HLS stream like the opens before it. After `EXT-X-DISCONTINUITY` a stream may count on
 * another clock: a channel with advertisements does, and so does one whose encoder started again. While one open plays
 * over such a place, FFmpeg moves the new part to where it belongs. The next open starts inside that part and
 * knows only the part's own clock, which can be hours away.
 */
internal class HlsLiveClock {
    /** One open: the number of the first segment it read, and what its times were moved by. */
    private class Open(val firstSequence: Long, val movedMicros: Long)

    private val opens = ArrayList<Open>()

    /** The numbers of the segments that start a part with a clock of its own, from every open. */
    private val parts = HashSet<Long>()

    private var last: HlsLiveWindow? = null

    /** What the times of [last]'s window are behind the times of the item. */
    private var lastShiftMicros = 0L

    /**
     * What the times of an open are moved by. [window] is the open's own, and [shiftMicros] is what its times are
     * behind the stream's clock, as that open reads it.
     */
    fun moveFor(window: HlsLiveWindow, shiftMicros: Long): Long {
        val now = window.placed() ?: return 0L
        val before = last?.placed()
        parts += now.parts
        val moved = if (before == null) 0L else moveAfter(before, now, shiftMicros)
        opens += Open(now.firstSequence, moved)
        if (opens.size > MOST_OPENS) opens.removeAt(0)
        // A part that no playlist lists any more is asked for by the opens in it alone.
        val oldest = minOf(opens.minOf { it.firstSequence }, now.ends.keys.min())
        parts.removeAll { it <= oldest }
        last = window
        lastShiftMicros = shiftMicros + moved
        return moved
    }

    private fun moveAfter(before: HlsLiveWindow.Placed, now: HlsLiveWindow.Placed, shiftMicros: Long): Long {
        parts += before.parts
        // The edge moves on with the clock on the wall.
        val byTheClock = before.edgeMicros + lastShiftMicros + before.sinceMicros - now.sinceMicros - (now.edgeMicros + shiftMicros)
        fun near(moved: Long) = abs(moved - byTheClock) <= TOLERANCE_US
        val sameClock = opens.lastOrNull { open ->
            val from = minOf(open.firstSequence, now.firstSequence)
            val to = maxOf(open.firstSequence, now.firstSequence)
            parts.none { it > from && it <= to }
        }
        // The numbers of a low-latency stream are the player's own and start again with each open.
        val shared = if (before.numbered && now.numbered) now.ends.keys.filter { it in before.ends }.maxOrNull() else null
        if (shared != null) {
            val same = sameClock?.movedMicros
            val byNumber = before.ends.getValue(shared) + lastShiftMicros - (now.ends.getValue(shared) + shiftMicros)
            // Two qualities may number their segments apart, which the clock on the wall tells.
            if (before.address == now.address || near(byNumber)) return same ?: byNumber
        }
        val again = if (before.numbered && now.numbered) sameClock?.movedMicros else opens.lastOrNull { near(it.movedMicros) }?.movedMicros
        return again?.takeIf(::near) ?: byTheClock
    }

    private companion object {
        const val MOST_OPENS = 64

        /** How far the clock on the wall and the segments may be apart: a list comes late by a few segments. */
        const val TOLERANCE_US = 30_000_000L
    }
}
