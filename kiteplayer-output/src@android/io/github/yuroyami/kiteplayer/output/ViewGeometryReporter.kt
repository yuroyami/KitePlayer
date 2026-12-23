package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.VideoSize

/**
 * Tells the view what shape its Surface needs, and only when that shape changes: each word costs
 * the view a message to the main thread and a layout of the whole window (#1414).
 *
 * The drawing thread, the decode worker and the main thread all report here. The lock is held
 * while [consumer] runs, so the view hears the changes in the order they came.
 */
internal class ViewGeometryReporter(private val consumer: (VideoSize, Int, PictureCrop?) -> Unit) {
    private data class Shape(val size: VideoSize, val rotationDegrees: Int, val crop: PictureCrop?)

    private var told: Shape? = null
    private var closed = false

    /** The stored size, the turn and the crop of the picture that now shows. */
    @Synchronized
    fun picture(size: VideoSize, rotationDegrees: Int, crop: PictureCrop?) = tell(Shape(size, rotationDegrees, crop))

    private fun tell(next: Shape) {
        if (closed || next == told) return
        told = next
        consumer(next.size, next.rotationDegrees, next.crop)
    }

    /** Nothing is told after this. */
    @Synchronized
    fun close() {
        closed = true
        told = null
    }
}
