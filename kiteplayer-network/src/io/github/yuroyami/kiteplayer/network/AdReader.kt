package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.Interstitial
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.subtitle.xml.XmlElement
import io.github.yuroyami.kiteplayer.subtitle.xml.XmlMini
import io.github.yuroyami.kiteplayer.subtitle.xml.XmlSyntaxException
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The error codes of VAST that the player reports. */
internal object VastError {
    const val NO_XML = 100
    const val WRONG_ANSWER = 101
    const val WRONG_VERSION = 102
    const val NOT_LINEAR = 201
    const val WRAPPER = 300
    const val WRAPPER_SILENT = 301
    const val WRAPPER_LIMIT = 302
    const val NO_AD = 303
    const val NO_MEDIA = 403
    const val CANNOT_PLAY = 405
}

/** An answer, or an ad of one, that cannot be used. */
private class AdRefusal(val code: Int, message: String) : Exception(message)

/** Turns the answers of ad servers into an [AdSchedule] (#1593). */
internal class AdReader(private val options: AdOptions, private val server: AdServer, time: TimeSource = TimeSource.Monotonic) {
    private val calls = AdCalls(options.reporter ?: server)

    /** An answer can name so many servers that asking them all never ends, so one load has a limit of requests, of calls and of time. */
    private val requests = atomic(0)
    private val told = atomic(0)
    private val until = time.markNow() + options.loadTimeout

    /** What the wrappers around an answer add to each ad in it. */
    private class Around(
        val depth: Int = 0,
        /** The addresses that the wrappers want called for the ad. */
        val tracking: List<AdTracking> = emptyList(),
        /** False once a wrapper said that no other wrapper may follow. */
        val mayFollow: Boolean = true,
        /** False when only one ad that is no part of a pod may come. */
        val severalAds: Boolean = true,
    )

    private class Place(val at: Duration, val id: String?, val ads: List<Ad>, val tracking: List<AdTracking>)

    private class Found(val places: List<Place>, val failures: List<AdFailure>)

    suspend fun load(uri: String): AdSchedule {
        val failures = ArrayList<AdFailure>()
        val root = try {
            parsed(fetched(uri, options.headers))
        } catch (refusal: AdRefusal) {
            failures += AdFailure(refusal.code, refusal.message.orEmpty(), null)
            return scheduled(Found(emptyList(), failures))
        }
        return scheduled(answer(root, uri))
    }

    suspend fun read(xml: String, baseUri: String?): AdSchedule {
        val root = try {
            parsed(xml)
        } catch (refusal: AdRefusal) {
            return scheduled(Found(emptyList(), listOf(AdFailure(refusal.code, refusal.message.orEmpty(), null))))
        }
        return scheduled(answer(root, baseUri))
    }

    private suspend fun answer(root: XmlElement, base: String?): Found {
        if (root.name == "VMAP") return breaks(root, base)
        val failures = ArrayList<AdFailure>()
        val ads = ads(root, base, Around(), null, failures)
        return Found(listOf(Place(options.at, null, ads, emptyList())), failures)
    }

    /** One break at each place, because the player plays one interstitial there. */
    private fun scheduled(found: Found): AdSchedule {
        val length = options.filmLength
        val breaks = found.places.filter { it.ads.isNotEmpty() }
            .groupBy { place ->
                when {
                    place.at <= Duration.ZERO -> Duration.ZERO
                    length != null && place.at >= length -> Duration.INFINITE
                    else -> place.at
                }
            }
            .map { (at, places) ->
                val ads = places.flatMap { it.ads }
                AdBreak(
                    id = places.firstNotNullOfOrNull { it.id },
                    ads = ads,
                    interstitial = Interstitial(
                        at = at,
                        assets = ads.map { it.media },
                        once = true,
                        links = ads.map { it.link },
                        assetSkipAfter = ads.map { it.skipAfter ?: Duration.INFINITE },
                    ),
                    tracking = places.flatMap { it.tracking },
                )
            }
            .sortedBy { it.interstitial.at }
            .take(MAX_BREAKS)
        return AdSchedule(breaks, found.failures, options)
    }

