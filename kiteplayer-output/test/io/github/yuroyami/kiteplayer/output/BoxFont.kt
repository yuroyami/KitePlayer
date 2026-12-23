package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.subtitle.SubtitleFont

/**
 * A small TrueType font whose letter A is a filled square, one em wide, from the baseline up. No
 * other font draws an A like it, so a test can tell that the application's font was used (#1382).
 */
internal fun boxFont(family: String, bold: Boolean = false): SubtitleFont {
    val em = 1000
    val glyph = bytes {
        u16(1); u16(0); u16(0); u16(em); u16(em) // one contour and its bounds
        u16(3); u16(0) // the last point, and no instructions
        repeat(4) { u8(0x01) } // on the curve, with long coordinates
        u16(0); u16(0); u16(em); u16(0)
        u16(0); u16(em); u16(0); u16(-em)
    }
    val names = listOf(1 to family, 2 to if (bold) "Bold" else "Regular", 3 to "$family test", 4 to family, 6 to family.replace(" ", ""))
    val tables = linkedMapOf(
        "OS/2" to bytes {
            u16(4); u16(em); u16(if (bold) 700 else 400); u16(5); u16(0)
            repeat(10) { u16(100) } // the sizes and places of subscripts and the strike line
            u16(0); repeat(10) { u8(0) }
            u32(1); u32(0); u32(0); u32(0)
            repeat(4) { u8('K'.code) }
            u16(if (bold) 0x20 else 0x40); u16(32); u16(65)
            u16(em); u16(0); u16(0); u16(em); u16(200)
            u32(1); u32(0)
            u16(em); u16(em); u16(0); u16(32); u16(1)
        },
        "cmap" to bytes {
            u16(0); u16(1); u16(3); u16(1); u32(12)
            u16(4); u16(40); u16(0); u16(6); u16(4); u16(1); u16(2)
            u16(32); u16(65); u16(0xFFFF); u16(0)
            u16(32); u16(65); u16(0xFFFF)
            u16(1 - 32); u16(2 - 65); u16(1)
            u16(0); u16(0); u16(0)
        },
        "glyf" to glyph,
        "head" to bytes {
            u32(0x10000); u32(0x10000); u32(0); u32(0x5F0F3CF5); u16(0x0003); u16(em)
            repeat(4) { u32(0) }
            u16(0); u16(0); u16(em); u16(em)
            u16(if (bold) 1 else 0); u16(8); u16(2); u16(1); u16(0)
        },
        "hhea" to bytes {
            u32(0x10000); u16(em); u16(-200); u16(0); u16(em); u16(0); u16(0); u16(em); u16(1)
            repeat(7) { u16(0) }
            u16(3)
        },
        "hmtx" to bytes { repeat(3) { u16(em); u16(0) } },
        // The missing glyph and the space are empty, and A is the third.
        "loca" to bytes { u32(0); u32(0); u32(0); u32(glyph.size) },
        "maxp" to bytes {
            u32(0x10000); u16(3); u16(4); u16(1); u16(0); u16(0); u16(1)
            repeat(8) { u16(0) }
        },
        "name" to bytes {
            u16(0); u16(names.size); u16(6 + names.size * 12)
            var at = 0
            for ((id, text) in names) {
                u16(3); u16(1); u16(0x409); u16(id); u16(text.length * 2); u16(at)
                at += text.length * 2
            }
            for ((_, text) in names) for (letter in text) u16(letter.code)
        },
        "post" to bytes { u32(0x30000); u32(0); u16(-100); u16(50); repeat(5) { u32(0) } },
    )
    fun sum(data: ByteArray): Int {
        var total = 0
        for (at in data.indices step 4) {
            var word = 0
            for (i in 0..3) word = (word shl 8) or (data.getOrElse(at + i) { 0 }.toInt() and 0xFF)
            total += word
        }
        return total
    }
    val file = bytes {
        u32(0x10000); u16(tables.size); u16(128); u16(3); u16(tables.size * 16 - 128)
        var at = 12 + tables.size * 16
        for ((tag, data) in tables) {
            for (letter in tag) u8(letter.code)
            u32(sum(data)); u32(at); u32(data.size)
            at += (data.size + 3) / 4 * 4
        }
        for (data in tables.values) {
            data.forEach { u8(it.toInt()) }
            repeat((4 - data.size % 4) % 4) { u8(0) }
        }
    }
    // The file's own sum, eight bytes into the head table.
    val head = 12 + tables.size * 16 +
        tables.entries.takeWhile { it.key != "head" }.sumOf { (it.value.size + 3) / 4 * 4 }
    val adjustment = 0xB1B0AFBA.toInt() - sum(file)
    for (i in 0..3) file[head + 8 + i] = (adjustment shr (24 - 8 * i)).toByte()
    return SubtitleFont("$family.ttf", file)
}

private class FontWriter {
    val out = ArrayList<Byte>()
    fun u8(value: Int) { out += value.toByte() }
    fun u16(value: Int) { u8(value shr 8); u8(value) }
    fun u32(value: Int) { u16(value shr 16); u16(value) }
}

private fun bytes(write: FontWriter.() -> Unit): ByteArray = FontWriter().apply(write).out.toByteArray()

/** The share of the pixels between the outermost ink of [pixels] that is solid. 1 for a filled box. */
internal fun solidShare(pixels: ByteArray, width: Int): Float {
    val height = pixels.size / 4 / width
    fun solid(x: Int, y: Int) = (pixels[(y * width + x) * 4 + 3].toInt() and 0xFF) > 128
    val columns = (0 until width).filter { x -> (0 until height).any { solid(x, it) } }
    val rows = (0 until height).filter { y -> (0 until width).any { solid(it, y) } }
    if (columns.isEmpty()) return 0f
    var count = 0
    for (y in rows.first()..rows.last()) for (x in columns.first()..columns.last()) if (solid(x, y)) count++
    return count.toFloat() / ((rows.last() - rows.first() + 1) * (columns.last() - columns.first() + 1))
}
