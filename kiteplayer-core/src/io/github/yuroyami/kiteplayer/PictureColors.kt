package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.averageOf

/**
 * The colours of the picture that [KitePlayer.pictureColors] read, as a small grid (#1668), for a page or a lamp that
 * glows in the colours of the film.
 *
 * The grid lies over the picture as the viewer sees it: without the edges its file cuts away, and turned and mirrored as
 * it is shown. The zoom, the subtitles and the picture controls change nothing. A colour is the mean light of its field, and
 * colours of an HDR film are those of a normal screen.
 */
public class PictureColors internal constructor(
    /** How many fields lie side by side. */
    public val columns: Int,
    /** How many fields lie one below the other. */
    public val rows: Int,
    private val argb: IntArray,
) {
    /** The colour of one field as `0xFFRRGGBB`, counted from the top left. */
    @Throws(IllegalArgumentException::class)
    public fun colorAt(column: Int, row: Int): Int {
        require(column in 0 until columns && row in 0 until rows) { "there is no field $column, $row in a grid of $columns by $rows" }
        return argb[row * columns + column]
    }

    /** Every field as `0xFFRRGGBB`, row after row from the top left. A new array each time. */
    public fun toArgb(): IntArray = argb.copyOf()

    /** The colour of the whole picture as `0xFFRRGGBB`, the mean light of all fields. */
    public val average: Int get() = averageOf(argb)

    override fun equals(other: Any?): Boolean =
        this === other || other is PictureColors && columns == other.columns && rows == other.rows && argb.contentEquals(other.argb)

    override fun hashCode(): Int = 31 * (31 * columns + rows) + argb.contentHashCode()

    override fun toString(): String =
        "PictureColors(columns=$columns, rows=$rows, argb=${argb.joinToString { "#" + (it and 0xFFFFFF).toString(16).padStart(6, '0') }})"

    internal companion object {
        /** The most fields each way that [KitePlayer.pictureColors] takes. */
        const val MOST_FIELDS: Int = 32
    }
}
