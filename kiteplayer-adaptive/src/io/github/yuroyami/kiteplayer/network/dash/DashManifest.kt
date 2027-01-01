@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.spi.CaptionServiceInfo
import io.github.yuroyami.kiteplayer.spi.LiveLimits
import io.github.yuroyami.kiteplayer.DashEvent
import io.github.yuroyami.kiteplayer.network.xml.XmlElement
import io.github.yuroyami.kiteplayer.network.xml.XmlLimits
import io.github.yuroyami.kiteplayer.network.xml.XmlMini
import kotlin.jvm.JvmSynthetic
import kotlin.math.round
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration.Companion.microseconds

/**
 * A DASH MPD parsed in pure commonMain Kotlin, because libxml2 was refused as a dependency.
 * The model keeps what segment resolution needs and nothing else:
 * periods, adaptation sets, representations, the three segment addressing forms (template
 * with number or timeline, an explicit list, and one file with a segment index), BaseURL
 * chains, and the clock of a live presentation.
 *
 * Honest scope, stated where it is true: static (VOD) presentations resolve fully. A dynamic
 * (live) manifest parses with its clock, and the DASH door plays it when HLS can carry its
 * segments; [DashManifestParser.segmentPlan] still refuses it. Several Periods play joined when
 * HLS can carry every one of them (#403). Xlink is out of this tier, and an encrypted set is
 * parsed for its `ContentProtection` schemes and key ids, so the door can refuse it (#404) or open it
 * with the keys of the item (#1514).
 */
public class DashManifest(
    public val isDynamic: Boolean,
    /** mediaPresentationDuration, microseconds, null when absent (live). */
    public val durationMicros: Long?,
    public val periods: List<DashPeriod>,
    /** The manifest-level BaseURL chain already applied onto the fetch URL. */
    public val baseUrl: String,
    /** availabilityStartTime, in microseconds since 1970 UTC: the moment a live presentation's time 0 became available. */
    public val availabilityStartTimeMicros: Long? = null,
    /** minimumUpdatePeriod, microseconds: how long a live manifest stays current before it is fetched again. */
    public val minimumUpdatePeriodMicros: Long? = null,
    /** timeShiftBufferDepth, microseconds: how far behind the live edge a live presentation's segments stay available. */
    public val timeShiftBufferDepthMicros: Long? = null,
    /** suggestedPresentationDelay, microseconds: how far behind the live edge the manifest asks a player to play. */
    public val suggestedPresentationDelayMicros: Long? = null,
    /**
     * The `Location` element, resolved: where a live manifest is to be fetched from from now on,
     * or null when it names none or one the policy refuses.
     */
    public val location: String? = null,
    /**
     * The `UTCTiming` elements, in the manifest's order of preference: where a player reads the
     * time of day that a live manifest's clock counts against, rather than trusting the device's.
     */
    public val utcTimings: List<DashUtcTiming> = emptyList(),
    /**
     * Every base address that the manifest names other locations for (#440): several `BaseURL`
     * elements at one level, which ISO/IEC 23009-1, 5.6 makes alternative locations of the same
     * segments, as broadcasters use them to fail over from one network to another. Empty for a
     * manifest that names one location at every level, which is most of them. With [contentSteering],
     * a single location with a `serviceLocation` is listed too, because the service can add others to it (#1583).
     */
    public val alternativeBaseUrls: List<DashBaseUrls> = emptyList(),
    /** The `ContentSteering` element: where the service says which location to read from (#1426), or null. */
    public val contentSteering: DashContentSteering? = null,
) {
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        isDynamic: Boolean,
        durationMicros: Long?,
        periods: List<DashPeriod>,
        baseUrl: String,
        availabilityStartTimeMicros: Long? = null,
        minimumUpdatePeriodMicros: Long? = null,
        timeShiftBufferDepthMicros: Long? = null,
        suggestedPresentationDelayMicros: Long? = null,
        location: String? = null,
        utcTimings: List<DashUtcTiming> = emptyList(),
        alternativeBaseUrls: List<DashBaseUrls> = emptyList(),
    ) : this(isDynamic, durationMicros, periods, baseUrl, availabilityStartTimeMicros, minimumUpdatePeriodMicros, timeShiftBufferDepthMicros, suggestedPresentationDelayMicros, location, utcTimings, alternativeBaseUrls, null)

    /**
     * `Latency@target` of the `ServiceDescription`, in microseconds: how far behind the time of day
     * a low-latency service asks to be played (#1406), or null. It takes no part in [equals].
     */
    internal var latencyTargetMicros: Long? = null

    /** `Latency@min`, `Latency@max` and `PlaybackRate` of the same description (#1582), or null. It takes no part in [equals]. */
    internal var latencyLimits: LiveLimits? = null

    /** What [untilProtected] left out behind the last Period (#1522), or null. It takes no part in [equals]. */
    internal var protectedEnd: DashProtectedEnd? = null

    /** The live manifest as the server wrote it, when it still names Periods to load from another address (#1584). */
    internal var unloaded: DashManifest? = null

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashManifest) return false
        return isDynamic == other.isDynamic &&
            durationMicros == other.durationMicros &&
            periods == other.periods &&
            baseUrl == other.baseUrl &&
            availabilityStartTimeMicros == other.availabilityStartTimeMicros &&
            minimumUpdatePeriodMicros == other.minimumUpdatePeriodMicros &&
            timeShiftBufferDepthMicros == other.timeShiftBufferDepthMicros &&
            suggestedPresentationDelayMicros == other.suggestedPresentationDelayMicros &&
            location == other.location &&
            utcTimings == other.utcTimings &&
            alternativeBaseUrls == other.alternativeBaseUrls &&
            contentSteering == other.contentSteering
    }

    override fun hashCode(): Int {
        var result = isDynamic.hashCode()
        result = 31 * result + durationMicros.hashCode()
        result = 31 * result + periods.hashCode()
        result = 31 * result + baseUrl.hashCode()
        result = 31 * result + availabilityStartTimeMicros.hashCode()
        result = 31 * result + minimumUpdatePeriodMicros.hashCode()
        result = 31 * result + timeShiftBufferDepthMicros.hashCode()
        result = 31 * result + suggestedPresentationDelayMicros.hashCode()
        result = 31 * result + location.hashCode()
        result = 31 * result + utcTimings.hashCode()
        result = 31 * result + alternativeBaseUrls.hashCode()
        result = 31 * result + contentSteering.hashCode()
        return result
    }

    override fun toString(): String =
        "DashManifest(isDynamic=$isDynamic, durationMicros=$durationMicros, periods=$periods, " +
            "baseUrl=$baseUrl, availabilityStartTimeMicros=$availabilityStartTimeMicros, " +
            "minimumUpdatePeriodMicros=$minimumUpdatePeriodMicros, " +
            "timeShiftBufferDepthMicros=$timeShiftBufferDepthMicros, " +
            "suggestedPresentationDelayMicros=$suggestedPresentationDelayMicros, location=$location, " +
            "utcTimings=$utcTimings, alternativeBaseUrls=$alternativeBaseUrls, " +
            "contentSteering=$contentSteering)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        isDynamic: Boolean = this.isDynamic,
        durationMicros: Long? = this.durationMicros,
        periods: List<DashPeriod> = this.periods,
        baseUrl: String = this.baseUrl,
        availabilityStartTimeMicros: Long? = this.availabilityStartTimeMicros,
        minimumUpdatePeriodMicros: Long? = this.minimumUpdatePeriodMicros,
        timeShiftBufferDepthMicros: Long? = this.timeShiftBufferDepthMicros,
        suggestedPresentationDelayMicros: Long? = this.suggestedPresentationDelayMicros,
        location: String? = this.location,
        utcTimings: List<DashUtcTiming> = this.utcTimings,
        alternativeBaseUrls: List<DashBaseUrls> = this.alternativeBaseUrls,
        contentSteering: DashContentSteering? = this.contentSteering,
    ): DashManifest = DashManifest(
        isDynamic = isDynamic,
        durationMicros = durationMicros,
        periods = periods,
        baseUrl = baseUrl,
        availabilityStartTimeMicros = availabilityStartTimeMicros,
        minimumUpdatePeriodMicros = minimumUpdatePeriodMicros,
        timeShiftBufferDepthMicros = timeShiftBufferDepthMicros,
        suggestedPresentationDelayMicros = suggestedPresentationDelayMicros,
        location = location,
        utcTimings = utcTimings,
        alternativeBaseUrls = alternativeBaseUrls,
        contentSteering = contentSteering,
    ).also {
        it.latencyTargetMicros = latencyTargetMicros
        it.latencyLimits = latencyLimits
        it.protectedEnd = protectedEnd
        it.unloaded = unloaded
    }

    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        isDynamic: Boolean = this.isDynamic,
        durationMicros: Long? = this.durationMicros,
        periods: List<DashPeriod> = this.periods,
        baseUrl: String = this.baseUrl,
        availabilityStartTimeMicros: Long? = this.availabilityStartTimeMicros,
        minimumUpdatePeriodMicros: Long? = this.minimumUpdatePeriodMicros,
        timeShiftBufferDepthMicros: Long? = this.timeShiftBufferDepthMicros,
        suggestedPresentationDelayMicros: Long? = this.suggestedPresentationDelayMicros,
        location: String? = this.location,
        utcTimings: List<DashUtcTiming> = this.utcTimings,
        alternativeBaseUrls: List<DashBaseUrls> = this.alternativeBaseUrls,
    ): DashManifest = copy(
        isDynamic = isDynamic,
        durationMicros = durationMicros,
        periods = periods,
        baseUrl = baseUrl,
        availabilityStartTimeMicros = availabilityStartTimeMicros,
        minimumUpdatePeriodMicros = minimumUpdatePeriodMicros,
        timeShiftBufferDepthMicros = timeShiftBufferDepthMicros,
        suggestedPresentationDelayMicros = suggestedPresentationDelayMicros,
        location = location,
        utcTimings = utcTimings,
        alternativeBaseUrls = alternativeBaseUrls,
        contentSteering = this.contentSteering,
    )
}

/**
 * A manifest's `ContentSteering` element (#1426). [url] is the steering file's address, resolved and
 * allowed by the policy. [defaultServiceLocations] are the locations to start on when the file
 * cannot be read, the first one that the manifest has.
 */
public class DashContentSteering(
    public val url: String,
    public val defaultServiceLocations: List<String> = emptyList(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashContentSteering) return false
        return url == other.url &&
            defaultServiceLocations == other.defaultServiceLocations
    }

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + defaultServiceLocations.hashCode()
        return result
    }

    override fun toString(): String =
        "DashContentSteering(url=$url, defaultServiceLocations=$defaultServiceLocations)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        url: String = this.url,
        defaultServiceLocations: List<String> = this.defaultServiceLocations,
    ): DashContentSteering = DashContentSteering(
        url = url,
        defaultServiceLocations = defaultServiceLocations,
    )
}

/**
 * One base address and its other locations (#440). [primary] is the resolved base that the
 * segments' addresses below it are built from, and [locations] every location of the same
 * segments, [primary] first, in the order the manifest asks for: DVB's priority, the lowest first,
 * then its weight, the highest first, then the document's order.
 */
public class DashBaseUrls(public val primary: String, public val locations: List<DashBaseUrl>) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashBaseUrls) return false
        return primary == other.primary &&
            locations == other.locations
    }

    override fun hashCode(): Int {
        var result = primary.hashCode()
        result = 31 * result + locations.hashCode()
        return result
    }

    override fun toString(): String =
        "DashBaseUrls(primary=$primary, locations=$locations)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        primary: String = this.primary,
        locations: List<DashBaseUrl> = this.locations,
    ): DashBaseUrls = DashBaseUrls(
        primary = primary,
        locations = locations,
    )
}

/**
 * One location of a manifest's segments, resolved. [serviceLocation] names the network it is on,
 * so a player that loses one location leaves the others on the same network for last; [priority]
 * and [weight] are DVB-DASH's (ETSI TS 103 285, 10.8.2.1), null when the manifest states none, which
 * DVB reads as 1.
 */
public class DashBaseUrl(
    public val url: String,
    public val serviceLocation: String? = null,
    public val priority: Int? = null,
    public val weight: Int? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashBaseUrl) return false
        return url == other.url &&
            serviceLocation == other.serviceLocation &&
            priority == other.priority &&
            weight == other.weight
    }

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + serviceLocation.hashCode()
        result = 31 * result + priority.hashCode()
        result = 31 * result + weight.hashCode()
        return result
    }

    override fun toString(): String =
        "DashBaseUrl(url=$url, serviceLocation=$serviceLocation, priority=$priority, " +
            "weight=$weight)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        url: String = this.url,
        serviceLocation: String? = this.serviceLocation,
        priority: Int? = this.priority,
        weight: Int? = this.weight,
    ): DashBaseUrl = DashBaseUrl(
        url = url,
        serviceLocation = serviceLocation,
        priority = priority,
        weight = weight,
    )
}

/**
 * One `UTCTiming` element (ISO/IEC 23009-1, 5.8.4.11): a [schemeIdUri] that says how to read the
 * time, such as `urn:mpeg:dash:utc:http-xsdate:2014` or `urn:mpeg:dash:utc:direct:2014`, and its
 * [value], an address to fetch or the time itself.
 */
public data class DashUtcTiming(val schemeIdUri: String, val value: String)

/** One `Period` of a manifest, with its BaseURL already resolved. */
public class DashPeriod(
    public val baseUrl: String,
    public val durationMicros: Long?,
    public val adaptationSets: List<DashAdaptationSet>,
    /** start, microseconds from the presentation's time 0, or null when the Period does not state it. */
    public val startMicros: Long? = null,
    /** id, which names the same Period across the fetches of a live manifest, or null. */
    public val id: String? = null,
    /**
     * The events of the Period's `EventStream` elements (#702), each with its
     * [DashEvent.position] counted from the Period's start, its stream's
     * `presentationTimeOffset` taken off. Empty when the Period has none.
     */
    public val events: List<DashEvent> = emptyList(),
) {
    /** Where the content of this Period is, when the manifest names an address for it (#1584), or null. */
    internal var remote: DashRemote? = null

    /** Whether [DashRemotePeriods] left [remote] to be loaded when this Period is about to play. */
    internal var loadsLater: Boolean = false

    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        baseUrl: String,
        durationMicros: Long?,
        adaptationSets: List<DashAdaptationSet>,
        startMicros: Long? = null,
        id: String? = null,
    ) : this(baseUrl, durationMicros, adaptationSets, startMicros, id, emptyList())

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashPeriod) return false
        return baseUrl == other.baseUrl &&
            durationMicros == other.durationMicros &&
            adaptationSets == other.adaptationSets &&
            startMicros == other.startMicros &&
            id == other.id &&
            events == other.events
    }

    override fun hashCode(): Int {
        var result = baseUrl.hashCode()
        result = 31 * result + durationMicros.hashCode()
        result = 31 * result + adaptationSets.hashCode()
        result = 31 * result + startMicros.hashCode()
        result = 31 * result + id.hashCode()
        result = 31 * result + events.hashCode()
        return result
    }

    override fun toString(): String =
        "DashPeriod(baseUrl=$baseUrl, durationMicros=$durationMicros, " +
            "adaptationSets=$adaptationSets, startMicros=$startMicros, id=$id, events=$events)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        baseUrl: String = this.baseUrl,
        durationMicros: Long? = this.durationMicros,
        adaptationSets: List<DashAdaptationSet> = this.adaptationSets,
        startMicros: Long? = this.startMicros,
        id: String? = this.id,
        events: List<DashEvent> = this.events,
    ): DashPeriod = DashPeriod(
        baseUrl = baseUrl,
        durationMicros = durationMicros,
        adaptationSets = adaptationSets,
        startMicros = startMicros,
        id = id,
        events = events,
    ).also {
        it.remote = remote
        it.loadsLater = loadsLater
    }

    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        baseUrl: String = this.baseUrl,
        durationMicros: Long? = this.durationMicros,
        adaptationSets: List<DashAdaptationSet> = this.adaptationSets,
        startMicros: Long? = this.startMicros,
        id: String? = this.id,
    ): DashPeriod = copy(baseUrl, durationMicros, adaptationSets, startMicros, id, events)
}

