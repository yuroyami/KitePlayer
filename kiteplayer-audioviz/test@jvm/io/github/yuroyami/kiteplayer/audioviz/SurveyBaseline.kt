package io.github.yuroyami.kiteplayer.audioviz

import java.io.File

/**
 * The committed readings of the picture survey, `audioviz-survey-baseline.txt` at the top of the
 * repository, and the verdict each rendering suite gives against them (#1014).
 *
 * The density, change, screen motion and recipe suites measure what no part of the standard puts a
 * number on, so they hold each drawing to its own reading instead of to one floor for all: a
 * drawing may get better and may not get worse. The fixed aims those suites print are survey-only
 * aims. They mark a drawing in the table and fail nothing.
 *
 * The file holds three kinds of line, one per line:
 *
 *     floor <suite> <measure> <value> <drawing>
 *     anchorless <drawing>: <why it draws no mover>
 *     known <check> #<issue> <drawing>: <what fails>
 *
 * Floors are never typed by hand. Each suite writes the readings it printed into
 * `build/reports/audioviz-survey/<suite>.txt`, and `./scripts/audioviz-tests.sh baseline` gathers
 * them into the file, keeping the anchorless and known lines as they were.
 *
 * An `anchorless` line is the only thing that lets a drawing with no anchors skip travel and
 * crossing. A `known` line names a check that fails for a drawing because of a fault in the
 * drawing that an open issue holds: the check reports it and passes, and fails again once the
 * drawing passes, so the line goes in the same commit as the fix.
 */
internal object SurveyBaseline {

    const val FILE_NAME = "audioviz-survey-baseline.txt"

    /**
     * How far a reading may fall below its floor and still pass. The tables print two decimals,
     * truncated, so one step of the last printed digit is rounding, not a drawing getting worse.
     */
    const val SLACK = 0.015f

    class Known(val issue: Int, val what: String)

    class Parsed(
        val floors: Map<Triple<String, String, String>, Float>,
        val anchorless: Map<String, String>,
        val known: Map<Pair<String, String>, Known>,
    )

    val file: File? by lazy {
        var directory: File? = File("").absoluteFile
        while (directory != null) {
            val candidate = File(directory, FILE_NAME)
            if (candidate.isFile) return@lazy candidate
            directory = directory.parentFile
        }
        null
    }

    val parsed: Parsed by lazy { parse(checkNotNull(file) { "$FILE_NAME was not found above ${File("").absolutePath}" }.readText()) }

    fun parse(text: String): Parsed {
        val floors = LinkedHashMap<Triple<String, String, String>, Float>()
        val anchorless = LinkedHashMap<String, String>()
        val known = LinkedHashMap<Pair<String, String>, Known>()
        text.lineSequence().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            fun bad(why: String): Nothing = error("$FILE_NAME line ${index + 1}: $why: $raw")
            val words = line.split(Regex("\\s+"))
            when (words[0]) {
                "floor" -> {
                    if (words.size < 5) bad("a floor needs a suite, a measure, a value and a drawing")
                    val value = words[3].toFloatOrNull() ?: bad("the value is not a number")
                    val drawing = words.drop(4).joinToString(" ")
                    if (floors.put(Triple(words[1], words[2], drawing), value) != null) bad("a second floor for the same reading")
                }
                "anchorless" -> {
                    val rest = line.removePrefix("anchorless").trim()
                    val drawing = rest.substringBefore(':').trim()
                    val reason = rest.substringAfter(':', "").trim()
                    if (drawing.isEmpty() || reason.isEmpty()) bad("an anchorless line needs a drawing and a reason after a colon")
                    anchorless[drawing] = reason
                }
                "known" -> {
                    if (words.size < 4) bad("a known line needs a check, an issue and a drawing")
                    val issue = words[2].removePrefix("#").toIntOrNull()
                    if (!words[2].startsWith("#") || issue == null) bad("the issue must be written as #<number>")
                    val rest = line.substringAfter(words[2]).trim()
                    val drawing = rest.substringBefore(':').trim()
                    val what = rest.substringAfter(':', "").trim()
                    if (drawing.isEmpty() || what.isEmpty()) bad("a known line needs a drawing and what fails after a colon")
                    known[words[1] to drawing] = Known(issue, what)
                }
                else -> bad("unknown kind of line")
            }
        }
        return Parsed(floors, anchorless, known)
    }

    /** True when [drawing] is marked as drawing no mover. */
    fun anchorless(drawing: String): Boolean = drawing in parsed.anchorless

    /** The known fault of [check] for [drawing], if the baseline records one. */
    fun known(check: String, drawing: String): Known? = parsed.known[check to drawing]

    /** The drawings this run measures: every one, unless AUDIOVIZ_SURVEY names some. */
    val wholeCatalogue: Boolean
        get() = System.getenv("AUDIOVIZ_SURVEY")?.split(',')?.none { it.isNotBlank() } ?: true

    /**
     * Applies the known faults of [check] to [failures], given as drawing to message. A listed fault
     * is reported and passes. A listed drawing that measured and passed fails, so its line goes.
     */
    fun applyKnown(check: String, measured: Collection<String>, failures: Map<String, String>): List<String> {
        val out = ArrayList<String>()
        for ((drawing, message) in failures) {
            val fault = known(check, drawing)
            if (fault == null) out += "$drawing: $message" else println("  known, #${fault.issue}: $drawing: $message")
        }
        for ((key, fault) in parsed.known) {
            if (key.first != check || key.second !in measured || key.second in failures) continue
            out += "${key.second} now passes $check: remove its known line for #${fault.issue} from $FILE_NAME"
        }
        return out
    }
}

