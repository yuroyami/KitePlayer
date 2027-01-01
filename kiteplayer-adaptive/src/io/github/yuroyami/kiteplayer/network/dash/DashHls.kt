package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.network.WIDE_CAPTIONS
import io.github.yuroyami.kiteplayer.network.angleAttributes
import io.github.yuroyami.kiteplayer.spi.CaptionServiceInfo
import io.github.yuroyami.kiteplayer.spi.LiveLimits
import io.github.yuroyami.kiteplayer.network.RequestNotes
import io.github.yuroyami.kiteplayer.network.STAND_IN_DASH
import io.github.yuroyami.kiteplayer.network.STAND_IN_TAG
import io.github.yuroyami.kiteplayer.network.StandInLatency

/**
 * One media segment with its place in time: [startMicros] and [durationMicros] are Period time,
 * or presentation time in a plan that joins Periods (#403).
 */
internal class DashTimedSegment(
    val url: String,
    /** The bytes of [url] that hold the segment, or null for all of it. */
    val range: LongRange?,
    /** The DASH segment number, which the HLS media sequence follows. */
    val number: Long,
    val startMicros: Long,
    val durationMicros: Long,
    /** The segment's own initialization, in a plan that joins Periods, whose initializations differ. */
    val initializationUrl: String? = null,
    val initializationRange: LongRange? = null,
    /** Whether a new Period begins with this segment. */
    val discontinuity: Boolean = false,
    /** How much of the segment lies before [startMicros], because it began before its Period did (#1084). */
    val beforeMicros: Long = 0,
)

/**
 * Whether the set is encrypted: it, or one of its representations, has a `ContentProtection`
 * element. Such a set is never played (#404). One that the item's keys open does not count as
 * protected any more, see [openedWith] (#1514).
 */
internal val DashAdaptationSet.isProtected: Boolean get() = contentProtectionSchemes.isNotEmpty()

/**
 * What a live playlist says of its delay (#1406): the manifest's `Latency@target` in [targetMicros],
 * or null, and how far the end of its list lies past the time of day in [aheadMicros]. With
 * [exact] the reader has the next segment in the list before it can be asked for, and reads
 * each one from [earlyMicros] before its end, so the target holds as it is.
 */
internal class DashDelay(
    val targetMicros: Long?,
    val aheadMicros: Long,
    val earlyMicros: Long,
    val exact: Boolean,
    val arriving: Boolean,
    /** How far the delay may go from the target (#1582). */
    val limits: LiveLimits? = null,
) {
    /**
     * The delay to hold for segments as long as [longestMicros], or null with no target. Unless
     * [exact], it is two segments at least, as every live start here is (#1298), and no delay can
     * be shorter than the wait for a segment's first bytes.
     */
    fun holdMicros(longestMicros: Long): Long? =
        targetMicros?.let { maxOf(it, if (exact) longestMicros - earlyMicros else 2 * longestMicros) }
}

/** A representation's segments in order, after its initialization, if it has one. */
internal class DashTimedPlan(
    val initializationUrl: String?,
    val initializationRange: LongRange?,
    val segments: List<DashTimedSegment>,
)

/**
 * What a representation is to HLS: a variant with a picture, a sound rendition, a subtitle
 * rendition, or the image stream of seek bar thumbnails (#433).
 */
internal enum class DashHlsRole { Video, Audio, Subtitles, Images }

/**
 * How a subtitle set reaches FFmpeg, whose HLS reader takes subtitles only as WebVTT text: as it
 * is, or converted to WebVTT by the reader, from TTML or from MP4 samples (#402).
 */
internal enum class DashSubtitleFormat { WebVtt, Ttml, Mp4 }

/**
 * One representation that the HLS stand-in names, and the address of its media playlist. The two
 * indexes find it again in a live manifest that was fetched anew.
 */
internal class DashHlsTrack(
    val address: String,
    val role: DashHlsRole,
    val setIndex: Int,
    val representationIndex: Int,
    val set: DashAdaptationSet,
    val representation: DashRepresentation,
    /** For a subtitle rendition, the form its segments arrive in. */
    val subtitleFormat: DashSubtitleFormat? = null,
)

/** Tells these notes that [text] is the media playlist of [track] (#1578). */
internal fun RequestNotes.playlist(track: DashHlsTrack, text: String) = playlist(
    track.address, text,
    kind = when (track.role) {
        DashHlsRole.Video -> "v"
        DashHlsRole.Audio -> "a"
        DashHlsRole.Subtitles -> "tt"
        DashHlsRole.Images -> "i"
    },
    bits = track.representation.bandwidth,
    topBits = track.set.representations.maxOfOrNull { it.bandwidth } ?: track.representation.bandwidth,
)

/**
 * A DASH presentation as HLS (#295): the master playlist that names every [tracks] entry, and
 * the tracks, whose media playlists are written on demand with [DashHls.mediaPlaylist].
 */
