package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.atomicArrayOfNulls
import kotlin.math.roundToInt

/**
 * What each code of each plane adds to red, green and blue, for one matrix and range.
 *
 * The numbers are fixed point, with [FRACTION_BITS] bits after the point. For BT.709 and BT.2020 all
 * 16 million codes give the byte that the same sum in doubles gives. The other matrices reach a sum
 * within a millionth of the half between two bytes for about one code in 100,000, and may round it
 * the other way. `YuvExhaustiveTest` checks both. The luma entries hold the half that rounds the sum.
 *
 * With [forLaw] a code has ten bits, and the sum is cut to the finer code of a [DisplayLaw] and not to
 * a byte. A 10-bit PQ sample cut to 8 bits before the curve loses three steps in four, which the EETF
 * stretches into visible bands in a slow gradient (#731).
 *
 * Chroma has its own scale. Studio-range luma spans 16 to 235, which is 219 levels, but studio-range
 * chroma spans 16 to 240, which is 224. Scaling both by the luma factor leaves every colour about 14
 * percent undersaturated, which nothing shows but a comparison against a reference.
 */
internal class YuvTables private constructor(private val colorSpace: ColorSpaceInfo, val forLaw: Boolean) {
    private val c = PackedCoefficients.of(colorSpace)

    /** The bits that a code of these tables has below one step of the 0 to 255 scale. */
    private val codeBits = if (forLaw) 2 else 0

    /** The bits that the sum drops: down to a byte, or to the code of a law. */
    private val dropped = if (forLaw) FRACTION_BITS - DisplayLaw.FINE_BITS else FRACTION_BITS
    val lumaRed = lumaTable(c.rY)
    /** The same array as [lumaRed] for every matrix but Identity, whose luma plane is only green. */
    val lumaGreen = if (c.gY == c.rY) lumaRed else lumaTable(c.gY)
    val lumaBlue = if (c.bY == c.rY) lumaRed else lumaTable(c.bY)
    val redFromB = chromaTable(c.rCb)
    val redFromR = chromaTable(c.rCr)
    val greenFromB = chromaTable(c.gCb)
    val greenFromR = chromaTable(c.gCr)
    val blueFromB = chromaTable(c.bCb)
    val blueFromR = chromaTable(c.bCr)

    private fun lumaTable(weight: Double) = IntArray(256 shl codeBits) { code ->
        fixed((onScale(code) - c.lumaOffset) * c.lumaScale * weight) + (1 shl dropped - 1)
    }

    private fun chromaTable(weight: Double) = IntArray(256 shl codeBits) { code ->
        fixed((onScale(code) - c.chromaZero) * c.chromaScale * weight)
    }

    /** [code] on the 0 to 255 scale. */
    private fun onScale(code: Int): Double = code / (1 shl codeBits).toDouble()

    /** Rows that no slice is using, so a picture after the first allocates none. */
    private val spare = atomicArrayOfNulls<YuvRow>(SPARE_ROWS)

    /** Runs [body] with a row of its own to fill. */
    inline fun withRow(width: Int, subsampleX: Int, body: (YuvRow) -> Unit) {
        val row = takeRow(width, subsampleX)
        body(row)
        giveRow(row)
    }

    fun takeRow(width: Int, subsampleX: Int): YuvRow {
        for (index in 0 until SPARE_ROWS) {
            val row = spare[index].getAndSet(null) ?: continue
            // One of another size is dropped, and one of this size takes its place later.
            if (row.width == width && row.subsampleX == subsampleX) return row
        }
        return YuvRow(this, width, subsampleX)
    }

    fun giveRow(row: YuvRow) {
        for (index in 0 until SPARE_ROWS) if (spare[index].compareAndSet(null, row)) return
    }

    private fun fixed(value: Double): Int = (value * (1 shl FRACTION_BITS)).roundToInt()

