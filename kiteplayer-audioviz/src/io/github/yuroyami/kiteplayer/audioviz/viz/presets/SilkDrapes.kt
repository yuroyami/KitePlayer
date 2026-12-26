package io.github.yuroyami.kiteplayer.audioviz.viz.presets

/**
 * One way the scarf of Silk hangs. [guide] is the curve it follows, as (x, y) shares of a wide view.
 * [turns] is how far it turns over along its length, in radians, [width] scales it and [fan] opens its end.
 */
internal class SilkDrape(
    val name: String,
    guide: FloatArray,
    turns: Float,
    broadside: Float,
    foldAt: Float,
    fan: Float,
    width: Float,
) {
    /** Everything that a morph eases, in one row: the guide, then turns, broadside, foldAt, fan and width. */
    val values: FloatArray = guide + floatArrayOf(turns, broadside, foldAt, fan, width)

    companion object {
        const val TURNS = 8
        const val BROADSIDE = 9
        const val FOLD_AT = 10
        const val FAN = 11
        const val WIDTH = 12
        const val COUNT = 13

        /** The drapes in the order the music moves through them. The drawing opens on Drift. */
        val ALL: List<SilkDrape> = listOf(
            SilkDrape("Drift", SilkCloth.WIDE, 2.8f, -0.24f, 0.4f, SilkCloth.FAN, 1f),
            SilkDrape("Loop", floatArrayOf(-0.18f, 1.02f, 1.5f, -0.12f, -0.5f, -0.12f, 1.18f, 1.02f), 3.4f, -0.3f, 0.3f, 0.15f, 0.62f),
            SilkDrape("Billow", floatArrayOf(-0.2f, 0.86f, 0.3f, 0.3f, 0.7f, 0.74f, 1.2f, 0.1f), 1.3f, -0.5f, 0.62f, 0.3f, 1.35f),
            SilkDrape("Rope", floatArrayOf(-0.34f, 0.12f, 0.34f, 0.74f, 0.66f, 0.2f, 1.34f, 0.9f), 9f, 0f, 0.25f, 0.2f, 0.85f),
            SilkDrape("Arch", floatArrayOf(0f, 1.45f, 0.02f, -0.5f, 0.98f, -0.5f, 1f, 1.45f), 4.2f, -0.2f, 0.5f, 0.1f, 0.72f),
            SilkDrape("Wave", floatArrayOf(-0.34f, 0.26f, 0.36f, 1.5f, 0.64f, -0.55f, 1.34f, 0.72f), 2f, -0.34f, 0.55f, 0.25f, 0.8f),
        )
    }
}
