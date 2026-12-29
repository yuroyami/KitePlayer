package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.KiteLog
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The `xlink:href` of a Period (#1584): [address] holds its content, and null means that nothing does, because the manifest
 * takes the Period out or the policy refuses the address. [onRequest] loads it shortly before it plays, and not with the manifest.
 */
internal class DashRemote(val address: String?, val onRequest: Boolean)

/** How long the answer for a slot may take. A later one leaves the slot out. */
private val ANSWER_TIME = 3.seconds

/** How long before its start a live stream loads a slot that is loaded on request. */
internal const val REMOTE_LEAD_MICROS: Long = 10_000_000L

/** What one address may answer. An ad break is some kilobytes. */
private const val MAX_REMOTE_BYTES: Long = 1L shl 20

/** How many slots one reading of a manifest loads, so that a broken manifest cannot make the player ask for thousands. */
internal const val MAX_REMOTE_PERIODS: Int = 64

/** How many of them load at a time. */
private const val REMOTES_AT_A_TIME = 8

/**
 * The Periods that the addresses of one manifest answered, or null for one that gave nothing. The parts of a stream open one
 * after the other and each reads the manifest again, so without this an ad would be asked for again at each, and another
 * one would move everything behind it.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class RemoteAnswers private constructor(private val mpdUrl: String) {
    private val answers = AtomicReference(emptyMap<String, List<DashPeriod>?>())
    private val used = AtomicReference(TimeSource.Monotonic.markNow())

    fun has(address: String): Boolean = address in answers.load()

    operator fun get(address: String): List<DashPeriod>? = answers.load()[address]

    fun put(address: String, periods: List<DashPeriod>?) = answers.update { it + (address to periods) }

    /** Forgets every answer that is for none of [slots], as a live stream leaves its old ones behind. */
    fun keepOnly(slots: Set<String>) = answers.update { all -> if (all.keys.all { it in slots }) all else all.filterKeys { it in slots } }

    /** Says that the stream still plays. */
    fun touch() {
        used.store(TimeSource.Monotonic.markNow())
        if (kept.load()[mpdUrl] !== this) kept.update { it + (mpdUrl to this) }
    }

    companion object {
        private val kept = AtomicReference(emptyMap<String, RemoteAnswers>())

        /** The answers for the manifest at [mpdUrl]. Those of a stream that nothing read for two minutes are forgotten. */
        fun of(mpdUrl: String): RemoteAnswers {
            kept.update { all -> all.filterValues { it.used.load().elapsedNow() < 2.minutes } }
            return kept.load()[mpdUrl] ?: RemoteAnswers(mpdUrl).also { it.touch() }
        }
    }
}

/**
 * Loads the content of the Periods that a manifest names by address (#1584). [fetch] makes the request, or is null when
 * nothing may be asked, as in a downloaded film. [finish] is what the reader does to the manifest it parsed itself.
 */