/** One `AdaptationSet`: the interchangeable representations of one kind of content. */
public class DashAdaptationSet(
    public val contentType: String?,
    public val mimeType: String?,
    public val segmentTemplate: DashSegmentTemplate?,
    public val representations: List<DashRepresentation>,
    /** lang, the RFC 5646 language of the set, or null. */
    public val lang: String? = null,
    /** id, which names the same content across Periods (ISO/IEC 23009-1, 5.3.3.1), or null. */
    public val id: String? = null,
    /** The text of the set's first `Label` element, a name to show for it, or null. */
    public val label: String? = null,
    /**
     * The values of the set's `Role` elements in the DASH role scheme (`urn:mpeg:dash:role:2011`),
     * such as `main`, `alternate`, `commentary`, `subtitle`, `caption` or `forced-subtitle`.
     */
    public val roles: List<String> = emptyList(),
    /**
     * The `schemeIdUri` of every `ContentProtection` element of the set and of its
     * representations: empty for content that is not encrypted.
     */
    public val contentProtectionSchemes: List<String> = emptyList(),
    /**
     * The `schemeIdUri` of every `InbandEventStream` element of the set and of its
     * representations (#702): the schemes of the `emsg` boxes in its segments that the player
     * announces. Empty when the set declares none, and then no `emsg` box is read.
     */
    public val inbandEventSchemes: List<String> = emptyList(),
    /**
     * The `id` of every set that the set's `urn:mpeg:dash:adaptation-set-switching:2016` property
     * names (ISO/IEC 23009-1, 5.3.3.5): the sets a player may switch to from this one, as from one
     * quality to another.
     */
    public val switchableSetIds: List<String> = emptyList(),
    /** The `value` of every `Viewpoint` element of the set, which tells one camera from another. */
    public val viewpoints: List<String> = emptyList(),
) {
    /** The key id that keeps this protected set from playing, when the item has keys and not that one (#1514). It takes no part in [equals]. */
    internal var missingKeyId: String? = null

    /** The closed captions inside the pictures of the set (#1643). It takes no part in [equals]. */
    internal var captionServices: List<CaptionServiceInfo> = emptyList()

    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        contentType: String?,
        mimeType: String?,
        segmentTemplate: DashSegmentTemplate?,
        representations: List<DashRepresentation>,
        lang: String? = null,
        id: String? = null,
        label: String? = null,
        roles: List<String> = emptyList(),
        contentProtectionSchemes: List<String> = emptyList(),
    ) : this(contentType, mimeType, segmentTemplate, representations, lang, id, label, roles, contentProtectionSchemes, emptyList())

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashAdaptationSet) return false
        return contentType == other.contentType &&
            mimeType == other.mimeType &&
            segmentTemplate == other.segmentTemplate &&
            representations == other.representations &&
            lang == other.lang &&
            id == other.id &&
            label == other.label &&
            roles == other.roles &&
            contentProtectionSchemes == other.contentProtectionSchemes &&
            inbandEventSchemes == other.inbandEventSchemes &&
            switchableSetIds == other.switchableSetIds &&
            viewpoints == other.viewpoints
    }

    override fun hashCode(): Int {
        var result = contentType.hashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + segmentTemplate.hashCode()
        result = 31 * result + representations.hashCode()
        result = 31 * result + lang.hashCode()
        result = 31 * result + id.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + roles.hashCode()
        result = 31 * result + contentProtectionSchemes.hashCode()
        result = 31 * result + inbandEventSchemes.hashCode()
        result = 31 * result + switchableSetIds.hashCode()
        result = 31 * result + viewpoints.hashCode()
        return result
    }

    override fun toString(): String =
        "DashAdaptationSet(contentType=$contentType, mimeType=$mimeType, " +
            "segmentTemplate=$segmentTemplate, representations=$representations, lang=$lang, id=$id, " +
            "label=$label, roles=$roles, contentProtectionSchemes=$contentProtectionSchemes, " +
            "inbandEventSchemes=$inbandEventSchemes, " +
            "switchableSetIds=$switchableSetIds, viewpoints=$viewpoints)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        contentType: String? = this.contentType,
        mimeType: String? = this.mimeType,
        segmentTemplate: DashSegmentTemplate? = this.segmentTemplate,
        representations: List<DashRepresentation> = this.representations,
        lang: String? = this.lang,
        id: String? = this.id,
        label: String? = this.label,
        roles: List<String> = this.roles,
        contentProtectionSchemes: List<String> = this.contentProtectionSchemes,
        inbandEventSchemes: List<String> = this.inbandEventSchemes,
        switchableSetIds: List<String> = this.switchableSetIds,
        viewpoints: List<String> = this.viewpoints,
    ): DashAdaptationSet = DashAdaptationSet(
        contentType = contentType,
        mimeType = mimeType,
        segmentTemplate = segmentTemplate,
        representations = representations,
        lang = lang,
        id = id,
        label = label,
        roles = roles,
        contentProtectionSchemes = contentProtectionSchemes,
        inbandEventSchemes = inbandEventSchemes,
        switchableSetIds = switchableSetIds,
        viewpoints = viewpoints,
    ).also { it.captionServices = captionServices }

    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        contentType: String? = this.contentType,
        mimeType: String? = this.mimeType,
        segmentTemplate: DashSegmentTemplate? = this.segmentTemplate,
        representations: List<DashRepresentation> = this.representations,
        lang: String? = this.lang,
        id: String? = this.id,
        label: String? = this.label,
        roles: List<String> = this.roles,
        contentProtectionSchemes: List<String> = this.contentProtectionSchemes,
    ): DashAdaptationSet = copy(contentType, mimeType, segmentTemplate, representations, lang, id, label, roles, contentProtectionSchemes, inbandEventSchemes)
}

/** One `Representation`: one encoding of the content, with its segments addressed by a template or a list. */
public class DashRepresentation(
    public val id: String?,
    public val bandwidth: Long,
    public val codecs: String?,
    public val mimeType: String?,
    public val width: Int?,
    public val height: Int?,
    public val baseUrl: String,
    public val segmentTemplate: DashSegmentTemplate?,
    /** SegmentList media URLs, already base-resolved, in order. */
    public val segmentUrls: List<String>,
    /** SegmentList initialization URL, base-resolved. */
    public val initializationUrl: String?,
    /** frameRate, of the representation or else its set, in frames per second, or null. */
    public val frameRate: Double? = null,
    /** The SegmentList in force, with its byte ranges and its timing, or null without one. */
    public val segmentList: DashSegmentList? = null,
    /** The SegmentBase in force, for one file whose segment index names its segments, or null without one. */
    public val segmentBase: DashSegmentBase? = null,
    /**
     * The number of audio channels its `AudioChannelConfiguration` states, of the representation
     * or else its set, in the schemes that state a count, or null.
     */
    public val audioChannels: Int? = null,
    /**
     * The picture's dynamic range as HLS names it, `PQ` or `HLG`, from the
     * `urn:mpeg:mpegB:cicp:TransferCharacteristics` property of the representation or else its set
     * (#447), or null for standard range and for a manifest that states nothing.
     */
    public val videoRange: String? = null,
    /**
     * The grid of a thumbnail image, columns by rows of tiles, from the DASH-IF
     * `http://dashif.org/thumbnail_tile` property of the representation or else its set (#433), or
     * null for a representation that is not one.
     */
    public val tiles: DashTiles? = null,
    /**
     * The sample rate of its sound, from `audioSamplingRate` of the representation or else its set,
     * in hertz, or null. A rate stated as a range gives its first value.
     */
    public val audioSamplingRate: Int? = null,
) {
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        id: String?,
        bandwidth: Long,
        codecs: String?,
        mimeType: String?,
        width: Int?,
        height: Int?,
        baseUrl: String,
        segmentTemplate: DashSegmentTemplate?,
        segmentUrls: List<String>,
        initializationUrl: String?,
        frameRate: Double? = null,
        segmentList: DashSegmentList? = null,
        segmentBase: DashSegmentBase? = null,
        audioChannels: Int? = null,
        videoRange: String? = null,
        tiles: DashTiles? = null,
    ) : this(
        id, bandwidth, codecs, mimeType, width, height, baseUrl, segmentTemplate, segmentUrls, initializationUrl,
        frameRate, segmentList, segmentBase, audioChannels, videoRange, tiles, null,
    )

    /**
     * How long before it is complete a segment may be asked for, in microseconds (#1406): the sum of
     * the `availabilityTimeOffset` of its `BaseURL` and of its segment element.
     * [DashManifestParser.WHOLE_AHEAD_MICROS]
     * stands for `INF`. It takes no part in [equals], and neither does [arrivesWhileWritten].
     */
    internal var availableEarlyMicros: Long = 0L

    /** Whether `availabilityTimeComplete` is false: the server sends such a segment as it is written (#1406). */
    internal var arrivesWhileWritten: Boolean = false

    /**
     * The key ids that the `cenc:default_KID` of the `ContentProtection` of the representation, or
     * else of its set, states, each in 32 lower case hexadecimal digits (#1514). It takes no part in
     * [equals].
     */
    internal var protectionKeyIds: List<String> = emptyList()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashRepresentation) return false
        return id == other.id &&
            bandwidth == other.bandwidth &&
            codecs == other.codecs &&
            mimeType == other.mimeType &&
            width == other.width &&
            height == other.height &&
            baseUrl == other.baseUrl &&
            segmentTemplate == other.segmentTemplate &&
            segmentUrls == other.segmentUrls &&
            initializationUrl == other.initializationUrl &&
            frameRate == other.frameRate &&
            segmentList == other.segmentList &&
            segmentBase == other.segmentBase &&
            audioChannels == other.audioChannels &&
            videoRange == other.videoRange &&
            tiles == other.tiles &&
            audioSamplingRate == other.audioSamplingRate
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + bandwidth.hashCode()
        result = 31 * result + codecs.hashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + width.hashCode()
        result = 31 * result + height.hashCode()
        result = 31 * result + baseUrl.hashCode()
        result = 31 * result + segmentTemplate.hashCode()
        result = 31 * result + segmentUrls.hashCode()
        result = 31 * result + initializationUrl.hashCode()
        result = 31 * result + frameRate.hashCode()
        result = 31 * result + segmentList.hashCode()
        result = 31 * result + segmentBase.hashCode()
        result = 31 * result + audioChannels.hashCode()
        result = 31 * result + videoRange.hashCode()
        result = 31 * result + tiles.hashCode()
        result = 31 * result + audioSamplingRate.hashCode()
        return result
    }

    override fun toString(): String =
        "DashRepresentation(id=$id, bandwidth=$bandwidth, codecs=$codecs, mimeType=$mimeType, " +
            "width=$width, height=$height, baseUrl=$baseUrl, segmentTemplate=$segmentTemplate, " +
            "segmentUrls=$segmentUrls, initializationUrl=$initializationUrl, frameRate=$frameRate, " +
            "segmentList=$segmentList, segmentBase=$segmentBase, audioChannels=$audioChannels, " +
            "videoRange=$videoRange, tiles=$tiles, audioSamplingRate=$audioSamplingRate)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        id: String? = this.id,
        bandwidth: Long = this.bandwidth,
        codecs: String? = this.codecs,
        mimeType: String? = this.mimeType,
        width: Int? = this.width,
        height: Int? = this.height,
        baseUrl: String = this.baseUrl,
        segmentTemplate: DashSegmentTemplate? = this.segmentTemplate,
        segmentUrls: List<String> = this.segmentUrls,
        initializationUrl: String? = this.initializationUrl,
        frameRate: Double? = this.frameRate,
        segmentList: DashSegmentList? = this.segmentList,
        segmentBase: DashSegmentBase? = this.segmentBase,
        audioChannels: Int? = this.audioChannels,
        videoRange: String? = this.videoRange,
        tiles: DashTiles? = this.tiles,
        audioSamplingRate: Int? = this.audioSamplingRate,
    ): DashRepresentation = DashRepresentation(
        id = id,
        bandwidth = bandwidth,
        codecs = codecs,
        mimeType = mimeType,
        width = width,
        height = height,
        baseUrl = baseUrl,
        segmentTemplate = segmentTemplate,
        segmentUrls = segmentUrls,
        initializationUrl = initializationUrl,
        frameRate = frameRate,
        segmentList = segmentList,
        segmentBase = segmentBase,
        audioChannels = audioChannels,
        videoRange = videoRange,
        tiles = tiles,
        audioSamplingRate = audioSamplingRate,
    ).also {
        it.availableEarlyMicros = availableEarlyMicros
        it.arrivesWhileWritten = arrivesWhileWritten
        it.protectionKeyIds = protectionKeyIds
    }

    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        id: String? = this.id,
        bandwidth: Long = this.bandwidth,
        codecs: String? = this.codecs,
        mimeType: String? = this.mimeType,
        width: Int? = this.width,
        height: Int? = this.height,
        baseUrl: String = this.baseUrl,
        segmentTemplate: DashSegmentTemplate? = this.segmentTemplate,
        segmentUrls: List<String> = this.segmentUrls,
        initializationUrl: String? = this.initializationUrl,
        frameRate: Double? = this.frameRate,
        segmentList: DashSegmentList? = this.segmentList,
        segmentBase: DashSegmentBase? = this.segmentBase,
        audioChannels: Int? = this.audioChannels,
        videoRange: String? = this.videoRange,
        tiles: DashTiles? = this.tiles,
    ): DashRepresentation = copy(
        id, bandwidth, codecs, mimeType, width, height, baseUrl, segmentTemplate, segmentUrls, initializationUrl,
        frameRate, segmentList, segmentBase, audioChannels, videoRange, tiles, audioSamplingRate,
    )
}