    // VMAP: the breaks of a film.

    private suspend fun breaks(root: XmlElement, base: String?): Found = coroutineScope {
        val asking = Semaphore(BREAKS_AT_ONCE)
        val found = root.children("AdBreak").take(MAX_BREAKS).map { element -> async { asking.withPermit { oneBreak(element, base) } } }.awaitAll()
        Found(found.flatMap { it.places }, found.flatMap { it.failures })
    }

    private suspend fun oneBreak(element: XmlElement, base: String?): Found {
        val id = element.attr("breakId")?.trim()?.ifEmpty { null }
        val failures = ArrayList<AdFailure>()
        val tracking = tracking(element, base)
        suspend fun refused(code: Int, message: String): Found {
            failures += AdFailure(code, message, id)
            tellFailed(tracking, code)
            return Found(emptyList(), failures)
        }
        // A break of overlays alone has nothing that plays in place of the film.
        val types = element.attr("breakType").orEmpty().split(',').map { it.trim().lowercase() }
        if (types != listOf("") && "linear" !in types) return Found(emptyList(), emptyList())
        val offset = element.attr("timeOffset").orEmpty().trim()
        val at = place(offset) ?: return refused(VastError.WRONG_ANSWER, "a break at \"$offset\" has no place that the player knows")
        val source = element.child("AdSource") ?: return Found(emptyList(), emptyList())
        val several = source.flag("allowMultipleAds") ?: true
        val around = Around(severalAds = several, mayFollow = source.flag("followRedirects") ?: true)
        val answer = source.child("VASTAdData") ?: source.child("VASTData")
        val tag = source.child("AdTagURI")?.text?.trim().orEmpty()
        val ads = when {
            answer != null -> answer.child("VAST")?.let { ads(it, base, around, id, failures) }
                ?: return refused(VastError.WRONG_ANSWER, "the break holds no VAST answer")
            tag.isNotEmpty() -> {
                val uri = address(tag, base) ?: return refused(VastError.WRONG_ANSWER, "the break names no web address")
                val root = try {
                    parsed(fetched(uri, emptyMap()))
                } catch (refusal: AdRefusal) {
                    return refused(refusal.code, refusal.message.orEmpty())
                }
                ads(root, uri, around, id, failures)
            }
            else -> return refused(VastError.WRONG_ANSWER, "the break names no ads that the player can read")
        }
        val every = clock(element.attr("repeatAfter").orEmpty())?.takeIf { it >= 1.seconds }
        val length = options.filmLength
        val places = if (every == null || length == null || !at.isFinite()) {
            listOf(at)
        } else {
            generateSequence(at) { it + every }.takeWhile { it == at || it < length }.take(MAX_BREAKS).toList()
        }
        return Found(places.map { Place(it, id, ads, tracking) }, failures)
    }

    /** Where a VMAP break stands, or null for a place that cannot be known here. */
    private fun place(offset: String): Duration? = when {
        offset == "start" -> Duration.ZERO
        offset == "end" -> Duration.INFINITE
        share(offset) == 0.0 -> Duration.ZERO
        share(offset) == 1.0 -> Duration.INFINITE
        else -> offset(offset, options.filmLength)
    }

    // VAST: the ads of one break.

