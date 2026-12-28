package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.CEA708_CAPTIONS_CODEC
import io.github.yuroyami.kiteplayer.spi.CLOSED_CAPTIONS_CODEC
import io.github.yuroyami.kiteplayer.spi.CaptionServiceInfo
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo

/*
 * The closed captions inside a video stream (#236), as broadcast H.264, HEVC and MPEG-2 carry them
 * in the A/53 data of their pictures, with no subtitle stream of their own. The video lane reads
 * each decoded picture's captions and queues them as the packets of a subtitle track the engine
 * makes, CC1, so the track is chosen, cached, timed and drawn as any container subtitle track is.
 * CC2, CC3 and CC4 are tracks of their own too, each from the first picture that carries a code of
 * its channel (#892).
 * The pictures leave the decoder in the order they are shown, which is the order the captions
 * were written in, and ahead of the moment playing, so each caption reaches its track ahead of
 * its time too. mpv makes a track of them the same way, from the first picture that carries any.
 *
 * The same bytes carry CEA-708 (#678), whose services the engine splits apart with [DtvccServices]
 * and lists as tracks of their own, Service 1, Service 2 and so on, from the first packet of each.
 */

/** Where the indexes of these tracks start, past any stream a container numbers. */
internal const val CAPTION_TRACK_BASE: Int = 1 shl 24

/** A caption track's service sits above the video stream's index, which stays below 1 shl 16. */
private const val SERVICE_SHIFT: Int = 16

/** Where the CEA-608 channels past CC1 sit among the services, above every CEA-708 service number (#892). */
private const val CEA608_CHANNEL_SLOT: Int = 64

/**
 * The index of the caption track inside the video stream at [videoIndex]: CC1 for [service] 0, and
 * the CEA-708 service of that number otherwise (#678).
 */
internal fun captionTrackIndex(videoIndex: Int, service: Int = 0): Int =
    CAPTION_TRACK_BASE + (service shl SERVICE_SHIFT) + videoIndex

/** True for the index of a caption track the engine made of the captions inside a picture. */
internal fun isCaptionTrack(index: Int): Boolean = index >= CAPTION_TRACK_BASE

/** The index of the video stream whose pictures carry the caption track at [index]. */
internal fun captionVideoOf(index: Int): Int = (index - CAPTION_TRACK_BASE) and ((1 shl SERVICE_SHIFT) - 1)

/**
 * The track of CEA-708 [service] inside [video] (#678). Service 1 is the primary caption service,
 * which speaks the picture's language when the stream does not say (#1643). [said] is what it says
 * of this one. It carries the size of the picture, because the grid that places a caption is narrower on a 4:3 one (#1355).
 */
internal fun cea708StreamOf(video: PlayerStreamInfo, service: Int, said: CaptionServiceInfo? = null): PlayerStreamInfo = PlayerStreamInfo(
    index = captionTrackIndex(video.index, service),
    kind = TrackKind.Subtitle,
    codec = CEA708_CAPTIONS_CODEC,
    language = said?.language ?: video.language.takeIf { service == 1 },
    title = captionTitle("Service $service", said),
    isAccessibility = true,
    isHearingImpaired = true,
    videoSize = video.visibleVideoSize,
    isSparse = true,
    metadata = captionTags(said),
)

/** The title of a caption track: [place], which its decoder reads, and then the name that the stream gives it. */
private fun captionTitle(place: String, said: CaptionServiceInfo?): String {
    val name = said?.name?.takeUnless { it.replace(" ", "").equals(place.replace(" ", ""), ignoreCase = true) } ?: return place
    return "$place $name"
}

private fun captionTags(said: CaptionServiceInfo?): Map<String, String> = buildMap {
    if (said?.easyReader == true) put("caption_easy_reader", "1")
    if (said?.wide == true) put("caption_wide", "1")
}

