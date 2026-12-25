package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.network.StreamKeys

/**
 * This manifest with every protected set that [keys] open written as a clear one, whose other
 * representations are left out (#1514). The rest of the reader then treats the set as any other.
 *
 * A representation counts as open when it is in MP4 and each key id that the manifest states for it
 * has a key. One that states no id counts as open too, because its initialization names the key, and
 * what reads that initialization asks for the key again. A set with nothing open stays protected.
 */
internal suspend fun DashManifest.openedWith(keys: StreamKeys?): DashManifest {
    if (keys == null || periods.none { period -> period.adaptationSets.any { it.isProtected } }) return this
    return copy(periods = periods.map { period -> period.copy(adaptationSets = period.adaptationSets.map { it.openedWith(keys) }) })
}

private suspend fun DashAdaptationSet.openedWith(keys: StreamKeys): DashAdaptationSet {
    if (!isProtected) return this
    var missing: String? = null
    val open = representations.filter { representation ->
        if (DashPeriods.containerOf(this, representation) != DashContainer.Mp4) return@filter false
        val lacks = keys.missing(representation.protectionKeyIds)
        if (missing == null) missing = lacks
        lacks == null
    }
    if (open.isNotEmpty()) return copy(representations = open, contentProtectionSchemes = emptyList())
    return copy().also { it.missingKeyId = missing }
}

/** The system that keeps this Period from playing, with the id of the key that is missing, or null for one that plays. */
internal fun DashPeriod.protection(): Pair<String, String?>? {
    fun refused(sets: List<DashAdaptationSet>): Pair<String, String?>? {
        if (sets.isEmpty() || !sets.all { it.isProtected }) return null
        val schemes = sets.flatMap { it.contentProtectionSchemes }.distinct()
        return (schemes.firstNotNullOfOrNull(::drmSystemOfScheme) ?: schemes.joinToString(", ")) to sets.firstNotNullOfOrNull { it.missingKeyId }
    }
    val pictures = adaptationSets.filter { it.isVideo() }
    val sounds = adaptationSets.filter { it.isAudio() }
    // An item with keys never plays with no sound because the key of its sound is not there.
    return refused(pictures.ifEmpty { sounds }) ?: refused(sounds)?.takeIf { it.second != null }
}

internal fun DashAdaptationSet.isVideo(): Boolean =
    contentType == "video" || mimeType?.startsWith("video/") == true ||
        representations.any { it.mimeType?.startsWith("video/") == true }

internal fun DashAdaptationSet.isAudio(): Boolean =
    contentType == "audio" || mimeType?.startsWith("audio/") == true ||
        representations.any { it.mimeType?.startsWith("audio/") == true }

/** Where the part of a presentation that nobody can play starts, and its protection: its [system], or the id of the key that is missing. */
internal class DashProtectedEnd(val startMicros: Long, val system: String, val keyId: String?)

/**
 * This manifest up to its first Period whose every picture, or every sound of a Period with no
 * picture, is protected, with [DashManifest.protectedEnd] saying what follows (#1522). A manifest that
 * begins with such a Period, or has none, is answered itself.
 */
internal fun DashManifest.untilProtected(): DashManifest {
    val at = periods.indexOfFirst { it.protection() != null }
    if (at <= 0) return this
    val timings = periodTimings()
    val (system, keyId) = checkNotNull(periods[at].protection())
    // Each Period keeps the length that the one after it gave it.
    val kept = timings.take(at).map { it.period.copy(startMicros = it.startMicros, durationMicros = it.durationMicros ?: it.period.durationMicros) }
    val end = timings[at].startMicros
    return copy(periods = kept, durationMicros = end).also { it.protectedEnd = DashProtectedEnd(end, system, keyId) }
}