internal class DashHlsPresentation(val masterAddress: String, val master: String, val tracks: List<DashHlsTrack>) {
    private val byAddress = tracks.associateBy { it.address }

    fun track(address: String): DashHlsTrack? = byAddress[address]
}

/**
 * Writes the HLS playlists that stand in for a DASH presentation (#295): each video
 * representation becomes a variant, each audio set an `EXT-X-MEDIA` rendition of one group, each
 * subtitle set a subtitle rendition, and FFmpeg's HLS demuxer plays them through the player's own
 * HLS path, which already selects, switches and steps variants. No byte of the media changes. A
 * TTML or MP4 subtitle set is the exception: its segments are served as WebVTT, which is the only
 * form FFmpeg's HLS reader takes subtitles in (#402).
 *
 * The playlists name each other under a host that cannot resolve, `kite-dash.invalid` (RFC 2606),
 * and the reader that serves them answers those addresses itself. Every other address is a
 * segment the manifest named, absolute and already checked against its [DashUrlPolicy].
 */
internal object DashHls {

    /** The reserved host the stand-in playlists live under. */
    const val HOST: String = "kite-dash.invalid"

    /** The most text that the events of one playlist take, four megabytes of messages as the playlist writes them. */
    private const val MAX_EVENT_CHARS: Long = 8L shl 20

    /**
     * Whether HLS can carry [period]: a set with a picture or sound, every such representation
     * in fragmented MP4, MPEG-TS or WebM with segment addressing of some kind. A subtitle set does
     * not decide it; one in a form the reader cannot convert is left out of the stand-in. An
     * encrypted set does not decide it either, because the stand-in leaves it out (#404).
     */
    fun carries(period: DashPeriod): Boolean {
        val media = offered(period).map { it.value }.filter { roleOf(it) == DashHlsRole.Video || roleOf(it) == DashHlsRole.Audio }
        if (media.isEmpty()) return false
        return media.all { set -> set.representations.isNotEmpty() && set.representations.all { carriable(set, it) } }
    }

    /**
     * The sets of [period] that the player offers, each with its place in the Period. An encrypted
     * set is not (#404), and neither is a picture that is not the film (#1164): sign language or
     * another camera, listed as one more quality, took the film's place on a slow link.
     *
     * The film is the first picture whose role is `main`, or else the first with no role, or else
     * the first. A set belongs to it when one of the two names the other with the
     * `adaptation-set-switching` property. Without that property a set belongs to it when it has the
     * same `Viewpoint` and its role is `main`, none, or the film's own, because packagers put each
     * codec of a ladder in a set of its own and often leave the property out. [cameras] has the others.
     */
    fun offered(period: DashPeriod): List<IndexedValue<DashAdaptationSet>> {
        val clear = period.adaptationSets.withIndex().filter { !it.value.isProtected }
        val pictures = clear.filter { roleOf(it.value) == DashHlsRole.Video }
        if (pictures.size < 2) return clear
        val film = filmOf(pictures)
        return clear.filter { (_, set) -> roleOf(set) != DashHlsRole.Video || isQualityOf(film, set) }
    }

    private fun filmOf(pictures: List<IndexedValue<DashAdaptationSet>>): DashAdaptationSet =
        (pictures.firstOrNull { "main" in it.value.roles } ?: pictures.firstOrNull { it.value.roles.isEmpty() } ?: pictures.first()).value

    /** Whether [set] holds qualities of the picture of [film], and not another picture. */
    private fun isQualityOf(film: DashAdaptationSet, set: DashAdaptationSet): Boolean = set === film ||
        (set.id != null && set.id in film.switchableSetIds) || (film.id != null && film.id in set.switchableSetIds) ||
        (set.viewpoints == film.viewpoints && (set.roles.isEmpty() || "main" in set.roles || set.roles == film.roles))

    /**
     * The other cameras of [period], each with the sets of its qualities (#1592): the pictures that [offered] leaves out
     * and HLS can carry. A picture of sign language is one too. Two sets are one camera by the rule of [offered], and
     * two that a label or an `id` alone tells apart are two.
     */
    fun cameras(period: DashPeriod): List<List<IndexedValue<DashAdaptationSet>>> {
        val pictures = period.adaptationSets.withIndex().filter { !it.value.isProtected && roleOf(it.value) == DashHlsRole.Video }
        if (pictures.size < 2) return emptyList()
        val film = filmOf(pictures)
        val cameras = ArrayList<ArrayList<IndexedValue<DashAdaptationSet>>>()
        for (one in pictures) {
            val set = one.value
            if (isQualityOf(film, set) || set.representations.isEmpty() || set.representations.any { !carriable(set, it) }) continue
            val same = cameras.firstOrNull { camera ->
                val first = camera.first().value
                val named = set.id != null && set.id in first.switchableSetIds || first.id != null && first.id in set.switchableSetIds
                named || set.viewpoints.isNotEmpty() && set.viewpoints == first.viewpoints && set.roles == first.roles && set.label == first.label
            }
            if (same != null) same += one else cameras += arrayListOf(one)
        }
        return cameras
    }