/** The grid of a DASH thumbnail image: [columns] by [rows] tiles, in reading order (#433). */
public data class DashTiles(val columns: Int, val rows: Int)

/** A `SegmentTemplate`, merged from every level that declares one, the lowest level winning each attribute. */
public class DashSegmentTemplate(
    public val initialization: String?,
    public val media: String?,
    public val startNumber: Long,
    public val timescale: Long,
    /** Per-segment duration in [timescale] units; null when a timeline speaks instead. */
    public val duration: Long?,
    public val timeline: List<DashTimelineEntry>,
    /** presentationTimeOffset, in [timescale] units: the media time at which the Period starts. */
    public val presentationTimeOffset: Long = 0,
    /** endNumber, the number of the last segment, or null when the template states none. */
    public val endNumber: Long? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashSegmentTemplate) return false
        return initialization == other.initialization &&
            media == other.media &&
            startNumber == other.startNumber &&
            timescale == other.timescale &&
            duration == other.duration &&
            timeline == other.timeline &&
            presentationTimeOffset == other.presentationTimeOffset &&
            endNumber == other.endNumber
    }

    override fun hashCode(): Int {
        var result = initialization.hashCode()
        result = 31 * result + media.hashCode()
        result = 31 * result + startNumber.hashCode()
        result = 31 * result + timescale.hashCode()
        result = 31 * result + duration.hashCode()
        result = 31 * result + timeline.hashCode()
        result = 31 * result + presentationTimeOffset.hashCode()
        result = 31 * result + endNumber.hashCode()
        return result
    }

    override fun toString(): String =
        "DashSegmentTemplate(initialization=$initialization, media=$media, " +
            "startNumber=$startNumber, timescale=$timescale, duration=$duration, timeline=$timeline, " +
            "presentationTimeOffset=$presentationTimeOffset, endNumber=$endNumber)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        initialization: String? = this.initialization,
        media: String? = this.media,
        startNumber: Long = this.startNumber,
        timescale: Long = this.timescale,
        duration: Long? = this.duration,
        timeline: List<DashTimelineEntry> = this.timeline,
        presentationTimeOffset: Long = this.presentationTimeOffset,
        endNumber: Long? = this.endNumber,
    ): DashSegmentTemplate = DashSegmentTemplate(
        initialization = initialization,
        media = media,
        startNumber = startNumber,
        timescale = timescale,
        duration = duration,
        timeline = timeline,
        presentationTimeOffset = presentationTimeOffset,
        endNumber = endNumber,
    )
}

/**
 * A `SegmentList`, with every URL base-resolved. A `SegmentURL` without `media` names a byte range
 * of the representation's own BaseURL.
 */
public class DashSegmentList(
    public val timescale: Long,
    /** Per-segment duration in [timescale] units; null when a timeline speaks instead, or nothing does. */
    public val duration: Long?,
    public val startNumber: Long,
    public val timeline: List<DashTimelineEntry>,
    public val initializationUrl: String?,
    /** The bytes of [initializationUrl] that hold the initialization, or null for all of it. */
    public val initializationRange: LongRange?,
    public val segments: List<DashSegmentUrl>,
    /** presentationTimeOffset, in [timescale] units: the media time at which the Period starts. */
    public val presentationTimeOffset: Long = 0,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashSegmentList) return false
        return timescale == other.timescale &&
            duration == other.duration &&
            startNumber == other.startNumber &&
            timeline == other.timeline &&
            initializationUrl == other.initializationUrl &&
            initializationRange == other.initializationRange &&
            segments == other.segments &&
            presentationTimeOffset == other.presentationTimeOffset
    }

    override fun hashCode(): Int {
        var result = timescale.hashCode()
        result = 31 * result + duration.hashCode()
        result = 31 * result + startNumber.hashCode()
        result = 31 * result + timeline.hashCode()
        result = 31 * result + initializationUrl.hashCode()
        result = 31 * result + initializationRange.hashCode()
        result = 31 * result + segments.hashCode()
        result = 31 * result + presentationTimeOffset.hashCode()
        return result
    }

    override fun toString(): String =
        "DashSegmentList(timescale=$timescale, duration=$duration, startNumber=$startNumber, " +
            "timeline=$timeline, initializationUrl=$initializationUrl, " +
            "initializationRange=$initializationRange, segments=$segments, " +
            "presentationTimeOffset=$presentationTimeOffset)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        timescale: Long = this.timescale,
        duration: Long? = this.duration,
        startNumber: Long = this.startNumber,
        timeline: List<DashTimelineEntry> = this.timeline,
        initializationUrl: String? = this.initializationUrl,
        initializationRange: LongRange? = this.initializationRange,
        segments: List<DashSegmentUrl> = this.segments,
        presentationTimeOffset: Long = this.presentationTimeOffset,
    ): DashSegmentList = DashSegmentList(
        timescale = timescale,
        duration = duration,
        startNumber = startNumber,
        timeline = timeline,
        initializationUrl = initializationUrl,
        initializationRange = initializationRange,
        segments = segments,
        presentationTimeOffset = presentationTimeOffset,
    )
}

/** One `SegmentURL`: a URL, and the bytes of it that hold the segment, or null for all of it. */
public class DashSegmentUrl(public val url: String, public val range: LongRange?) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashSegmentUrl) return false
        return url == other.url &&
            range == other.range
    }

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + range.hashCode()
        return result
    }

    override fun toString(): String =
        "DashSegmentUrl(url=$url, range=$range)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        url: String = this.url,
        range: LongRange? = this.range,
    ): DashSegmentUrl = DashSegmentUrl(
        url = url,
        range = range,
    )
}

/**
 * A `SegmentBase`: one file at the representation's BaseURL, whose own segment index (`sidx`)
 * names its segments. [indexRange] says where the index is; without it the index is looked for at
 * the start of the file.
 */
public class DashSegmentBase(
    public val timescale: Long,
    public val indexRange: LongRange?,
    /** Where the initialization is, base-resolved; the representation's BaseURL when no `sourceURL` names another. */
    public val initializationUrl: String?,
    public val initializationRange: LongRange?,
    /** presentationTimeOffset, in [timescale] units: the media time at which the Period starts. */
    public val presentationTimeOffset: Long = 0,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashSegmentBase) return false
        return timescale == other.timescale &&
            indexRange == other.indexRange &&
            initializationUrl == other.initializationUrl &&
            initializationRange == other.initializationRange &&
            presentationTimeOffset == other.presentationTimeOffset
    }

    override fun hashCode(): Int {
        var result = timescale.hashCode()
        result = 31 * result + indexRange.hashCode()
        result = 31 * result + initializationUrl.hashCode()
        result = 31 * result + initializationRange.hashCode()
        result = 31 * result + presentationTimeOffset.hashCode()
        return result
    }

    override fun toString(): String =
        "DashSegmentBase(timescale=$timescale, indexRange=$indexRange, " +
            "initializationUrl=$initializationUrl, initializationRange=$initializationRange, " +
            "presentationTimeOffset=$presentationTimeOffset)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        timescale: Long = this.timescale,
        indexRange: LongRange? = this.indexRange,
        initializationUrl: String? = this.initializationUrl,
        initializationRange: LongRange? = this.initializationRange,
        presentationTimeOffset: Long = this.presentationTimeOffset,
    ): DashSegmentBase = DashSegmentBase(
        timescale = timescale,
        indexRange = indexRange,
        initializationUrl = initializationUrl,
        initializationRange = initializationRange,
        presentationTimeOffset = presentationTimeOffset,
    )
}

/** One `S` element: an explicit start [t] (timescale units), duration [d], and [r] repeats. */
public data class DashTimelineEntry(val t: Long?, val d: Long, val r: Long)

/** The resolved segment plan for one representation: what to fetch, in order. */
public class DashSegmentPlan(
    public val initializationUrl: String?,
    public val mediaUrls: List<String>,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashSegmentPlan) return false
        return initializationUrl == other.initializationUrl &&
            mediaUrls == other.mediaUrls
    }

    override fun hashCode(): Int {
        var result = initializationUrl.hashCode()
        result = 31 * result + mediaUrls.hashCode()
        return result
    }

    override fun toString(): String =
        "DashSegmentPlan(initializationUrl=$initializationUrl, mediaUrls=$mediaUrls)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        initializationUrl: String? = this.initializationUrl,
        mediaUrls: List<String> = this.mediaUrls,
    ): DashSegmentPlan = DashSegmentPlan(
        initializationUrl = initializationUrl,
        mediaUrls = mediaUrls,
    )
}

/**
 * What a manifest is allowed to point this player at.
 *
 * An MPD is untrusted input: the player fetches whatever it names, using the CALLER'S `HttpClient`,
 * which carries that client's default headers and its cookie jar. The policy judges every URL the
 * manifest names, and every redirect a server answers with, before the player requests it. A
 * request follows at most five redirects, and a chain that comes back to an address it already
 * asked for is refused.
 *
 * **Cross-origin is allowed by default and that is deliberate.** A BaseURL pointing at a different
 * CDN host is ordinary, correct DASH, and refusing it would break real manifests. The two things
 * that are NOT ordinary are refused by default instead: a scheme other than http or https, and an
 * https manifest naming http resources.
 *
 * **A caller whose `HttpClient` carries credentials should pass [SameOrigin].** Then nothing
 * outside the manifest's own scheme, host and port gets a request, whether the manifest names it
 * or a redirect leads to it.
 *
 * The policy judges URLs, not network addresses. A public host name can resolve to an address on
 * the device's own network, and the policy never sees that address. To keep requests off such
 * addresses, filter them where the client connects, for example with OkHttp's `Dns` on Android and
 * the JVM.
 *
 * Redirects are judged where Ktor follows them. The OkHttp and Darwin engines that
 * `kiteplayer-network` brings leave every redirect to Ktor. An engine configured to follow
 * redirects by itself hides them from the policy. A browser follows a redirect by itself and does not show where it leads, so
 * in a browser [SameOrigin] refuses every redirect and [Default] lets the browser follow them.
 */
public class DashUrlPolicy(
    /** Lowercase schemes a resolved URL, or a redirect, may use. */
    public val allowedSchemes: Set<String> = setOf("http", "https"),
    /** Whether an `https` manifest may name `http` resources, or redirect to them. */
    public val allowSchemeDowngrade: Boolean = false,
    /** Whether every resolved URL, and every redirect, must share the manifest's scheme, host and port. */
    public val sameOriginOnly: Boolean = false,
) {
    /** The two policies most callers want. */
    public companion object {
        /** http and https, no downgrade, cross-origin allowed. */
        public val Default: DashUrlPolicy = DashUrlPolicy()

        /** [Default] plus: nothing outside the manifest's own origin is ever fetched, redirects included. */
        public val SameOrigin: DashUrlPolicy = DashUrlPolicy(sameOriginOnly = true)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashUrlPolicy) return false
        return allowedSchemes == other.allowedSchemes &&
            allowSchemeDowngrade == other.allowSchemeDowngrade &&
            sameOriginOnly == other.sameOriginOnly
    }

    override fun hashCode(): Int {
        var result = allowedSchemes.hashCode()
        result = 31 * result + allowSchemeDowngrade.hashCode()
        result = 31 * result + sameOriginOnly.hashCode()
        return result
    }

    override fun toString(): String =
        "DashUrlPolicy(allowedSchemes=$allowedSchemes, " +
            "allowSchemeDowngrade=$allowSchemeDowngrade, sameOriginOnly=$sameOriginOnly)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        allowedSchemes: Set<String> = this.allowedSchemes,
        allowSchemeDowngrade: Boolean = this.allowSchemeDowngrade,
        sameOriginOnly: Boolean = this.sameOriginOnly,
    ): DashUrlPolicy = DashUrlPolicy(
        allowedSchemes = allowedSchemes,
        allowSchemeDowngrade = allowSchemeDowngrade,
        sameOriginOnly = sameOriginOnly,
    )
}

/** A URL a manifest asked for and [DashUrlPolicy] refused. */
public class DashUrlRefusedException(message: String) : IllegalArgumentException(message)

/** Parses a DASH MPD into a [DashManifest]. */
public object DashManifestParser {

    /** The most URLs one segment plan, or one representation's SegmentList, may hold, its initialization URL included. */
    internal const val MAX_PLAN_URLS: Int = 100_000

    /**
     * The characters one segment plan, or one representation's SegmentList, may read to build its
     * URLs. Each URL reads its reference and the base URL it resolves against.
     */
    internal const val MAX_PLAN_CHARS: Long = 16L * 1024 * 1024

    /** The longest URL, and the longest SegmentTemplate, a manifest may use, in characters. */
    internal const val MAX_URL_LENGTH: Int = 8 * 1024

    /** The most locations one base keeps, its own BaseURLs and those of the levels above it together. */
    internal const val MAX_BASE_LOCATIONS: Int = 8

    /** The widest `%0Nd` a SegmentTemplate may ask for. */
    internal const val MAX_PAD_WIDTH: Int = 32

    /** The most URLs one parse may build, BaseURLs and every representation's SegmentList together. */
    internal const val MAX_PARSE_URLS: Int = 1024 * 1024

    /** The characters one parse may read to build its URLs, counted as for [MAX_PLAN_CHARS]. */
    internal const val MAX_PARSE_CHARS: Long = 32L * 1024 * 1024

    /** The URL ceilings of one parse or one plan. The defaults are the constants above; tests pass smaller ones. */
    internal class UrlLimits(
        val planUrls: Int = MAX_PLAN_URLS,
        val planChars: Long = MAX_PLAN_CHARS,
        val parseUrls: Int = MAX_PARSE_URLS,
        val parseChars: Long = MAX_PARSE_CHARS,
    ) {
        companion object {
            /**
             * The defaults, with the parse's own ceilings raised in proportion for a document
             * limit above 8 Mi characters: one URL per 8 characters, and 4 characters read per
             * character.
             */
            fun forDocument(maxLength: Int): UrlLimits = UrlLimits(
                parseUrls = maxOf(MAX_PARSE_URLS, maxLength / 8),
                parseChars = maxOf(MAX_PARSE_CHARS, 4L * maxLength),
            )
        }
    }

    /**
     * Parses [xml] fetched from [manifestUrl]; the URL anchors every relative BaseURL, and
     * [policy] decides what the manifest is allowed to point at. A document longer than 8 Mi
     * characters, with more than 262,144 elements or 1,048,576 attributes, or with an element that
     * carries more than 128 attributes, is refused with
     * [io.github.yuroyami.kiteplayer.network.xml.XmlException].
     *
     * A parse builds at most 1,048,576 URLs, BaseURLs and SegmentList entries together, and reads
     * at most 32 Mi characters to build them: each URL reads its reference and the base URL it
     * resolves against. A representation's SegmentList also has the ceilings of a [segmentPlan],
     * and no URL may be longer than 8,192 characters. A manifest that passes one of those is
     * refused with [IllegalArgumentException].
     */
    public fun parse(
        xml: String,
        manifestUrl: String,
        policy: DashUrlPolicy = DashUrlPolicy.Default,
    ): DashManifest = parse(xml, manifestUrl, policy, XmlLimits())