    internal companion object {
        /** The largest sum here is under 600, so it needs 10 bits before the point and one for the sign. */
        const val FRACTION_BITS: Int = 20

        /** The most slices a picture is cut into. */
        private const val SPARE_ROWS = 4

        private val last = atomic<YuvTables?>(null)

        /** The tables for [colorSpace], kept while it stays the same, as it does for a whole stream. */
        fun of(colorSpace: ColorSpaceInfo, forLaw: Boolean): YuvTables =
            last.value?.takeIf { it.colorSpace == colorSpace && it.forLaw == forLaw }
                ?: YuvTables(colorSpace, forLaw).also { last.value = it }
    }
}

/**
 * Turns one row of codes at a time into RGBA. One slice of a picture owns one of these.
 *
 * Each step is a plain loop over whole arrays that all start at zero, because that is the shape that
 * the JVM's compiler and LLVM turn into vector instructions. One loop that reads the codes, sums and
 * stores four bytes for each pixel stays scalar on the JVM, and took six times as long.
 *
 * ### Chroma
 *
 * The nearest chroma sample to luma column `x` is `x / 2`, whatever siting the stream declares. With
 * left-sited chroma, which is what MPEG-2 and H.264 use, chroma sample `j` sits on luma column `2j`.
 * With centre-sited chroma, which JPEG uses, it sits at `2j + 0.5`. There the distances are 0.5 for
 * both columns of the pair and 1.5 for the next sample along, and at `2j` the two candidates tie at a
 * distance of one, so the same sample is a nearest one.
 *
 * Siting sets the phase of an interpolating upsampler, which is a tier 1 improvement. It cannot change
 * which single sample a nearest neighbour picks. FFmpeg's own `format=rgba` with
 * `-sws_flags neighbor` gives the same bytes for a left-sited and a centre-sited copy of one clip, and
 * a nearest-filtered GPU texture, which this converter exists to be comparable with, reads chroma
 * texel `x / 2` whatever the metadata says.
 */
internal class YuvRow(private val tables: YuvTables, val width: Int, val subsampleX: Int) {
    init {
        require(subsampleX in 0..1) { "chroma is as wide as luma or half as wide, not 1/${1 shl subsampleX}" }
    }

    private val lumaRed = IntArray(width)
    private val lumaGreen = if (tables.lumaGreen === tables.lumaRed) lumaRed else IntArray(width)
    private val lumaBlue = if (tables.lumaBlue === tables.lumaRed) lumaRed else IntArray(width)
    private val chromaWidth = (width + (1 shl subsampleX) - 1) shr subsampleX
    // Whole chroma samples, so an odd width leaves one column that nothing reads.
    private val red = IntArray(chromaWidth shl subsampleX)
    private val green = IntArray(red.size)
    private val blue = IntArray(red.size)
    private val pixels = IntArray(width)

    // The codes a law reads. Without one the sums go straight into bytes.
    private val lawRow = if (tables.forLaw) LawRow(width) else null

    /** The luma codes of the row, each 0..255, or 0..1023 for a law. */
    inline fun luma(code: (column: Int) -> Int) {
        look(tables.lumaRed, lumaRed, code)
        if (lumaGreen !== lumaRed) look(tables.lumaGreen, lumaGreen, code)
        if (lumaBlue !== lumaRed) look(tables.lumaBlue, lumaBlue, code)
    }

    inline fun look(table: IntArray, into: IntArray, code: (column: Int) -> Int) {
        for (column in 0 until width) into[column] = table[code(column)]
    }

    /** The two chroma codes of each chroma sample. They stay for every row until the next call. */
    inline fun chroma(codeB: (sample: Int) -> Int, codeR: (sample: Int) -> Int) {
        // Nearest neighbour whatever the siting says, as the documentation of [YuvRow] explains. The
        // two cases are two loops, because a shift that the compilers cannot see costs a bounds check on
        // every store.
        if (subsampleX == 0) {
            eachChroma(codeB, codeR) { sample, addRed, addGreen, addBlue ->
                red[sample] = addRed
                green[sample] = addGreen
                blue[sample] = addBlue
            }
        } else {
            eachChroma(codeB, codeR) { sample, addRed, addGreen, addBlue ->
                red[sample * 2] = addRed
                red[sample * 2 + 1] = addRed
                green[sample * 2] = addGreen
                green[sample * 2 + 1] = addGreen
                blue[sample * 2] = addBlue
                blue[sample * 2 + 1] = addBlue
            }
        }
    }