    /** Whether HLS can carry every Period of [manifest], which then play joined (#403). */
    fun carries(manifest: DashManifest): Boolean =
        manifest.periods.firstOrNull()?.let(::carries) == true && manifest.periods.all { it.loadsLater || carries(it) }

    /**
     * The stand-in for [period]. Video sets give variants, in ascending bandwidth. Those of the other [cameras]
     * follow, each marked with its camera (#1592). With no video, the
     * representations of the default audio set are the variants, and every other audio set is an
     * audio rendition beside them, so an audio only stream in several languages or mixes offers each
     * one (#630). A [live] presentation offers no subtitle file that has no segments, because such a
     * file has no length to give. A set that [offered] leaves out is not in it.
     *
     * Each audio rendition is a tier of its set: its representations ranked by bandwidth (#859). Of
     * n variants ranked by bandwidth, the variant of rank i takes the tier of rank ⌈i·m/n⌉ of a set
     * of m tiers. Variants that take the same tiers share one `AUDIO` group, and a variant's
     * `BANDWIDTH` counts its picture and the largest sound of its group.
     *
     * A rendition is named by its set's `Label`, or else by its language and roles. Its DASH roles
     * become what HLS says of it: `caption` the accessibility characteristic of subtitles that
     * describe sound, `description` that of sound that describes the picture, `easyreader` the
     * easy-to-read one, and `forced-subtitle` a forced rendition. The first audio set whose role is
     * `main` is the default, or else the first that is neither a description nor a commentary, and
     * an audio rendition states its channels. With no video the default set is the variants' own
     * sound, which a rendition with no URI names, as RFC 8216 asks of a variant that carries audio.
     *
     * With [thumbnails], the first thumbnail set's representation of the largest tiles becomes an
     * HLS image stream, as Roku's and Apple's packagers write one, with RESOLUTION the size of one
     * tile (#433). A live presentation offers none, because its images have no fixed place on the
     * stream's timeline. In one of several Periods, the image playlist joins the thumbnail set of
     * each Period on the presentation's timeline, up to the first Period with none, in every stream
     * run (#1019).
     */
    fun presentation(period: DashPeriod, live: Boolean = false, thumbnails: Boolean = !live, source: String = STAND_IN_DASH): DashHlsPresentation {
        require(carries(period)) { "HLS cannot carry this Period" }
        val root = "https://$HOST"
        val tracks = mutableListOf<DashHlsTrack>()
        fun track(role: DashHlsRole, setIndex: Int, set: DashAdaptationSet, index: Int, format: DashSubtitleFormat? = null) =
            DashHlsTrack("$root/$setIndex-$index.m3u8", role, setIndex, index, set, set.representations[index], format)

        // A set that is not offered keeps its place in the numbering, which the playlists look sets up by.
        val sets = offered(period)
        val videoSets = sets.filter { roleOf(it.value) == DashHlsRole.Video }
        val audioSets = sets.filter { roleOf(it.value) == DashHlsRole.Audio }
        val textSets = sets.filter { roleOf(it.value) == DashHlsRole.Subtitles }

        val variants: List<DashHlsTrack>
        // The audio sets that are renditions, each one's tiers from the lowest bandwidth up (#859).
        val renditionSets: List<IndexedValue<DashAdaptationSet>>
        // With no video, the set whose sound the variants carry, which a rendition with no URI names.
        var soundOfVariants: DashHlsTrack? = null
        if (videoSets.isNotEmpty()) {
            variants = videoSets.flatMap { (setIndex, set) ->
                set.representations.indices.map { track(DashHlsRole.Video, setIndex, set, it) }
            }.sortedBy { it.representation.bandwidth }
            renditionSets = audioSets
        } else {
            // The default sound by the rule the renditions follow, so a description listed first is
            // not the only thing a listener can hear (#630).
            val chosen = audioSets.indexOfFirst { "main" in it.value.roles }.takeIf { it >= 0 }
                ?: audioSets.indexOfFirst { (_, set) -> set.roles.none { it == "description" || it == "commentary" } }.coerceAtLeast(0)
            val (setIndex, set) = audioSets[chosen]
            variants = set.representations.indices.map { track(DashHlsRole.Audio, setIndex, set, it) }
                .sortedBy { it.representation.bandwidth }
            renditionSets = audioSets.filterIndexed { index, _ -> index != chosen }
            if (renditionSets.isNotEmpty()) soundOfVariants = variants.last()
        }
        val tiers = renditionSets.map { (setIndex, set) ->
            set.representations.indices.sortedBy { set.representations[it].bandwidth }.map { track(DashHlsRole.Audio, setIndex, set, it) }
        }
        val cameraSets = if (videoSets.isEmpty()) emptyList() else cameras(period)
        val ladders = listOf(variants) + cameraSets.map { camera ->
            camera.flatMap { (setIndex, set) -> set.representations.indices.map { track(DashHlsRole.Video, setIndex, set, it) } }
                .sortedBy { it.representation.bandwidth }
        }
        // The variant of rank i of n takes the tier of rank ⌈i·m/n⌉ of each set of m tiers, ranks counted from 1.
        val picks = ladders.flatMap { ladder -> ladder.indices.map { rank -> tiers.map { tier -> tier[((rank + 1) * tier.size + ladder.size - 1) / ladder.size - 1] } } }
        val groups = picks.distinctBy { pick -> pick.map { it.address } }
        fun groupOf(rank: Int): Int = groups.indexOfFirst { group -> group.map { it.address } == picks[rank].map { it.address } }
        fun groupId(index: Int): String = if (groups.size == 1) AUDIO_GROUP else "$AUDIO_GROUP-${index + 1}"
        val audio = groups.flatten().distinctBy { it.address }
        val variantSound = soundOfVariants
        val subtitles = textSets.mapNotNull { (setIndex, set) ->
            val rep = set.representations.firstOrNull() ?: return@mapNotNull null
            val format = subtitleFormat(set) ?: return@mapNotNull null
            val segmented = rep.segmentTemplate != null || rep.segmentList?.segments?.isNotEmpty() == true ||
                (format == DashSubtitleFormat.Mp4 && rep.segmentBase != null)
            if (live && !segmented) null else track(DashHlsRole.Subtitles, setIndex, set, 0, format)
        }
        val images = if (thumbnails) {
            sets.firstOrNull { roleOf(it.value) == DashHlsRole.Images }?.let { (setIndex, set) ->
                set.representations.indices.filter { set.representations[it].tiles != null }
                    .maxByOrNull { index -> tileSize(set.representations[index])?.let { (w, h) -> w.toLong() * h } ?: 0L }
                    ?.let { track(DashHlsRole.Images, setIndex, set, it) }
            }
        } else {
            null
        }
        tracks += variants
        tracks += audio
        tracks += subtitles
        images?.let { tracks += it }
        ladders.drop(1).forEach { tracks += it }
        val angles = if (cameraSets.isEmpty()) {
            emptyList()
        } else {
            val firsts = listOf(filmOf(videoSets)) + cameraSets.map { it.first().value }
            val names = cameraNames(firsts)
            firsts.mapIndexed { index, set -> angleAttributes(index, names[index], set.lang, set.roles) }
        }

        val master = buildString {
            append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n$STAND_IN_TAG$source\n")
            // Each group names its sets in the same order and by the same names, so a player finds
            // a rendition's counterpart in another group by its name and language (#859).
            for ((groupIndex, group) in groups.withIndex()) {
                val id = groupId(groupIndex)
                // With no set marked main, a description or a commentary is nobody's default sound.
                val audioNames = names("audio", listOfNotNull(variantSound) + group)
                if (variantSound != null) {
                    // The variants' own sound is the default, and the other sets are its alternatives.
                    append(rendition("AUDIO", id, variantSound, audioNames[0], isDefault = true, withUri = false))
                    for ((index, rendition) in group.withIndex()) {
                        append(rendition("AUDIO", id, rendition, audioNames[index + 1], isDefault = false))
                    }
                } else {
                    val mainAudio = group.indexOfFirst { "main" in it.set.roles }.takeIf { it >= 0 }
                        ?: group.indexOfFirst { track -> track.set.roles.none { it == "description" || it == "commentary" } }.coerceAtLeast(0)
                    for ((index, rendition) in group.withIndex()) {
                        append(rendition("AUDIO", id, rendition, audioNames[index], isDefault = index == mainAudio))
                    }
                }
            }
            val subtitleNames = names("subtitles", subtitles)
            for ((index, rendition) in subtitles.withIndex()) {
                append(rendition("SUBTITLES", SUBTITLE_GROUP, rendition, subtitleNames[index], isDefault = false))
            }
            val captions = videoSets.flatMap { it.value.captionServices }.distinctBy { it.digital to it.number }
            captions.forEach { append(closedCaptions(it)) }
            val shown = ladders.flatMapIndexed { angle, ladder -> ladder.map { angle to it } }
            for ((rank, one) in shown.withIndex()) {
                val (angle, variant) = one
                val group = groups.getOrNull(groupOf(rank)).orEmpty()
                // A variant that carries its own sound is not also paying for an alternative it replaces.
                val audioBandwidth = if (variantSound != null) 0L else group.maxOfOrNull { it.representation.bandwidth } ?: 0L
                val audioCodecs = group.mapNotNull { it.representation.codecs }.distinct()
                val rep = variant.representation
                val attributes = mutableListOf("BANDWIDTH=${rep.bandwidth + audioBandwidth}")
                val codecs = (listOfNotNull(rep.codecs) + audioCodecs).distinct()
                if (codecs.isNotEmpty()) attributes += "CODECS=\"${codecs.joinToString(",")}\""
                if (rep.width != null && rep.height != null) attributes += "RESOLUTION=${rep.width}x${rep.height}"
                rep.frameRate?.let { attributes += "FRAME-RATE=${decimal(it, 3)}" }
                // The variant choice reads the range here as it does in an HLS master (#447).
                rep.videoRange?.let { attributes += "VIDEO-RANGE=$it" }
                if (audio.isNotEmpty()) attributes += "AUDIO=\"${groupId(groupOf(rank))}\""
                if (subtitles.isNotEmpty()) attributes += "SUBTITLES=\"$SUBTITLE_GROUP\""
                if (captions.isNotEmpty()) attributes += "CLOSED-CAPTIONS=\"$CAPTION_GROUP\""
                append("#EXT-X-STREAM-INF:").append(attributes.joinToString(",")).append(angles.getOrElse(angle) { "" }).append('\n')
                append(variant.address).append('\n')
            }
            images?.let { image ->
                val attributes = mutableListOf("BANDWIDTH=${image.representation.bandwidth}")
                tileSize(image.representation)?.let { (w, h) -> attributes += "RESOLUTION=${w}x$h" }
                image.representation.mimeType?.substringAfter("image/", "")?.takeIf { it.isNotEmpty() }?.let {
                    attributes += "CODECS=\"$it\""
                }
                attributes += "URI=\"${image.address}\""
                append("#EXT-X-IMAGE-STREAM-INF:").append(attributes.joinToString(",")).append('\n')
            }
        }
        return DashHlsPresentation("$root/master.m3u8", master, tracks)
    }

