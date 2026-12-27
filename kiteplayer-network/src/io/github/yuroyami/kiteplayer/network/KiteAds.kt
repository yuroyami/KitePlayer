package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.Interstitial
import io.github.yuroyami.kiteplayer.InterstitialPlayback
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.PlayerEvent
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Reads the answer of an ad server, in the VAST or VMAP format of the IAB, and gives the ads to a player (#1593).
 *
 * ```kotlin
 * val ads = KiteAds.load("https://ads.example/vmap?slot=film")
 * scope.launch(start = CoroutineStart.UNDISPATCHED) { ads.track(player) }
 * player.open(ads.addTo(MediaItem(film)))
 * ```
 *
 * VAST names the ads of one break, and VMAP the breaks of a whole film. The player plays them as the
 * [Interstitial]s that they are, so a skip button and a click work as `docs/interstitials.md` says. `docs/ads.md`
 * says what is read and what is reported.
 *
 * Ads that run code of their own, VPAID and SIMID, do not play: their other media files are taken when they have
 * any. Overlays and companion pictures are left out.
 */
public object KiteAds {
    /**
     * Reads the VAST or VMAP answer at [uri], follows its wrappers, and picks a media file for each ad.
     *
     * A server with no ad, a broken answer and a server that does not answer throw nothing: what went wrong is in
     * [AdSchedule.failures], is reported to the servers that ask for it, and the film plays with the ads that are
     * left. Each request may take [AdOptions.timeout], and all of them together [AdOptions.loadTimeout]. The breaks of a VMAP answer are read together, before the
     * film starts.
     */
    @Throws(CancellationException::class)
    public suspend fun load(uri: String, options: AdOptions = AdOptions()): AdSchedule = withAdServer(options) { server ->
        AdReader(options, server).load(uri)
    }

    /**
     * As [load], for an answer that the app already has as [xml]. [baseUri] is the address it came from, which a
     * relative address in it counts from.
     */
    @Throws(CancellationException::class)
    public suspend fun read(xml: String, options: AdOptions = AdOptions(), baseUri: String? = null): AdSchedule = withAdServer(options) { server ->
        AdReader(options, server).read(xml, baseUri)
    }

    private suspend fun <T> withAdServer(options: AdOptions, block: suspend (AdServer) -> T): T {
        val server = HttpAdServer(options.timeout, options.proxy)
        try {
            return block(server)
        } finally {
            server.close()
        }
    }
}

/**
 * How [KiteAds] reads an answer.
 *
 * @property at where the ads of a VAST answer play, as [Interstitial.at] counts it. Zero is before the film. A VMAP
 *   answer has places of its own.
 * @property filmLength the length of the film. A VMAP answer can place a break at a percentage of it, and without the
 *   length such a break is left out.
 * @property headers go with the request of [KiteAds.load] alone, and to no other server.
 * @property maxWrappers how many wrappers may stand before an ad. A wrapper is an answer that names another server.
 * @property timeout the most time that one request takes.
 * @property loadTimeout the most time that the requests of one [KiteAds.load] take together. The ads that came by then
 *   play. A slow [reporter] can hold the load for longer.
 * @property maxVideoHeight the tallest picture to pick when an ad has several files, in pixels, or null for any.
 * @property maxBitrate the highest bit rate to pick, in bits per second, or null for any. When no file is within the
 *   two, the smallest one plays.
 * @property reporter is asked to make each call that the ads want, or null for the player to make it. [AdReporter.None]
 *   makes none.
 * @property proxy the proxy that every request and call goes through, or null for none. The ads do not read
 *   [NetworkConfig.proxy][io.github.yuroyami.kiteplayer.NetworkConfig.proxy] of the player, so an app with a proxy
 *   gives it here too. A browser ignores it.
 *
 * @throws IllegalArgumentException when [maxWrappers] is negative, when [timeout] or [loadTimeout] is not positive, or when
 *         [maxVideoHeight] or [maxBitrate] is not positive.
 */
public class AdOptions @Throws(IllegalArgumentException::class) constructor(
    public val at: Duration = Duration.ZERO,
    public val filmLength: Duration? = null,
    public val headers: Map<String, String> = emptyMap(),
    public val maxWrappers: Int = 5,
    public val timeout: Duration = 5.seconds,
    public val loadTimeout: Duration = 15.seconds,
    public val maxVideoHeight: Int? = 1080,
    public val maxBitrate: Long? = null,
    public val reporter: AdReporter? = null,
    public val proxy: NetworkProxy? = null,
) {
    init {
        require(maxWrappers >= 0) { "maxWrappers must not be negative, was $maxWrappers" }
        require(timeout > Duration.ZERO) { "timeout must be positive, was $timeout" }
        require(loadTimeout > Duration.ZERO) { "loadTimeout must be positive, was $loadTimeout" }
        require(maxVideoHeight == null || maxVideoHeight > 0) { "maxVideoHeight must be positive, was $maxVideoHeight" }
        require(maxBitrate == null || maxBitrate > 0) { "maxBitrate must be positive, was $maxBitrate" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AdOptions) return false
        return at == other.at &&
            filmLength == other.filmLength &&
            headers == other.headers &&
            maxWrappers == other.maxWrappers &&
            timeout == other.timeout &&
            loadTimeout == other.loadTimeout &&
            maxVideoHeight == other.maxVideoHeight &&
            maxBitrate == other.maxBitrate &&
            reporter == other.reporter &&
            proxy == other.proxy
    }

    override fun hashCode(): Int {
        var result = at.hashCode()
        result = 31 * result + filmLength.hashCode()
        result = 31 * result + headers.hashCode()
        result = 31 * result + maxWrappers
        result = 31 * result + timeout.hashCode()
        result = 31 * result + loadTimeout.hashCode()
        result = 31 * result + maxVideoHeight.hashCode()
        result = 31 * result + maxBitrate.hashCode()
        result = 31 * result + reporter.hashCode()
        result = 31 * result + proxy.hashCode()
        return result
    }

    /** The values of [headers] are left out, because they can hold a login. */
    override fun toString(): String =
        "AdOptions(at=$at, filmLength=$filmLength, headers=${headers.keys}, maxWrappers=$maxWrappers, timeout=$timeout, " +
            "loadTimeout=$loadTimeout, maxVideoHeight=$maxVideoHeight, maxBitrate=$maxBitrate, reporter=$reporter, proxy=$proxy)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        at: Duration = this.at,
        filmLength: Duration? = this.filmLength,
        headers: Map<String, String> = this.headers,
        maxWrappers: Int = this.maxWrappers,
        timeout: Duration = this.timeout,
        loadTimeout: Duration = this.loadTimeout,
        maxVideoHeight: Int? = this.maxVideoHeight,
        maxBitrate: Long? = this.maxBitrate,
        reporter: AdReporter? = this.reporter,
        proxy: NetworkProxy? = this.proxy,
    ): AdOptions = AdOptions(at, filmLength, headers, maxWrappers, timeout, loadTimeout, maxVideoHeight, maxBitrate, reporter, proxy)

    public companion object {
        /** Options with each time in milliseconds. [atMillis] is [Long.MAX_VALUE] for after the film. For Java, which cannot make a [Duration]. */
        @kotlin.jvm.JvmStatic
        @kotlin.jvm.JvmOverloads
        @Throws(IllegalArgumentException::class)
        public fun ofMillis(
            atMillis: Long = 0L,
            filmLengthMillis: Long? = null,
            headers: Map<String, String> = emptyMap(),
            maxWrappers: Int = 5,
            timeoutMillis: Long = 5_000L,
            loadTimeoutMillis: Long = 15_000L,
            maxVideoHeight: Int? = 1080,
            maxBitrate: Long? = null,
            reporter: AdReporter? = null,
            proxy: NetworkProxy? = null,
        ): AdOptions = AdOptions(
            atMillis.milliseconds, filmLengthMillis?.milliseconds, headers, maxWrappers, timeoutMillis.milliseconds, loadTimeoutMillis.milliseconds,
            maxVideoHeight, maxBitrate, reporter, proxy,
        )
    }
}

