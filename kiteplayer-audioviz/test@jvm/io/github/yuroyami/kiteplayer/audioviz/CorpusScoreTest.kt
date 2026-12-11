package io.github.yuroyami.kiteplayer.audioviz

import java.io.File
import javax.sound.sampled.AudioSystem
import kotlin.math.abs
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Scores the detectors against the held-out music corpus (#681).
 *
 * The corpus is fetched, not committed: `scripts/audioviz-corpus.py fetch` puts its clips beside
 * their committed annotations in `kiteplayer-audioviz/corpus`, or AUDIOVIZ_CORPUS names another
 * folder. With no clips the test skips. Each clip is:
 *
 * - `name.wav`, 16 bit PCM, any sample rate, mono or stereo.
 * - `name.beats.txt`, one beat time in seconds per line.
 * - `name.onsets.txt`, one onset time in seconds per line. Optional.
 * - `name.notes.txt`, `key: value` lines: its `source`, whether it `gates`, its `category`, where
 *   it came from, its licence, who annotated it and the matching rules.
 *
 * It reports, per clip, per category and per source: onset precision, recall and F1 at 70 ms, the
 * signed median onset error, beat F1 at 70 ms, and how long the tempo took to become usable. A
 * clip whose tempo never became usable is a warm-up failure and is listed as one. Downbeats are
 * not scored, because nothing here infers a downbeat. The report is also written to
 * `build/reports/audioviz-corpus/corpus-score.txt`.
 *
 * It fails when a source whose clips say `gates: yes` averages a beat F1 under the standard's live
 * target of 0.70: the analyser runs live, one block at a time, as it does in the player. The
 * sources with exact truth from MIDI gate, and the hand-annotated one reports only. Nobody tunes
 * on these clips: a threshold tuned until this run passes turns held-out music into development
 * music, and a change of method needs a new method version and a fresh corpus.
 */
class CorpusScoreTest {

    private class Clip(
        val name: String, val source: String, val gates: Boolean, val category: String,
        val onsets: Score?, val beats: Score?, val usableAfter: Float, val foundBeats: List<Float>,
    )

    @Test
    fun scoreTheCorpus() {
        val folder = folder()
        val clips = folder?.listFiles { file: File -> file.name.endsWith(".wav") }?.sortedBy { it.name }.orEmpty()
        // Skipped, not passed: the annotations are committed, the clips are a download.
        assumeTrue(
            "no corpus clips: run scripts/audioviz-corpus.py fetch, or set AUDIOVIZ_CORPUS",
            folder != null && clips.isNotEmpty(),
        )
        val report = StringBuilder()
        fun say(line: String) { println(line); report.append(line).append('\n') }
        say("corpus at ${checkNotNull(folder).absolutePath}, ${clips.size} clips")
        say("clip                                                        source     onsets P/R/F1        median ms   beats P/R/F1         median ms   tempo usable")
        val scored = ArrayList<Clip>()
        for (file in clips) {
            val name = file.name.removeSuffix(".wav")
            val samples = readWav(file)
            if (samples == null) {
                say("  ${name.padEnd(58)} could not be read as 16 bit pcm")
                continue
            }
            val notes = notes(File(folder, "$name.notes.txt"))
            val found = detect(samples.first, samples.second)
            val clip = Clip(
                name = name,
                source = notes["source"] ?: "unknown",
                gates = notes["gates"]?.startsWith("yes") == true,
                category = notes["category"] ?: "no category",
                onsets = times(File(folder, "$name.onsets.txt"))?.let { match(it, found.onsets) },
                beats = times(File(folder, "$name.beats.txt"))?.let { match(it, found.beats) },
                usableAfter = found.usableAfter,
                foundBeats = found.beats,
            )
            scored += clip
            say(
                "  ${name.padEnd(58)} ${clip.source.padEnd(10)} " +
                    (clip.onsets?.let { "${round(it.precision)}/${round(it.recall)}/${round(it.f1)}" } ?: "                 none") +
                    "   ${clip.onsets?.let { round(it.medianMillis) } ?: "  none"}" +
                    "   ${clip.beats?.let { "${round(it.precision)}/${round(it.recall)}/${round(it.f1)}" } ?: "                 none"}" +
                    "   ${clip.beats?.let { round(it.medianMillis) } ?: "  none"}" +
                    "   ${if (clip.usableAfter.isNaN()) "never (warm-up failure)" else "${round(clip.usableAfter)} s"}",
            )
        }
        fun summary(label: String, group: List<Clip>) {
            val onsets = group.mapNotNull { it.onsets?.f1 }
            val beats = group.mapNotNull { it.beats?.f1 }
            val failures = group.count { it.usableAfter.isNaN() }
            say(
                "  ${label.padEnd(58)} ${group.size.toString().padStart(2)} clips   onset F1 ${mean(onsets)}" +
                    "   beat F1 ${mean(beats)}   warm-up failures $failures",
            )
        }
        say("by category:")
        for ((category, group) in scored.groupBy { it.category }.toSortedMap()) summary(category, group)
        val present = scored.joinToString(" ") { it.category }
        val missing = STANDARD_CATEGORIES.filter { it !in present }
        say("categories of the standard with no clip: ${missing.joinToString(", ").ifEmpty { "none" }}")
        say("by source:")
        for ((source, group) in scored.groupBy { it.source }.toSortedMap()) {
            summary("$source${if (group.all { it.gates }) " (gates)" else " (reports only)"}", group)
        }
        // The beats found against the truth's half and double tempo, so a tracker locked to another
        // metrical level reads as that rather than as noise. Reported only; the gate reads the truth's own level.
        say("beat F1 against the truth's half and double tempo, for reading only:")
        for (clip in scored) {
            val truth = times(File(folder, "${clip.name}.beats.txt")) ?: continue
            val found = clip.foundBeats
            val half = truth.filterIndexed { index, _ -> index % 2 == 0 }
            val double = truth.zipWithNext { a, b -> listOf(a, (a + b) / 2f) }.flatten() + truth.takeLast(1)
            say("  ${clip.name.padEnd(58)} half ${round(match(half, found).f1)}   double ${round(match(double, found).f1)}")
        }
        val failing = scored.filter { it.gates }.groupBy { it.source }.mapNotNull { (source, group) ->
            val beats = group.mapNotNull { it.beats?.f1 }
            val average = if (beats.isEmpty()) 0f else beats.sum() / beats.size
            if (average < LIVE_BEAT_TARGET) "$source averages beat F1 ${round(average).trim()}" else null
        }
        say(
            "The gate: each source with exact truth must average beat F1 of at least $LIVE_BEAT_TARGET, the " +
                "standard's live target at 70 ms. ${if (failing.isEmpty()) "Met." else "Not met: ${failing.joinToString("; ")}."}",
        )
        File("build/reports/audioviz-corpus").apply { mkdirs() }.resolve("corpus-score.txt").writeText(report.toString())
        assertTrue(failing.isEmpty(), "under the live beat target of $LIVE_BEAT_TARGET: ${failing.joinToString("; ")}")
    }

    private class Found(val onsets: List<Float>, val beats: List<Float>, val usableAfter: Float)

    private class Score(val precision: Float, val recall: Float, val f1: Float, val medianMillis: Float)

    /** Runs the analyser over [samples] and collects what it reports. */
    private fun detect(samples: FloatArray, sampleRate: Int): Found {
        val analyzer = SpectrumAnalyzer(sampleRate = sampleRate)
        val onsets = ArrayList<Float>()
        var usableAfter = -1f
        // The tracker reports a rate and a phase rather than a list of beats, so a beat is counted
        // where the phase wraps while the estimate is usable.
        val beats = ArrayList<Float>()
        var lastPhase = -1f
        analyzer.onAnalysis = { frame ->
            frame.detections?.let { batch ->
                for (index in 0 until batch.size) {
                    val detection = batch[index]
                    if (detection.isHit && detection.kind == AudioEventKind.Onset) {
                        onsets += detection.ptsMicros / 1_000_000f
                    }
                }
            }
            val rhythm = frame.rhythm
            if (rhythm != null && rhythm.usable) {
                if (usableAfter < 0f) usableAfter = frame.ptsMicros / 1_000_000f
                val phase = rhythm.beatPhase
                if (lastPhase >= 0f && phase < lastPhase - 0.5f) beats += frame.ptsMicros / 1_000_000f
                lastPhase = phase
            } else {
                lastPhase = -1f
            }
        }
        analyzer.feed(samples, samples.size, 1, 0L)
        return Found(onsets, beats, if (usableAfter < 0f) Float.NaN else usableAfter)
    }

    /** Precision, recall, F1 and the signed median error of [found] against [truth], within 70 ms. */
    private fun match(truth: List<Float>, found: List<Float>): Score {
        if (truth.isEmpty() || found.isEmpty()) return Score(0f, 0f, 0f, Float.NaN)
        val taken = BooleanArray(found.size)
        val errors = ArrayList<Float>()
        var hits = 0
        for (time in truth) {
            var best = -1
            var closest = WINDOW
            for (index in found.indices) {
                if (taken[index]) continue
                val gap = abs(found[index] - time)
                if (gap <= closest) { closest = gap; best = index }
            }
            if (best >= 0) {
                taken[best] = true
                hits++
                errors += (found[best] - time) * 1000f
            }
        }
        val precision = hits.toFloat() / found.size
        val recall = hits.toFloat() / truth.size
        val f1 = if (precision + recall <= 0f) 0f else 2f * precision * recall / (precision + recall)
        val median = if (errors.isEmpty()) Float.NaN else errors.sorted()[errors.size / 2]
        return Score(precision, recall, f1, median)
    }

    private fun folder(): File? {
        val named = System.getenv("AUDIOVIZ_CORPUS")?.let { File(it) }
        if (named != null && named.isDirectory) return named
        val here = File("corpus")
        return if (here.isDirectory) here else null
    }

    /** The `key: value` lines of a clip's notes. */
    private fun notes(file: File): Map<String, String> =
        if (!file.isFile) emptyMap()
        else file.readLines().mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null else line.substring(0, colon).trim() to line.substring(colon + 1).trim()
        }.toMap()

    private fun mean(values: List<Float>): String = if (values.isEmpty()) "  none" else round(values.sum() / values.size)

    private fun times(file: File): List<Float>? =
        if (!file.isFile) null
        else file.readLines().mapNotNull { it.trim().toFloatOrNull() }.sorted()

    /** The clip as mono floats, with its sample rate, or null when it is not 16 bit pcm. */
    private fun readWav(file: File): Pair<FloatArray, Int>? {
        AudioSystem.getAudioInputStream(file).use { stream ->
            val format = stream.format
            if (format.sampleSizeInBits != 16 || format.isBigEndian) return null
            val bytes = stream.readAllBytes()
            val channels = format.channels
            val frames = bytes.size / (2 * channels)
            val out = FloatArray(frames)
            var at = 0
            for (frame in 0 until frames) {
                var sum = 0f
                for (channel in 0 until channels) {
                    val low = bytes[at].toInt() and 0xFF
                    val high = bytes[at + 1].toInt()
                    sum += ((high shl 8) or low) / 32768f
                    at += 2
                }
                out[frame] = sum / channels
            }
            return out to format.sampleRate.toInt()
        }
    }

    private fun round(value: Float): String =
        if (value.isNaN()) "  none" else ((value * 100).toInt() / 100f).toString().padStart(6)

    private companion object {
        /** How close a report has to be to count, in seconds. The standard's 70 ms. */
        const val WINDOW = 0.07f

        /** The standard's starting beat target for the live analyser, at [WINDOW]. */
        const val LIVE_BEAT_TARGET = 0.70f

        /** The categories `docs/audioviz-standard.md` asks the corpus to cover, as the notes name them. */
        val STANDARD_CATEGORIES = listOf(
            "steady tempo", "tempo changes", "swing", "syncopation", "half and double time",
            "3/4 and changing meter", "rubato", "ambient", "silence",
            "drum stems", "mixtures", "bass with kick", "vibrato and tremolo",
        )
    }
}