    /**
     * [parse] under [limits], which the DASH door widens to match its own byte ceiling, and
     * [urlLimits], which follow [limits] unless a test passes its own.
     */
    internal fun parse(
        xml: String,
        manifestUrl: String,
        policy: DashUrlPolicy,
        limits: XmlLimits,
        urlLimits: UrlLimits = UrlLimits.forDocument(limits.maxLength),
    ): DashManifest {
        val root = XmlMini.parse(xml, limits)
        require(root.name == "MPD") { "not a DASH manifest: root element is <${root.name}>" }
        requireAllowedScheme(manifestUrl, policy)
        val budget = UrlBudget(urlLimits.parseUrls, urlLimits.parseChars, "the manifest")
        // The manifest's own URL is the base. Resolution drops its last path segment and its query.
        val alternatives = LinkedHashMap<String, DashBaseUrls>()
        val mpdBase = resolveBaseUrl(UrlBase(manifestUrl), root, policy, budget, alternatives)
        val isDynamic = root.attr("type") == "dynamic"
        val duration = root.attr("mediaPresentationDuration")?.let(::parseIsoDurationMicros)
        val periods = root.children("Period").map { period ->
            val periodBase = resolveBaseUrl(mpdBase, period, policy, budget, alternatives)
            val periodTemplate = TemplateLevel.under(null, period)
            // Each segment element inherits level by level, Period to Representation (ISO/IEC
            // 23009-1, 5.3.9.1), the Period's SegmentList included, which was never read (#744).
            val periodSegmentList = period.child("SegmentList")
            val periodSegmentBase = period.child("SegmentBase")
            DashPeriod(
                baseUrl = periodBase.url,
                durationMicros = period.attr("duration")?.let(::parseIsoDurationMicros),
                // An element whose EssentialProperty this reader does not understand is left out,
                // as ISO/IEC 23009-1 asks (5.8.4.8). A trick play set says so through one, and played
                // as a quality it was the lowest variant that a step down could pick (#622).
                adaptationSets = understoodSets(period).map { (set, understood) ->
                    // Each level's BaseURL resolves against the level above it: MPD, Period,
                    // AdaptationSet, Representation (ISO/IEC 23009-1, 5.6.4).
                    val setBase = resolveBaseUrl(periodBase, set, policy, budget, alternatives)
                    // Read once per set, not once per representation: a set can hold many
                    // representations, and each lookup walks the set's children.
                    val setTemplate = TemplateLevel.under(periodTemplate, set)
                    val setSegmentLists = listOfNotNull(set.child("SegmentList"), periodSegmentList)
                    val setSegmentBases = listOfNotNull(set.child("SegmentBase"), periodSegmentBase)
                    DashAdaptationSet(
                        contentType = set.attr("contentType"),
                        mimeType = set.attr("mimeType"),
                        segmentTemplate = setTemplate?.template,
                        representations = understood.map { rep ->
                            parseRepresentation(
                                rep, setBase, set, setSegmentLists, setSegmentBases, setTemplate, policy, budget, urlLimits,
                                alternatives,
                            )
                        },
                        lang = set.attr("lang"),
                        id = set.attr("id"),
                        label = set.child("Label")?.text?.trim()?.takeIf { it.isNotEmpty() },
                        roles = set.children("Role")
                            .filter { it.attr("schemeIdUri").equals(ROLE_SCHEME, ignoreCase = true) }
                            .mapNotNull { it.attr("value")?.trim() },
                        // A representation of its own may be the one that says it is encrypted.
                        contentProtectionSchemes = (set.children("ContentProtection") +
                            set.children("Representation").flatMap { it.children("ContentProtection") })
                            .mapNotNull { it.attr("schemeIdUri") }.distinct(),
                        inbandEventSchemes = (set.children("InbandEventStream") +
                            set.children("Representation").flatMap { it.children("InbandEventStream") })
                            .mapNotNull { it.attr("schemeIdUri")?.trim()?.takeIf(String::isNotEmpty) }.distinct(),
                        switchableSetIds = set.children("SupplementalProperty")
                            .filter { it.attr("schemeIdUri")?.trim().equals(SWITCHING_SCHEME, ignoreCase = true) }
                            .flatMap { it.attr("value").orEmpty().split(',') }.map(String::trim).filter(String::isNotEmpty).distinct(),
                        viewpoints = set.children("Viewpoint").mapNotNull { it.attr("value")?.trim() }.distinct(),
                    ).also { read ->
                        read.captionServices = set.children("Accessibility").flatMap { DashCaptions.read(it.attr("schemeIdUri"), it.attr("value")) }
                    }
                },
                startMicros = period.attr("start")?.let(::parseIsoDurationMicros),
                id = period.attr("id"),
                events = period.children("EventStream").flatMap(::parseEventStream),
            ).also { read ->
                read.remote = period.attr("href")?.trim()?.takeIf { it.isNotEmpty() }?.let { reference ->
                    // One that the policy refuses only leaves the slot empty, as an answer that never comes does.
                    val address = if (reference.lowercase() == RESOLVE_TO_ZERO) null else runCatching { resolveUrl(periodBase, reference, policy) }.getOrNull()
                    DashRemote(address, onRequest = !period.attr("actuate").equals("onLoad", ignoreCase = true))
                }
            }
        }
        return DashManifest(
            isDynamic = isDynamic,
            durationMicros = duration,
            periods = periods,
            baseUrl = mpdBase.url,
            availabilityStartTimeMicros = root.attr("availabilityStartTime")?.let(::parseDateTimeMicros),
            minimumUpdatePeriodMicros = root.attr("minimumUpdatePeriod")?.let(::parseIsoDurationMicros),
            timeShiftBufferDepthMicros = root.attr("timeShiftBufferDepth")?.let(::parseIsoDurationMicros),
            suggestedPresentationDelayMicros = root.attr("suggestedPresentationDelay")?.let(::parseIsoDurationMicros),
            // A Location the policy refuses is no reason to refuse the manifest that names it.
            location = root.child("Location")?.text?.trim()?.takeIf { it.isNotEmpty() }?.let { reference ->
                runCatching { resolveUrl(UrlBase(manifestUrl), reference, policy) }.getOrNull()
            },
            utcTimings = root.children("UTCTiming").mapNotNull { timing ->
                timing.attr("schemeIdUri")?.let { DashUtcTiming(it.trim(), timing.attr("value")?.trim().orEmpty()) }
            },
            alternativeBaseUrls = alternatives.values.filter { it.locations.size > 1 || root.child("ContentSteering") != null },
            // One that the policy refuses only leaves the stream unsteered, as a Location does.
            contentSteering = root.child("ContentSteering")?.let { steering ->
                val reference = steering.text?.trim()?.takeIf { it.isNotEmpty() } ?: return@let null
                val url = runCatching { resolveUrl(UrlBase(manifestUrl), reference, policy) }.getOrNull() ?: return@let null
                DashContentSteering(url, steering.attr("defaultServiceLocation").orEmpty().split(' ').filter { it.isNotEmpty() })
            },
        ).also { manifest ->
            val service = service(root) ?: root.children("Period").firstNotNullOfOrNull(::service) ?: return@also
            manifest.latencyTargetMicros = service.first
            manifest.latencyLimits = service.second
        }
    }

    /**
     * The delay that a `ServiceDescription` of [element] asks for, in microseconds, and its limits (#1406, #1582), or
     * null when none asks for a delay. A description can be for some players only, which its `Scope`s say. The one for
     * low-latency players as DVB names them is for this player, then one for everybody, and any other is not.
     */
    private fun service(element: XmlElement): Pair<Long, LiveLimits?>? {
        val descriptions = element.children("ServiceDescription")
        val own = descriptions.filter { it.children("Scope").any { scope -> scope.attr("schemeIdUri")?.trim() == LOW_LATENCY_SCOPE } }
        for (description in own + descriptions.filter { it.children("Scope").isEmpty() }) {
            val latency = description.children("Latency").firstOrNull { targetOf(it) != null } ?: continue
            val target = targetOf(latency) ?: continue
            // A range that does not hold the target is a mistake, and the target is the clearer wish.
            val nearest = millis(latency, "min")?.takeIf { it <= target }
            val furthest = millis(latency, "max")?.takeIf { it >= target }
            val rate = description.child("PlaybackRate")
            val limits = LiveLimits(nearest?.microseconds, furthest?.microseconds, speed(rate, "min"), speed(rate, "max"))
            return target to limits.takeIf { it != LiveLimits() }
        }
        return null
    }

    /** `Latency@target`, or the middle of the range of a description that names no target. */
    private fun targetOf(latency: XmlElement): Long? = millis(latency, "target")
        ?: millis(latency, "min")?.let { low -> millis(latency, "max")?.takeIf { it >= low }?.let { (low + it) / 2 } }

    /** The attribute [name], milliseconds in the manifest, in microseconds. */
    private fun millis(latency: XmlElement, name: String): Long? =
        latency.attr(name)?.trim()?.toLongOrNull()?.takeIf { it in 1..MAX_LATENCY_MILLIS }?.let { it * 1_000L }

