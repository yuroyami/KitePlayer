package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.HlsDateRange
import io.github.yuroyami.kiteplayer.Interstitial
import io.github.yuroyami.kiteplayer.InterstitialPlayback
import io.github.yuroyami.kiteplayer.MediaItem
import kotlin.time.Duration

/**
 * A place where assets play instead of the item, whoever asked for it (#1296): an interstitial of
 * an HLS playlist, or one the application put in [MediaItem.interstitials]. The engine plays this
 * type and knows neither source.
 */
internal class PlannedBreak(
    /** Names the break among those of its item, in logs and in what the player remembers of it. */
    val id: String,
    /** Where it plays, in the item's time. Not read for a [pre] or a [post] break. */
    val position: Duration,
    /** Plays before the item starts. */
    val pre: Boolean,
    /** Plays after the item ended. */
    val post: Boolean,
    /** Plays only the first time playback reaches it. */
    val once: Boolean,
    /** Its assets may be skipped and sought out of. */
    val skippable: Boolean,
    /** A seek over it plays it first. */
    val stopsSeeks: Boolean,
    /** How far past [position] the item resumes, or null for as long as the assets played. */
    val resumeOffsetUs: Long?,
    /** The most time its assets play in all, or null. */
    val limitUs: Long?,
    /** Its assets, when they are known without asking a server, or null when [assetList] names them. */
    val assets: List<MediaItem>?,
    /** The address of the list of its assets, or null when [assets] holds them. */
    val assetList: String?,
    /** The date range that asked for it, or null. */
    val dateRange: HlsDateRange?,
    /** The interstitial of the application that asked for it, or null. */
    val interstitial: Interstitial?,
    /** How much of each asset plays before it may be skipped, when it may be. */
    val skipAfterUs: Long = 0L,
    /** [skipAfterUs] of the first assets, where each has its own. The largest number is never. */
    val assetSkipAfterUs: List<Long> = emptyList(),
) {
    /** True when an asset may not be ended early, at least at its start. */
    val holdsViewer: Boolean get() = !skippable || skipAfterUs > 0L || assetSkipAfterUs.any { it > 0L }

    /** How much of the asset at [index] plays before it may be ended early, or null for never. */
    fun skipAfterUsOf(index: Int): Long? = (assetSkipAfterUs.getOrNull(index) ?: skipAfterUs).takeIf { skippable && it != Long.MAX_VALUE }

    /** Whether an asset after the one at [index] may never be ended early, so a seek may not leave them out. */
    fun holdsAfter(index: Int): Boolean = assetSkipAfterUs.withIndex().any { (each, after) -> each > index && after == Long.MAX_VALUE }

    /** The address its assets come from: the first one's, or else that of their list. */
    val assetSource: String get() = assets?.firstOrNull()?.uri ?: assetList ?: ""

    /** True when it plays at [position], in an item [duration] long, or of no known length. */
    fun isMidRoll(duration: Duration?): Boolean = !pre && !isPostRoll(duration)

    /** True when it plays after an item [duration] long, or of no known length. */
    fun isPostRoll(duration: Duration?): Boolean =
        post || (interstitial != null && !pre && duration != null && position >= duration)
}

/** The break this date range asks for, or null for one that is no interstitial or names no asset (#1010). */
internal fun HlsDateRange.toPlannedBreak(): PlannedBreak? {
    if (className != InterstitialPlayback.CLASS) return null
    val asset = attributes["X-ASSET-URI"]
    val list = attributes["X-ASSET-LIST"]
    if (asset == null && list == null) return null
    val cues = attributes["CUE"]?.split(',')?.map { it.trim() }.orEmpty()
    val restricted = attributes["X-RESTRICT"]?.split(',')?.map { it.trim() }.orEmpty()
    return PlannedBreak(
        id = id,
        position = position,
        pre = "PRE" in cues,
        post = "POST" in cues,
        once = "ONCE" in cues,
        skippable = "SKIP" !in restricted,
        stopsSeeks = "JUMP" in restricted,
        resumeOffsetUs = secondsUs("X-RESUME-OFFSET"),
        limitUs = secondsUs("X-PLAYOUT-LIMIT"),
        assets = asset?.let { listOf(MediaItem(it)) },
        assetList = list.takeIf { asset == null },
        dateRange = this,
        interstitial = null,
    )
}

/** A number of seconds an attribute states, in microseconds, or null. */
private fun HlsDateRange.secondsUs(name: String): Long? =
    attributes[name]?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 1_000_000).toLong() }

/** The breaks the application gave this item, in the order of their positions (#1296). */
internal fun MediaItem.plannedBreaks(): List<PlannedBreak> = interstitials.mapIndexed { number, asked ->
    PlannedBreak(
        id = "item-interstitial-$number",
        position = asked.at,
        pre = asked.at <= Duration.ZERO,
        post = asked.at == Duration.INFINITE,
        once = asked.once,
        skippable = asked.skippable,
        stopsSeeks = !asked.skippable || asked.skipAfter > Duration.ZERO || asked.assetSkipAfter.any { it > Duration.ZERO },
        resumeOffsetUs = asked.resumeOffset?.inWholeMicroseconds,
        limitUs = asked.playoutLimit?.inWholeMicroseconds,
        // An asset is no item of the queue, so a break inside a break plays nothing.
        assets = asked.assets.map { if (it.interstitials.isEmpty()) it else it.copy(interstitials = emptyList()) },
        assetList = null,
        dateRange = null,
        interstitial = asked,
        skipAfterUs = asked.skipAfter.inWholeMicroseconds,
        assetSkipAfterUs = asked.assetSkipAfter.map { it.inWholeMicroseconds },
    )
}.sortedBy { it.position }