/** Makes the calls that ads want when they play, in place of the player (#1593). See [AdOptions.reporter]. */
public fun interface AdReporter {
    /** Makes [call]. The next call waits until this returns, and an exception that it throws is ignored. */
    public suspend fun report(call: AdCall)

    public companion object {
        /** Makes no call at all. */
        public val None: AdReporter = AdReporter { }
    }
}

/**
 * One call that an ad wants.
 *
 * @property event what happened.
 * @property uri the address to call, with its placeholders, such as `[CACHEBUSTING]`, filled in.
 * @property ad the ad that wants it, or null when a break wants it, or an answer that gave no ad.
 */
public class AdCall internal constructor(
    public val event: AdEvent,
    public val uri: String,
    public val ad: Ad?,
) {
    override fun toString(): String = "AdCall(event=$event, uri=${shownUri(uri)}, ad=${ad?.id})"
}

/** What an ad server can ask to be told of. */
public enum class AdEvent {
    /** The ad showed. It is what an ad is paid for. */
    Impression,

    /** The picture of the ad showed. It comes with [Start]. */
    CreativeView,

    /** The ad started to play. */
    Start,

    /** A quarter of the ad played. */
    FirstQuartile,

    /** Half of the ad played. */
    Midpoint,

    /** Three quarters of the ad played. */
    ThirdQuartile,

