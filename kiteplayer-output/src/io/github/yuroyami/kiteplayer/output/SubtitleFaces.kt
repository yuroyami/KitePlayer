package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.subtitle.SubtitleFont

/** What a font file says of itself: the families it answers to, and whether it is a bold or italic one. */
internal class FontFace(val families: Set<String>, val bold: Boolean, val italic: Boolean)

/**
 * The application's own fonts by family (#1382), each made into the platform's [T] by the caller.
 * Families match without regard to case, as every platform matches them.
 */
internal class SubtitleFaces<T : Any>(fonts: List<SubtitleFont>, make: (SubtitleFont, FontFace) -> T?) {

    class Entry<T>(val face: FontFace, val font: T)

    private val entries: List<Entry<T>> = fonts.mapNotNull { font ->
        val face = readFontFace(font.data) ?: return@mapNotNull null
        make(font, face)?.let { Entry(face, it) }
    }

    /** The font of [family] that comes closest to the style asked for, or null when none has the name. */
    fun find(family: String?, bold: Boolean, italic: Boolean): Entry<T>? {
        if (family == null || entries.isEmpty()) return null
        return entries.filter { entry -> entry.face.families.any { it.equals(family.trim(), ignoreCase = true) } }
            .minByOrNull { (if (it.face.bold != bold) 2 else 0) + (if (it.face.italic != italic) 1 else 0) }
    }
}

/**
 * Reads the `name` and `head` tables of a TrueType or OpenType file, or of the first font of a
 * collection. Null for a file that names no family, a compressed web font included.
 */
internal fun readFontFace(data: ByteArray): FontFace? {
    fun u8(at: Int): Int = if (at in data.indices) data[at].toInt() and 0xFF else 0
    fun u16(at: Int): Int = (u8(at) shl 8) or u8(at + 1)
    fun u32(at: Int): Int = (u16(at) shl 16) or u16(at + 2)

    val start = if (u32(0) == TAG_TTCF) u32(12) else 0
    if (start < 0 || start > data.size) return null
    var name = -1
    var head = -1
    for (index in 0 until u16(start + 4)) {
        val record = start + 12 + index * 16
        if (record + 16 > data.size) break
        when (u32(record)) {
            TAG_NAME -> name = u32(record + 8)
            TAG_HEAD -> head = u32(record + 8)
        }
    }
    if (name < 0 || name > data.size) return null

    val families = LinkedHashSet<String>()
    val strings = name + u16(name + 4)
    for (index in 0 until u16(name + 2)) {
        val record = name + 6 + index * 12
        if (record + 12 > data.size) break
        // 1 is the family of four styles, 16 the family of all of them.
        val id = u16(record + 6)
        if (id != 1 && id != 16) continue
        val length = u16(record + 8)
        val at = strings + u16(record + 10)
        if (at + length > data.size) continue
        val platform = u16(record)
        val text = when {
            platform == 0 || platform == 3 -> CharArray(length / 2) { u16(at + it * 2).toChar() }
            platform == 1 && u16(record + 2) == 0 -> CharArray(length) { u8(at + it).toChar() }
            else -> continue
        }.concatToString().trim()
        if (text.isNotEmpty()) families += text
    }
    if (families.isEmpty()) return null
    val macStyle = if (head in 0..data.size) u16(head + 44) else 0
    return FontFace(families, bold = macStyle and 1 != 0, italic = macStyle and 2 != 0)
}

private const val TAG_TTCF = 0x74746366
private const val TAG_NAME = 0x6E616D65
private const val TAG_HEAD = 0x68656164
