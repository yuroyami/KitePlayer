package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.DownloadRefusal
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.StreamVariant
import io.github.yuroyami.kiteplayer.internal.CodecChoice
import io.github.yuroyami.kiteplayer.internal.tracksInLanguages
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
    /** Those of [addresses] that are media segments, for each representation in their order. The rest is needed (#1873). */
    public val segments: List<List<String>> = emptyList(),
    /** The languages of the sounds and of the subtitles, as the manifest writes them (#1883). */
    public val audioLanguages: List<String> = emptyList(),
    public val subtitleLanguages: List<String> = emptyList(),
    /** The languages that were asked for and are in no Period. */
    public val missingAudioLanguages: List<String> = emptyList(),
    public val missingSubtitleLanguages: List<String> = emptyList(),
    /** Whether the manifest has a picture that the download does not take (#1886). */
    public val pictureLeftOut: Boolean = false,
    /** Whether the download takes a picture. */
    public val hasPicture: Boolean = false,
    /** How long all Periods are, or null when one does not say (#1725). */
    public val durationMicros: Long? = null,
    /** Those of [addresses] that are the small pictures of the seek bar, without which the film plays (#1527). */
    public val thumbnails: List<String> = emptyList(),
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
     * subtitles in [subtitleLanguages] or else its main ones, with the forced ones of each sound.
     * [playsCodec] refuses a picture or a sound whose codec the device cannot decode. With [soundOnly] no
     * Period gives a picture, where each of them has a sound of its own (#1886). Where one has none, each gives its smallest picture.
     * [codecs] chooses the picture codec that the device decodes in hardware (#1695).
     * With [thumbnails] the pictures of the seek bar come, the tallest within [maxThumbnailHeight] or else the smallest (#1527).
     *
     * A live manifest is refused with [PlaybackError.DownloadRefused], one with no picture that
     * [playsCodec] takes with [PlaybackError.ConfigurationInvalid], and a protected one with [PlaybackError.DrmUnsupported].
     */
    public suspend fun plan(
        body: ByteArray,
        mpdUrl: String,
        maxVideoHeight: Int? = null,
        maxBitrate: Long? = null,
        audioLanguages: List<String> = emptyList(),
        subtitleLanguages: List<String> = emptyList(),
        playsCodec: ((String) -> Boolean)? = null,
        soundOnly: Boolean = false,
        thumbnails: Boolean = false,
        maxThumbnailHeight: Int? = null,
        codecs: CodecChoice? = null,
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
            throw PlaybackException(PlaybackError.DownloadRefused(mpdUrl, DownloadRefusal.LiveStream))
        }
        DashDoor.refuseProtected(mpdUrl, manifest.withoutEmptyPeriods())

        // One rule for all Periods, or the film would lose its picture in the middle.
        val roles = manifest.periods.map { period -> DashHls.offered(period).filter { it.value.representations.isNotEmpty() }.map { DashHls.roleOf(it.value) } }
            .filter { DashHlsRole.Video in it || DashHlsRole.Audio in it }
        val withoutPicture = soundOnly && roles.isNotEmpty() && roles.all { DashHlsRole.Audio in it }

        fun decodable(codecs: String?): Boolean =
            playsCodec == null || codecs == null || codecs.split(',').map { it.trim() }.filter { it.isNotEmpty() }.all(playsCodec)

        fun best(from: List<Pair<DashAdaptationSet, DashRepresentation>>, height: Int?): Pair<DashAdaptationSet, DashRepresentation> {
            val fitting = from.filter { (_, representation) ->
                (height == null || representation.height == null || representation.height <= height) &&
                    (maxBitrate == null || representation.bandwidth <= maxBitrate)
            }
            return fitting.maxByOrNull { it.second.bandwidth } ?: from.minBy { it.second.bandwidth }
        }

        /** The picture to take: the best by the bandwidth, or one of a codec that the device has a chip for. */
        suspend fun bestPicture(from: List<Pair<DashAdaptationSet, DashRepresentation>>): Pair<DashAdaptationSet, DashRepresentation> {
            val usual = best(from, maxVideoHeight)
            codecs ?: return usual
            val variants = from.mapIndexed { at, (set, one) ->
                StreamVariant(at, one.bandwidth, one.width, one.height, one.frameRate, one.codecs)
            }
            val chosen = codecs.choose(variants, from.indexOf(usual)) {
                (maxBitrate == null || it.bitrate <= maxBitrate) && (maxVideoHeight == null || (it.height ?: 0) <= maxVideoHeight)
            }
            return from[chosen]
        }

        fun inLanguages(sets: List<DashAdaptationSet>, wanted: List<String>): List<Int> =
            tracksInLanguages(sets.map { it.lang to it.label }, wanted).toList()

        val spokenIn = LinkedHashSet<String>()
        val readIn = LinkedHashSet<String>()
        val foundSounds = HashSet<String>()
        val foundTexts = HashSet<String>()

        /** The picture, the sounds and the subtitles that [period] gives the download. */
        suspend fun choose(period: DashPeriod): List<Pair<DashAdaptationSet, DashRepresentation>> {
            // The sets that the player itself offers (#1164): no protected one, and no second camera.
            val sets = DashHls.offered(period).map { it.value }.filter { it.representations.isNotEmpty() }
            val chosen = ArrayList<Pair<DashAdaptationSet, DashRepresentation>>()
            fun plays(role: DashHlsRole) = sets.filter { DashHls.roleOf(it) == role }.mapNotNull { set ->
                val listed = set.representations.map { set to it }
                listed.filter { decodable(it.second.codecs) }.ifEmpty { null }
            }
            val pictures = if (withoutPicture) emptyList() else plays(DashHlsRole.Video).flatten()
            val sounds = plays(DashHlsRole.Audio)
            for ((role, playable) in listOf(DashHlsRole.Video to pictures, DashHlsRole.Audio to sounds)) {
                if (role == DashHlsRole.Video && withoutPicture) continue
                if (playable.isEmpty() && sets.any { DashHls.roleOf(it) == role }) {
                    val kind = if (role == DashHlsRole.Video) "picture" else "sound"
                    throw PlaybackException(PlaybackError.ConfigurationInvalid("no $kind of ${shownUri(mpdUrl)} has a codec that this device plays"))
                }
            }
            if (pictures.isNotEmpty()) chosen += if (soundOnly) pictures.minBy { it.second.bandwidth } else bestPicture(pictures)
            if (sounds.isNotEmpty()) {
                val soundSets = sounds.map { it.first().first }
                val spoken = inLanguages(soundSets, audioLanguages).map(sounds::get)
                audioLanguages.filterTo(foundSounds) { inLanguages(soundSets, listOf(it)).isNotEmpty() }
                val default = sounds.firstOrNull { "main" in it.first().first.roles }
                    ?: sounds.firstOrNull { sound -> sound.first().first.roles.none { it == "description" || it == "commentary" } }
                    ?: sounds.first()
                for (sound in spoken.ifEmpty { listOf(default) }) chosen += best(sound, null)
            }
            val subtitles = sets.filter { DashHls.roleOf(it) == DashHlsRole.Subtitles }
            subtitleLanguages.filterTo(foundTexts) { inLanguages(subtitles, listOf(it)).isNotEmpty() }
            val heard = chosen.map { it.first }.filter { DashHls.roleOf(it) == DashHlsRole.Audio }.mapNotNull { it.lang }
            spokenIn += heard
            // The forced ones translate signs and foreign speech, and online the player shows them by itself.
            val forced = subtitles.filter { "forced-subtitle" in it.roles }
            val read = (inLanguages(subtitles, subtitleLanguages).map(subtitles::get)
                .ifEmpty { listOfNotNull(subtitles.firstOrNull { "main" in it.roles }) } + inLanguages(forced, heard).map(forced::get)).distinct()
            read.mapNotNullTo(readIn) { it.lang }
            // The player always takes the first representation of a subtitle set.
            for (set in read) chosen += set to set.representations.first()
            // The player reads the first set of them.
            val small = if (thumbnails && !withoutPicture) sets.firstOrNull { DashHls.roleOf(it) == DashHlsRole.Images } else null
            val sizes = small?.representations.orEmpty().filter { it.tiles != null }.associateWith { DashHls.tileSize(it)?.second ?: 0 }
            val size = sizes.entries.filter { it.value <= (maxThumbnailHeight ?: 0) }.maxByOrNull { it.value } ?: sizes.entries.minByOrNull { it.value }
            if (small != null && size != null) chosen += small to size.key
            return chosen
        }

        val addresses = LinkedHashSet<String>()
        val segments = ArrayList<List<String>>()
        val pictures = LinkedHashSet<String>()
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
                val files = filesOf(manifest, timing, representation, policy, joined)
                addresses += files.first + files.second
                if (DashHls.roleOf(set) == DashHlsRole.Images) pictures += files.first + files.second
                else if (files.second.isNotEmpty()) segments += files.second
                bits += representation.bandwidth.toDouble() * (timing.durationMicros ?: 0L) / 1_000_000
            }
        }
        if (addresses.isEmpty()) {
            throw PlaybackException(PlaybackError.NotMedia(mpdUrl, "the manifest names no picture and no sound"))
        }
        val lengths = manifest.periodTimings().map { it.durationMicros }
        val text = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            write(root, kept)
        }
        return DashDownload(
            text, addresses.toList(), (bits / 8).toLong().takeIf { it > 0 }, segments,
            spokenIn.toList(), readIn.toList(), audioLanguages.filter { it !in foundSounds }, subtitleLanguages.filter { it !in foundTexts },
            durationMicros = lengths.filterNotNull().sum().takeIf { it > 0 && null !in lengths },
            thumbnails = pictures.toList(),
            hasPicture = !withoutPicture && roles.any { DashHlsRole.Video in it },
            pictureLeftOut = withoutPicture && roles.any { DashHlsRole.Video in it },
        )
    }

    /** The files that playing [representation] in the Period of [timing] asks for: those it needs, and its segments in their order. */
    private fun filesOf(
        manifest: DashManifest,
        timing: DashPeriodTiming,
        representation: DashRepresentation,
        policy: DashUrlPolicy,
        joined: Boolean,
    ): Pair<List<String>, List<String>> {
        val plan = DashManifestParser.timedPlan(
            manifest, timing.period, representation, policy, nowMicros = null,
            periodStartMicros = timing.startMicros, periodDurationMicros = timing.durationMicros,
        ) ?: return listOfNotNull(representation.segmentBase?.initializationUrl, representation.baseUrl) to emptyList()
        // Joined Periods leave out a segment that begins after its Period, as the player does (#403).
        val segments = plan.segments.takeWhile { !joined || timing.durationMicros == null || it.startMicros < timing.durationMicros }
        val needed = listOfNotNull(plan.initializationUrl)
        return needed to (segments.map { it.url }.distinct() - needed)
    }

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
