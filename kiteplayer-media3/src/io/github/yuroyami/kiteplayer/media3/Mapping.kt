package io.github.yuroyami.kiteplayer.media3

import android.graphics.Bitmap
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import io.github.yuroyami.kiteplayer.MediaClip
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.SubtitleSource
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import java.nio.ByteBuffer
import kotlin.time.Duration.Companion.milliseconds
import androidx.media3.common.MediaItem as Media3Item

/**
 * The item KitePlayer opens for [item]: its address, title, artist, album, clipping, media id and subtitle files. The
 * default of [asMedia3Player], for an app that adds to it:
 *
 * ```kotlin
 * player.asMedia3Player(toMediaItem = { kiteMediaItem(it).copy(headers = signedHeaders) })
 * ```
 *
 * @throws IllegalArgumentException when [item] has no address.
 */
public fun kiteMediaItem(item: Media3Item): MediaItem {
    val local = requireNotNull(item.localConfiguration) { "the Media3 item ${item.mediaId} has no address" }
    val clipping = item.clippingConfiguration
    val clipped = clipping.startPositionMs > 0 || clipping.endPositionMs != C.TIME_END_OF_SOURCE
    return MediaItem(
        uri = local.uri.toString(),
        externalSubtitles = local.subtitleConfigurations.map {
            SubtitleSource(
                uri = it.uri.toString(),
                title = it.label,
                language = it.language,
                selectImmediately = it.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0,
            )
        },
        title = item.mediaMetadata.title?.toString(),
        artist = item.mediaMetadata.artist?.toString(),
        album = item.mediaMetadata.albumTitle?.toString(),
        clip = if (!clipped) null else MediaClip(
            start = clipping.startPositionMs.milliseconds,
            end = clipping.endPositionMs.takeIf { it != C.TIME_END_OF_SOURCE }?.milliseconds,
        ),
        id = item.mediaId.takeIf { it != Media3Item.DEFAULT_MEDIA_ID },
    )
}

/** Media3's item for one that the app opened on the KitePlayer itself. */
internal fun media3Item(item: MediaItem): Media3Item = Media3Item.Builder()
    .setMediaId(item.id ?: item.uri)
    .setUri(item.uri)
    .setMediaMetadata(
        MediaMetadata.Builder().setTitle(item.title).setArtist(item.artist).setAlbumTitle(item.album).build(),
    )
    .build()

/** What the current item is called: its own words over the tags of the file, over the tags alone. */
internal fun metadataOf(snapshot: PlayerSnapshot, given: MediaMetadata): MediaMetadata {
    fun tag(name: String) = snapshot.metadata.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    val item = snapshot.media
    return MediaMetadata.Builder()
        .setTitle(tag("title")).setArtist(tag("artist")).setAlbumTitle(tag("album"))
        .apply {
            item?.title?.let { setTitle(it) }
            item?.artist?.let { setArtist(it) }
            item?.album?.let { setAlbumTitle(it) }
        }
        .populate(given)
        .build()
}

/** The tracks of [snapshot], each in a group of its own whose id is the track's. */
internal fun tracksOf(snapshot: PlayerSnapshot): Tracks {
    val tracks = snapshot.tracks
    val selected = setOf(tracks.selectedVideo, tracks.selectedAudio, tracks.selectedSubtitle)
    return Tracks(
        tracks.all.filterNot { it.isCoverArt }.map { track ->
            Tracks.Group(
                TrackGroup(track.id.value.toString(), formatOf(track)),
                /* adaptiveSupported = */ false,
                intArrayOf(C.FORMAT_HANDLED),
                booleanArrayOf(track.id in selected),
            )
        },
    )
}

/** The track a group of [tracksOf] stands for, or null for a group of somebody else's. */
internal fun trackOf(group: TrackGroup): TrackId? = group.id.toIntOrNull()?.let(::TrackId)

private fun formatOf(track: TrackInfo): Format = Format.Builder()
    .setId(track.id.value.toString())
    .setSampleMimeType(mimeTypeOf(track.kind, track.codec))
    .setLanguage(track.language)
    .setLabel(track.title)
    .setSelectionFlags((if (track.isDefault) C.SELECTION_FLAG_DEFAULT else 0) or (if (track.isForced) C.SELECTION_FLAG_FORCED else 0))
    .setRoleFlags(
        (if (track.isCommentary) C.ROLE_FLAG_COMMENTARY else 0) or
            (if (track.isHearingImpaired) C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND else 0) or
            (if (track.isVisualImpaired) C.ROLE_FLAG_DESCRIBES_VIDEO else 0),
    )
    .setAverageBitrate(track.bitrate?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: Format.NO_VALUE)
    .setWidth(track.videoSize?.width ?: Format.NO_VALUE)
    .setHeight(track.videoSize?.height ?: Format.NO_VALUE)
    .setFrameRate(track.frameRate?.toFloat() ?: Format.NO_VALUE.toFloat())
    .setSampleRate(track.sampleRate ?: Format.NO_VALUE)
    .setChannelCount(track.channels ?: Format.NO_VALUE)
    .build()

/** Media3 reads the kind of a track from its type, so a codec it has no name for keeps the kind in front. */
internal fun mimeTypeOf(kind: TrackKind, codec: String): String = MIME_TYPES[codec] ?: when (kind) {
    TrackKind.Video -> "video/x-$codec"
    TrackKind.Audio -> "audio/x-$codec"
    TrackKind.Subtitle -> "text/x-$codec"
}