/**
 * One suite's readings, held to their floors. A reading that has no floor fails, and so does a
 * floor with no reading on a run of the whole catalogue, so the baseline lists exactly what is
 * measured.
 */
internal class Ratchet(private val suite: String) {

    enum class Better { Higher, Lower }

    private class Reading(val drawing: String, val measure: String, val value: Float, val better: Better)

    private val readings = ArrayList<Reading>()

    /** Records a reading as the tables print it: two decimals, truncated toward zero. */
    fun read(drawing: String, measure: String, value: Float, better: Better = Better.Higher) {
        readings += Reading(drawing, measure, (value * 100).toInt() / 100f, better)
    }

    /** Writes the readings to the suite's report and answers what got worse. */
    fun verdict(): List<String> {
        write()
        val floors = SurveyBaseline.parsed.floors
        val failures = ArrayList<String>()
        val raised = ArrayList<String>()
        for (reading in readings) {
            val floor = floors[Triple(suite, reading.measure, reading.drawing)]
            if (floor == null) {
                failures += "${reading.drawing}: ${reading.measure} ${reading.value} has no floor in ${SurveyBaseline.FILE_NAME}"
                continue
            }
            val worse = if (reading.better == Better.Higher) floor - reading.value else reading.value - floor
            if (worse > SurveyBaseline.SLACK) {
                failures += "${reading.drawing}: ${reading.measure} ${reading.value}, worse than its floor $floor"
            } else if (-worse > SurveyBaseline.SLACK) {
                raised += "${reading.drawing}: ${reading.measure} ${reading.value} against $floor"
            }
        }
        if (SurveyBaseline.wholeCatalogue) {
            val read = readings.map { Triple(suite, it.measure, it.drawing) }.toSet()
            for (key in floors.keys) {
                if (key.first == suite && key !in read) failures += "${key.third}: ${key.second} has a floor and no reading"
            }
        }
        if (raised.isNotEmpty()) {
            println("$suite: better than the baseline, so raise it with ./scripts/audioviz-tests.sh baseline:")
            raised.forEach { println("  $it") }
        }
        println("$suite: ${if (failures.isEmpty()) "PASS" else "FAIL"}, ${readings.size} readings against ${SurveyBaseline.FILE_NAME}")
        return failures
    }

    private fun write() {
        val root = SurveyBaseline.file?.parentFile ?: File("")
        val directory = File(root, "build/reports/audioviz-survey").apply { mkdirs() }
        val text = readings.sortedWith(compareBy({ it.drawing }, { it.measure }))
            .joinToString("") { "floor $suite ${it.measure} ${it.value} ${it.drawing}\n" }
        File(directory, "$suite.txt").writeText(text)
    }
}
