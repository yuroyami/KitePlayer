package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.Frame

/**
 * [columns] by [rows] points of the hardware picture [frame] of [width] by [height], read where they lie, or null where this
 * platform cannot read a surface without a copy of all of it (#1668).
 */
internal expect fun surfacePoints(frame: Frame, width: Int, height: Int, columns: Int, rows: Int): PlanarCopy?

/** Where point [index] of [count] lies on a line of [length] samples. */
internal fun pointAt(index: Int, count: Int, length: Int): Int = ((index.toLong() * 2 + 1) * length / (count.toLong() * 2)).toInt()
