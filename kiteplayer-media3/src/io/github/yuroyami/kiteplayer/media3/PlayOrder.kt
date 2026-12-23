package io.github.yuroyami.kiteplayer.media3

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi

/** [base] with the order that the player goes through its shuffled queue in, as [order] lists it. */
@UnstableApi
internal class ShuffledTimeline(private val base: Timeline, private val order: List<Int>) : Timeline() {
    override fun getWindowCount(): Int = base.windowCount
    override fun getWindow(index: Int, window: Window, defaultPositionProjectionUs: Long): Window =
        base.getWindow(index, window, defaultPositionProjectionUs)

    override fun getPeriodCount(): Int = base.periodCount
    override fun getPeriod(index: Int, period: Period, setIds: Boolean): Period = base.getPeriod(index, period, setIds)
    override fun getIndexOfPeriod(uid: Any): Int = base.getIndexOfPeriod(uid)
    override fun getUidOfPeriod(index: Int): Any = base.getUidOfPeriod(index)

    override fun getNextWindowIndex(index: Int, repeatMode: Int, shuffle: Boolean): Int = step(index, repeatMode, shuffle, 1)
    override fun getPreviousWindowIndex(index: Int, repeatMode: Int, shuffle: Boolean): Int = step(index, repeatMode, shuffle, -1)

    override fun getFirstWindowIndex(shuffle: Boolean): Int = if (shuffle) order.firstOrNull() ?: C.INDEX_UNSET else base.getFirstWindowIndex(false)
    override fun getLastWindowIndex(shuffle: Boolean): Int = if (shuffle) order.lastOrNull() ?: C.INDEX_UNSET else base.getLastWindowIndex(false)

    private fun step(index: Int, repeatMode: Int, shuffle: Boolean, by: Int): Int {
        if (repeatMode == Player.REPEAT_MODE_ONE) return index
        if (!shuffle) return if (by > 0) base.getNextWindowIndex(index, repeatMode, false) else base.getPreviousWindowIndex(index, repeatMode, false)
        val at = order.indexOf(index)
        if (at < 0) return C.INDEX_UNSET
        order.getOrNull(at + by)?.let { return it }
        return if (repeatMode == Player.REPEAT_MODE_ALL) (if (by > 0) order.first() else order.last()) else C.INDEX_UNSET
    }
}