    /** The ads of the answer [root] in the order in which they play, or none. What is wrong goes into [failures] and to the servers. */
    private suspend fun ads(root: XmlElement, base: String?, around: Around, breakId: String?, failures: MutableList<AdFailure>): List<Ad> {
        suspend fun failed(code: Int, message: String, own: List<AdTracking> = emptyList()) {
            failures += AdFailure(code, message, breakId)
            tellFailed(own + around.tracking, code)
        }
        if (root.name != "VAST") {
            failed(if (root.name == "VideoAdServingTemplate") VastError.WRONG_VERSION else VastError.WRONG_ANSWER, "the answer is ${root.name} and not VAST 2 to 4")
            return emptyList()
        }
        val version = root.attr("version")?.trim()?.substringBefore('.')
        if (version != null && version !in setOf("2", "3", "4")) {
            failed(VastError.WRONG_VERSION, "the answer is VAST $version")
            return emptyList()
        }
        val all = root.children("Ad")
        if (all.isEmpty()) {
            failed(VastError.NO_AD, "the server has no ad", calls(root, "Error", AdEvent.Error, base))
            return emptyList()
        }

        /** The ads that [ad] gives, or null when it failed. */
        suspend fun use(ad: XmlElement): List<Ad>? {
            val body = ad.child("InLine") ?: ad.child("Wrapper")
            val errors = body?.let { calls(it, "Error", AdEvent.Error, base) }.orEmpty()
            return try {
                when {
                    body == null -> throw AdRefusal(VastError.WRONG_ANSWER, "an ad is neither one nor names another server")
                    body.name == "InLine" -> listOf(inLine(ad, body, base, around))
                    else -> behind(body, base, around, breakId, failures).ifEmpty { null }
                }
            } catch (refusal: AdRefusal) {
                failed(refusal.code, refusal.message.orEmpty(), errors)
                null
            }
        }

        // The ads with a number play one after another. Those without are for one that fails, or for no pod at all.
        val pod = if (around.severalAds) all.mapNotNull { ad -> ad.number()?.let { it to ad } }.sortedBy { it.first }.map { it.second } else emptyList()
        val spare = all.filter { it.number() == null }.ifEmpty { if (pod.isEmpty()) all else emptyList() }.take(MAX_ADS).toMutableList()
        suspend fun useSpare(): List<Ad>? {
            while (spare.isNotEmpty()) {
                val next = spare.removeAt(0)
                use(next)?.let { return it }
                if (!next.allowsFallback()) return null
            }
            return null
        }
        if (pod.isEmpty()) return useSpare().orEmpty()
        return pod.take(MAX_ADS).flatMap { ad -> use(ad) ?: (if (ad.allowsFallback()) useSpare() else null).orEmpty() }.take(MAX_ADS)
    }

    private fun XmlElement.number(): Int? = attr("sequence")?.trim()?.toIntOrNull()

    /** A wrapper can say that no other ad stands in when it gives none. */
    private fun XmlElement.allowsFallback(): Boolean = child("Wrapper")?.flag("fallbackOnNoAd") ?: true

    private fun inLine(ad: XmlElement, body: XmlElement, base: String?, around: Around): Ad {
        val linear = body.linears().firstOrNull { it.child("MediaFiles") != null }
            ?: throw AdRefusal(VastError.NOT_LINEAR, "the ad does not play in place of the film")
        val file = pick(linear.child("MediaFiles")?.children("MediaFile").orEmpty(), base)
            ?: throw AdRefusal(VastError.NO_MEDIA, "the ad has no media file that the player plays")
        val duration = linear.child("Duration")?.let { clock(it.text) }?.takeIf { it > Duration.ZERO }
        val clicks = linear.child("VideoClicks")
        return Ad(
            id = ad.attr("id")?.ifBlank { null },
            title = body.child("AdTitle")?.text?.trim()?.ifEmpty { null },
            system = body.child("AdSystem")?.text?.trim()?.ifEmpty { null },
            // An id of its own, so that a second schedule with the same file does not take this ad for one of its own.
            media = MediaItem(file, id = "ad-${Random.nextLong().toULong().toString(16)}"),
            duration = duration,
            skipAfter = linear.attr("skipoffset")?.let { offset(it, duration) },
            link = clicks?.child("ClickThrough")?.let { address(it.text, base) },
            tracking = (calls(body, "Impression", AdEvent.Impression, base) + calls(body, "Error", AdEvent.Error, base) +
                linearTracking(linear, base) + around.tracking).mapNotNull { it.within(duration) },
        )
    }

