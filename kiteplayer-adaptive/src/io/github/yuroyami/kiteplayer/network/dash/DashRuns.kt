package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.mp4.Fmp4Rewrite
import io.github.yuroyami.kiteplayer.webm.Webm

/**
 * One stream run of a DASH presentation (#706): the Periods that play in one open of the item.
 * [key] is the first Period's [DashPeriodTiming.key], which stays the same across the fetches of a
 * live manifest. [durationMicros] is null when a Period of the run states no length.
 */
internal class DashRunPlan(val key: String, val timings: List<DashPeriodTiming>) {
    val durationMicros: Long? = if (timings.any { it.durationMicros == null }) null else timings.sumOf { it.durationMicros ?: 0L }
}

/**
 * Cuts a DASH presentation into stream runs (#706). FFmpeg's HLS reader keeps the first
 * initialization of each track for the whole stream, so a Period whose picture or sound needs
 * another decoder setup starts a run of its own, which the player plays in an open of its own.
 */
internal object DashRuns {

    /**
     * The stream runs of [manifest], in order. The first Period starts the first run. Each later
     * Period joins the run before it, unless a picture or sound track of that run's stand-in
     * finds its like in the Period in another form:
     * - a picture in another container, or in another codec family by `@codecs` (avc1 and avc3 are
     *   one family, as are hvc1 and hev1, because the reader writes parameter sets in band);
     * - a sound in another container, or with other `@codecs`, `audioSamplingRate` or
     *   `audioChannels`.
     *
     * When the manifest leaves one of those out on either side, [initOf] reads the two
     * initializations of the track and the run, and they decide. A subtitle or image track never
     * starts a run, nor does a track with no like in the Period.
     */
    suspend fun plan(manifest: DashManifest, initOf: suspend (DashPeriodTiming, DashAdaptationSet, DashRepresentation) -> ByteArray?): List<DashRunPlan> {
        val timings = manifest.periodTimings()
        val runs = ArrayList<MutableList<DashPeriodTiming>>()
        var standIn: DashHlsPresentation? = null
        for (timing in timings) {
            val current = runs.lastOrNull()
            val tracks = standIn
            if (current == null || tracks == null || cuts(tracks, current.first(), timing, initOf)) {
                runs += mutableListOf(timing)
                standIn = DashHls.presentation(timing.period, live = manifest.isDynamic, thumbnails = false)
            } else {
                current += timing
            }
        }
        return runs.map { DashRunPlan(it.first().key, it) }
    }

    /** True when [timing]'s Period cannot join the run that [first] starts and [standIn] stands in for. */
    private suspend fun cuts(
        standIn: DashHlsPresentation,
        first: DashPeriodTiming,
        timing: DashPeriodTiming,
        initOf: suspend (DashPeriodTiming, DashAdaptationSet, DashRepresentation) -> ByteArray?,
    ): Boolean {
        for (track in standIn.tracks) {
            if (track.role != DashHlsRole.Video && track.role != DashHlsRole.Audio) continue
            val (setIndex, representationIndex) = DashPeriods.match(track, first.period, timing.period) ?: continue
            val set = timing.period.adaptationSets[setIndex]
            val representation = set.representations[representationIndex]
            val container = DashPeriods.containerOf(set, representation)
            if (container != DashPeriods.containerOf(track.set, track.representation)) return true
            val byAttributes = if (track.role == DashHlsRole.Video) {
                sameFamily(track.representation.codecs, representation.codecs)
            } else {
                sameSound(track.representation, representation)
            }
            when (byAttributes) {
                false -> return true
                true -> continue
                null -> {
                    val ours = initOf(first, track.set, track.representation) ?: continue
                    val theirs = initOf(timing, set, representation) ?: continue
                    if (!initializationsJoin(container, ours, theirs)) return true
                }
            }
        }
        return false
    }

    /** Whether two `@codecs` name one picture codec family, or null when either is not stated. */
    private fun sameFamily(one: String?, other: String?): Boolean? {
        if (one == null || other == null) return null
        return family(one) == family(other)
    }

    private fun family(codecs: String): String = when (val name = codecs.substringBefore('.').lowercase()) {
        "avc3" -> "avc1"
        "hev1" -> "hvc1"
        "dvhe" -> "dvh1"
        else -> name
    }

    /** Whether two sound representations decode with one setup, or null when either leaves an attribute out. */
    private fun sameSound(one: DashRepresentation, other: DashRepresentation): Boolean? {
        val codecs = one.codecs to other.codecs
        val rates = one.audioSamplingRate to other.audioSamplingRate
        val channels = one.audioChannels to other.audioChannels
        for ((a, b) in listOf<Pair<Any?, Any?>>(codecs, rates, channels)) {
            if (a != null && b != null && a.toString().lowercase() != b.toString().lowercase()) return false
        }
        if (listOf(codecs, rates, channels).any { it.first == null || it.second == null }) return null
        return true
    }

    /** Whether a decoder set up from [ours] plays the samples [theirs] is the initialization of. */
    private fun initializationsJoin(container: DashContainer, ours: ByteArray, theirs: ByteArray): Boolean = when (container) {
        DashContainer.Mp4 -> {
            val target = Fmp4.tracks(ours).firstOrNull()
            val source = Fmp4.tracks(theirs).firstOrNull()
            target == null || source == null || Fmp4Rewrite.joins(source, target)
        }
        DashContainer.Webm -> try {
            val a = Webm.header(ours).tracks
            val b = Webm.header(theirs).tracks
            a.size == b.size && a.zip(b).all { (x, y) -> x.codecId == y.codecId && x.codecPrivate.contentEquals(y.codecPrivate) }
        } catch (_: Exception) {
            false
        }
        else -> true
    }
}