    /** All of the ad played. */
    Complete,

    /** The ad played as far as [AdTracking.offset]. */
    Progress,

    /** The viewer skipped the ad. */
    Skip,

    /** The viewer paused the ad. */
    Pause,

    /** The ad plays on after a [Pause]. */
    Resume,

    /** The sound went off during the ad. */
    Mute,

    /** The sound came back during the ad. */
    Unmute,

    /** The viewer clicked on the ad. The app says so with [AdSchedule.reportClick]. */
    Click,

    /** The ad, or the answer that should have named one, failed. */
    Error,

    /** The first ad of a break is about to play. */
    BreakStart,

    /** The last ad of a break is over. */
    BreakEnd,
}

/**
 * An address that an ad wants called.
 *
 * @property event when to call it.
 * @property uri the address as the answer has it, with its placeholders.
 * @property offset how far the ad played by then, for [AdEvent.Progress], and null for the others.
 */
public class AdTracking internal constructor(
    public val event: AdEvent,
    public val uri: String,
    public val offset: Duration? = null,
    /** [offset] as a part of the ad's length, while that is not known yet. No ad holds one. */
    internal val share: Double? = null,
) {
    /** [offset] in milliseconds, or -1 for none. For Java, which cannot read a [Duration]. */
    public val offsetMillis: Long get() = offset?.inWholeMilliseconds ?: -1L

    override fun toString(): String = "AdTracking(event=$event, uri=${shownUri(uri)}, offset=$offset)"
}

/**
 * An ad that a server answered with, and the media file that was picked for it.
 *
 * @property id the server's own name for it, or null.
 * @property title its title, or null.
 * @property system the ad server that has it, or null.
 * @property media what plays.
 * @property duration its length, as the answer states it, or null.
 * @property skipAfter how much of it plays before the viewer may skip it, or null for never.
 * @property link the address that a click on the picture opens, or null. The player opens nothing itself.
 * @property tracking every address that the ad wants called, those of its wrappers included.
 */
public class Ad internal constructor(
    public val id: String?,
    public val title: String?,
    public val system: String?,
    public val media: MediaItem,
    public val duration: Duration?,
    public val skipAfter: Duration?,
    public val link: String?,
    public val tracking: List<AdTracking>,
) {
    /** [duration] in milliseconds, or -1 when the answer states none. For Java, which cannot read a [Duration]. */
    public val durationMillis: Long get() = duration?.inWholeMilliseconds ?: -1L

    /** [skipAfter] in milliseconds, or -1 for never. For Java, which cannot read a [Duration]. */
    public val skipAfterMillis: Long get() = skipAfter?.inWholeMilliseconds ?: -1L

    override fun toString(): String =
        "Ad(id=$id, title=$title, system=$system, media=$media, duration=$duration, skipAfter=$skipAfter, " +
            "link=${link?.let(::shownUri)}, tracking=${tracking.size})"
}

