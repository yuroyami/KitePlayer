package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.network.xml.XmlElement
import io.github.yuroyami.kiteplayer.network.xml.XmlLimits
import io.github.yuroyami.kiteplayer.network.xml.XmlMini
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * What a download of one DASH presentation needs (#1130): [manifest], which names only the chosen
 * representations, the address of each file they play from, and about how many bytes that is, or
 * null when the manifest does not say.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public class DashDownload(
    public val manifest: String,
    public val addresses: List<String>,
    public val expectedBytes: Long?,
)

/**
 * Chooses what a download takes of a DASH manifest, with the same reading of it that playback uses,
 * so an offline player asks for no file that was not stored (#1130).
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public object DashDownloads {

    /**
     * The download of the manifest [body] at [mpdUrl], or null when [body] is not a DASH manifest.
     * Each Period gives one picture, the sound in [audioLanguages] or else its main sound, and the
     * subtitles in [subtitleLanguages] or else its main ones. [playsCodec] refuses a picture or a
     * sound whose codec the device cannot decode.
     *
     * A live manifest and one with no picture that [playsCodec] takes are refused with
     * [PlaybackError.ConfigurationInvalid], and a protected one with [PlaybackError.DrmUnsupported].
     */
    public fun plan(
        body: ByteArray,
        mpdUrl: String,
        maxVideoHeight: Int? = null,
        maxBitrate: Long? = null,
        audioLanguages: List<String> = emptyList(),
        subtitleLanguages: List<String> = emptyList(),
        playsCodec: ((String) -> Boolean)? = null,
    ): DashDownload? {
        val root = try {
            XmlMini.parse(body.decodeToString(), XmlLimits(maxLength = maxOf(XmlMini.MAX_LENGTH, body.size)))
        } catch (_: Exception) {
            return null
        }
        if (root.name != "MPD") return null
        val policy = DashUrlPolicy.Default
        val manifest = DashDoor.manifest(body, mpdUrl, policy, body.size.toLong())
        if (manifest.isDynamic) {
            throw PlaybackException(PlaybackError.ConfigurationInvalid("${shownUri(mpdUrl)} is live, and only a finished stream can be downloaded"))
        }
        DashDoor.refuseProtected(mpdUrl, manifest.withoutEmptyPeriods())

        fun decodable(codecs: String?): Boolean =
            playsCodec == null || codecs == null || codecs.split(',').map { it.trim() }.filter { it.isNotEmpty() }.all(playsCodec)

        fun best(from: List<Pair<DashAdaptationSet, DashRepresentation>>, height: Int?): Pair<DashAdaptationSet, DashRepresentation> {
            val fitting = from.filter { (_, representation) ->
                (height == null || representation.height == null || representation.height <= height) &&
                    (maxBitrate == null || representation.bandwidth <= maxBitrate)
            }
            return fitting.maxByOrNull { it.second.bandwidth } ?: from.minBy { it.second.bandwidth }
        }

        /** The picture, the sounds and the subtitles that [period] gives the download. */
        fun choose(period: DashPeriod): List<Pair<DashAdaptationSet, DashRepresentation>> {
            // The sets that the player itself offers (#1164): no protected one, and no second camera.
            val sets = DashHls.offered(period).map { it.value }.filter { it.representations.isNotEmpty() }
            val chosen = ArrayList<Pair<DashAdaptationSet, DashRepresentation>>()
            fun plays(role: DashHlsRole) = sets.filter { DashHls.roleOf(it) == role }.mapNotNull { set ->
                val listed = set.representations.map { set to it }
                listed.filter { decodable(it.second.codecs) }.ifEmpty { null }
            }
            val pictures = plays(DashHlsRole.Video).flatten()
            val sounds = plays(DashHlsRole.Audio)
            for ((role, playable) in listOf(DashHlsRole.Video to pictures, DashHlsRole.Audio to sounds)) {
                if (playable.isEmpty() && sets.any { DashHls.roleOf(it) == role }) {
                    val kind = if (role == DashHlsRole.Video) "picture" else "sound"
                    throw PlaybackException(PlaybackError.ConfigurationInvalid("no $kind of ${shownUri(mpdUrl)} has a codec that this device plays"))
                }
            }
            if (pictures.isNotEmpty()) chosen += best(pictures, maxVideoHeight)
            if (sounds.isNotEmpty()) {
                val spoken = sounds.filter { matches(it.first().first.lang, audioLanguages) }
                val default = sounds.firstOrNull { "main" in it.first().first.roles }
                    ?: sounds.firstOrNull { sound -> sound.first().first.roles.none { it == "description" || it == "commentary" } }
                    ?: sounds.first()
                for (sound in spoken.ifEmpty { listOf(default) }) chosen += best(sound, null)
            }
            val subtitles = sets.filter { DashHls.roleOf(it) == DashHlsRole.Subtitles }
            val read = subtitles.filter { matches(it.lang, subtitleLanguages) }
                .ifEmpty { listOfNotNull(subtitles.firstOrNull { "main" in it.roles }) }
            // The player always takes the first representation of a subtitle set.
            for (set in read) chosen += set to set.representations.first()
            return chosen
        }

        val addresses = LinkedHashSet<String>()
        var bits = 0.0
        // Matched by place: the model has one set for each element that the parser understood.
        val kept = ArrayList<XmlElement>()
        val joined = manifest.withoutEmptyPeriods().periods.size > 1
        val elements = root.children("Period")
        for ((index, timing) in manifest.periodTimings().withIndex()) {
            val understood = DashManifestParser.understoodSets(elements[index])
            for ((set, representation) in choose(timing.period)) {
                val (setElement, representations) = understood[timing.period.adaptationSets.indexOfFirst { it === set }]
                kept += setElement
                kept += representations[set.representations.indexOfFirst { it === representation }]
                addresses += filesOf(manifest, timing, representation, policy, joined)
                bits += representation.bandwidth.toDouble() * (timing.durationMicros ?: 0L) / 1_000_000
            }
        }
        if (addresses.isEmpty()) {
            throw PlaybackException(PlaybackError.NotMedia(mpdUrl, "the manifest names no picture and no sound"))
        }
        val text = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            write(root, kept)
        }
        return DashDownload(text, addresses.toList(), (bits / 8).toLong().takeIf { it > 0 })
    }

    /** Every file that playing [representation] in the Period of [timing] asks for. */
    private fun filesOf(
        manifest: DashManifest,
        timing: DashPeriodTiming,
        representation: DashRepresentation,
        policy: DashUrlPolicy,
        joined: Boolean,
    ): List<String> {
        val plan = DashManifestParser.timedPlan(
            manifest, timing.period, representation, policy, nowMicros = null,
            periodStartMicros = timing.startMicros, periodDurationMicros = timing.durationMicros,
        ) ?: return listOfNotNull(representation.segmentBase?.initializationUrl, representation.baseUrl)
        // Joined Periods leave out a segment that begins after its Period, as the player does (#403).
        val segments = plan.segments.takeWhile { !joined || timing.durationMicros == null || it.startMicros < timing.durationMicros }
        return listOfNotNull(plan.initializationUrl) + segments.map { it.url }
    }

    /** True when [language] is one of [wanted], or a region of one, ignoring case. */
    private fun matches(language: String?, wanted: List<String>): Boolean =
        language != null && wanted.any { language.equals(it, ignoreCase = true) || language.startsWith("$it-", ignoreCase = true) }

    /** Writes [element] with only the sets and representations in [kept]. The reader drops prefixes, so none is written. */
    private fun StringBuilder.write(element: XmlElement, kept: List<XmlElement>) {
        append('<').append(element.name)
        for ((name, value) in element.attributes) append(' ').append(name).append("=\"").append(escaped(value)).append('"')
        val children = element.children.filter { child ->
            (child.name != "AdaptationSet" && child.name != "Representation") || kept.any { it === child }
        }
        if (children.isEmpty() && element.text.isEmpty()) {
            append("/>")
            return
        }
        append('>').append(escaped(element.text))
        for (child in children) write(child, kept)
        append("</").append(element.name).append('>')
    }

    private fun escaped(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
            .replace("\n", "&#10;").replace("\r", "&#13;").replace("\t", "&#9;")
}