private val MIME_TYPES = mapOf(
    "h264" to "video/avc", "hevc" to "video/hevc", "av1" to "video/av01", "vp8" to "video/x-vnd.on2.vp8",
    "vp9" to "video/x-vnd.on2.vp9", "mpeg4" to "video/mp4v-es", "mpeg2video" to "video/mpeg2",
    "aac" to "audio/mp4a-latm", "ac3" to "audio/ac3", "eac3" to "audio/eac3", "truehd" to "audio/true-hd",
    "dts" to "audio/vnd.dts", "opus" to "audio/opus", "vorbis" to "audio/vorbis", "flac" to "audio/flac",
    "alac" to "audio/alac", "mp3" to "audio/mpeg",
    "subrip" to "application/x-subrip", "webvtt" to "text/vtt", "ass" to "text/x-ssa", "ssa" to "text/x-ssa",
    "ttml" to "application/ttml+xml", "hdmv_pgs_subtitle" to "application/pgs", "dvd_subtitle" to "application/vobsub",
    "dvb_subtitle" to "application/dvbsubs", "mov_text" to "application/x-quicktime-tx3g",
)

/** The picture's size as Media3 lays it out, turned when its track is shown turned. */
internal fun videoSizeOf(snapshot: PlayerSnapshot): VideoSize {
    val size = snapshot.videoSize ?: return VideoSize.UNKNOWN
    val turned = snapshot.tracks.all.firstOrNull { it.id == snapshot.tracks.selectedVideo }?.rotationDegrees?.let { it % 180 != 0 } ?: false
    val aspect = if (size.pixelAspectDenominator == 0) 1f else size.pixelAspectNumerator.toFloat() / size.pixelAspectDenominator
    return if (turned) VideoSize(size.height, size.width, 1f / aspect) else VideoSize(size.width, size.height, aspect)
}

/** Media3's state for a status. A failure is idle there, with the error beside it. */
internal fun playbackStateOf(status: PlaybackStatus): Int = when (status) {
    PlaybackStatus.Idle, PlaybackStatus.Failed -> androidx.media3.common.Player.STATE_IDLE
    PlaybackStatus.Opening, PlaybackStatus.Buffering -> androidx.media3.common.Player.STATE_BUFFERING
    PlaybackStatus.Playing, PlaybackStatus.Paused -> androidx.media3.common.Player.STATE_READY
    PlaybackStatus.Ended -> androidx.media3.common.Player.STATE_ENDED
}

/** [error] with the nearest of Media3's codes. The cause is KitePlayer's own exception. */
internal fun media3ExceptionOf(error: PlaybackError): PlaybackException = PlaybackException(
    error.message,
    io.github.yuroyami.kiteplayer.PlaybackException(error),
    when (error) {
        is PlaybackError.SourceUnavailable -> codeOf(error)
        is PlaybackError.SchemeUnsupported -> PlaybackException.ERROR_CODE_IO_UNSPECIFIED
        is PlaybackError.SourceStalled -> PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        is PlaybackError.NotDownloaded -> PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
        is PlaybackError.DrmUnsupported -> PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED
        is PlaybackError.DrmKeyMissing -> PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED
        is PlaybackError.NotMedia, is PlaybackError.SourceNotSeekable -> PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
        is PlaybackError.NoPlayableStream -> PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
        is PlaybackError.AudioDeviceUnavailable -> PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
        else -> PlaybackException.ERROR_CODE_UNSPECIFIED
    },
)

/** The code for why the bytes of [error] could not be reached (#1802). */
private fun codeOf(error: PlaybackError.SourceUnavailable): Int = when {
    error.httpStatus != null -> PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
    error.reason == SourceFailureReason.NotFound -> PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
    error.reason == SourceFailureReason.NoFileAccess -> PlaybackException.ERROR_CODE_IO_NO_PERMISSION
    error.reason == SourceFailureReason.NoNetwork || error.reason == SourceFailureReason.UnknownHost ||
        error.reason == SourceFailureReason.NoAnswer || error.reason == SourceFailureReason.CertificateNotTrusted -> PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
    else -> PlaybackException.ERROR_CODE_IO_UNSPECIFIED
}

/**
 * Whether the queue waits at the end of an item for a play that opens the next one (#1757). Media3 has to see a
 * paused player there: its own play button seeks an ended one back to the start first.
 */
internal fun waitsAtItemEnd(snapshot: PlayerSnapshot): Boolean =
    snapshot.status == PlaybackStatus.Ended && snapshot.pauseAtItemEnd && snapshot.hasNext

/** The images of [overlay] as cues, each at its place in the picture. */
internal fun cuesOf(overlay: SubtitleOverlay?): List<Cue> {
    if (overlay == null || overlay.viewportWidth <= 0 || overlay.viewportHeight <= 0) return emptyList()
    return overlay.images.mapNotNull { image ->
        val pixels = image.bitmap.pixels
        val width = image.bitmap.width
        val height = image.bitmap.height
        if (width <= 0 || height <= 0 || pixels.size.toLong() != width.toLong() * height * 4) return@mapNotNull null
        // Both hold premultiplied RGBA bytes, so this is a plain copy.
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
        Cue.Builder()
            .setBitmap(bitmap)
            .setPosition(image.x.toFloat() / overlay.viewportWidth)
            .setPositionAnchor(Cue.ANCHOR_TYPE_START)
            .setLine(image.y.toFloat() / overlay.viewportHeight, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .setSize(width.toFloat() / overlay.viewportWidth)
            .setBitmapHeight(height.toFloat() / overlay.viewportHeight)
            .build()
    }
}