/**
 * The ads that play one after another at one place of the film.
 *
 * @property id the server's own name for the break, or null.
 * @property ads the ads, in the order in which they play.
 * @property interstitial the break as the player takes it. It plays once.
 * @property tracking the addresses that the break itself wants called.
 */
public class AdBreak internal constructor(
    public val id: String?,
    public val ads: List<Ad>,
    public val interstitial: Interstitial,
    public val tracking: List<AdTracking>,
) {
    override fun toString(): String = "AdBreak(id=$id, at=${interstitial.at}, ads=$ads)"
}

/**
 * Why an ad, or an answer, is not in the [AdSchedule].
 *
 * @property code the error code of VAST, such as 303 for a server with no ad.
 * @property message what happened, for a log.
 * @property breakId the VMAP break that it belongs to, or null.
 */
public class AdFailure internal constructor(
    public val code: Int,
    public val message: String,
    public val breakId: String?,
) {
    override fun toString(): String = "AdFailure(code=$code, message=$message, breakId=$breakId)"
}

/**
 * The ads of a film, as [KiteAds] read them.
 *
 * @property breaks the breaks that have an ad to play, by their place.
 * @property failures what did not work. The film plays all the same.
 */
public class AdSchedule internal constructor(
    public val breaks: List<AdBreak>,
    public val failures: List<AdFailure>,
    private val options: AdOptions,
) {
    /** The breaks as [MediaItem.interstitials] takes them. */
    public val interstitials: List<Interstitial> get() = breaks.map { it.interstitial }

    /**
     * [item] with the ads beside the interstitials that it already has. The player plays one interstitial at each
     * place, so an ad at the place of one that the item has already does not play.
     */
    public fun addTo(item: MediaItem): MediaItem = item.copy(interstitials = item.interstitials + interstitials)

    /** The ad that [playback] plays, or null when it is none of this schedule. */
    public fun adOf(playback: InterstitialPlayback): Ad? = breakOf(playback)?.ads?.getOrNull(playback.assetIndex)

    /**
     * Calls the addresses that the ads want while [player] plays them, until the caller is cancelled. Start it
     * before the item opens, and once for each schedule and player. A call that fails is not made again and stops nothing.
     *
     * An ad counts as shown once a part of it played, so one that never opens is reported as failed alone.
     */
    @Throws(CancellationException::class)
    public suspend fun track(player: KitePlayer): Unit = track(player.losslessEvents, player.interstitial, player.state)

    internal suspend fun track(
        events: kotlinx.coroutines.flow.Flow<PlayerEvent>,
        playing: kotlinx.coroutines.flow.Flow<InterstitialPlayback?>,
        states: kotlinx.coroutines.flow.Flow<io.github.yuroyami.kiteplayer.PlayerSnapshot>,
    ) = reporting { report -> AdTracker(this, report).run(events, playing, states) }

    /**
     * Tells the ad's servers that the viewer clicked on the ad that [playback] shows. The app opens
     * [InterstitialPlayback.link] itself. Does nothing for an ad of no server.
     */
    @Throws(CancellationException::class)
    public suspend fun reportClick(playback: InterstitialPlayback) {
        val ad = adOf(playback) ?: return
        reporting { report -> report.all(AdEvent.Click, ad, ad.tracking, playback) }
    }

    internal fun breakOf(playback: InterstitialPlayback): AdBreak? {
        val asked = playback.interstitial ?: return null
        // The app can have changed the rest of it, such as whether it plays once.
        val same = breaks.filter { it.interstitial.assets == asked.assets }
        return same.firstOrNull { it.interstitial.at == asked.at } ?: same.firstOrNull()
    }

    private suspend fun reporting(block: suspend (AdCalls) -> Unit) {
        options.reporter?.let { return block(AdCalls(it)) }
        val server = HttpAdServer(options.timeout, options.proxy)
        try {
            block(AdCalls(server))
        } finally {
            server.close()
        }
    }

    override fun toString(): String = "AdSchedule(breaks=$breaks, failures=$failures)"
}