    /**
     * The media playlist of [plan]. A live one has no end, so FFmpeg loads it again for the
     * segments that arrive; [sequence] numbers its first segment. With [dateOriginMicros], the time
     * of day of the plan's time zero in microseconds since 1970 UTC, each segment carries its own
     * `EXT-X-PROGRAM-DATE-TIME`, which the player reads for the time of day of its positions (#444).
     */
    fun mediaPlaylist(
        plan: DashTimedPlan,
        live: Boolean,
        sequence: Long = plan.segments.firstOrNull()?.number ?: 0L,
        images: DashRepresentation? = null,
        dateOriginMicros: Long? = null,
        /**
         * Ends a live playlist whose event has ended, with `EXT-X-ENDLIST` and no playlist type,
         * because a playlist that began live may not change its type (RFC 8216, 6.2.1) (#616).
         */
        ended: Boolean = false,
        /**
         * How far behind the live edge a player should start, the manifest's
         * `suggestedPresentationDelay`, written as `EXT-X-START` so that FFmpeg starts there (#627).
         * Null, and any playlist that is not live, writes none. A delay shorter than two segments
         * is lengthened to two: with one in hand the next is listed only once that one has been
         * played, and the player stopped to wait at every segment (#1298).
         */
        startBehindLiveMicros: Long? = null,
        /**
         * True for a live stream run opened by its key (#706): the playlist writes
         * `EXT-X-START:TIME-OFFSET=0`, so that FFmpeg starts at the run's first segment.
         */
        startAtFirstSegment: Boolean = false,
        /**
         * The presentation's timed events (#702), each with its time on the plan's timeline. Each is
         * written before the segment it falls in, in KitePlayer's own tag, with its offset into the
         * segment, so the player places it by the segment FFmpeg plays. One that falls in no listed
         * segment is not written.
         */
        events: List<Pair<Long, io.github.yuroyami.kiteplayer.TimedEvent>> = emptyList(),
        /**
         * True when the presentation's segments may carry events (#702): each segment is written
         * with its start on the plan's timeline, in KitePlayer's own tag, which places them.
         */
        planTimes: Boolean = false,
        /**
         * For a live presentation that states a delay or lists its segments early, what it says of
         * them (#1406). The start then counts from the time of day, not from the end of the list.
         */
        delay: DashDelay? = null,
        /** The protected Period that follows and that nobody can play (#1522), for the reader of the playlist to say so. */
        protectedEnd: DashProtectedEnd? = null,
    ): String =
        buildString {
            val longest = plan.segments.maxOfOrNull { it.durationMicros } ?: 1_000_000L
            append("#EXTM3U\n#EXT-X-VERSION:7\n")
            append("#EXT-X-TARGETDURATION:").append((longest + 999_999) / 1_000_000).append('\n')
            append("#EXT-X-MEDIA-SEQUENCE:").append(sequence).append('\n')
            if (!live) append("#EXT-X-PLAYLIST-TYPE:VOD\n")
            if (live && !ended && startAtFirstSegment) {
                append("#EXT-X-START:TIME-OFFSET=0\n")
            } else if (live && !ended) {
                val hold = delay?.holdMicros(longest)
                val behind = hold ?: startBehindLiveMicros?.takeIf { it > 0 }?.let { maxOf(it, 2 * longest) }
                if (behind != null) {
                    val fromTheEnd = (behind + (delay?.aheadMicros ?: 0L)).coerceAtLeast(1_000L)
                    append("#EXT-X-START:TIME-OFFSET=-").append(seconds(fromTheEnd)).append('\n')
                }
            }
            if (live && !ended && delay != null) {
                append(StandInLatency(delay.holdMicros(longest), delay.aheadMicros, delay.arriving, delay.limits).tag()).append('\n')
            }
            // A thumbnail set's playlist is an image playlist: each segment one grid image, whose
            // tiles share its time evenly (#433).
            val grid = images?.tiles
            if (grid != null) append("#EXT-X-IMAGES-ONLY\n")
            var tilesWritten: Long? = null
            fun map(url: String, range: LongRange?) {
                append("#EXT-X-MAP:URI=\"").append(url).append('"')
                range?.let { append(",BYTERANGE=\"").append(byteRange(it)).append('"') }
                append('\n')
            }
            // A plan that joins Periods names each segment's initialization, and a new one where it changes.
            val ownInitializations = plan.segments.any { it.initializationUrl != null }
            if (!ownInitializations) plan.initializationUrl?.let { map(it, plan.initializationRange) }
            var current: String? = null
            val inOrder = events.sortedBy { it.first }
            var nextEvent = 0
            var eventChars = 0L
            for (segment in plan.segments) {
                if (segment.discontinuity) append("#EXT-X-DISCONTINUITY\n")
                val init = segment.initializationUrl
                if (ownInitializations && init != null && "$init#${segment.initializationRange}" != current) {
                    map(init, segment.initializationRange)
                    current = "$init#${segment.initializationRange}"
                }
                // A tile stands for its share of the image's nominal length, which the last image
                // keeps when the presentation's end cuts it short (DASH-IF IOP 6.2.6).
                val nominal = images?.segmentTemplate?.duration?.takeIf { it > 0 }
                    ?.let { it * 1_000_000L / images.segmentTemplate.timescale } ?: segment.durationMicros
                if (grid != null && nominal != tilesWritten) {
                    val tileMicros = nominal / (grid.columns.toLong() * grid.rows)
                    append("#EXT-X-TILES:")
                    tileSize(images)?.let { (w, h) -> append("RESOLUTION=${w}x$h,") }
                    append("LAYOUT=${grid.columns}x${grid.rows},DURATION=").append(seconds(tileMicros)).append('\n')
                    tilesWritten = nominal
                }
                if (grid == null) {
                    // Each event once, before the first segment that holds it.
                    while (nextEvent < inOrder.size && inOrder[nextEvent].first < segment.startMicros + segment.durationMicros) {
                        val (at, event) = inOrder[nextEvent++]
                        val offset = at - segment.startMicros
                        if (offset < 0 || eventChars >= MAX_EVENT_CHARS) continue
                        val tag = io.github.yuroyami.kiteplayer.network.standInEventTag(offset, event) ?: continue
                        eventChars += tag.length
                        append(tag).append('\n')
                    }
                }
                if (planTimes && grid == null) {
                    append(io.github.yuroyami.kiteplayer.network.STAND_IN_PLAN_TIME_TAG).append(segment.startMicros - segment.beforeMicros).append('\n')
                }
                if (dateOriginMicros != null && grid == null) {
                    append("#EXT-X-PROGRAM-DATE-TIME:").append(dateTime(dateOriginMicros + segment.startMicros)).append('\n')
                }
                append("#EXTINF:").append(seconds(segment.durationMicros)).append(",\n")
                segment.range?.let { append("#EXT-X-BYTERANGE:").append(byteRange(it)).append('\n') }
                append(segment.url).append('\n')
            }
            if (protectedEnd != null) {
                append(io.github.yuroyami.kiteplayer.network.STAND_IN_PROTECTED_TAG)
                append(protectedEnd.keyId?.let { "KEYID=0x$it" } ?: "SYSTEM=\"${protectedEnd.system.replace('"', ' ')}\"").append('\n')
            }
            if (!live || ended) append("#EXT-X-ENDLIST\n")
        }

    /**
     * Which part [set] plays, or null for a set the stand-in does not carry. A thumbnail set is
     * an image set whose grid the manifest states (#433).
     */
    fun roleOf(set: DashAdaptationSet): DashHlsRole? {
        val types = listOfNotNull(set.contentType) +
            listOfNotNull(set.mimeType) + set.representations.mapNotNull { it.mimeType }
        return when {
            types.any { it == "video" || it.startsWith("video/") } -> DashHlsRole.Video
            types.any { it == "audio" || it.startsWith("audio/") } -> DashHlsRole.Audio
            subtitleFormat(set) != null -> DashHlsRole.Subtitles
            types.any { it == "image" || it.startsWith("image/") } && set.representations.any { it.tiles != null } -> DashHlsRole.Images
            else -> null
        }
    }

    /**
     * The form [set]'s subtitles arrive in: WebVTT files or segments, TTML documents
     * (`application/ttml+xml`), or MP4 segments of TTML (`stpp`) or WebVTT (`wvtt`) samples. Null
     * for a set that is not subtitles, or whose form the reader cannot convert.
     */
    fun subtitleFormat(set: DashAdaptationSet): DashSubtitleFormat? {
        val types = (listOfNotNull(set.mimeType) + set.representations.mapNotNull { it.mimeType }).map { it.lowercase() }
        val codecs = set.representations.mapNotNull { it.codecs?.lowercase() }
        return when {
            types.any { it == "text/vtt" } -> DashSubtitleFormat.WebVtt
            types.any { it == "application/ttml+xml" } -> DashSubtitleFormat.Ttml
            (types.any { it == "application/mp4" } || set.contentType == "text") &&
                codecs.any { it.startsWith("stpp") || it.startsWith("wvtt") } -> DashSubtitleFormat.Mp4
            else -> null
        }
    }

    /**
     * Fragmented MP4, MPEG-TS or WebM, with segments that a playlist can name. The HLS
     * specification names only the first two, but FFmpeg's HLS reader probes each playlist's
     * segments for their format, so it reads WebM as well (#401).
     */
    private fun carriable(set: DashAdaptationSet, rep: DashRepresentation): Boolean {
        val mime = (rep.mimeType ?: set.mimeType)?.lowercase()
        val container = mime in MP4_TYPES || mime in TS_TYPES || mime in WEBM_TYPES ||
            (mime == null && rep.segmentTemplate?.media?.substringBefore('?')?.lowercase()?.let { media ->
                CARRIED_EXTENSIONS.any { media.endsWith(it) }
            } == true)
        val addressed = rep.segmentTemplate != null || rep.segmentBase != null || rep.segmentList?.segments?.isNotEmpty() == true
        return container && addressed
    }

    /**
     * The name of each of [tracks]: its set's label, or else its language, or [kind], and the words
     * of its roles. A name is unique in its group, so names that would repeat are counted.
     */
    private fun names(kind: String, tracks: List<DashHlsTrack>): List<String> {
        val bases = tracks.map { track ->
            track.set.label ?: (listOf(track.set.lang ?: kind) + track.set.roles.mapNotNull { ROLE_WORDS[it.lowercase()] }).joinToString(" ")
        }
        val seen = HashMap<String, Int>()
        return bases.map { base ->
            if (bases.count { it == base } == 1) return@map base
            val count = (seen[base] ?: 0) + 1
            seen[base] = count
            "$base $count"
        }
    }

    /** The name of each camera, whose first set is one of [sets]: its label, or its viewpoint, or null (#1592). */
    private fun cameraNames(sets: List<DashAdaptationSet>): List<String?> = sets.map { set ->
        // A viewpoint is often only a number or an address of a list, which still tells two cameras apart.
        set.label ?: set.viewpoints.firstOrNull { it.isNotBlank() }
    }

    private fun rendition(type: String, group: String, track: DashHlsTrack, name: String, isDefault: Boolean, withUri: Boolean = true): String {
        val set = track.set
        val language = set.lang
        val roles = set.roles.map { it.lowercase() }
        val attributes = mutableListOf("TYPE=$type", "GROUP-ID=\"$group\"", "NAME=\"${quoted(name)}\"")
        if (language != null) attributes += "LANGUAGE=\"${quoted(language)}\""
        attributes += "DEFAULT=${if (isDefault) "YES" else "NO"}"
        attributes += "AUTOSELECT=YES"
        if (type == "SUBTITLES" && "forced-subtitle" in roles) attributes += "FORCED=YES"
        val characteristics = roles.mapNotNull { CHARACTERISTICS[it] }.distinct()
        if (characteristics.isNotEmpty()) attributes += "CHARACTERISTICS=\"${characteristics.joinToString(",")}\""
        if (type == "AUDIO") track.representation.audioChannels?.let { attributes += "CHANNELS=\"$it\"" }
        if (withUri) attributes += "URI=\"${track.address}\""
        return "#EXT-X-MEDIA:" + attributes.joinToString(",") + "\n"
    }

    /** The rendition of captions inside the picture, which has no address (#1643). */
    private fun closedCaptions(said: CaptionServiceInfo): String {
        val id = if (said.digital) "SERVICE${said.number}" else "CC${said.number}"
        val attributes = mutableListOf("TYPE=CLOSED-CAPTIONS", "GROUP-ID=\"$CAPTION_GROUP\"", "NAME=\"$id\"", "INSTREAM-ID=\"$id\"")
        said.language?.let { attributes += "LANGUAGE=\"${quoted(it)}\"" }
        if (said.easyReader) attributes += "CHARACTERISTICS=\"public.easy-to-read\""
        if (said.wide) attributes += "$WIDE_CAPTIONS=YES"
        return "#EXT-X-MEDIA:" + attributes.joinToString(",") + "\n"
    }

    private const val CAPTION_GROUP = "cc"

    /** [text] with what cannot stand inside an HLS quoted string, a quote or a line break, replaced. */
    private fun quoted(text: String): String = text.replace('"', '\'').replace('\n', ' ').replace('\r', ' ')

    /** The words a rendition's made-up name gives its DASH roles. */
    private val ROLE_WORDS = mapOf(
        "commentary" to "commentary", "description" to "description", "caption" to "captions",
        "forced-subtitle" to "forced", "dub" to "dub", "alternate" to "alternate",
        "supplementary" to "supplementary", "sign" to "sign language", "easyreader" to "easy reader",
    )

    /** The HLS characteristics (RFC 8216bis, 4.4.6.1) of the DASH roles that have one. */
    private val CHARACTERISTICS = mapOf(
        "caption" to "public.accessibility.describes-music-and-sound",
        "description" to "public.accessibility.describes-video",
        "easyreader" to "public.easy-to-read",
    )

    /** An HLS byte range, `length@offset`. */
    private fun byteRange(range: LongRange): String = "${range.last - range.first + 1}@${range.first}"

    /** The size of one tile of a thumbnail [representation], from the size of its whole grid image. */
    internal fun tileSize(representation: DashRepresentation): Pair<Int, Int>? {
        val grid = representation.tiles ?: return null
        val width = representation.width?.takeIf { it > 0 } ?: return null
        val height = representation.height?.takeIf { it > 0 } ?: return null
        return width / grid.columns to height / grid.rows
    }

    /** [micros] since 1970 UTC as RFC 8216 writes a date, `2026-10-07T21:34:00.000Z`, to the millisecond. */
    internal fun dateTime(micros: Long): String {
        val millis = micros.floorDiv(1_000L)
        val days = millis.floorDiv(86_400_000L)
        val ofDay = millis - days * 86_400_000L
        // The civil date of a day count, the inverse of the manifest reader's daysFromCivil.
        val z = days + 719_468
        val era = (if (z >= 0) z else z - 146_096) / 146_097
        val dayOfEra = z - era * 146_097
        val yearOfEra = (dayOfEra - dayOfEra / 1_460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
        val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        val shifted = (5 * dayOfYear + 2) / 153
        val day = dayOfYear - (153 * shifted + 2) / 5 + 1
        val month = if (shifted < 10) shifted + 3 else shifted - 9
        val year = yearOfEra + era * 400 + if (month <= 2) 1 else 0
        fun two(value: Long) = value.toString().padStart(2, '0')
        return "${year.toString().padStart(4, '0')}-${two(month)}-${two(day)}T${two(ofDay / 3_600_000)}:" +
            "${two(ofDay / 60_000 % 60)}:${two(ofDay / 1_000 % 60)}.${(ofDay % 1_000).toString().padStart(3, '0')}Z"
    }

    /** Microseconds as seconds with six decimals, with no locale anywhere near it. */
    private fun seconds(micros: Long): String =
        "${micros / 1_000_000}.${(micros % 1_000_000).toString().padStart(6, '0')}"

    private fun decimal(value: Double, places: Int): String {
        var scale = 1L
        repeat(places) { scale *= 10 }
        val scaled = kotlin.math.round(value * scale).toLong()
        return "${scaled / scale}.${(scaled % scale).toString().padStart(places, '0')}"
    }

    private const val AUDIO_GROUP = "audio"
    private const val SUBTITLE_GROUP = "subtitles"
    private val MP4_TYPES = setOf("video/mp4", "audio/mp4")
    private val TS_TYPES = setOf("video/mp2t", "audio/mp2t")
    private val WEBM_TYPES = setOf("video/webm", "audio/webm", "video/x-matroska", "audio/x-matroska")
    private val CARRIED_EXTENSIONS = listOf(".m4s", ".mp4", ".m4v", ".m4a", ".cmfv", ".cmfa", ".ts", ".webm", ".weba", ".mkv", ".mka")

    /** Whether [rep] is WebM or Matroska, whose single files an index of `Cues` describes instead of a `sidx`. */
    fun isWebm(set: DashAdaptationSet, rep: DashRepresentation): Boolean {
        val mime = (rep.mimeType ?: set.mimeType)?.lowercase()
        if (mime != null) return mime in WEBM_TYPES
        val path = rep.baseUrl.substringBefore('#').substringBefore('?').lowercase()
        return listOf(".webm", ".weba", ".mkv", ".mka").any { path.endsWith(it) }
    }
}