    /** The ads of the server that the wrapper [body] names. */
    private suspend fun behind(body: XmlElement, base: String?, around: Around, breakId: String?, failures: MutableList<AdFailure>): List<Ad> {
        if (around.depth >= options.maxWrappers || !around.mayFollow) {
            throw AdRefusal(VastError.WRAPPER_LIMIT, "more than ${around.depth} servers sent the ad on")
        }
        val uri = body.child("VASTAdTagURI")?.let { address(it.text, base) } ?: throw AdRefusal(VastError.WRAPPER, "a wrapper names no server")
        val own = calls(body, "Impression", AdEvent.Impression, base) + calls(body, "Error", AdEvent.Error, base) +
            body.linears().flatMap { linearTracking(it, base) }
        val root = parsed(fetched(uri, emptyMap()))
        return ads(
            root, uri,
            Around(
                around.depth + 1, own + around.tracking,
                mayFollow = body.flag("followAdditionalWrappers") ?: true,
                severalAds = around.severalAds && body.flag("allowMultipleAds") ?: false,
            ),
            breakId, failures,
        )
    }

    private fun XmlElement.linears(): List<XmlElement> = child("Creatives")?.children("Creative").orEmpty().mapNotNull { it.child("Linear") }

    /** The media file for this device: a stream that fits itself to the network, or else the best one within the limits. */
    private fun pick(files: List<XmlElement>, base: String?): String? {
        class File(val uri: String, val streams: Boolean, val height: Int, val bitrate: Long)

        val known = files.mapNotNull { file ->
            val uri = address(file.text, base) ?: return@mapNotNull null
            val type = file.attr("type").orEmpty().trim().lowercase()
            // One with a framework is a program and no media. Some servers write the name of the format there.
            val framework = file.attr("apiFramework").orEmpty().trim()
            if ((framework.isNotEmpty() && !framework.equals("VAST", ignoreCase = true)) || !plays(type)) return@mapNotNull null
            val rate = file.attr("bitrate")?.trim()?.toLongOrNull() ?: file.attr("maxBitrate")?.trim()?.toLongOrNull() ?: 0L
            File(uri, "mpegurl" in type || type in STREAMS, file.attr("height")?.trim()?.toIntOrNull() ?: 0, rate * 1_000)
        }
        known.firstOrNull { it.streams }?.let { return it.uri }
        val order = compareBy<File>({ it.height }, { it.bitrate })
        return known.filter { it.height <= (options.maxVideoHeight ?: Int.MAX_VALUE) && it.bitrate <= (options.maxBitrate ?: Long.MAX_VALUE) }
            .maxWithOrNull(order)?.uri
            ?: known.minWithOrNull(order)?.uri
    }

    private fun plays(type: String): Boolean =
        type.isEmpty() || type.startsWith("video/") || type.startsWith("audio/") || "mpegurl" in type || type in STREAMS

    // The parts that both formats share.

    private fun linearTracking(linear: XmlElement, base: String?): List<AdTracking> =
        tracking(linear, base) + linear.child("VideoClicks")?.let { calls(it, "ClickTracking", AdEvent.Click, base) }.orEmpty()

    /** The calls that the `TrackingEvents` of [element] name. */
    private fun tracking(element: XmlElement, base: String?): List<AdTracking> =
        element.child("TrackingEvents")?.children("Tracking").orEmpty().mapNotNull { each ->
            val event = EVENTS[each.attr("event")?.trim()?.lowercase()] ?: return@mapNotNull null
            val uri = address(each.text, base) ?: return@mapNotNull null
            if (event != AdEvent.Progress) return@mapNotNull AdTracking(event, uri)
            val offset = each.attr("offset").orEmpty()
            val share = share(offset)
            AdTracking(event, uri, (if (share == null) clock(offset) else Duration.ZERO) ?: return@mapNotNull null, share)
        }

    /** This call with its place in an ad that is [duration] long, or null when its place is a share of a length that nobody states. */
    private fun AdTracking.within(duration: Duration?): AdTracking? =
        if (share == null) this else duration?.let { AdTracking(event, uri, it * share) }

    private fun calls(element: XmlElement, name: String, event: AdEvent, base: String?): List<AdTracking> =
        element.children(name).mapNotNull { each -> address(each.text, base)?.let { AdTracking(event, it) } }

    private suspend fun tellFailed(tracking: List<AdTracking>, code: Int) {
        for (each in tracking) if (each.event == AdEvent.Error && told.incrementAndGet() <= MAX_CALLS) calls.one(each, null, error = code)
    }

