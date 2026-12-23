@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals

/** The page's own loop gives the bytes of [StandardGamut] (#1404). */
class StandardGamutWebTest {

    @Test
    fun theLoopMatchesTheKotlinLaw() {
        val colours = ByteArray(8 * 8 * 8 * 4) { at ->
            val colour = at / 4
            when (at % 4) {
                0 -> (colour / 64 * 36).toByte()
                1 -> (colour / 8 % 8 * 36).toByte()
                2 -> (colour % 8 * 36).toByte()
                else -> 77
            }
        }
        val page = newBytes(colours.size)
        for (at in colours.indices) setByte(page, at, colours[at].toInt() and 0xFF)
        wideToStandard(makeGamutTables(), page, colours.size)
        StandardGamut.mapInPlace(colours)
        for (at in colours.indices) assertEquals(colours[at].toInt() and 0xFF, byteAt(page, at), "byte $at")
    }
}

@JsFun("(n) => new Uint8ClampedArray(n)")
private external fun newBytes(size: Int): JsAny

@JsFun("(a, i, v) => { a[i] = v; }")
private external fun setByte(array: JsAny, index: Int, value: Int)

@JsFun("(a, i) => a[i]")
private external fun byteAt(array: JsAny, index: Int): Int