/** What [source] says of the caption channel or [digital] service [number] inside the picture at [video] (#1643). */
internal fun saidOfCaptions(source: PlayerMediaSource, video: Int, digital: Boolean, number: Int): CaptionServiceInfo? {
    val listed = source.captionServices.filter { it.digital == digital && it.number == number }
    if (listed.isEmpty()) return null
    return listed.firstOrNull { said ->
        said.program == null || source.programs.any { it.number == said.program && TrackId(video) in it.tracks }
    } ?: listed.singleOrNull()?.takeIf { source.programs.isEmpty() }
}

/**
 * True when [triplets] are whole `cc_data` triplets that carry CEA-708 and no valid CEA-608 pair
 * (#678), so a CC1 track of them would never show anything.
 */
internal fun onlyCea708(triplets: ByteArray): Boolean {
    if (triplets.size % 3 != 0) return false
    var dtvcc = false
    for (at in triplets.indices step 3) {
        val marker = triplets[at].toInt()
        if (marker and 0x04 == 0) continue
        if (marker and 0x02 == 0) return false
        dtvcc = true
    }
    return dtvcc
}

/**
 * True when [triplets] hold a CEA-608 pair that says something. Encoders fill the space for captions
 * with pairs of two zeros, `FC 80 80` with their parity, when a program has none (#1348). Bytes that
 * are not whole triplets count, because this cannot read them.
 */
internal fun carriesCea608(triplets: ByteArray): Boolean = triplets.size % 3 != 0 || (triplets.indices step 3).any { at ->
    triplets[at].toInt() and 0x06 == 0x04 && (triplets[at + 1].toInt() or triplets[at + 2].toInt()) and 0x7F != 0
}

/**
 * The track of CEA-608 [channel] 1 to 4 inside [video] (#892). Its title names the channel, which
 * the decoder reads. CC1 speaks the picture's language when [said], what the stream says of the
 * channel (#1643), names none, and the others often carry a second language.
 */
internal fun captionStreamOf(video: PlayerStreamInfo, channel: Int = 1, said: CaptionServiceInfo? = null): PlayerStreamInfo = PlayerStreamInfo(
    index = if (channel == 1) captionTrackIndex(video.index) else captionTrackIndex(video.index, CEA608_CHANNEL_SLOT + channel),
    kind = TrackKind.Subtitle,
    codec = CLOSED_CAPTIONS_CODEC,
    language = said?.language ?: video.language.takeIf { channel == 1 },
    title = captionTitle("CC$channel", said),
    isAccessibility = true,
    isHearingImpaired = true,
    isSparse = true,
    metadata = captionTags(said),
)

/**
 * The CEA-608 channels past CC1 whose control codes [triplets] carry (#892), as bit n for CCn. A
 * control code's first byte is 0x10 to 0x1F, and its bit 0x08 names the second channel of its
 * field. Field 2 holds CC3 and CC4. Padding, text and the XDS data of field 2 name no channel.
 */
internal fun cea608Channels(triplets: ByteArray): Int {
    var channels = 0
    for (at in 0 until triplets.size - 2 step 3) {
        val marker = triplets[at].toInt()
        // A valid pair of field 1 or field 2; types 2 and 3 are CEA-708.
        if (marker and 0x04 == 0 || marker and 0x02 != 0) continue
        val first = triplets[at + 1].toInt() and 0xFF
        val second = triplets[at + 2].toInt() and 0xFF
        if (first.countOneBits() % 2 == 0 || second.countOneBits() % 2 == 0) continue
        val code = first and 0x7F
        if (code !in 0x10..0x1F || (second and 0x7F) !in 0x20..0x7F) continue
        val channel = (marker and 0x01) * 2 + (if (code and 0x08 != 0) 2 else 1)
        if (channel > 1) channels = channels or (1 shl channel)
    }
    return channels
}

/** One picture's caption bytes, as a packet of its caption track. */
internal class CaptionPacket(
    override val streamIndex: Int,
    override val pts: Pts,
    private val bytes: ByteArray,
) : PlayerPacket {
    override val dts: Pts get() = pts
    override val duration: Pts? get() = null
    override val isKeyframe: Boolean get() = true
    override val sizeBytes: Int get() = bytes.size
    override fun copyBytes(): ByteArray = bytes.copyOf()
    override val bytePosition: Long? get() = null
    override fun close() = Unit
}