    private suspend fun fetched(uri: String, headers: Map<String, String>): String = try {
        if (requests.incrementAndGet() > MAX_REQUESTS) throw AdRefusal(VastError.WRAPPER_LIMIT, "the ads took more than $MAX_REQUESTS requests")
        val left = -until.elapsedNow()
        if (left <= Duration.ZERO) throw AdServerSilent("the ads took more than ${options.loadTimeout}")
        withTimeoutOrNull(left) { server.read(filledIn(uri), headers) } ?: throw AdServerSilent("the ads took more than ${options.loadTimeout}")
    } catch (refusal: AdRefusal) {
        throw refusal
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        throw AdRefusal(VastError.WRAPPER_SILENT, "${shownUri(uri)}: ${failure.message ?: failure::class.simpleName}")
    }

    private fun parsed(xml: String): XmlElement = try {
        XmlMini.parse(xml.trim(), XmlMini.Limits(maxLength = MAX_LENGTH))
    } catch (failure: XmlSyntaxException) {
        throw AdRefusal(VastError.NO_XML, "the answer is no XML: ${failure.message}")
    }

    /** The web address that [text] names, or null for none. No other kind is read, so an answer cannot name a file of the device. */
    private fun address(text: String, base: String?): String? {
        val named = text.trim().ifEmpty { return null }
        val whole = if (isWeb(named)) named else base?.let { resolveReference(it, named).firstOrNull() }
        return whole?.takeIf(::isWeb)
    }

    private fun isWeb(uri: String): Boolean = uri.startsWith("https://", ignoreCase = true) || uri.startsWith("http://", ignoreCase = true)

    /** A time of the clock, or a percentage of [duration], or null for neither. */
    private fun offset(text: String, duration: Duration?): Duration? {
        val share = share(text) ?: return clock(text)
        return duration?.times(share)
    }

    /** The part of the whole that a text such as `25%` names, from 0 to 1, or null for another text. */
    private fun share(text: String): Double? =
        text.trim().takeIf { it.endsWith('%') }?.dropLast(1)?.toDoubleOrNull()?.takeIf { it in 0.0..100.0 }?.div(100)

    private fun XmlElement.flag(name: String): Boolean? = when (attr(name)?.trim()?.lowercase()) {
        "1", "true" -> true
        "0", "false" -> false
        else -> null
    }

    private companion object {
        const val MAX_LENGTH = 4 * 1024 * 1024
        const val MAX_REQUESTS = 100
        const val MAX_CALLS = 200

        /** More than any film has, so an answer cannot make the player ask without end. */
        const val MAX_BREAKS = 200
        const val MAX_ADS = 50
        const val BREAKS_AT_ONCE = 4
        val STREAMS = setOf("application/dash+xml", "application/vnd.ms-sstr+xml")
        val EVENTS = mapOf(
            "creativeview" to AdEvent.CreativeView, "start" to AdEvent.Start, "firstquartile" to AdEvent.FirstQuartile,
            "midpoint" to AdEvent.Midpoint, "thirdquartile" to AdEvent.ThirdQuartile, "complete" to AdEvent.Complete,
            "progress" to AdEvent.Progress, "skip" to AdEvent.Skip, "pause" to AdEvent.Pause, "resume" to AdEvent.Resume,
            "mute" to AdEvent.Mute, "unmute" to AdEvent.Unmute, "breakstart" to AdEvent.BreakStart, "breakend" to AdEvent.BreakEnd,
            "error" to AdEvent.Error,
        )
    }
}

/** A time as VAST and VMAP write it, `HH:MM:SS` or `HH:MM:SS.mmm`, or null for anything else. */
internal fun clock(text: String): Duration? {
    val parts = text.trim().split(':')
    if (parts.size != 3) return null
    val hours = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
    val minutes = parts[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
    val seconds = parts[2].toDoubleOrNull()?.takeIf { it >= 0.0 && it < 60.0 } ?: return null
    return hours.hours + minutes.minutes + seconds.seconds
}