    private fun speed(rate: XmlElement?, name: String): Double? =
        rate?.attr(name)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }

    /** The `Scope` of DVB for players that play with a low latency (ETSI TS 103 285). */
    private const val LOW_LATENCY_SCOPE = "urn:dvb:dash:lowlatency:scope:2019"

    /** The longest `Latency@target` that is taken for one: an hour. */
    private const val MAX_LATENCY_MILLIS: Long = 3_600_000L

    /** What `availabilityTimeOffset="INF"` reads as: far more than any segment lasts, and safe to add to a time of day. */
    internal const val WHOLE_AHEAD_MICROS: Long = Long.MAX_VALUE / 8

    /** An `availabilityTimeOffset`, seconds or `INF`, in microseconds; zero for none and for one that would make a segment late (#1406). */
    private fun earlyMicros(raw: String?): Long {
        val value = raw?.trim() ?: return 0L
        if (value == "INF") return WHOLE_AHEAD_MICROS
        val seconds = value.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: return 0L
        return minOf(seconds * 1_000_000, WHOLE_AHEAD_MICROS.toDouble()).toLong()
    }

    /**
     * A SegmentList or SegmentBase as its levels make it, the Representation's own first (#744). An
     * attribute or a child element comes from the nearest level that has it, and the SegmentURL
     * entries from the nearest level that lists any, so a Representation that lists only its URLs
     * keeps the duration and the Initialization its AdaptationSet states. Taking the nearest
     * element whole lost them.
     */
    private class SegmentLevels private constructor(private val nearestFirst: List<XmlElement>) {
        fun attr(name: String): String? = nearestFirst.firstNotNullOfOrNull { it.attr(name) }

        fun child(name: String): XmlElement? = nearestFirst.firstNotNullOfOrNull { it.child(name) }

        fun children(name: String): List<XmlElement> =
            nearestFirst.firstOrNull { it.children(name).isNotEmpty() }?.children(name).orEmpty()

        companion object {
            fun of(nearestFirst: List<XmlElement>): SegmentLevels? = nearestFirst.takeIf { it.isNotEmpty() }?.let(::SegmentLevels)
        }
    }

    /** The key ids that [element]'s own `ContentProtection` elements state. One element can list several. */
    private fun keyIdsOf(element: XmlElement): List<String> =
        element.children("ContentProtection").flatMap { it.attr("default_KID").orEmpty().split(' ', '\t', '\n', '\r') }
            .map { it.replace("-", "").lowercase() }
            .filter { id -> id.length == 32 && id.all { it in '0'..'9' || it in 'a'..'f' } }.distinct()

    private fun parseRepresentation(
        rep: XmlElement,
        setBase: UrlBase,
        set: XmlElement,
        /** The SegmentList elements above [rep], nearest first. */
        setSegmentLists: List<XmlElement>,
        /** The SegmentBase elements above [rep], nearest first. */
        setSegmentBases: List<XmlElement>,
        setTemplate: TemplateLevel?,
        policy: DashUrlPolicy,
        budget: UrlBudget,
        urlLimits: UrlLimits,
        alternatives: MutableMap<String, DashBaseUrls>,
    ): DashRepresentation {
        val repBase = resolveBaseUrl(setBase, rep, policy, budget, alternatives)
        val segmentList = SegmentLevels.of(listOfNotNull(rep.child("SegmentList")) + setSegmentLists)
        // A representation's SegmentList is its segment plan, so it has the same ceilings as one,
        // and it also counts against the manifest's.
        val listBudget = UrlBudget(urlLimits.planUrls, urlLimits.planChars, "a representation's SegmentList", budget)
        fun take(reference: String): String = listBudget.resolve(repBase, reference, policy)
        val entries = segmentList?.children("SegmentURL").orEmpty()
        listBudget.reserve(entries.count { it.attr("media") != null }.toLong())
        // Each URL is resolved once. A SegmentURL without media names a range of the BaseURL.
        val listed = entries.map { entry ->
            entry.attr("media")?.let(::take) to entry.attr("mediaRange")?.let(::parseByteRange)
        }
        val initialization = segmentList?.child("Initialization")
        val initializationUrl = initialization?.attr("sourceURL")?.let(::take)
        val template = TemplateLevel.under(setTemplate, rep)
        // The list wins over a template in the plan, so its attributes count first here too.
        val early = if (entries.isNotEmpty()) segmentList?.attr(TIME_OFFSET) else template?.availabilityTimeOffset
        val complete = if (entries.isNotEmpty()) segmentList?.attr(TIME_COMPLETE) else template?.availabilityTimeComplete
        return DashRepresentation(
            id = rep.attr("id"),
            bandwidth = rep.attr("bandwidth")?.toLongOrNull() ?: 0L,
            codecs = rep.attr("codecs") ?: set.attr("codecs"),
            mimeType = rep.attr("mimeType") ?: set.attr("mimeType"),
            // Common attributes, as codecs is: a size the set states holds for each of its
            // representations, and a set with one size states it only there (#623).
            width = (rep.attr("width") ?: set.attr("width"))?.toIntOrNull(),
            height = (rep.attr("height") ?: set.attr("height"))?.toIntOrNull(),
            baseUrl = repBase.url,
            segmentTemplate = template?.template,
            segmentUrls = listed.mapNotNull { it.first },
            initializationUrl = initializationUrl,
            frameRate = (rep.attr("frameRate") ?: set.attr("frameRate"))?.let(::parseFrameRate),
            // A list may state the channels in several schemes, one of them unknown here (#1327).
            audioChannels = (rep.children("AudioChannelConfiguration") + set.children("AudioChannelConfiguration")).firstNotNullOfOrNull(::channelCount),
            audioSamplingRate = (rep.attr("audioSamplingRate") ?: set.attr("audioSamplingRate"))
                ?.trim()?.split(' ')?.firstOrNull()?.toIntOrNull()?.takeIf { it > 0 },
            // A representation that states its own transfer wins, standard range included.
            videoRange = if (transferOf(rep) != null) videoRangeOf(rep) else videoRangeOf(set),
            tiles = tilesOf(rep) ?: tilesOf(set),
            segmentList = segmentList?.let { list ->
                DashSegmentList(
                    timescale = positiveTimescale(list.attr("timescale")),
                    duration = list.attr("duration")?.toLongOrNull(),
                    startNumber = list.attr("startNumber")?.toLongOrNull() ?: 1L,
                    timeline = list.child("SegmentTimeline")?.let(::parseTimeline).orEmpty(),
                    initializationUrl = initializationUrl
                        ?: repBase.url.takeIf { initialization?.attr("range") != null },
                    initializationRange = initialization?.attr("range")?.let(::parseByteRange),
                    segments = listed.map { (url, range) -> DashSegmentUrl(url ?: repBase.url, range) },
                    presentationTimeOffset = list.attr("presentationTimeOffset")?.toLongOrNull() ?: 0L,
                )
            },
            segmentBase = SegmentLevels.of(listOfNotNull(rep.child("SegmentBase")) + setSegmentBases)?.let { base ->
                val baseInitialization = base.child("Initialization")
                DashSegmentBase(
                    timescale = positiveTimescale(base.attr("timescale")),
                    indexRange = base.attr("indexRange")?.let(::parseByteRange),
                    initializationUrl = baseInitialization?.attr("sourceURL")?.let(::take) ?: repBase.url,
                    initializationRange = baseInitialization?.attr("range")?.let(::parseByteRange),
                    presentationTimeOffset = base.attr("presentationTimeOffset")?.toLongOrNull() ?: 0L,
                )
            },
        ).also {
            it.availableEarlyMicros = minOf(repBase.earlyMicros + earlyMicros(early), WHOLE_AHEAD_MICROS)
            it.arrivesWhileWritten = (complete ?: repBase.complete)?.trim() in INCOMPLETE
            it.protectionKeyIds = keyIdsOf(rep).ifEmpty { keyIdsOf(set) }
        }
    }

    private const val TIME_OFFSET: String = "availabilityTimeOffset"
    private const val TIME_COMPLETE: String = "availabilityTimeComplete"

    /** How XML writes false. */
    private val INCOMPLETE = setOf("false", "0")

    /**
     * The channels an `AudioChannelConfiguration` states, in the schemes that state a count: a
     * plain number (ISO/IEC 23003-3), a CICP channel layout index (ISO/IEC 23091-3), or Dolby's
     * sixteen bit speaker mask, in which some bits stand for a pair. Null for another scheme or a
     * value it does not know.
     */
    internal fun channelCount(configuration: XmlElement): Int? {
        val value = configuration.attr("value")?.trim() ?: return null
        return when (configuration.attr("schemeIdUri")?.trim()?.lowercase()) {
            "urn:mpeg:dash:23003:3:audio_channel_configuration:2011" -> value.toIntOrNull()?.takeIf { it > 0 }
            "urn:mpeg:mpegb:cicp:channelconfiguration" -> value.toIntOrNull()?.let { CICP_CHANNELS[it] }
            "tag:dolby.com,2014:dash:audio_channel_configuration:2011", "urn:dolby:dash:audio_channel_configuration:2011" ->
                value.toIntOrNull(16)?.takeIf { value.length <= 4 }?.let { mask ->
                    DOLBY_MASK_CHANNELS.indices.sumOf { bit -> if (mask and (0x8000 ushr bit) != 0) DOLBY_MASK_CHANNELS[bit] else 0 }
                }?.takeIf { it > 0 }
            else -> null
        }
    }

    /**
     * The dynamic range [element]'s `urn:mpeg:mpegB:cicp:TransferCharacteristics` property states,
     * as HLS names it (#447): 16 is PQ and 18 is HLG (ISO/IEC 23091-2), and any other value is
     * standard range, as is no property at all. DASH-IF puts it in a `SupplementalProperty`, and
     * some packagers in an `EssentialProperty`.
     */
    internal fun videoRangeOf(element: XmlElement): String? = when (transferOf(element)) {
        16 -> "PQ"
        18 -> "HLG"
        else -> null
    }

    /**
     * The thumbnail grid [element]'s `thumbnail_tile` property states, `10x1` for ten columns of
     * one row, or null (#433). DASH-IF names it in an `EssentialProperty`, and both its addresses
     * are in use.
     */
    internal fun tilesOf(element: XmlElement): DashTiles? {
        val value = (element.children("EssentialProperty") + element.children("SupplementalProperty"))
            .firstOrNull { it.attr("schemeIdUri")?.trim()?.lowercase() in TILE_SCHEMES }
            ?.attr("value")?.trim() ?: return null
        val columns = value.substringBefore('x', "").trim().toIntOrNull()?.takeIf { it > 0 } ?: return null
        val rows = value.substringAfter('x', "").trim().toIntOrNull()?.takeIf { it > 0 } ?: return null
        // A grid of 65536 by 65536 overflowed the tile count to zero and failed the whole playlist.
        // One past the limit is no thumbnail track a viewer can use, so it reads as no grid (#745).
        if (columns.toLong() * rows > MAX_TILES) return null
        return DashTiles(columns, rows)
    }

    /** The most tiles one thumbnail image may hold; real grids are a few by a few (#745). */
    private const val MAX_TILES = 10_000L

    /**
     * The sets of [period] that the model has, each with its representations that the model has, in
     * the order of the model. A download writes them again (#1130).
     */
    internal fun understoodSets(period: XmlElement): List<Pair<XmlElement, List<XmlElement>>> =
        period.children("AdaptationSet").filter(::essentialUnderstood).mapNotNull { set ->
            val representations = set.children("Representation")
            val understood = representations.filter(::essentialUnderstood)
            (set to understood).takeIf { understood.isNotEmpty() || representations.isEmpty() }
        }

    /** Whether every `EssentialProperty` of [element] names a scheme this reader understands (#622). */
    private fun essentialUnderstood(element: XmlElement): Boolean =
        element.children("EssentialProperty").all { property ->
            val scheme = property.attr("schemeIdUri")?.trim()?.lowercase() ?: return@all true
            // The colour description is read from the bitstream as well, the tiles are read here,
            // and a font to download only styles subtitles the player draws with its own fonts.
            scheme in TILE_SCHEMES || scheme.startsWith(CICP_SCHEME_PREFIX) || scheme == DVB_FONT_DOWNLOAD_SCHEME
        }

    private const val CICP_SCHEME_PREFIX: String = "urn:mpeg:mpegb:cicp:"
    private const val DVB_FONT_DOWNLOAD_SCHEME: String = "urn:dvb:dash:fontdownload:2014"

    /** The two addresses DASH-IF has given the thumbnail grid property. */
    private val TILE_SCHEMES = setOf("http://dashif.org/thumbnail_tile", "http://dashif.org/guidelines/thumbnail_tile")

    /** The transfer characteristics value [element] states, or null when it states none. */
    private fun transferOf(element: XmlElement): Int? =
        (element.children("SupplementalProperty") + element.children("EssentialProperty"))
            .firstOrNull { it.attr("schemeIdUri")?.trim().equals(TRANSFER_SCHEME, ignoreCase = true) }
            ?.attr("value")?.trim()?.toIntOrNull()

    /** The CICP property scheme that names a picture's transfer characteristics. */
    private const val TRANSFER_SCHEME: String = "urn:mpeg:mpegB:cicp:TransferCharacteristics"

    /** The property that names the sets a player may switch to from a set. */
    private const val SWITCHING_SCHEME: String = "urn:mpeg:dash:adaptation-set-switching:2016"

    /** The DASH role scheme, whose values name what an adaptation set is for. */
    internal const val ROLE_SCHEME: String = "urn:mpeg:dash:role:2011"

    /** The channels of each CICP channel layout index that names a fixed layout. */
    private val CICP_CHANNELS = mapOf(
        1 to 1, 2 to 2, 3 to 3, 4 to 4, 5 to 5, 6 to 6, 7 to 8, 9 to 3, 10 to 4, 11 to 7, 12 to 8,
        13 to 24, 14 to 8, 15 to 12, 16 to 10, 17 to 12, 18 to 14, 19 to 12, 20 to 14,
    )

    /**
     * The speakers of each bit of Dolby's mask, from the highest: L, C, R, Ls, Rs, Lc and Rc, Lrs
     * and Rrs, Cs, Ts, Lsd and Rsd, Lw and Rw, Vhl and Vhr, Vhc, Lts and Rts, LFE2, LFE.
     */
    private val DOLBY_MASK_CHANNELS = intArrayOf(1, 1, 1, 1, 1, 2, 2, 1, 1, 2, 2, 2, 1, 2, 1, 1)

    /** A timescale attribute, 1 when absent, refused when it is not positive. */
    private fun positiveTimescale(raw: String?): Long =
        (raw?.toLongOrNull() ?: 1L).also { require(it > 0) { "a timescale must be positive, not $it" } }

    /** The `S` elements of a SegmentTimeline. */
    private fun parseTimeline(timeline: XmlElement): List<DashTimelineEntry> =
        timeline.children("S").map { s ->
            DashTimelineEntry(
                t = s.attr("t")?.toLongOrNull(),
                d = s.attr("d")?.toLongOrNull() ?: 0L,
                r = s.attr("r")?.toLongOrNull() ?: 0L,
            )
        }

    /** A byte range written `first-last`, both inclusive, as the MPD writes them. */
    internal fun parseByteRange(raw: String): LongRange {
        val first = raw.substringBefore('-').trim().toLongOrNull()
        val last = raw.substringAfter('-', "").trim().toLongOrNull()
        require(first != null && last != null && first >= 0 && last >= first) { "not a byte range: $raw" }
        return first..last
    }

    /** A frame rate written as a number or as `numerator/denominator`, or null when it is neither. */
    internal fun parseFrameRate(raw: String): Double? {
        val numerator = raw.substringBefore('/').trim().toDoubleOrNull() ?: return null
        val denominator = if ('/' in raw) raw.substringAfter('/').trim().toDoubleOrNull() ?: return null else 1.0
        return (numerator / denominator).takeIf { it.isFinite() && it > 0 }
    }

    /**
     * The SegmentTemplate in force at one level: Period, AdaptationSet or Representation. A lower
     * level overrides only the attributes it sets, and its own SegmentTimeline replaces the one
     * above it (ISO/IEC 23009-1, 5.3.9.1).
     *
     * A level without a template of its own is its parent, the same object. So a timeline is read
     * once, and every representation that inherits it shares one [template].
     */
    private class TemplateLevel(
        private val initialization: String?,
        private val media: String?,
        private val startNumber: String?,
        private val timescale: String?,
        private val duration: String?,
        private val presentationTimeOffset: String?,
        private val timeline: List<DashTimelineEntry>?,
        private val endNumber: String?,
        val availabilityTimeOffset: String?,
        val availabilityTimeComplete: String?,
    ) {
        /** Built on first use, so a level that only passes attributes down is never checked alone. */
        val template: DashSegmentTemplate by lazy {
            DashSegmentTemplate(
                initialization = initialization,
                media = media,
                startNumber = startNumber?.toLongOrNull() ?: 1L,
                // Refused here rather than at the division that uses it: `timescale="0"` used to
                // reach `duration * 1_000_000 / timescale` and raise an untyped ArithmeticException.
                timescale = (timescale?.toLongOrNull() ?: 1L).also {
                    require(it > 0) { "SegmentTemplate timescale must be positive, not $it" }
                },
                duration = duration?.toLongOrNull(),
                timeline = timeline ?: emptyList(),
                presentationTimeOffset = presentationTimeOffset?.toLongOrNull() ?: 0L,
                endNumber = endNumber?.toLongOrNull(),
            )
        }

        companion object {
            /** The level [element] makes under [parent], or [parent] itself when [element] has no template. */
            fun under(parent: TemplateLevel?, element: XmlElement): TemplateLevel? {
                val own = element.child("SegmentTemplate") ?: return parent
                return TemplateLevel(
                    initialization = own.attr("initialization") ?: parent?.initialization,
                    media = own.attr("media") ?: parent?.media,
                    startNumber = own.attr("startNumber") ?: parent?.startNumber,
                    timescale = own.attr("timescale") ?: parent?.timescale,
                    duration = own.attr("duration") ?: parent?.duration,
                    presentationTimeOffset = own.attr("presentationTimeOffset") ?: parent?.presentationTimeOffset,
                    timeline = own.child("SegmentTimeline")?.let(::parseTimeline) ?: parent?.timeline,
                    endNumber = own.attr("endNumber") ?: parent?.endNumber,
                    availabilityTimeOffset = own.attr(TIME_OFFSET) ?: parent?.availabilityTimeOffset,
                    availabilityTimeComplete = own.attr(TIME_COMPLETE) ?: parent?.availabilityTimeComplete,
                )
            }
        }
    }

    /**
     * The fetch plan for [representation] inside [period]: template substitution with
     * `$RepresentationID$`, `$Number$` (its `%0Nd` width form included), `$Bandwidth$`,
     * `$Time$` and `$$`, counted from the timeline when one speaks and from the period (or
     * presentation) duration otherwise. An explicit SegmentList wins over any template.
     *
     * A plan holds at most 100,000 URLs, its initialization URL included, and reads at most 16 Mi
     * characters to build them: each URL reads its reference and the base URL it resolves against.
     * No URL and no SegmentTemplate may be longer than 8,192 characters, and a `%0Nd` width is at
     * most 32. A plan that passes one of those, whose timescale or segment durations are not
     * positive, or whose segment numbers or times pass the range of a Long, is refused with
     * [IllegalArgumentException]. A segment count that passes the limit is refused before any URL
     * is built. The same checks apply to model objects a caller builds without [parse].
     */
    public fun segmentPlan(
        manifest: DashManifest,
        period: DashPeriod,
        representation: DashRepresentation,
        policy: DashUrlPolicy = DashUrlPolicy.Default,
    ): DashSegmentPlan = segmentPlan(manifest, period, representation, policy, UrlLimits())

    internal fun segmentPlan(
        manifest: DashManifest,
        period: DashPeriod,
        representation: DashRepresentation,
        policy: DashUrlPolicy,
        urlLimits: UrlLimits,
    ): DashSegmentPlan {
        if (manifest.isDynamic) {
            throw DashUnsupportedException("live (dynamic) manifests need a live window this tier does not do yet")
        }
        if (representation.segmentUrls.isNotEmpty()) {
            return DashSegmentPlan(representation.initializationUrl, representation.segmentUrls)
        }
        val template = representation.segmentTemplate
            ?: run {
                // No addressing at all: the representation IS one file at its base URL.
                return DashSegmentPlan(null, listOf(representation.baseUrl))
            }
        val media = template.media
            ?: throw IllegalArgumentException("SegmentTemplate without media for ${representation.id}")
        // Checked here as well as in the parse, because a caller can build the model itself.
        require(template.timescale > 0) { "SegmentTemplate timescale must be positive, not ${template.timescale}" }
        val durationMicros = (period.durationMicros ?: manifest.durationMicros)?.also {
            require(it >= 0) { "a duration of $it microseconds is negative" }
        }

        val budget = UrlBudget(urlLimits.planUrls, urlLimits.planChars, "the segment plan")
        val base = UrlBase(representation.baseUrl)
        val initialization = template.initialization?.let {
            budget.resolve(base, substitute(it, representation, number = null, time = null), policy)
        }
        val mediaTemplate = compileTemplate(media, representation, numberKnown = true, timeKnown = true)
        val mediaUrls = mutableListOf<String>()
        fun add(number: Long, time: Long) {
            mediaUrls += budget.resolve(base, renderTemplate(mediaTemplate, number, time), policy)
        }
        if (template.timeline.isNotEmpty()) {
            var number = template.startNumber
            var time = 0L
            val timeline = template.timeline
            for ((index, entry) in timeline.withIndex()) {
                require(entry.d > 0) { "degenerate segment duration" }
                entry.t?.let { time = startAfter(timeline.getOrNull(index - 1), time, it) }
                // r >= 0 is that many EXTRA segments. r = -1 is the spec's compact "repeat to
                // the end": until the next entry's own start, or the period's end in timescale
                // units (0..-1 used to expand this entry to nothing at all).
                val repeats: Long = if (entry.r >= 0) entry.r else {
                    // A t counts from presentationTimeOffset, so the Period's end does too, as the
                    // live expander has it; without the offset the repeat stopped that far early,
                    // and at one segment when the offset passed the Period's length (#748).
                    val untilTime = timeline.getOrNull(index + 1)?.t
                        ?: durationMicros?.let {
                            plus(
                                rescale(it, template.timescale, 1_000_000L, "the period in timescale units"),
                                template.presentationTimeOffset,
                                "the period end",
                            )
                        }
                        ?: throw IllegalArgumentException(
                            "SegmentTimeline r=-1 needs the next entry's t or a duration to stop at",
                        )
                    val span = minus(untilTime, time, "the time until the next entry")
                    if (span <= 0) 0 else (span - 1) / entry.d
                }
                budget.reserve(if (repeats < Long.MAX_VALUE) repeats + 1 else repeats)
                for (repeat in 0..repeats) {
                    if (template.endNumber != null && number > template.endNumber) break
                    add(number, time)
                    time = plus(time, entry.d, "a segment time")
                    number = plus(number, 1, "a segment number")
                }
            }
        } else {
            val segmentDuration = template.duration
                ?: throw IllegalArgumentException("SegmentTemplate needs duration or a timeline")
            val segmentMicros = rescale(segmentDuration, 1_000_000L, template.timescale, "the segment duration")
            require(segmentMicros > 0) { "degenerate segment duration" }
            // endNumber names the last segment, so it counts them when the duration does not.
            val numbered = template.endNumber?.let { (minus(it, template.startNumber, "the segment count") + 1).coerceAtLeast(0) }
            val counted = durationMicros?.let { countOver(it, segmentDuration, template.timescale) }
            val count = listOfNotNull(numbered, counted).minOrNull()
                ?: throw IllegalArgumentException("cannot count segments without a duration")
            budget.reserve(count)
            var time = 0L
            for (i in 0 until count) {
                add(plus(template.startNumber, i, "a segment number"), time)
                time = plus(time, segmentDuration, "a segment time")
            }
        }
        return DashSegmentPlan(initialization, mediaUrls)
    }

    /**
     * Every segment of [representation] with its place in time, for the HLS route (#295), or null
     * for a [DashSegmentBase] representation, whose segments only its own index names.
     *
     * A static presentation gives all its segments. A dynamic one gives those available at
     * [nowMicros], microseconds since 1970 UTC: a segment is available once its end has passed
     * the presentation's availability start plus the Period's start, and it stays so for the
     * time-shift buffer. One that names none keeps every segment, and [MAX_LIVE_WINDOW_MICROS]
     * of them are listed at most (#1189). A
     * representation with no segment addressing is one segment, the whole of its BaseURL, which
     * needs a duration to say how long it is.
     *
     * The ceilings, URL checks and refusals are those of [segmentPlan].
     */
    internal fun timedPlan(
        manifest: DashManifest,
        period: DashPeriod,
        representation: DashRepresentation,
        policy: DashUrlPolicy,
        nowMicros: Long?,
        urlLimits: UrlLimits = UrlLimits(),
        periodStartMicros: Long = period.startMicros ?: 0L,
        periodDurationMicros: Long? = period.durationMicros ?: manifest.durationMicros,
        /**
         * For a live presentation, the Period time before which nothing is listed, or null to list
         * the whole time-shift buffer. The segment that holds it is listed. The reader passes the
         * start of the last segment FFmpeg asked for, since FFmpeg never reads behind it in a live
         * playlist, so a reload builds only the segments it may still read (#969).
         */
        notBeforeMicros: Long? = null,
        /** For a live presentation, how long before its end a segment is listed, at most from its start (#1406). */
        earlyMicros: Long = 0L,
        /** How many segments past those are listed too, where the manifest says when each one begins (#1406). */
        ahead: Int = 0,
    ): DashTimedPlan? {
        val totalMicros = periodDurationMicros?.also {
            require(it >= 0) { "a duration of $it microseconds is negative" }
        }
        val window = liveWindow(manifest, periodStartMicros, nowMicros)?.let { whole ->
            val from = if (notBeforeMicros != null && notBeforeMicros > whole.fromMicros) minOf(notBeforeMicros, whole.edgeMicros) else whole.fromMicros
            LiveWindow(from, whole.edgeMicros, earlyMicros, ahead)
        }
        val list = representation.segmentList
        val template = representation.segmentTemplate
        return when {
            list != null && list.segments.isNotEmpty() -> listPlan(list, totalMicros, window)
            template != null -> templatePlan(template, representation, totalMicros, window, policy, urlLimits)
            representation.segmentBase != null -> null
            else -> {
                require(window == null) { "a live representation needs segment addressing" }
                val whole = requireNotNull(totalMicros) { "a single-file representation needs a duration" }
                DashTimedPlan(null, null, listOf(DashTimedSegment(representation.baseUrl, null, 1, 0, whole)))
            }
        }
    }

    /**
     * How far back a live presentation that names no time-shift buffer is listed: a day. Such a
     * manifest keeps its whole history, so a late viewer can start at the beginning of an event
     * (#1189). A channel that never ends would make a list of every segment since its first day.
     */
    internal const val MAX_LIVE_WINDOW_MICROS: Long = 86_400_000_000L

    /** The span of Period time, in microseconds, whose segments a live presentation has available. */
    private class LiveWindow(
        val fromMicros: Long,
        val edgeMicros: Long,
        /** How long before its end a segment is listed, at most from its start, and how many more after those (#1406). */
        val earlyMicros: Long = 0L,
        val ahead: Int = 0,
    ) {
        /** Where the last segment listed may end, for segments of [durationMicros]. */
        fun reach(durationMicros: Long): Long = edgeMicros + minOf(earlyMicros, durationMicros) + ahead * durationMicros
    }

    /**
     * How many segments of [duration] ticks [totalMicros] holds, the last one whole or not. Counted
     * in ticks, because a length cut to whole microseconds is wrong by its fraction for each segment
     * (#1135).
     */
    private fun countOver(totalMicros: Long, duration: Long, timescale: Long): Long {
        val ticks = rescale(totalMicros, timescale, 1_000_000L, "the period in timescale units")
        return ticks / duration + if (ticks % duration != 0L) 1 else 0
    }

    /**
     * Whether a live [manifest] states an end that the clock has passed: a packager ends a live
     * event by stating `mediaPresentationDuration` in an update (DASH-IF IOP), and the presentation
     * then ends that long after its availability start (#616).
     */
    internal fun liveEnded(manifest: DashManifest, nowMicros: Long): Boolean {
        if (!manifest.isDynamic) return false
        val duration = manifest.durationMicros ?: return false
        val start = manifest.availabilityStartTimeMicros ?: return false
        return nowMicros - start >= duration
    }

    private fun liveWindow(manifest: DashManifest, periodStartMicros: Long, nowMicros: Long?): LiveWindow? {
        if (!manifest.isDynamic) return null
        val start = requireNotNull(manifest.availabilityStartTimeMicros) {
            "a live manifest needs an availabilityStartTime"
        }
        val now = requireNotNull(nowMicros) { "a live manifest needs the time of day" }
        val edge = now - start - periodStartMicros
        return LiveWindow(edge - (manifest.timeShiftBufferDepthMicros ?: MAX_LIVE_WINDOW_MICROS), edge)
    }

    /** Whether a segment that ends at [endMicros] of Period time is in this window, or anywhere when there is none. */
    private fun LiveWindow?.holds(endMicros: Long, durationMicros: Long): Boolean =
        this == null || (endMicros <= reach(durationMicros) && endMicros > fromMicros)

    private fun listPlan(list: DashSegmentList, totalMicros: Long?, window: LiveWindow?): DashTimedPlan {
        val count = list.segments.size
        val timeline = expandTimeline(list.timeline, list.timescale, totalMicros, window, count.toLong(), list.presentationTimeOffset)
        val segments = ArrayList<DashTimedSegment>(count)
        if (timeline.isNotEmpty()) {
            // The timeline holds only the segments still in the window, each with its place in the
            // whole list, so each is paired with the address at that place. Paired by its place among
            // the ones left, the list's first address took the timing of the first segment still in
            // the window, and the player asked for segments long gone (#743).
            for (timed in timeline) {
                val entry = list.segments.getOrNull(timed.index.toInt()) ?: break
                segments += DashTimedSegment(entry.url, entry.range, list.startNumber + timed.index, timed.startMicros, timed.durationMicros)
            }
            return DashTimedPlan(list.initializationUrl, list.initializationRange, segments)
        }
        for ((index, entry) in list.segments.withIndex()) {
            val (startMicros, durationMicros) = when {
                list.duration != null -> {
                    fun at(place: Long) = rescale(times(place, list.duration, "a segment start"), 1_000_000L, list.timescale, "a segment start")
                    require(at(1) > 0) { "degenerate segment duration" }
                    at(index.toLong()).let { it to at(index + 1L) - it }
                }
                else -> {
                    val total = requireNotNull(totalMicros) { "a SegmentList without durations needs a total duration" }
                    val each = total / count
                    require(each > 0) { "degenerate segment duration" }
                    index * each to each
                }
            }
            if (window.holds(startMicros + durationMicros, durationMicros)) {
                segments += DashTimedSegment(entry.url, entry.range, list.startNumber + index, startMicros, durationMicros)
            }
        }
        return DashTimedPlan(list.initializationUrl, list.initializationRange, segments)
    }

    private fun templatePlan(
        template: DashSegmentTemplate,
        representation: DashRepresentation,
        totalMicros: Long?,
        window: LiveWindow?,
        policy: DashUrlPolicy,
        urlLimits: UrlLimits,
    ): DashTimedPlan {
        val media = template.media
            ?: throw IllegalArgumentException("SegmentTemplate without media for ${representation.id}")
        require(template.timescale > 0) { "SegmentTemplate timescale must be positive, not ${template.timescale}" }
        val budget = UrlBudget(urlLimits.planUrls, urlLimits.planChars, "the segment plan")
        val base = UrlBase(representation.baseUrl)
        val initialization = template.initialization?.let {
            budget.resolve(base, substitute(it, representation, number = null, time = null), policy)
        }
        val mediaTemplate = compileTemplate(media, representation, numberKnown = true, timeKnown = true)
        val segments = mutableListOf<DashTimedSegment>()
        fun add(number: Long, time: Long, startMicros: Long, durationMicros: Long) {
            segments += DashTimedSegment(
                budget.resolve(base, renderTemplate(mediaTemplate, number, time), policy),
                null,
                number,
                startMicros,
                durationMicros,
            )
        }
        // A live window lists at most what the plan's budgets hold, the segments nearest the live
        // edge, where FFmpeg starts anyway. A window past them, a 72 hour time shift of two second
        // segments among them, was refused as a whole, so the channel never opened (#750). Each
        // address costs its base and its reference, whose number or time takes at most 20 digits.
        val liveLimit: Long? = window?.let {
            val cost = base.url.length.toLong() + media.length + 20
            minOf(urlLimits.planUrls.toLong() - 1, (urlLimits.planChars - (initialization?.length ?: 0)) / cost).coerceAtLeast(1)
        }
        if (template.timeline.isNotEmpty()) {
            val timed = expandTimeline(template.timeline, template.timescale, totalMicros, window, null, template.presentationTimeOffset)
            val listed = if (liveLimit != null && timed.size > liveLimit) timed.subList(timed.size - liveLimit.toInt(), timed.size) else timed
            for (entry in listed) {
                val number = plus(template.startNumber, entry.index, "a segment number")
                if (template.endNumber != null && number > template.endNumber) break
                budget.reserve(1)
                add(number, entry.time, entry.startMicros, entry.durationMicros)
            }
        } else {
            val segmentDuration = template.duration
                ?: throw IllegalArgumentException("SegmentTemplate needs duration or a timeline")
            val segmentMicros = rescale(segmentDuration, 1_000_000L, template.timescale, "the segment duration")
            require(segmentMicros > 0) { "degenerate segment duration" }
            var first: Long
            var end: Long
            // endNumber names the last segment, so it counts them when nothing else does.
            val count = template.endNumber?.let { (minus(it, template.startNumber, "the segment count") + 1).coerceAtLeast(0) }
            if (window == null) {
                first = 0
                end = when (val total = totalMicros) {
                    null -> count ?: throw IllegalArgumentException("cannot count segments without a duration")
                    else -> countOver(total, segmentDuration, template.timescale)
                }
            } else {
                // Segment k ends at (k + 1) segment lengths, and is available once that has passed.
                // Counted in the manifest's own ticks: a length cut to microseconds gave a stream
                // that counts from 1970 a hundred segments that do not exist yet (#1135).
                fun passed(micros: Long): Long =
                    if (micros < 0) 0 else rescale(micros, template.timescale, 1_000_000L, "the live edge") / segmentDuration
                end = passed(window.edgeMicros + minOf(window.earlyMicros, segmentMicros))
                if (end > 0) end += window.ahead
                first = passed(window.fromMicros)
                // A live presentation that states its length has no segment past it, so the clock
                // alone listed segments that do not exist after the event ended (#616).
                totalMicros?.let { total -> end = minOf(end, countOver(total, segmentDuration, template.timescale)) }
            }
            if (count != null) end = minOf(end, count)
            if (liveLimit != null && end - first > liveLimit) first = end - liveLimit
            budget.reserve((end - first).coerceAtLeast(0))
            fun startOf(k: Long) = rescale(times(k, segmentDuration, "a segment time"), 1_000_000L, template.timescale, "a segment start")
            for (k in first until end) {
                val startMicros = startOf(k)
                // The last segment of a finished presentation ends with it, not a whole length later.
                val next = startOf(k + 1)
                add(
                    plus(template.startNumber, k, "a segment number"),
                    times(k, segmentDuration, "a segment time"),
                    startMicros,
                    (if (totalMicros != null) minOf(next, totalMicros) else next) - startMicros,
                )
            }
        }
        return DashTimedPlan(initialization, null, segments)
    }

    /**
     * [start], the `t` of an entry, when it lies after the start of the last segment of [before], which ends at [end].
     * Packagers overlap two segments a little, but a timeline that goes back further would play one time many times.
     */
    private fun startAfter(before: DashTimelineEntry?, end: Long, start: Long): Long {
        require(before == null || start > end - before.d) { "a SegmentTimeline goes back from $end to $start" }
        return start
    }

    /** One timeline segment: its place in the timeline, its time in timescale units, and its span in microseconds. */
    private class TimelineSegment(val index: Long, val time: Long, val startMicros: Long, val durationMicros: Long)

    /**
     * [timeline] laid out segment by segment, at most [limit] of them, keeping those in [window].
     * An `r` of -1 repeats until the next entry's start, the Period's end, or for a live
     * presentation the live edge. Times count from [presentationTimeOffset], and a segment that ends
     * before the Period starts or begins after it ends is left out (#1084).
     */
    private fun expandTimeline(
        timeline: List<DashTimelineEntry>,
        timescale: Long,
        totalMicros: Long?,
        window: LiveWindow?,
        limit: Long?,
        presentationTimeOffset: Long = 0,
    ): List<TimelineSegment> {
        val out = ArrayDeque<TimelineSegment>()
        var time = 0L
        var index = 0L
        fun micros(units: Long) = rescale(units, 1_000_000L, timescale, "a segment time")
        fun timescaleUnits(micros: Long) = rescale(micros, timescale, 1_000_000L, "the period in timescale units")
        for ((at, entry) in timeline.withIndex()) {
            require(entry.d > 0) { "degenerate segment duration" }
            entry.t?.let { time = startAfter(timeline.getOrNull(at - 1), time, it) }
            val repeats: Long = if (entry.r >= 0) entry.r else {
                val untilTime = timeline.getOrNull(at + 1)?.t
                    ?: totalMicros?.let { plus(timescaleUnits(it), presentationTimeOffset, "the period end") }
                    ?: window?.let { plus(timescaleUnits(it.reach(micros(entry.d)).coerceAtLeast(0)), presentationTimeOffset, "the live edge") }
                    ?: throw IllegalArgumentException("SegmentTimeline r=-1 needs the next entry's t or a duration to stop at")
                val span = minus(untilTime, time, "the time until the next entry")
                if (span <= 0) 0 else (span - 1) / entry.d
            }
            val durationMicros = micros(entry.d)
            // A segment shorter than a microsecond truncates to none, which turned off the step over
            // a live window and left the loop one segment a pass through some 1e16 repeats (#746).
            // The template path refuses the same case.
            require(durationMicros > 0) { "degenerate segment duration: ${entry.d} at timescale $timescale is under a microsecond" }
            var repeat = 0L
            while (repeat <= repeats) {
                if (limit != null && index >= limit) return out
                val startMicros = micros(minus(time, presentationTimeOffset, "a segment start"))
                // Nothing that starts where the list ends is in it, and the timeline is in order.
                if (window != null && startMicros >= window.reach(durationMicros)) return out
                if (totalMicros != null && totalMicros > 0 && startMicros >= totalMicros) return out
                // A timeline can repeat one entry for days: step over what left the live window, and
                // over what a media file holds before the Period starts in it (#1084).
                val behind = maxOf(window?.fromMicros ?: 0L, 0L) - (startMicros + durationMicros)
                val skip = if (behind > 0) minOf(behind / durationMicros, repeats - repeat) else 0
                if (skip > 0) {
                    time = plus(time, times(skip, entry.d, "a segment time"), "a segment time")
                    index = plus(index, skip, "a segment number")
                    repeat += skip
                    continue
                }
                if (startMicros + durationMicros > 0 && window.holds(startMicros + durationMicros, durationMicros)) {
                    // A live window past the limit keeps the segments nearest its edge (#1189).
                    if (window != null && out.size >= MAX_PLAN_URLS) out.removeFirst()
                    require(out.size < MAX_PLAN_URLS) { "the segment plan needs more than $MAX_PLAN_URLS URLs" }
                    out += TimelineSegment(index, time, startMicros, durationMicros)
                }
                time = plus(time, entry.d, "a segment time")
                index = plus(index, 1, "a segment number")
                repeat++
            }
        }
        return out
    }

    /**
     * [value] times [multiplier], divided by [divisor], which is positive. The division comes
     * first, so the product passes the range of a Long only when the result nearly does.
     */
    private fun rescale(value: Long, multiplier: Long, divisor: Long, what: String): Long =
        plus(
            times(value / divisor, multiplier, what),
            times(value % divisor, multiplier, what) / divisor,
            what,
        )

    /** [a] + [b], or a refusal naming [what] when the sum passes the range of a Long. */
    private fun plus(a: Long, b: Long, what: String): Long {
        val sum = a + b
        if (((a xor sum) and (b xor sum)) < 0) throw IllegalArgumentException("$what passes the range of a Long")
        return sum
    }

    /** [a] - [b], or a refusal naming [what] when the difference passes the range of a Long. */
    private fun minus(a: Long, b: Long, what: String): Long {
        val difference = a - b
        if (((a xor b) and (a xor difference)) < 0) throw IllegalArgumentException("$what passes the range of a Long")
        return difference
    }

    /** [a] times [b], or a refusal naming [what] when the product passes the range of a Long. */
    private fun times(a: Long, b: Long, what: String): Long {
        if (a == 0L || b == 0L) return 0L
        val product = a * b
        if (product / b != a || (a == -1L && b == Long.MIN_VALUE) || (b == -1L && a == Long.MIN_VALUE)) {
            throw IllegalArgumentException("$what passes the range of a Long")
        }
        return product
    }

    /**
     * The URLs one segment plan, one representation's SegmentList or one parse builds, and the
     * characters it reads to build them. Each URL reads its reference and the base URL it
     * resolves against, which covers the URL, never longer than the two, and the work of
     * resolving it. [resolve] charges a URL before that work and refuses the URL that passes a
     * ceiling. [reserve] refuses a count that can never fit, before any of its URLs is built. A
     * [parent] is charged with everything this budget is.
     */
    private class UrlBudget(
        private val maxUrls: Int,
        private val maxChars: Long,
        private val what: String,
        private val parent: UrlBudget? = null,
    ) {
        private var urls = 0
        private var chars = 0L

        fun reserve(count: Long) {
            if (count > maxUrls - urls) throw IllegalArgumentException("$what needs more than $maxUrls URLs")
            parent?.reserve(count)
        }

        fun resolve(base: UrlBase, reference: String, policy: DashUrlPolicy): String {
            charge(base.url.length.toLong() + reference.length)
            val url = resolveUrl(base, reference, policy)
            if (url.length > MAX_URL_LENGTH) {
                throw IllegalArgumentException("$what has a URL longer than $MAX_URL_LENGTH characters")
            }
            return url
        }

        private fun charge(cost: Long) {
            if (urls == maxUrls) throw IllegalArgumentException("$what needs more than $maxUrls URLs")
            if (cost > maxChars - chars) {
                throw IllegalArgumentException("$what reads more than $maxChars characters of base URLs and references")
            }
            urls++
            chars += cost
            parent?.charge(cost)
        }
    }

    /** A piece of a compiled SegmentTemplate: fixed text, or a `$Number$` or `$Time$` field. */
    private sealed interface TemplatePart {
        class Text(val text: String) : TemplatePart
        class Field(val isNumber: Boolean, val width: Int) : TemplatePart
    }

    /** `$identifier$` substitution, the `$Number%05d$` width form and `$$` escape included. */
    internal fun substitute(
        template: String,
        representation: DashRepresentation,
        number: Long?,
        time: Long?,
    ): String = renderTemplate(
        compileTemplate(template, representation, numberKnown = number != null, timeKnown = time != null),
        number ?: 0L,
        time ?: 0L,
    )

    /**
     * [template] split into its parts once, so each segment costs only the length of its URL.
     * `$RepresentationID$`, `$Bandwidth$` and `$$` do not change between segments and are written
     * into the text here. A `$Number$` or `$Time$` that is not known stays literal, and so does any
     * other `$...$`, whose closing `$` then opens the next field.
     */
    private fun compileTemplate(
        template: String,
        representation: DashRepresentation,
        numberKnown: Boolean,
        timeKnown: Boolean,
    ): List<TemplatePart> {
        if (template.length > MAX_URL_LENGTH) {
            throw IllegalArgumentException("a SegmentTemplate is longer than $MAX_URL_LENGTH characters")
        }
        val parts = mutableListOf<TemplatePart>()
        val text = StringBuilder()
        // Every URL holds all the fixed text, so a value written into it may not take the fixed
        // text past the URL limit. The template's own characters are bounded above.
        var flushed = 0
        fun addValue(value: String) {
            if (value.length > MAX_URL_LENGTH - flushed - text.length) {
                throw IllegalArgumentException("a SegmentTemplate puts more than $MAX_URL_LENGTH characters into every URL")
            }
            text.append(value)
        }
        var i = 0
        while (i < template.length) {
            val c = template[i]
            if (c != '$') { text.append(c); i++; continue }
            val end = template.indexOf('$', i + 1)
            if (end < 0) { text.append(c); i++; continue }
            val token = template.substring(i + 1, end)
            val name = token.substringBefore('%')
            val format = token.substringAfter('%', "")
            when {
                name.isEmpty() -> text.append('$')
                name == "RepresentationID" -> addValue(representation.id ?: "")
                name == "Bandwidth" -> addValue(representation.bandwidth.toString().padStart(padWidth(format), '0'))
                (name == "Number" && numberKnown) || (name == "Time" && timeKnown) -> {
                    if (text.isNotEmpty()) {
                        flushed += text.length
                        parts += TemplatePart.Text(text.toString())
                        text.clear()
                    }
                    parts += TemplatePart.Field(isNumber = name == "Number", width = padWidth(format))
                }
                else -> { text.append(c); i++; continue }
            }
            i = end + 1
        }
        if (text.isNotEmpty()) parts += TemplatePart.Text(text.toString())
        return parts
    }

    /**
     * The width a `%0Nd` format asks for: 0 without one, or for a format that is not a number, as
     * before. A number below 0 or past [MAX_PAD_WIDTH] is refused, however many digits it has.
     */
    private fun padWidth(format: String): Int {
        if (format.isEmpty()) return 0
        // %0Nd: zero-pad to N. The only printf form the spec allows here.
        val number = format.removePrefix("0").removeSuffix("d")
        if (number.isEmpty() || number.any { it !in '0'..'9' && it != '-' }) return 0
        val width = number.toIntOrNull()
        if (width == null || width < 0 || width > MAX_PAD_WIDTH) {
            val shown = if (number.length > 12) number.take(12) + "..." else number
            throw IllegalArgumentException("a SegmentTemplate pads to $shown digits, and the limit is $MAX_PAD_WIDTH")
        }
        return width
    }

    /** One URL from [parts], refused before it passes [MAX_URL_LENGTH]. */
    private fun renderTemplate(parts: List<TemplatePart>, number: Long, time: Long): String {
        val out = StringBuilder()
        for (part in parts) {
            val piece = when (part) {
                is TemplatePart.Text -> part.text
                is TemplatePart.Field -> (if (part.isNumber) number else time).toString().padStart(part.width, '0')
            }
            if (piece.length > MAX_URL_LENGTH - out.length) {
                throw IllegalArgumentException("a SegmentTemplate makes a URL longer than $MAX_URL_LENGTH characters")
            }
            out.append(piece)
        }
        return out.toString()
    }

    /**
     * The element's BaseURLs applied onto [parent], charged to [budget], or [parent] itself
     * when the element has none. Each level's base is split once, however many elements below
     * resolve against it.
     *
     * Several BaseURLs are alternative locations (#440): each resolves against every location of
     * the level above, in the order the manifest asks for, the first being the base that the
     * addresses below are built from. A location the policy refuses is left out, and only when it
     * refuses every one is the element refused. A base with more than one location is recorded in
     * [alternatives], at most [MAX_BASE_LOCATIONS] locations of it.
     */
    private fun resolveBaseUrl(
        parent: UrlBase,
        element: XmlElement,
        policy: DashUrlPolicy,
        budget: UrlBudget,
        alternatives: MutableMap<String, DashBaseUrls>,
    ): UrlBase {
        val own = element.children("BaseURL").mapNotNull { base ->
            base.text.trim().takeIf { it.isNotEmpty() }?.let { base to it }
        }
        if (own.isEmpty()) return parent
        // A stable sort, so the document's order decides between equals.
        val ordered = own.sortedWith(compareBy({ dvbNumber(it.first, "priority") ?: 1 }, { -(dvbNumber(it.first, "weight") ?: 1) }))
        val above = parent.locations.ifEmpty { listOf(DashBaseUrl(parent.url)) }
        val locations = LinkedHashMap<String, DashBaseUrl>()
        var refusal: DashUrlRefusedException? = null
        for ((base, reference) in ordered) {
            for (location in above) {
                if (locations.size == MAX_BASE_LOCATIONS) break
                val from = if (location.url == parent.url) parent else UrlBase(location.url)
                val url = try {
                    budget.resolve(from, reference, policy)
                } catch (refused: DashUrlRefusedException) {
                    refusal = refusal ?: refused
                    continue
                }
                val _ = locations.getOrPut(url) {
                    DashBaseUrl(
                        url = url,
                        serviceLocation = base.attr("serviceLocation")?.trim()?.takeIf { it.isNotEmpty() } ?: location.serviceLocation,
                        priority = dvbNumber(base, "priority") ?: location.priority,
                        weight = dvbNumber(base, "weight") ?: location.weight,
                    )
                }
            }
        }
        val list = locations.values.toList()
        if (list.isEmpty()) throw refusal ?: DashUrlRefusedException("no BaseURL of <${element.name}> resolves")
        // A single one with a name is kept too, for a service that adds others to it (#1583).
        val known = alternatives[list.first().url]?.locations?.size ?: 0
        if ((list.size > 1 && known < 2) || (known == 0 && list.first().serviceLocation != null)) {
            alternatives[list.first().url] = DashBaseUrls(list.first().url, list)
        }
        // The location that is read first says how early its segments come. Each level adds its own (#1406).
        val first = ordered.first().first
        return UrlBase(
            list.first().url,
            if (list.size > 1) list else emptyList(),
            earlyMicros = minOf(parent.earlyMicros + earlyMicros(first.attr(TIME_OFFSET)), WHOLE_AHEAD_MICROS),
            complete = first.attr(TIME_COMPLETE) ?: parent.complete,
        )
    }

    /** The DVB attribute [name] of a BaseURL, under whatever prefix its namespace was given, or null. */
    private fun dvbNumber(base: XmlElement, name: String): Int? =
        base.attributes.entries.firstOrNull { (key, _) -> key == name || key.endsWith(":$name") }?.value?.trim()?.toIntOrNull()

    /**
     * RFC 3986 resolution (section 5.2), then [policy].
     *
     * A reference resolves against the base's path alone: the base's query and fragment never take
     * part, so a slash inside a signed query cannot pass for a directory. A scheme is detected by
     * its grammar rather than by looking for `://`, which is what let `file:/etc/passwd` through as
     * a relative path and would have accepted a relative segment name that happened to contain
     * `://` as absolute.
     */
    internal fun resolveUrl(
        base: String,
        reference: String,
        policy: DashUrlPolicy = DashUrlPolicy.Default,
    ): String = resolveUrl(UrlBase(base), reference, policy)

    /**
     * A base URL, split on first use and then kept, for every reference resolved against it. A
     * reference with a scheme of its own never needs the split.
     */
    private class UrlBase(
        val url: String,
        val locations: List<DashBaseUrl> = emptyList(),
        /** How early its segments may be asked for, from the `BaseURL`s down to this one, and what the nearest says of [TIME_COMPLETE] (#1406). */
        val earlyMicros: Long = 0L,
        val complete: String? = null,
    ) {
        val parts: UriParts by lazy { split(url) }
        val scheme: String? by lazy { schemeOf(url) }
        val origin: String by lazy { originOf(url) }
    }

    private fun resolveUrl(base: UrlBase, reference: String, policy: DashUrlPolicy): String {
        val target = split(reference)
        val resolved = if (target.scheme != null) {
            target.copy(path = removeDotSegments(target.path))
        } else {
            val from = base.parts
            // `//host/path` inherits the manifest's scheme, and refuses when there is none to
            // inherit rather than guessing one.
            if (target.authority != null && from.scheme == null) {
                throw DashUrlRefusedException("$reference is scheme-relative and the manifest URL ${base.url} has no scheme")
            }
            when {
                target.authority != null -> target.copy(scheme = from.scheme, path = removeDotSegments(target.path))
                target.path.isEmpty() -> from.copy(query = target.query ?: from.query, fragment = target.fragment)
                target.path.startsWith("/") ->
                    target.copy(scheme = from.scheme, authority = from.authority, path = removeDotSegments(target.path))
                else -> target.copy(
                    scheme = from.scheme,
                    authority = from.authority,
                    path = removeDotSegments(merge(from, target.path)),
                )
            }
        }
        return checkAgainst(base, resolved.toString(), policy)
    }

    /** A URI in the five parts of RFC 3986, appendix B. A part that is absent is null. */
    private data class UriParts(
        val scheme: String?,
        val authority: String?,
        val path: String,
        val query: String?,
        val fragment: String?,
    ) {
        override fun toString(): String = buildString {
            if (scheme != null) append(scheme).append(':')
            if (authority != null) append("//").append(authority)
            append(path)
            if (query != null) append('?').append(query)
            if (fragment != null) append('#').append(fragment)
        }
    }

    private fun split(uri: String): UriParts {
        val scheme = schemeOf(uri)
        val rest = if (scheme == null) uri else uri.substring(uri.indexOf(':') + 1)
        val parts = checkNotNull(RELATIVE_PARTS.matchEntire(rest)) { "every string matches this pattern" }.groups
        return UriParts(
            scheme = if (scheme == null) null else uri.substring(0, uri.indexOf(':')),
            authority = parts[2]?.value,
            path = parts[3]?.value.orEmpty(),
            query = parts[5]?.value,
            fragment = parts[7]?.value,
        )
    }

    /** The base's path up to its last slash, with [path] after it. RFC 3986, section 5.2.3. */
    private fun merge(base: UriParts, path: String): String {
        if (base.authority != null && base.path.isEmpty()) return "/$path"
        val cut = base.path.lastIndexOf('/')
        return if (cut < 0) path else base.path.substring(0, cut + 1) + path
    }

    /**
     * `.` and `..` segments applied and removed. RFC 3986, section 5.2.4, walked with an index
     * rather than by cutting the front off the input, so the cost follows the length of [path].
     */
    internal fun removeDotSegments(path: CharSequence): String {
        val output = StringBuilder(path.length)
        fun dropLastSegment() = output.setLength(output.lastIndexOf("/").coerceAtLeast(0))
        val n = path.length
        var i = 0
        while (i < n) {
            when {
                path.startsWith("../", i) -> i += 3
                path.startsWith("./", i) -> i += 2
                path.startsWith("/./", i) -> i += 2
                i + 2 == n && path.startsWith("/.", i) -> {
                    output.append('/')
                    i = n
                }
                path.startsWith("/../", i) -> {
                    i += 3
                    dropLastSegment()
                }
                i + 3 == n && path.startsWith("/..", i) -> {
                    dropLastSegment()
                    output.append('/')
                    i = n
                }
                (i + 1 == n && path[i] == '.') || (i + 2 == n && path.startsWith("..", i)) -> i = n
                else -> {
                    val end = path.indexOf('/', i + 1).let { if (it < 0) n else it }
                    // Not append(path, i, end): on the web that converts all of [path] each time.
                    output.append(path.subSequence(i, end))
                    i = end
                }
            }
        }
        return output.toString()
    }

    /** The whole of [DashUrlPolicy], applied once, at the only place a URL is produced. */
    private fun checkAgainst(base: UrlBase, resolved: String, policy: DashUrlPolicy): String {
        val scheme = schemeOf(resolved)
            ?: throw DashUrlRefusedException("$resolved has no scheme, so nothing can vouch for it")
        if (scheme !in policy.allowedSchemes) {
            throw DashUrlRefusedException(
                "the manifest asked for $resolved; scheme '$scheme' is not in " +
                    "${policy.allowedSchemes.sorted()}, and a manifest is untrusted input",
            )
        }
        if (!policy.allowSchemeDowngrade && base.scheme == "https" && scheme != "https") {
            throw DashUrlRefusedException(
                "an https manifest asked for $resolved over '$scheme'; set " +
                    "DashUrlPolicy(allowSchemeDowngrade = true) if that is genuinely intended",
            )
        }
        if (policy.sameOriginOnly && originOf(resolved) != base.origin) {
            throw DashUrlRefusedException(
                "the manifest at ${base.origin} asked for $resolved, and this policy is " +
                    "sameOriginOnly; use DashUrlPolicy.Default to allow other CDN hosts",
            )
        }
        return resolved
    }

    /**
     * [url], which a playlist written from the manifest at [manifestUrl] names, checked against
     * the whole of [policy] as if the manifest had named it.
     */
    internal fun requireAllowed(manifestUrl: String, url: String, policy: DashUrlPolicy): String =
        checkAgainst(UrlBase(manifestUrl), url, policy)

    /** The manifest URL itself goes through the scheme half of the policy before it is fetched. */
    @HiddenFromObjC
    @JvmSynthetic
    @io.github.yuroyami.kiteplayer.KitePlayerInternalApi
    public fun requireAllowedScheme(url: String, policy: DashUrlPolicy) {
        val scheme = schemeOf(url)
            ?: throw DashUrlRefusedException("$url has no scheme, so nothing can vouch for it")
        if (scheme !in policy.allowedSchemes) {
            throw DashUrlRefusedException(
                "$url uses scheme '$scheme', which is not in ${policy.allowedSchemes.sorted()}",
            )
        }
    }

    /** The lowercase scheme of [url], or null when it has none. `scheme:` per RFC 3986. */
    private fun schemeOf(url: String): String? {
        val colon = url.indexOf(':')
        if (colon <= 0) return null
        if (!url[0].isLetter()) return null
        for (i in 1 until colon) {
            val ch = url[i]
            if (!ch.isLetterOrDigit() && ch != '+' && ch != '-' && ch != '.') return null
        }
        return url.substring(0, colon).lowercase()
    }

    /** Scheme and authority, compared case-blind. The port is not normalised, so it must match too. */
    private fun originOf(url: String): String {
        val parts = split(url)
        return "${parts.scheme?.lowercase()}://${parts.authority?.lowercase()}"
    }

    /**
     * The events of an `EventStream` element (ISO/IEC 23009-1, 5.10.2), each placed from its
     * Period's start: its `presentationTime` less the stream's `presentationTimeOffset`, in the
     * stream's `timescale`, which is 1 when it states none. The message is the `messageData`
     * attribute, or else the element's text, decoded when its `contentEncoding` is `base64`. An
     * event that a number of it cannot be read leaves only itself out (#702).
     */
    private fun parseEventStream(stream: XmlElement): List<DashEvent> {
        val scheme = stream.attr("schemeIdUri")?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val value = stream.attr("value")
        val timescale = stream.attr("timescale")?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: 1L
        val offset = stream.attr("presentationTimeOffset")?.trim()?.toLongOrNull() ?: 0L
        fun micros(ticks: Long): Long = ticks / timescale * 1_000_000 + ticks % timescale * 1_000_000 / timescale
        return stream.children("Event").mapNotNull { event ->
            val time = event.attr("presentationTime")?.trim()?.let { it.toLongOrNull() ?: return@mapNotNull null } ?: 0L
            val duration = event.attr("duration")?.trim()?.let { it.toLongOrNull() ?: return@mapNotNull null }
            val text = event.attr("messageData") ?: event.text
            val data = if (event.attr("contentEncoding").equals("base64", ignoreCase = true)) {
                decodeBase64(text) ?: return@mapNotNull null
            } else {
                text.encodeToByteArray()
            }
            DashEvent(
                position = micros(time - offset).microseconds,
                duration = duration?.let { micros(it).microseconds },
                schemeIdUri = scheme,
                value = value,
                id = event.attr("id"),
                messageData = data,
                inband = false,
            )
        }
    }

    /** [text] as Base64, with any white space in it skipped, or null when it is not Base64. */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private fun decodeBase64(text: String): ByteArray? =
        runCatching { kotlin.io.encoding.Base64.Default.decode(text.filterNot { it.isWhitespace() }) }.getOrNull()

    /** The address that says a Period is to be taken out of the presentation (ISO/IEC 23009-1, 5.5.3). */
    private const val RESOLVE_TO_ZERO = "urn:mpeg:dash:resolve-to-zero:2013"

    /**
     * ISO 8601 duration to microseconds, every component xs:duration allows plus weeks.
     * P0Y0M0DT0H9M56.46S is what several packagers emit, and rejecting the year and
     * month zeros killed the whole manifest. Years and months use the 365 and 30 day
     * conventions, which is what every player does with a calendar-free duration.
     */
    internal fun parseIsoDurationMicros(raw: String): Long {
        val match = ISO_DURATION.matchEntire(raw.trim())
            ?: throw IllegalArgumentException("not an ISO 8601 duration: $raw")
        val g = match.groupValues
        // The seconds are read exactly, whole seconds and up to six digits of fraction; a double
        // made PT2.002S 2,001,999 us (#757). A fraction of a larger unit is rare and rounds.
        fun part(text: String, unitSeconds: Long): Long =
            text.toDoubleOrNull()?.let { round(it * unitSeconds * 1_000_000).toLong() } ?: 0L
        return part(g[1], 365L * 86_400) + part(g[2], 30L * 86_400) + part(g[3], 7L * 86_400) +
            part(g[4], 86_400) + part(g[5], 3_600) + part(g[6], 60) + exactSecondsMicros(g[7])
    }

    /** [text], decimal seconds, in microseconds without a double: digits past the sixth are dropped. */
    private fun exactSecondsMicros(text: String): Long {
        if (text.isEmpty()) return 0L
        val point = text.indexOfFirst { it == '.' || it == ',' }
        val whole = (if (point < 0) text else text.substring(0, point)).ifEmpty { "0" }.toLongOrNull() ?: return 0L
        val fraction = if (point < 0) "" else text.substring(point + 1).take(6).padEnd(6, '0')
        return whole * 1_000_000 + (fraction.toLongOrNull() ?: 0L)
    }

    /**
     * An xs:dateTime such as `2026-10-02T10:00:00Z`, `2026-10-02T12:00:00.5+02:00` or
     * `2026-10-02T10:00:00`, in microseconds since 1970 UTC. A time without a zone is read as
     * UTC, which is what live packagers mean by it.
     */
    internal fun parseDateTimeMicros(raw: String): Long {
        val match = DATE_TIME.matchEntire(raw.trim()) ?: throw IllegalArgumentException("not an xs:dateTime: $raw")
        val g = match.groupValues
        val year = g[1].toLong()
        val month = g[2].toInt()
        val day = g[3].toInt()
        require(month in 1..12 && day in 1..31) { "not an xs:dateTime: $raw" }
        val seconds = daysFromCivil(year, month, day) * 86_400 + g[4].toLong() * 3_600 + g[5].toLong() * 60 + g[6].toLong()
        val fraction = g[7].takeIf { it.isNotEmpty() }?.let { (it.take(6).padEnd(6, '0')).toLong() } ?: 0L
        val offsetSeconds = when {
            g[8].isEmpty() || g[8] == "Z" -> 0L
            else -> (if (g[8].startsWith('-')) -1 else 1) * (g[9].toLong() * 3_600 + g[10].toLong() * 60)
        }
        return (seconds - offsetSeconds) * 1_000_000 + fraction
    }

    /** Days from 1970-01-01 to the proleptic Gregorian [year]-[month]-[day]. */
    private fun daysFromCivil(year: Long, month: Int, day: Int): Long {
        val y = if (month <= 2) year - 1 else year
        val era = (if (y >= 0) y else y - 399) / 400
        val yearOfEra = y - era * 400
        val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
        val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
        return era * 146_097 + dayOfEra - 719_468
    }

    private val DATE_TIME = Regex(
        """(-?\d{4,})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?(Z|[+-](\d{2}):(\d{2}))?""",
    )

    /** Appendix B of RFC 3986 without the scheme, which [schemeOf] reads by its grammar first. */
    private val RELATIVE_PARTS = Regex("""(//([^/?#]*))?([^?#]*)(\?([^#]*))?(#([\s\S]*))?""")

    private val ISO_DURATION = Regex(
        """P(?:([0-9.]+)Y)?(?:([0-9.]+)M)?(?:([0-9.]+)W)?(?:([0-9.]+)D)?""" +
            """(?:T(?:([0-9.]+)H)?(?:([0-9.]+)M)?(?:([0-9.]+)S)?)?""",
    )
}
