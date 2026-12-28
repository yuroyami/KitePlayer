package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.EqualizerFilter
import io.github.yuroyami.kiteplayer.EqualizerFilterKind
import io.github.yuroyami.kiteplayer.EqualizerSettings
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Reads the text form that headphone profiles are published in (#1672): lines such as `Preamp: -6.3 dB`,
 * `Filter 1: ON PK Fc 125 Hz Gain -2.7 dB Q 0.55` and `GraphicEQ: 20 -0.2; 21 -0.2; ...`, as Equalizer APO,
 * AutoEq and Room EQ Wizard write them.
 *
 * A line of notes is skipped. A line that would change the sound in a way this equaliser has no filter for is
 * refused by name, because a profile with a part missing sounds wrong without a word.
 */
internal object EqualizerProfile {

    fun parse(text: String): EqualizerSettings {
        var preamp = 0f
        var found = false
        val filters = ArrayList<EqualizerFilter>()
        for (raw in text.removePrefix("\uFEFF").lineSequence()) {
            val line = raw.replace('\u00A0', ' ').trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val command = line.substringBefore(':', "").trim()
            val rest = line.substringAfter(':').trim()
            when {
                command.equals("Preamp", ignoreCase = true) -> {
                    preamp += numberOf(LEADING.find(rest)?.value) ?: refuse(line)
                    found = true
                }
                command.startsWith("Filter", ignoreCase = true) -> {
                    filterOf(rest, line)?.let { filters += it }
                    found = true
                }
                command.equals("GraphicEQ", ignoreCase = true) -> {
                    val curve = graphic(pointsOf(rest, line))
                    preamp += curve.preampDb
                    filters += curve.filters
                    found = true
                }
                command.equals("Channel", ignoreCase = true) -> if (!rest.equals("all", ignoreCase = true)) refuse(line)
                NOT_HERE.any { command.equals(it, ignoreCase = true) } -> refuse(line)
            }
        }
        require(found) { "no line of an equaliser profile was found" }
        return EqualizerSettings(preampDb = preamp, filters = filters)
    }

    private fun refuse(line: String): Nothing = throw IllegalArgumentException("cannot use this line of an equaliser profile: ${line.take(120)}")

    private fun filterOf(rest: String, line: String): EqualizerFilter? {
        val words = rest.split(' ', '\t').filter { it.isNotEmpty() }
        if (!words.firstOrNull().equals("ON", ignoreCase = true)) return null
        val type = words.getOrNull(1)?.uppercase() ?: refuse(line)
        if (type == "NONE") return null
        val kind = KINDS[type] ?: refuse(line)
        val shelf = kind == EqualizerFilterKind.LowShelf || kind == EqualizerFilterKind.HighShelf
        val cut = kind == EqualizerFilterKind.LowCut || kind == EqualizerFilterKind.HighCut
        var frequency = numberOf(FREQUENCY.find(rest)?.groupValues?.get(1), thousands = true) ?: refuse(line)
        val gain = if (cut) 0f else numberOf(GAIN.find(rest)?.groupValues?.get(1)) ?: refuse(line)
        var q = numberOf(Q.find(rest)?.groupValues?.get(1))
        if (!shelf) {
            numberOf(OCTAVES.find(rest)?.groupValues?.get(1))?.let { q = (1 / (2 * sinh(ln(2.0) / 2 * it))).toFloat() }
        } else {
            // A shelf is written with a q, with a slope where 12 dB is the steepest, or with neither. How the two relate
            // follows from the gain. Only the types that end in C name the middle of the shelf, the others its edge.
            val a = 10.0.pow(gain / 40.0)
            val both = a + 1 / a
            val slope = numberOf(SLOPE.find(rest.substringAfter(words[1]).trim())?.groupValues?.get(1))
            val steepness = when {
                slope != null -> slope / 12.0
                q != null -> 1 / ((1 / (q!!.toDouble() * q!!) - 2) / both + 1)
                else -> PLAIN_SLOPE
            }
            if (!(steepness > 0)) refuse(line)
            if (q == null || slope != null) q = (1 / sqrt((both * (1 / steepness - 1) + 2).coerceAtLeast(1e-4))).toFloat()
            if (!type.endsWith("C") && (slope != null || Q.find(rest) != null)) {
                val apart = 10.0.pow(abs(gain) / 80 / steepness).toFloat()
                frequency = if (kind == EqualizerFilterKind.LowShelf) frequency * apart else frequency / apart
            }
        }
        if (kind == EqualizerFilterKind.Peak && q == null) refuse(line)
        return try {
            EqualizerFilter(kind, frequency, gain, q ?: EqualizerFilter.DEFAULT_Q)
        } catch (_: IllegalArgumentException) {
            refuse(line)
        }
    }

    private fun pointsOf(rest: String, line: String): Map<Float, Float> = rest.split(';').filter { it.isNotBlank() }.associate { point ->
        val parts = point.trim().split(' ', '\t').filter { it.isNotEmpty() }
        if (parts.size != 2) refuse(line)
        (numberOf(parts[0], thousands = true) ?: refuse(line)) to (numberOf(parts[1]) ?: refuse(line))
    }

    /**
     * A curve through [points], gains in decibels by frequency, as filters a third of an octave apart. Between two points
     * the curve is a straight line over the octaves, and outside of them it goes on level. What the whole curve has in
     * common becomes the preamp. The filters overlap, so their gains are worked out together, as those of the ten bands are.
     */
    fun graphic(points: Map<Float, Float>): EqualizerSettings {
        require(points.isNotEmpty()) { "a curve needs at least one point" }
        require(points.all { it.key.isFinite() && it.key > 0f && it.value.isFinite() && abs(it.value) <= EqualizerFilter.MOST_DB }) {
            "every point of a curve needs a frequency above 0 and a gain within ${EqualizerFilter.MOST_DB} dB either way"
        }
        val sorted = points.entries.sortedBy { it.key }
        val wanted = DoubleArray(CENTRES.size) { at ->
            val hertz = CENTRES[at]
            val next = sorted.indexOfFirst { it.key >= hertz }
            when (next) {
                -1 -> sorted.last().value.toDouble()
                0 -> sorted.first().value.toDouble()
                else -> {
                    val (lowHz, low) = sorted[next - 1]
                    val (highHz, high) = sorted[next]
                    low + (high - low) * ln(hertz / lowHz) / ln(highHz.toDouble() / lowHz)
                }
            }
        }
        val level = wanted.average()
        val gains = DoubleArray(CENTRES.size)
        for (pass in 0 until PASSES) {
            val left = DoubleArray(CENTRES.size) { at -> wanted[at] - level - CENTRES.indices.sumOf { responseDb(it, gains[it], at) } }
            if (left.all { abs(it) < CLOSE_DB }) break
            for (row in gains.indices) {
                val most = EqualizerFilter.MOST_DB.toDouble()
                gains[row] = (gains[row] + left.indices.sumOf { INVERSE[row][it] * left[it] }).coerceIn(-most, most)
            }
        }
        return EqualizerSettings(
            preampDb = level.toFloat(),
            filters = CENTRES.indices.mapNotNull { at ->
                gains[at].takeIf { abs(it) >= CLOSE_DB }?.let { EqualizerFilter(EqualizerFilterKind.Peak, CENTRES[at].toFloat(), it.toFloat(), GRAPHIC_Q.toFloat()) }
            },
        )
    }

    private fun responseDb(filter: Int, gainDb: Double, at: Int): Double = peakDb(CENTRES[filter], GRAPHIC_Q, gainDb, CENTRES[at], USUAL_RATE)

    /** A number as a profile writes it. Some write a comma for the point, and Room EQ Wizard one between thousands. */
    private fun numberOf(text: String?, thousands: Boolean = false): Float? {
        val plain = text ?: return null
        val comma = plain.indexOf(',')
        val parts = plain.split(',')
        val grouped = thousands && comma > 0 && parts.drop(1).all { it.substringBefore('.').length == 3 }
        return (if (grouped) plain.replace(",", "") else plain.replace(',', '.')).toFloatOrNull()?.takeIf { it.isFinite() }
    }

    private const val PLAIN_SLOPE = 0.9
    private const val PASSES = 20
    private const val CLOSE_DB = 0.01
    private const val USUAL_RATE = 48_000

    /** Thirds of an octave around 1 kHz, from 20 Hz to 20 kHz. */
    private val CENTRES = DoubleArray(31) { 1_000 * 2.0.pow((it - 17) / 3.0) }

    /**
     * Wide enough that the curve stays smooth between two of the filters. At the q of a third of an octave, 4.3, a curve
     * of 4 dB missed by 1.7 dB there, and at this one by 0.2 dB.
     */
    private const val GRAPHIC_Q = 1.7

    private val INVERSE: Array<DoubleArray> by lazy {
        inverseOf(Array(CENTRES.size) { at -> DoubleArray(CENTRES.size) { responseDb(it, 6.0, at) / 6.0 } })
    }

    private const val NUMBER = "([-+]?[0-9.,]+(?:[eE][-+]?[0-9]+)?)"
    private val LEADING = Regex("^$NUMBER")
    private val FREQUENCY = Regex("\\bFc\\s*$NUMBER", RegexOption.IGNORE_CASE)
    private val GAIN = Regex("\\bGain\\s*$NUMBER", RegexOption.IGNORE_CASE)
    private val Q = Regex("\\bQ\\s*$NUMBER", RegexOption.IGNORE_CASE)
    private val OCTAVES = Regex("\\bBW\\s+Oct\\s*$NUMBER", RegexOption.IGNORE_CASE)
    private val SLOPE = Regex("^$NUMBER\\s*dB", RegexOption.IGNORE_CASE)

    private val KINDS = mapOf(
        "PK" to EqualizerFilterKind.Peak,
        "PEQ" to EqualizerFilterKind.Peak,
        "MODAL" to EqualizerFilterKind.Peak,
        "LS" to EqualizerFilterKind.LowShelf,
        "LSC" to EqualizerFilterKind.LowShelf,
        "LSQ" to EqualizerFilterKind.LowShelf,
        "HS" to EqualizerFilterKind.HighShelf,
        "HSC" to EqualizerFilterKind.HighShelf,
        "HSQ" to EqualizerFilterKind.HighShelf,
        "HP" to EqualizerFilterKind.LowCut,
        "HPQ" to EqualizerFilterKind.LowCut,
        "LP" to EqualizerFilterKind.HighCut,
        "LPQ" to EqualizerFilterKind.HighCut,
    )

    /** Commands of Equalizer APO that change the sound and have no counterpart here. */
    private val NOT_HERE = setOf("Copy", "Delay", "Convolution", "Include", "Device", "Stage", "If", "ElseIf", "Else", "Eval", "LoudnessCorrection", "VSTPlugin")
}

/** The gain in decibels that a cookbook peak at [centre], of [q] and [gainDb], has at [hertz] in sound of [sampleRate]. */
internal fun peakDb(centre: Double, q: Double, gainDb: Double, hertz: Double, sampleRate: Int): Double {
    val a = 10.0.pow(gainDb / 40.0)
    // The frequency as the analogue filter behind the cookbook's sees it, in units of its centre.
    val w = tan(PI * hertz / sampleRate) / tan(PI * centre / sampleRate)
    val off = (1.0 - w * w).pow(2)
    return 10.0 * log10((off + (a * w / q).pow(2)) / (off + (w / (a * q)).pow(2)))
}

/** The inverse of [matrix], by elimination. The largest share of every band is at its own centre. */
internal fun inverseOf(matrix: Array<DoubleArray>): Array<DoubleArray> {
    val size = matrix.size
    val rows = Array(size) { row -> DoubleArray(2 * size) { if (it < size) matrix[row][it] else if (it - size == row) 1.0 else 0.0 } }
    for (pivot in 0 until size) {
        val scale = rows[pivot][pivot]
        for (at in rows[pivot].indices) rows[pivot][at] /= scale
        for (row in 0 until size) {
            if (row == pivot) continue
            val factor = rows[row][pivot]
            for (at in rows[row].indices) rows[row][at] -= factor * rows[pivot][at]
        }
    }
    return Array(size) { rows[it].copyOfRange(size, 2 * size) }
}
