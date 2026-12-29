package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkConfig
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SourceFailure
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.microseconds
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * Downloads one rendition of a finished HLS or DASH presentation for playback with no network
 * (#680), and reports and removes what was downloaded.
 *
 * A download goes into a store of its own, made with [fileDownloadStore], which never evicts. Play
 * it with that store as [NetworkConfig.downloadStore], and with [NetworkConfig.offline] on to make
 * no request at all. A player can use a playback cache in [NetworkConfig.segmentStore] at the same
 * time.
 *
 * A download is known by the address of its item. The headers and the login do not count, so an
 * item downloaded with one token plays offline with another or with none (#1093). An address that
 * carries a signature or a token in its query changes with it. For such a service, give the store an
 * [addressRule][SegmentStore.addressRule] that leaves it out (#1761), or keep the address that was
 * downloaded and give it to every call here and to the player.
 *
 * A store holds the downloads of one account, whatever its [SegmentStore.privateToOneAccount]
 * says, because the app chose what goes into it. Two accounts of one app take two stores with
 * different [SegmentStore.namespace] values, which can share a directory.
 *
 * [KiteDownloadManager] works through a list of downloads, with an order, a pause and rules (#1526). Here, scheduling
 * stays in the app. On Android, run the collection in a WorkManager worker with a
 * network constraint; on Apple platforms, in a task the app keeps alive in the background. A worker
 * that is stopped cancels the collection, and the next run collects again and resumes.
 */
public object KiteDownloads {
    /**
     * Whether the downloads of this app wait while one of its players needs the network (#1807). A film that plays then
     * keeps its quality on a slow network, and the downloads go on whenever its buffer is full. True by default. It counts
     * for every download and for each player that reads through this module, and can change at any time.
     */
    @Volatile
    public var givesWay: Boolean = true

    /**
     * The highest rate of all downloads of this app together, in bits per second, or null, the default, for no limit
     * (#1807). A value below 1 means no limit too, and reads as null. It can change at any time.
     */
    @Volatile
    public var maxBitsPerSecond: Long? = null
        set(value) {
            field = value?.takeIf { it > 0 }
        }

    /**
     * Downloads [item] into [store] and emits the progress when the
     * playlists or the manifest are read, and then after each initialization segment, key and media
     * segment that was stored. A large file also moves [DownloadProgress.bytesDone] every few
     * megabytes. The last value is [DownloadProgress.finished].
     *
     * Cancelling the collection pauses the download. Collecting again resumes it: what is already
     * in [store] is not fetched again, and a file that stopped in the middle goes on from there. It
     * starts again when the file changed on the server, or when the server gives no ranges.
     *
     * An item that is no playlist and no manifest, such as an MP4 or an MP3 file, is stored whole as
     * it is (#1185), and [selection] does not apply to it, except that [DownloadPicture.Never] refuses a film.
     *
     * A call with another [selection] than the last one reads the playlist or the manifest from the
     * server again and fetches what the new choice adds (#1118). What only the old choice named
     * stays until the new download is finished, so the item plays offline as before until then, and
     * is removed after that.
     *
     * A stream protected by digital rights management is refused with [PlaybackError.DrmUnsupported]
     * before any of its segments is asked for (#1123).
     *
     * A live stream, a list of songs and a Smooth Streaming manifest are refused with
     * [PlaybackError.DownloadRefused], whose reason says which it is (#1874).
     *
     * A segment that the server does not have, with an answer of 404 or 410, leaves a gap, and the rest
     * is downloaded: see [DownloadProgress.resourcesMissing] (#1873). Any other failed request fails the
     * download, and so does a web page in place of a file, such as the login page of a hotel network
     * (#1872). A failure of [store], as on a full disk, is [PlaybackError.StoreFailed], and a failure
     * of the server is [PlaybackError.SourceUnavailable] (#1286).
     *
     * The store keeps the title, the cover and the other details of [item], which [downloaded] gives back, and the files
     * that the item brings are downloaded with it (#1725). A later call with nothing but the address leaves them as they are.
     *
     * The item's headers go with every request. The files are read and written off the
     * thread that collects.
     *
     * With a [proxy], such as the [NetworkConfig.proxy] of the player, every request goes through it, with its
     * login, and none past it (#1528). On Apple platforms a proxy with a login cannot be served, so the
     * download fails with [PlaybackError.ConfigurationInvalid] before any request. A browser applies its own proxy settings.
     *
     * With a [reader], such as the [NetworkConfig.ioResolver] of the player, that reader brings every byte and this
     * module opens no connection (#1529). [proxy] is then left out. The first reader it gives opens the
     * playlists and the segments through [MediaIo.openRelated], and an address that this one refuses goes to the
     * resolver again. Let a failure implement [SourceFailure], so that a missing segment is told from a broken network.
     */
    public fun download(
        item: MediaItem,
        selection: DownloadSelection = DownloadSelection(),
        store: SegmentStore,
        proxy: NetworkProxy? = null,
        reader: MediaIoResolver? = null,
    ): Flow<DownloadProgress> = flow {
        if (reader == null && proxy?.username != null && !clientSendsProxyLogin) {
            throw PlaybackException(
                PlaybackError.ConfigurationInvalid("this platform cannot send the login of the proxy $proxy, and a download does not go past it"),
            )
        }
        val files = ReportingStore(store, item.uri)
        val downloads = Downloads(files, offline = false, item.uri)
        val client = if (reader != null) readerClient(reader) else itemClient(proxy)
        try {
            Downloader(item, selection, files, downloads).run(client) { emit(it) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: PlaybackException) {
            throw failure
        } catch (failure: Exception) {
            throw PlaybackException(PlaybackError.SourceUnavailable(item.uri, failure, failure.message))
        } finally {
            client.close()
        }
        // With no buffer between, a collector that stops after a value stops the download there.
    }.buffer(Channel.RENDEZVOUS).flowOn(Dispatchers.Default)

    /** The form from before the proxy, kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun download(
        item: MediaItem,
        selection: DownloadSelection = DownloadSelection(),
        store: SegmentStore,
    ): Flow<DownloadProgress> = download(item, selection, store, proxy = null)

    /**
     * How far the download of [item] in [store] has come, or null when it never started. It reads
     * one small file, writes none and makes no request. It answers what the last run of [download]
     * counted; only the next run looks at the files themselves.
     */
    public fun status(item: MediaItem, store: SegmentStore): DownloadProgress? {
        return Downloads(store, offline = false, item.uri).state()?.progress()
    }

    /**
     * The addresses of the items that [store] holds a download of, finished or not, in the order
     * in which they were started (#1277). It reads one small file.
     */
    public fun items(store: SegmentStore): List<String> = Downloads.items(store)

    /**
     * The downloads that [store] holds, finished or not, in the order in which they were started, each with a complete item that
     * an offline player takes as it is (#1725). It makes no request. It reads two small files for each download, so call it off the main thread.
     */
    public fun downloaded(store: SegmentStore): List<DownloadedItem> = Downloads.items(store).map { uri ->
        val downloads = Downloads(store, offline = false, uri)
        val state = downloads.state()
        DownloadedItem(downloads.item() ?: MediaItem(withoutLogin(uri)), state?.progress(), state?.durationMicros?.microseconds)
    }

    /**
     * Loads the first [maxBytes] of [item] into [store], the [NetworkConfig.segmentStore] of the player, so that it starts at once
     * later (#1580). It is for one plain file, such as the next song or the next video of a list, and what is there already is
     * not loaded again. A film that plays has the network first, as with a download ([givesWay]). Cancel the call to stop; what came stays.
     *
     * Answers how many bytes from the start of the file the store then holds. Zero says that the file is not one that the store
     * keeps: a playlist or a manifest, a file larger than [SegmentStore.maxFileBytes], or an answer that the server
     * forbids to store. Throws [PlaybackException] when the server does not give the file.
     *
     * The store can drop the file again for newer ones. [download] is for what has to stay.
     */
    @Throws(PlaybackException::class, CancellationException::class)
    public suspend fun loadAhead(item: MediaItem, store: SegmentStore, maxBytes: Long = Long.MAX_VALUE, proxy: NetworkProxy? = null): Long {
        if (proxy?.username != null && !clientSendsProxyLogin) {
            throw PlaybackException(
                PlaybackError.ConfigurationInvalid("this platform cannot send the login of the proxy $proxy, and a load ahead does not go past it"),
            )
        }
        return withContext(Dispatchers.Default) {
            try {
                NetworkTurns.awaitTurn()
                val reader = KtorMediaIo.open(
                    item.uri, null, item.headers, HttpReaderPolicy(), redirects = null, meter = DownloadMeter(forPlayer = false),
                    reuse = SegmentReuse(store), proxy = proxy, isLive = item.isLive,
                )
                try {
                    val buffer = ByteArray(LOAD_AHEAD_CHUNK)
                    // What the store holds already costs neither a read nor a turn of the rate limit.
                    val held = if (reader.keepsFile) reader.storedFromStart() else 0L
                    var left = if (held > 0 && reader.size.let { it != null && held >= it }) 0L else maxBytes - held
                    if (held > 0 && left > 0) reader.seek(held)
                    while (left > 0 && reader.keepsFile) {
                        NetworkTurns.awaitTurn(reader::letGo)
                        val read = reader.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                        if (read < 0) break
                        if (read > 0) DownloadPace.after(read)
                        left -= read
                    }
                    reader.storedFromStart()
                } finally {
                    reader.close()
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                throw PlaybackException(PlaybackError.SourceUnavailable(item.uri, failure, failure.message))
            }
        }
    }

    /**
     * Removes from [store] everything that was downloaded for [item]. Does nothing when there is
     * none. A resource that another download needs too, such as the opening segments that the
     * episodes of a show share, stays until the last download that needs it is removed (#1277).
     * Cancel a running download of [item] first. This deletes a file for every resource, so call it
     * off the main thread.
     */
    public fun remove(item: MediaItem, store: SegmentStore) {
        Downloads(store, offline = false, item.uri).remove()
    }
}

private const val LOAD_AHEAD_CHUNK = 65_536

/** Whether a download takes the picture, in [DownloadSelection.picture] (#1886). */
public enum class DownloadPicture {
    /** The picture comes with the sound. */
    Wanted,

    /**
     * Only the sound, for a talk or a concert that is listened to. A stream whose sound is only inside its picture is
     * stored with its smallest picture, and a film in one file is stored whole.
     * [DownloadProgress.pictureLeftOut] says how it went.
     */
    OnlyIfNeeded,

    /**
     * Only the sound, and nothing where that cannot be: a stream whose sound is only inside its picture is refused with
     * [PictureInside][io.github.yuroyami.kiteplayer.DownloadRefusal.PictureInside], and so is a file that is not known to be sound alone.
     */
    Never,
}

/**
 * Which rendition [KiteDownloads.download] takes (#680). The video is the variant with the highest
 * bandwidth within [maxVideoHeight] and [maxBitrate], or the lowest one when none is within them.
 * The audio and subtitle renditions are those whose language is in [audioLanguages] and
 * [subtitleLanguages], or the default one of each group when the list is empty. Languages are
 * matched as playback matches them: `fr`, `fra` and `fre` are one language, and `pt-BR` takes `pt` when
 * the stream has nothing closer (#1883). [DownloadProgress] says which ones came, and which ones the
 * stream does not have. The forced subtitles of each stored sound come along by themselves.
 */
public class DownloadSelection(
    /** The tallest picture to download, in pixels, or null for any. */
    public val maxVideoHeight: Int? = null,
    /** The highest bandwidth to download, in bits per second, or null for any. */
    public val maxBitrate: Long? = null,
    /** The languages of the audio renditions to download; empty takes the default one. */
    public val audioLanguages: List<String> = emptyList(),
    /** The languages of the subtitle renditions to download; empty takes the default one, if any. */
    public val subtitleLanguages: List<String> = emptyList(),
    /**
     * Answers whether the device can decode a codec, written as the playlist or the manifest writes
     * it, or null to take any (#1123). A stream often has an HEVC or an AV1 rendition above the
     * H.264 one, and offline there is no other one to change to. `playsCodec` in `kiteplayer-ffmpeg`
     * answers for the default player. A download where it refuses every rendition fails with
     * [PlaybackError.ConfigurationInvalid].
     *
     * Two selections that differ here only are the same choice for a download that is stored.
     */
    public val playsCodec: ((String) -> Boolean)? = null,
    /** Whether the picture comes too, or the sound alone (#1886). A later download that wants the picture adds only that. */
    public val picture: DownloadPicture = DownloadPicture.Wanted,
    /**
     * Whether the files that the item brings come too (#1725): its [cover][MediaItem.cover], its
     * [externalSubtitles][MediaItem.externalSubtitles], [externalAudio][MediaItem.externalAudio] and
     * [linkedFiles][MediaItem.linkedFiles]. Each has to be one file with an `http` or `https` address, and no playlist.
     */
    public val itemFiles: Boolean = true,
    /**
     * Whether the small pictures of the seek bar come too (#1527): those of the stream, and those of the item's
     * [thumbnails][MediaItem.thumbnails] file. A download without the picture has none.
     */
    public val thumbnails: Boolean = true,
    /**
     * How tall one of those pictures may be, in pixels, where the stream has them in more than one size: the tallest
     * within this comes. Null, or a height that none fits, takes the smallest.
     */
    public val maxThumbnailHeight: Int? = null,
    /**
     * Answers whether the device decodes a codec at a width and a height in hardware, or null when it cannot tell (#1695).
     * The codec is written as in [playsCodec]. The download then takes the biggest picture that the device decodes in hardware,
     * in the newest codec it has a chip for, and not the highest bitrate. `decodesInHardware` in `kiteplayer-ffmpeg` answers for
     * the default player. One that answers false for a codec keeps the download from it where there is another. Null leaves the
     * choice to the bitrate.
     *
     * Two selections that differ here only are the same choice for a download that is stored.
     */
    public val decodesInHardware: (suspend (codec: String, width: Int?, height: Int?) -> Boolean?)? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DownloadSelection) return false
        return maxVideoHeight == other.maxVideoHeight &&
            maxBitrate == other.maxBitrate &&
            audioLanguages == other.audioLanguages &&
            subtitleLanguages == other.subtitleLanguages &&
            playsCodec == other.playsCodec &&
            picture == other.picture &&
            itemFiles == other.itemFiles &&
            thumbnails == other.thumbnails &&
            maxThumbnailHeight == other.maxThumbnailHeight &&
            decodesInHardware == other.decodesInHardware
    }

    override fun hashCode(): Int {
        var result = maxVideoHeight.hashCode()
        result = 31 * result + maxBitrate.hashCode()
        result = 31 * result + audioLanguages.hashCode()
        result = 31 * result + subtitleLanguages.hashCode()
        result = 31 * result + playsCodec.hashCode()
        result = 31 * result + picture.hashCode()
        result = 31 * result + itemFiles.hashCode()
        result = 31 * result + thumbnails.hashCode()
        result = 31 * result + maxThumbnailHeight.hashCode()
        result = 31 * result + decodesInHardware.hashCode()
        return result
    }

    /** This choice as one line, which a download keeps to notice another one. */
    internal fun key(): String = listOfNotNull(
        maxVideoHeight?.toString().orEmpty(),
        maxBitrate?.toString().orEmpty(),
        audioLanguages.joinToString(",").lowercase(),
        subtitleLanguages.joinToString(",").lowercase(),
        picture.name.takeIf { picture != DownloadPicture.Wanted },
        "noFiles".takeIf { !itemFiles },
        // An older version took no such pictures and wrote no such word, so the next call gets them.
        "thumbnails${maxThumbnailHeight ?: ""}".takeIf { thumbnails },
    ).joinToString(";").replace('\n', ' ')

    override fun toString(): String =
        "DownloadSelection(maxVideoHeight=$maxVideoHeight, maxBitrate=$maxBitrate, " +
            "audioLanguages=$audioLanguages, subtitleLanguages=$subtitleLanguages, " +
            "playsCodec=${if (playsCodec == null) "null" else "given"}, picture=$picture, itemFiles=$itemFiles, " +
            "thumbnails=$thumbnails, maxThumbnailHeight=$maxThumbnailHeight, " +
            "decodesInHardware=${if (decodesInHardware == null) "null" else "given"})"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        maxVideoHeight: Int? = this.maxVideoHeight,
        maxBitrate: Long? = this.maxBitrate,
        audioLanguages: List<String> = this.audioLanguages,
        subtitleLanguages: List<String> = this.subtitleLanguages,
        playsCodec: ((String) -> Boolean)? = this.playsCodec,
        picture: DownloadPicture = this.picture,
        itemFiles: Boolean = this.itemFiles,
        thumbnails: Boolean = this.thumbnails,
        maxThumbnailHeight: Int? = this.maxThumbnailHeight,
        decodesInHardware: (suspend (codec: String, width: Int?, height: Int?) -> Boolean?)? = this.decodesInHardware,
    ): DownloadSelection = DownloadSelection(
        maxVideoHeight, maxBitrate, audioLanguages, subtitleLanguages, playsCodec, picture, itemFiles, thumbnails, maxThumbnailHeight, decodesInHardware,
    )
}

/**
 * How far a download has come (#680): [resourcesDone] of [resourcesTotal] playlists, manifests,
 * keys and segments are in the store, holding [bytesDone] bytes. [resourcesTotal] is known once
 * the playlists are read, and is 0 before that.
 */
public class DownloadProgress(
    /** The resources stored so far. */
    public val resourcesDone: Int,
    /** The resources the download needs, or 0 while that is not known yet. */
    public val resourcesTotal: Int,
    /** The bytes stored so far. */
    public val bytesDone: Long,
    /**
     * About how many bytes the whole download takes, or null when that is not known (#1286). For a
     * plain file it is its size. For a stream it comes from the bandwidth that the playlist or the
     * manifest states, which is often higher than the real one. The first progress has it, so an
     * app can compare it with the free space and stop.
     */
    public val bytesExpected: Long? = null,
    /**
     * How many segments the server does not have (#1873). Offline playback skips each of them with
     * `PlaybackWarning.SegmentSkipped`, as it does online. Another call asks for them once more. A
     * download with many of them fails.
     */
    public val resourcesMissing: Int = 0,
    /**
     * The languages of the stored sound, as the stream writes them (#1883). The first progress has
     * these lists, before any segment is fetched. A plain file has none, and neither has a stream that names none.
     */
    public val audioLanguages: List<String> = emptyList(),
    /** The languages of the stored subtitles, as the stream writes them. */
    public val subtitleLanguages: List<String> = emptyList(),
    /** Those of [DownloadSelection.audioLanguages] that no sound of the stream is in. When none is, the default sound comes. */
    public val missingAudioLanguages: List<String> = emptyList(),
    /** Those of [DownloadSelection.subtitleLanguages] that no subtitles of the stream are in. */
    public val missingSubtitleLanguages: List<String> = emptyList(),
    /**
     * True when the stream has a picture and the download has none of it, because [DownloadSelection.picture] asked for
     * the sound alone (#1886). The item then plays offline as sound, with no picture track to choose. False with such a
     * selection means that the sound came only with the picture, or that there is no picture to leave out.
     */
    public val pictureLeftOut: Boolean = false,
) {
    /** True once every resource is stored but the [resourcesMissing], so the item plays with [NetworkConfig.offline] on. */
    public val finished: Boolean get() = resourcesTotal > 0 && resourcesDone + resourcesMissing == resourcesTotal

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DownloadProgress) return false
        return resourcesDone == other.resourcesDone &&
            resourcesTotal == other.resourcesTotal &&
            bytesDone == other.bytesDone &&
            bytesExpected == other.bytesExpected &&
            resourcesMissing == other.resourcesMissing &&
            audioLanguages == other.audioLanguages &&
            subtitleLanguages == other.subtitleLanguages &&
            missingAudioLanguages == other.missingAudioLanguages &&
            missingSubtitleLanguages == other.missingSubtitleLanguages &&
            pictureLeftOut == other.pictureLeftOut
    }

    override fun hashCode(): Int {
        var result = resourcesDone
        result = 31 * result + resourcesTotal
        result = 31 * result + bytesDone.hashCode()
        result = 31 * result + bytesExpected.hashCode()
        result = 31 * result + resourcesMissing
        result = 31 * result + audioLanguages.hashCode()
        result = 31 * result + subtitleLanguages.hashCode()
        result = 31 * result + missingAudioLanguages.hashCode()
        result = 31 * result + missingSubtitleLanguages.hashCode()
        result = 31 * result + pictureLeftOut.hashCode()
        return result
    }

    override fun toString(): String =
        "DownloadProgress(resourcesDone=$resourcesDone, resourcesTotal=$resourcesTotal, " +
            "bytesDone=$bytesDone, bytesExpected=$bytesExpected, resourcesMissing=$resourcesMissing, " +
            "audioLanguages=$audioLanguages, subtitleLanguages=$subtitleLanguages, " +
            "missingAudioLanguages=$missingAudioLanguages, missingSubtitleLanguages=$missingSubtitleLanguages, " +
            "pictureLeftOut=$pictureLeftOut)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        resourcesDone: Int = this.resourcesDone,
        resourcesTotal: Int = this.resourcesTotal,
        bytesDone: Long = this.bytesDone,
        bytesExpected: Long? = this.bytesExpected,
        resourcesMissing: Int = this.resourcesMissing,
        audioLanguages: List<String> = this.audioLanguages,
        subtitleLanguages: List<String> = this.subtitleLanguages,
        missingAudioLanguages: List<String> = this.missingAudioLanguages,
        missingSubtitleLanguages: List<String> = this.missingSubtitleLanguages,
        pictureLeftOut: Boolean = this.pictureLeftOut,
    ): DownloadProgress = DownloadProgress(
        resourcesDone, resourcesTotal, bytesDone, bytesExpected, resourcesMissing,
        audioLanguages, subtitleLanguages, missingAudioLanguages, missingSubtitleLanguages, pictureLeftOut,
    )
}
