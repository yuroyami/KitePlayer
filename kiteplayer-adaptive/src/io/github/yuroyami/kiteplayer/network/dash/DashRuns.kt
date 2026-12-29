package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.mp4.Fmp4Rewrite
import io.github.yuroyami.kiteplayer.webm.Webm

/**
 * One stream run of a DASH presentation (#706): the Periods that play in one open of the item.
 * [key] is the first Period's [DashPeriodTiming.key], which stays the same across the fetches of a
 * live manifest. [durationMicros] is null when a Period of the run states no length. [standIn] is
 * the Period whose tracks and ladder the run's stand-in names: the run's widest (#1018).
 */
internal class DashRunPlan(val key: String, val timings: List<DashPeriodTiming>, val standIn: DashPeriodTiming = timings.first()) {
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
     * Period joins the run before it, unless:
     * - it has a picture where the run has none, or none where the run has one, and the same of
     *   sound (#1018). A Period with no sound between two with sound is a run of its own, so the
     *   picture plays through it and the sound around it, rather than leaving a gap in one sound
     *   playlist, which FFmpeg reads as the sound ending;
     * - neither it nor the run's stand-in offers every language the other offers (#1018). The run's
     *   tracks come from one Period, so a language only the other one offers would be lost;
     * - a picture or sound track of the run's stand-in finds its like in the Period, or in a Period
     *   of the run, in another form than in the run's first Period, whose initialization the
     *   track's playlist names:
     *   - a picture in another container, or in another codec family by `@codecs` (avc1 and avc3
     *     are one family, as are hvc1 and hev1, because the reader writes parameter sets in band);
     *   - a sound in another container, or with other `@codecs`, `audioSamplingRate` or
     *     `audioChannels`.
     *
     * The stand-in of a run is the Period of the run that offers the most: every language of every
     * other Period of the run, then the most sound and subtitle sets, then the most rungs (#1018).
     * A one-language pre-roll in the programme's codec therefore joins the programme's run, which
     * lists the programme's languages and ladder; the pre-roll plays the nearest like of each.
     * A live presentation keeps its run's first Period as the stand-in, because the stand-in of a
     * live stream is written before its later Periods are known, so there a Period that offers a
     * language the first does not starts a run of its own.
     *
     * When the manifest leaves a codec attribute out on either side, [initOf] reads the two
     * initializations, and they decide. A subtitle or image track never starts a run by its form.
     */
    suspend fun plan(manifest: DashManifest, initOf: suspend (DashPeriodTiming, DashAdaptationSet, DashRepresentation) -> ByteArray?): List<DashRunPlan> {
        val timings = manifest.periodTimings()
        val runs = ArrayList<DashRunPlan>()
        for (timing in timings) {
            val current = runs.lastOrNull()
            // A slot whose content is not loaded yet is a part of its own (#1584).
            val apart = timing.period.loadsLater || current?.timings?.last()?.period?.loadsLater == true
            val standIn = current?.takeIf { !apart }?.let { joined(it, timing, manifest.isDynamic, initOf) }
            if (current == null || standIn == null) {
                runs += DashRunPlan(timing.key, listOf(timing))
            } else {
                runs[runs.lastIndex] = DashRunPlan(current.key, current.timings + timing, standIn)
            }
        }
        return runs
    }

    /** The stand-in of [run] once [timing]'s Period joins it, or null when the Period starts a run of its own. */
    private suspend fun joined(
        run: DashRunPlan,
        timing: DashPeriodTiming,
        live: Boolean,
        initOf: suspend (DashPeriodTiming, DashAdaptationSet, DashRepresentation) -> ByteArray?,
    ): DashPeriodTiming? {
        val first = run.timings.first()
        if (Offer.of(first.period).kinds != Offer.of(timing.period).kinds) return null
        val standIn = run.standIn
        val ours = Offer.of(standIn.period)
        val theirs = Offer.of(timing.period)
        val keeps = ours.covers(theirs)
        val takes = !live && theirs.covers(ours) && (!keeps || theirs.wider(ours))
        val chosen = when {
            takes -> timing
            keeps -> standIn
            else -> return null
        }
        // A new stand-in brings tracks whose likes in the run's Periods nobody checked yet.
        val checked = if (chosen === standIn) listOf(timing) else run.timings + timing
        val tracks = DashHls.presentation(chosen.period, live = live, thumbnails = false).tracks
        for (track in tracks) {
            if (track.role != DashHlsRole.Video && track.role != DashHlsRole.Audio) continue
            val base = likeOf(track, chosen, first) ?: continue
            for (other in checked) {
                if (other === first) continue
                val like = likeOf(track, chosen, other) ?: continue
                if (!sameForm(track.role, first, base, other, like, initOf)) return null
            }
        }
        return chosen
    }

    /** The set and representation that play [track], a track of [standIn]'s Period, in [timing]'s Period. */
    private fun likeOf(track: DashHlsTrack, standIn: DashPeriodTiming, timing: DashPeriodTiming): Pair<DashAdaptationSet, DashRepresentation>? {
        if (timing === standIn) return track.set to track.representation
        val (setIndex, representationIndex) = DashPeriods.match(track, standIn.period, timing.period) ?: return null
        val set = timing.period.adaptationSets[setIndex]
        return set to set.representations[representationIndex]
    }

    /** Whether [like] in [timing]'s Period decodes with the setup of [base] in [first]'s. */
    private suspend fun sameForm(
        role: DashHlsRole,
        first: DashPeriodTiming,
        base: Pair<DashAdaptationSet, DashRepresentation>,
        timing: DashPeriodTiming,
        like: Pair<DashAdaptationSet, DashRepresentation>,
        initOf: suspend (DashPeriodTiming, DashAdaptationSet, DashRepresentation) -> ByteArray?,
    ): Boolean {
        val container = DashPeriods.containerOf(like.first, like.second)
        if (container != DashPeriods.containerOf(base.first, base.second)) return false
        val byAttributes = if (role == DashHlsRole.Video) {
            sameFamily(base.second.codecs, like.second.codecs)
        } else {
            sameSound(base.second, like.second)
        }
        return byAttributes ?: run {
            val ours = initOf(first, base.first, base.second) ?: return true
            val theirs = initOf(timing, like.first, like.second) ?: return true
            initializationsJoin(container, ours, theirs)
        }
    }

    /**
     * What a Period offers (#1018): whether it has a picture and a sound, the languages of its
     * sound and subtitle sets, and how many sets and rungs it has.
     */
    private class Offer(
        val kinds: Set<DashHlsRole>,
        val languages: Map<DashHlsRole, Set<String>>,
        val sets: Map<DashHlsRole, Int>,
        val rungs: Int,
    ) {
        /** Whether this offers every language [other] states, and as many sets of each kind. */
        fun covers(other: Offer): Boolean = TEXT_AND_SOUND.all { role ->
            languages[role].orEmpty().containsAll(other.languages[role].orEmpty()) && (sets[role] ?: 0) >= (other.sets[role] ?: 0)
        }

        /** Whether this has more sound and subtitle sets than [other], or as many and more rungs. */
        fun wider(other: Offer): Boolean {
            val ours = TEXT_AND_SOUND.sumOf { sets[it] ?: 0 }
            val theirs = TEXT_AND_SOUND.sumOf { other.sets[it] ?: 0 }
            return ours > theirs || (ours == theirs && rungs > other.rungs)
        }

        companion object {
            private val TEXT_AND_SOUND = listOf(DashHlsRole.Audio, DashHlsRole.Subtitles)

            fun of(period: DashPeriod): Offer {
                val sets = DashHls.offered(period).map { it.value }.groupBy { DashHls.roleOf(it) }
                val media = listOf(DashHlsRole.Video, DashHlsRole.Audio).filterTo(HashSet()) { !sets[it].isNullOrEmpty() }
                // A set that states no language, or "und", may be any, so it neither offers nor asks for one.
                val languages = TEXT_AND_SOUND.associateWith { role ->
                    sets[role].orEmpty().mapNotNullTo(HashSet()) { set -> set.lang?.lowercase()?.takeIf { it != "und" } }
                }
                val ladder = if (DashHlsRole.Video in media) DashHlsRole.Video else DashHlsRole.Audio
                return Offer(
                    kinds = media,
                    languages = languages,
                    sets = TEXT_AND_SOUND.associateWith { sets[it]?.size ?: 0 },
                    rungs = sets[ladder].orEmpty().sumOf { it.representations.size },
                )
            }
        }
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
            target == null || source == null || Fmp4Rewrite.joins(source.unprotected(), target.unprotected())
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