    inline fun eachChroma(
        codeB: (sample: Int) -> Int,
        codeR: (sample: Int) -> Int,
        put: (sample: Int, addRed: Int, addGreen: Int, addBlue: Int) -> Unit,
    ) {
        val redFromB = tables.redFromB
        val redFromR = tables.redFromR
        val greenFromB = tables.greenFromB
        val greenFromR = tables.greenFromR
        val blueFromB = tables.blueFromB
        val blueFromR = tables.blueFromR
        for (sample in 0 until chromaWidth) {
            val b = codeB(sample)
            val r = codeR(sample)
            put(sample, redFromB[b] + redFromR[r], greenFromB[b] + greenFromR[r], blueFromB[b] + blueFromR[r])
        }
    }

    /** Sums the row and writes it as RGBA bytes from [at] on, through [law] when these tables are for one. */
    fun write(out: ByteArray, at: Int, law: DisplayLaw?) {
        if (lawRow != null) {
            sumForLaw(lumaRed, red, lawRow.red, width)
            sumForLaw(lumaGreen, green, lawRow.green, width)
            sumForLaw(lumaBlue, blue, lawRow.blue, width)
            checkNotNull(law) { "rows made for a law need one" }.mapRow(lawRow, pixels, width)
        } else {
            sum(lumaRed, lumaGreen, lumaBlue, red, green, blue, pixels, width)
        }
        writePixels(pixels, width, out, at)
    }

    private fun sum(
        lumaRed: IntArray, lumaGreen: IntArray, lumaBlue: IntArray,
        red: IntArray, green: IntArray, blue: IntArray, into: IntArray, count: Int,
    ) {
        for (column in 0 until count) {
            into[column] = byteOf(lumaRed[column] + red[column]) or
                (byteOf(lumaGreen[column] + green[column]) shl 8) or
                (byteOf(lumaBlue[column] + blue[column]) shl 16) or
                OPAQUE
        }
    }

    private fun sumForLaw(luma: IntArray, chroma: IntArray, into: IntArray, count: Int) {
        for (column in 0 until count) {
            val fine = (luma[column] + chroma[column]) shr (YuvTables.FRACTION_BITS - DisplayLaw.FINE_BITS)
            into[column] = minOf(maxOf(fine, 0), DisplayLaw.STEPS)
        }
    }

    // minOf and maxOf, and not coerceIn: they are vector instructions, and its branches are not.
    @Suppress("NOTHING_TO_INLINE")
    private inline fun byteOf(fixed: Int): Int = minOf(maxOf(fixed shr YuvTables.FRACTION_BITS, 0), 255)

    private companion object {
        const val OPAQUE = 0xFF shl 24
    }
}

/**
 * Cuts a 16-bit word to the code that [tables] take. [toByte] is how far down its top eight bits are.
 *
 * Scaling ten bits to eight keeps the most significant eight of the ten and drops the rest. Keeping
 * the low eight instead throws away each sample's magnitude and produces an image that is dark and
 * noisy, which looks like a decode failure rather than a conversion bug. A display law takes all ten.
 */
internal class WordCut(toByte: Int, tables: YuvTables) {
    val drop: Int = if (tables.forLaw) toByte - 2 else toByte
    val most: Int = if (tables.forLaw) 1023 else 255

    /** Stray bits above the ten of a low-aligned sample read as the largest code. */
    @Suppress("NOTHING_TO_INLINE")
    inline fun of(low: Int, high: Int): Int = minOf(((high shl 8) or low) shr drop, most)
}

/** Writes [count] pixels from [at] on, four bytes each, with the lowest byte of the number first. */
internal expect fun writePixels(pixels: IntArray, count: Int, out: ByteArray, at: Int)