internal class DashRemotePeriods(
    private val policy: DashUrlPolicy,
    private val answers: RemoteAnswers,
    private val fetch: (suspend (url: String, limit: Long, what: String) -> ByteArray)?,
    private val finish: suspend (DashManifest) -> DashManifest = { it },
) {
    /**
     * [manifest] with the content of its remote Periods in their place. One that gives nothing is left out, with what the
     * manifest itself holds for it kept, if anything.
     *
     * In a finished presentation what follows moves by as much as the content is longer or shorter than the slot. One that is
     * loaded on request stays, with [DashPeriod.loadsLater] set, and plays as a part of its own; the first Period is loaded now.
     *
     * In a live one nothing moves, because the time of day places it, and a slot loaded on request stays empty until
     * [nowMicros] in the presentation's time is within [REMOTE_LEAD_MICROS] of its start. It then keeps its content until the
     * manifest drops it, because a viewer plays it after its time of day, and one that can still be sought to is loaded late.
     */
    suspend fun load(manifest: DashManifest, nowMicros: Long? = null): DashManifest {
        if (manifest.periods.none { it.remote != null }) return manifest
        val periods = if (manifest.isDynamic) manifest.periodsWithStarts() else manifest.periods
        val stated = periods.mapIndexed { index, period ->
            val next = if (index < periods.lastIndex) periods[index + 1].startMicros else manifest.durationMicros
            period.durationMicros ?: if (next != null && period.startMicros != null) next - period.startMicros else null
        }
        fun waits(index: Int): Boolean {
            val period = periods[index]
            if (fetch == null || period.remote?.onRequest != true || period.remote?.address == null) return false
            if (!manifest.isDynamic) return index > 0 && (stated[index] ?: 0L) > 0L
            if (answers.has(manifest.keyOf(period))) return false
            val start = period.startMicros ?: return false
            val window = manifest.timeShiftBufferDepthMicros
            return nowMicros == null || nowMicros < start - REMOTE_LEAD_MICROS ||
                window != null && stated[index]?.let { nowMicros - window > start + it } == true
        }
        if (manifest.isDynamic) answers.keepOnly(periods.filter { it.remote != null }.mapTo(HashSet()) { manifest.keyOf(it) })
        val waiting = periods.indices.filterTo(HashSet(), ::waits)
        if (fetch != null) {
            val wanted = periods.filterIndexed { index, it -> it.remote?.address != null && index !in waiting && !answers.has(manifest.keyOf(it)) }
            // A live stream plays at its end.
            val tooMany = if (manifest.isDynamic) wanted.dropLast(MAX_REMOTE_PERIODS) else wanted.drop(MAX_REMOTE_PERIODS)
            if (tooMany.isNotEmpty()) KiteLog.log("KiteDash", "the manifest names ${wanted.size} Periods to load, and ${tooMany.size} of them are left out")
            for (slot in tooMany) answers.put(manifest.keyOf(slot), null)
        }
        val turns = Semaphore(REMOTES_AT_A_TIME)
        val loaded = coroutineScope {
            periods.mapIndexed { index, period ->
                async { if (period.remote == null || index in waiting) null else turns.withPermit { content(manifest, period).orEmpty() } }
            }.awaitAll()
        }
        val out = ArrayList<DashPeriod>()
        var shift = 0L
        for ((index, period) in periods.withIndex()) {
            val start = period.startMicros?.plus(shift)
            val content = loaded[index]
            when {
                // The slot keeps its place, so a part that opens later finds the presentation as it was.
                content == null && period.remote != null && !manifest.isDynamic -> out += period.copy(startMicros = start, durationMicros = stated[index]).also { it.loadsLater = true }
                content == null -> out += period.copy(startMicros = start)
                content.isEmpty() && period.adaptationSets.isNotEmpty() -> out += period.copy(startMicros = start).also { it.remote = null }
                manifest.isDynamic -> out += fitted(content, start, stated[index])
                else -> {
                    val lengths = content.mapIndexed { at, one -> one.durationMicros ?: if (at == content.lastIndex && at == 0) stated[index] else null }
                    content.forEachIndexed { at, one -> out += one.copy(startMicros = start.takeIf { at == 0 }, durationMicros = lengths[at]) }
                    val length = if (null in lengths) null else lengths.sumOf { it ?: 0L }
                    stated[index]?.let { shift += (length ?: it) - it }
                }
            }
        }
        val result = manifest.copy(periods = out, durationMicros = manifest.durationMicros?.plus(shift))
        if (manifest.isDynamic) result.unloaded = manifest.unloaded ?: manifest
        return result
    }

    /** The Periods with the start of each stated, or as they are when one cannot be worked out. */
    private fun DashManifest.periodsWithStarts(): List<DashPeriod> {
        if (periods.none { it.startMicros == null }) return periods
        val timings = try {
            periodTimings()
        } catch (_: DashUnsupportedException) {
            return periods
        }
        return timings.map { if (it.period.startMicros == null) it.period.copy(startMicros = it.startMicros) else it.period }
    }

    /**
     * What an answer is kept under: the address, and in a live stream the Period's id when it has one, because a server can sign
     * the address anew at each reading of the manifest and what plays must not change.
     */
    private fun DashManifest.keyOf(slot: DashPeriod): String =
        slot.id?.takeIf { isDynamic }?.let { "#$it" } ?: slot.remote?.address.orEmpty()

    /** The content of [slot], a Period of the finished [manifest] that [load] left for later, inside its own time. Empty when there is none. */
    suspend fun contentOf(manifest: DashManifest, slot: DashPeriodTiming): List<DashPeriod> =
        fitted(content(manifest, slot.period).orEmpty(), slot.startMicros, slot.durationMicros)

    /** [content] from [start] on, cut at the end of a slot that is [length] long. */
    private fun fitted(content: List<DashPeriod>, start: Long?, length: Long?): List<DashPeriod> {
        if (start == null) return content
        val out = ArrayList<DashPeriod>()
        var at = start
        for (one in content) {
            val left = length?.let { start + it - at }
            if (left != null && left <= 0) break
            val lasts = one.durationMicros?.let { if (left == null) it else minOf(it, left) } ?: left
            out += one.copy(startMicros = at, durationMicros = lasts)
            at += lasts ?: break
        }
        return out
    }

    /** What the address of [slot] answers, or null when it gives nothing that plays. */
    private suspend fun content(manifest: DashManifest, slot: DashPeriod): List<DashPeriod>? {
        val address = slot.remote?.address ?: return null
        val request = fetch ?: return null
        val key = manifest.keyOf(slot)
        if (answers.has(key)) return answers[key]
        val shown = shownUri(address)
        val periods = try {
            withTimeoutOrNull(ANSWER_TIME) {
                val body = request(address, MAX_REMOTE_BYTES, "the Period at $shown").decodeToString()
                // The answer is one Period or more with nothing around them, so it is no document until they have a root.
                val inside = body.removePrefix("\uFEFF").trimStart().let { if (it.startsWith("<?xml")) it.substringAfter("?>") else it }
                val read = DashManifestParser.parse("<MPD>$inside</MPD>", manifest.baseUrl, policy)
                finish(read).periods.onEach { it.remote = null }.filter { it.adaptationSets.isNotEmpty() }
            }.also { if (it == null) KiteLog.log("KiteDash", "the Period at $shown did not come in time, so it is left out") }
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            KiteLog.log("KiteDash", "the Period at $shown is left out: ${failure.message}")
            null
        }?.takeIf { it.isNotEmpty() }
        answers.put(key, periods)
        return periods
    }
}
