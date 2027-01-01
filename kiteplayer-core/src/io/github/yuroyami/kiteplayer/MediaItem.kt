@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.SubtitleEncodings
import io.github.yuroyami.kiteplayer.internal.redactUri
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What to play. */
public class MediaItem @Throws(IllegalArgumentException::class) constructor(
    /**
     * Where the media is: a file path, or an address.
     *
     * With no [io] and no resolver answer, the FFmpeg backend opens the address through FFmpeg's
     * own protocols. On Android, Apple platforms, the JVM and native desktop those are `file`,
     * `fd`, `pipe`, `data`, `http`, `tcp`, `udp`, `rtp`, `rtsp` and `rtmp`, and a path with no
     * scheme is a file. An `https` address plays through `kiteplayer-network`, an `srt` address
     * through `kiteplayer-srt`, an `smb` address through `kiteplayer-smb`, and an `nfs` address
     * through `kiteplayer-nfs`. Any other scheme, among them `rtmps` and `rtsps`, fails the open
     * with [PlaybackError.SchemeUnsupported] before anything goes over the network. So do `srt`,
     * `smb` and `nfs` when the app does not include their module. A web page has no sockets, so there an address plays
     * only through [io] or `kiteplayer-network`, and the open of any other fails the same way.
     *
     * A live sender is read as it sends. RTSP tries UDP and falls back to TCP when nothing arrives;
     * `rtsp_transport` in [openOptions], set to `tcp` or `udp`, chooses one. A `udp` or `rtp`
     * address may name a multicast group, which plays where the host is allowed to join it, and a
     * file ending in `.sdp` plays the RTP session it describes. A sender that goes silent for
     * [BufferPolicy.stallTimeout] fails the open or ends the playback. The user name and password in an address never
     * reach a log or an error.
     *
     * The player stays about the buffer policy's ready duration behind such a sender. When the
     * open or a stall leaves it more than half a second further behind, it plays 1.1 times faster,
     * keeping the pitch, until it is back within a tenth of a second of that, so each second of
     * extra delay clears in ten. It leaves a speed the caller chose alone, and does not catch up
     * with the pitch correction off, which would raise every voice by a tenth. A raw `tcp` address
     * is not caught up, because a sender there may as well send a file as fast as it can.
     *
     * When [io] is set, the bytes come from that reader and this is a label. The FFmpeg backend
     * still reads its extension to recognise an HLS playlist, and resolves the playlist's relative
     * addresses against it when the reader reports no [MediaIo.location].
     */
    public val uri: String,
    /**
     * Request headers, for the http and https protocols. Passed to a configured or automatic
     * [MediaIoResolver] when it supplies the transport. An external subtitle gets them only when it
     * has the same scheme, host and port as [uri]; see [SubtitleSource]. The reader of
     * `kiteplayer-network` drops them when a redirect leaves that server.
     *
     * Respelled by the FFmpeg backend as the http protocol's own `headers` option, one
     * CRLF-joined block, through the same pre-open funnel [openOptions] uses. FFmpeg keeps that
     * block on a redirect. A `headers` key in [openOptions] as well refuses the open. On media no
     * http protocol opens (a local file), the unused-option warning reports them, typed.
     */
    public val headers: Map<String, String> = emptyMap(),
    /**
     * Subtitle files to load alongside the media. Each becomes a selectable synthetic subtitle
     * track; see [SubtitleSource] for the formats and the exact contract.
     *
     * The open waits only for a file with [SubtitleSource.selectImmediately] and for one in a preferred
     * language. Any other file that is still being read is listed by its name, its lines come in while
     * the media plays, and a file that turns out unreadable leaves the list with a warning.
     */
    public val externalSubtitles: List<SubtitleSource> = emptyList(),
    /**
     * A video filter chain attached at open: a compiled filter description, or a raw
     * FFmpeg chain like `scale=1280:720,eq=brightness=0.1`. Every decoded frame runs through
     * it before presentation. Filters run on SOFTWARE frames: under HwdecPolicy.Auto or Prefer
     * the hardware route stands down with a warning, and under Require the video track is
     * refused, because both demands cannot hold at once. A filter that makes other times, such as
     * `fps=30`, works too: the pictures are shown at the times it gives them. The chain cannot change
     * while the item plays.
     *
     * `kiteplayer-ffmpeg` has `MediaItem.withVideoFilter`, which takes a typed chain and needs no
     * opt-in.
     */
    @property:KitePlayerLowLevelApi
    public val videoFilter: String? = null,
    /**
     * Where to start. Null means the beginning, or the container's own start time. With a [clip]
     * it counts from the clip's start, as every position of a clipped item does, and null means
     * the clip's start.
     *
     * Honoured in two halves: the source is moved to the keyframe at or before this position
     * BEFORE the first frame is decoded, so nothing from the beginning of the media is ever
     * shown or heard, and the exact landing then rides an ordinary precise seek. Needs a
     * seekable source; a position that cannot be honoured (unseekable media, or past the end)
     * starts at the beginning and warns `StartPositionIgnored`, typed.
     */
    public val startPosition: Duration? = null,
    /**
     * Read the bytes through your own code instead of through FFmpeg's protocols.
     *
     * A FACTORY, not a reader. The engine calls it once per open and closes what it gets when that
     * session ends, so every call must return a FRESH reader. One media item is opened more than
     * once by perfectly ordinary playback: a track switch reopens the container, so does a hardware
     * decoder recovery, so does a loop, and so does a queue coming back round. Holding one live
     * reader here meant the second open was handed the one the first session had already closed,
     * and the media simply stopped.
     *
     * Wired through the custom AVIO bridge: when set, [uri] is a label only and
     * every byte the demuxer touches comes from the reader this makes. This is how an application
     * plays through its own HTTP client with its own TLS and auth, from an encrypted store, a
     * torrent, a cache, or bytes it already holds.
     */
    public val io: MediaIoFactory? = null,
    /**
     * The demuxer to open the item with, by FFmpeg name, for example "mpegts" or "s16le". Almost
     * never needed: probing is reliable.
     *
     * The FFmpeg backend forces this demuxer, as the command line's `-f` does, so the open does
     * not probe. That opens input with nothing to probe, such as raw PCM, whose parameters go in
     * [openOptions] (`sample_rate`, `ch_layout`). Bytes that are not that format fail the open, and
     * a name the build does not carry fails it too.
     */
    public val formatHint: String? = null,
    /**
     * Demuxer options applied between allocation and open, the only moment `probesize`, `fflags`,
     * format forcing and protocol options can act. Passed straight to the source's pre-open funnel;
     * a key the demuxer does not consume is reported rather than silently dropped.
     *
     * These belong to the ITEM and not to the backend because the useful ones differ per file. The
     * motivating case is Android: a picked `content://` file reaches FFmpeg as the `fd:` protocol
     * with `"fd"` set to a descriptor number, and that number is different for every file.
     *
     * On Android, Apple platforms and Linux, the FFmpeg backend reads such a descriptor by position
     * when it holds a regular file, so no open moves the file offset of the caller. You still own
     * the descriptor and close it. A pipe is read as a stream.
     *
     * A key that a typed field also sets, such as `headers` next to [headers], refuses the open
     * with [PlaybackError.ConfigurationInvalid] naming both. Neither side wins quietly.
     */
    @property:KitePlayerLowLevelApi
    public val openOptions: Map<String, String> = emptyMap(),
    /**
     * Typed settings for opening the container: how far to probe, what to do with damaged packets,
     * low latency, and bytes to skip at the start. The default changes nothing. See [DemuxPolicy].
     */
    public val demux: DemuxPolicy = DemuxPolicy(),
    /**
     * The title the lock screen, the notification and the car show for this item. Null falls back
     * to the file's own title tag, then to [label]. Nothing else reads it.
     */
    public val title: String? = null,
    /** The line under [title] on those screens. Null falls back to the file's artist tag. */
    public val artist: String? = null,
    /** The album line, where a screen shows one. Null falls back to the file's album tag. */
    public val album: String? = null,
    /**
     * An audio filter chain attached at open: a raw FFmpeg chain like `volume=0.5` or
     * `loudnorm`. Every decoded audio buffer runs through it before the engine's own stages, so
     * it works on untagged files, keeps pitch and speed apart, and can change the level or the
     * key. Keep the chain's timing consistent with the audio it takes in; the buffers it gives
     * back carry the timestamps FFmpeg puts on them. The async codec modules of the web
     * run no filters, so an item with one that they read fails to open with
     * [PlaybackError.ConfigurationInvalid] rather than playing without it.
     *
     * `kiteplayer-ffmpeg` has `MediaItem.withAudioFilter`, which takes a typed chain and needs no
     * opt-in.
     */
    @property:KitePlayerLowLevelApi
    public val audioFilter: String? = null,
    /**
     * What the item's sound is, for the platform's sound processing: see [AudioContent]. The
     * default declares a film when the item shows a picture, cover art aside, and music when it
     * shows none. Name [AudioContent.Speech] for a podcast or an audiobook.
     */
    public val audioContent: AudioContent = AudioContent.Automatic,
    /**
     * The part of the file this item is, or null for the whole file: a track of an album ripped
     * to one file, a chapter played on its own, or any clip of a longer file (#456). The item is
     * then an item of the clip's length, and every position and length the player reports for it
     * counts from the clip's start. See [MediaClip].
     */
    public val clip: MediaClip? = null,
    /**
     * Marks the file as still being written, as a recording in progress, a download that plays
     * while it arrives or a TV recorder's file is (#430), or null, the default, for a file that is
     * complete. See [FileGrowth].
     */
    public val growth: FileGrowth? = null,
    /**
     * A WebVTT or BIF thumbnail file whose pictures a seek bar shows for this item, or null (#433). A
     * stream that carries thumbnails of its own needs none: [KitePlayer.thumbnailAt] answers from
     * this file when it is set, and from the stream otherwise. See [ThumbnailSource].
     */
    public val thumbnails: ThumbnailSource? = null,
    /**
     * True when this item's sound runs into the next one's, as the tracks of an album can, so the
     * queue joins the two gapless whatever [QueueConfig.crossfade] says (#434). False, the default,
     * lets a crossfade overlap them.
     */
    public val runsIntoNext: Boolean = false,
    /**
     * Audio files or streams that play beside the media, such as a dub or a commentary (#392).
     * Each audio track of each one is listed in [Tracks] beside the media's own, and
     * [KitePlayer.selectTrack] plays one in step with the picture. See [AudioSource]. The list is
     * read at the open; [KitePlayer.addExternalAudio] adds one while the item plays.
     */
    public val externalAudio: List<AudioSource> = emptyList(),
    /**
     * Files that may hold the segments an ordered edition of the media links to (#501), such as the
     * opening and the ending a season of episodes shares. The player reads each one's segment UID
     * and plays the ranges the edition names from the file that holds them. A local file is also
     * looked for beside the media, so an application needs this only for media whose folder the
     * player cannot list: an address, a content URI, or a file read through [io]. See [LinkedFile].
     */
    public val linkedFiles: List<LinkedFile> = emptyList(),
    /**
     * Media that plays in the middle of this item, before it or after it, such as advertisements
     * (#1296). The item, its duration and its tags stay those of the item meanwhile. See
     * [Interstitial].
     */
    public val interstitials: List<Interstitial> = emptyList(),
    /**
     * Whether [KitePlayer.thumbnailAt] makes a picture from the video itself when neither the media
     * nor [thumbnails] has one (#1274). It opens the media a second time and decodes one keyframe
     * for each picture. Null, the default, does so for a file on this device only, where that costs
     * no download. True does it for an address too, and false never.
     */
    public val thumbnailsFromVideo: Boolean? = null,
    /**
     * The ReplayGain of this item in decibels, for a file that carries none (#1267), such as what
     * `AudioAnalysis.measureLoudness` found. It counts while ReplayGain is on, in place of
     * [AudioSettings.replayGainFallbackDb], and a gain in the file goes before it. As with every
     * gain whose peak is not known, it can turn the sound down and not up past the file's own level.
     */
    public val replayGainDb: Float? = null,
    /**
     * What the app knows about the protection of this item, such as the keys of a file under Common
     * Encryption, or null, the default, for an item that needs none. See [DrmConfig].
     */
    public val drm: DrmConfig? = null,
    /**
     * The app's own name for this item, such as its key in a database, or null for none (#1559). The
     * player never changes it, and uses it only when [CmcdConfig.itemIdIsContentId] says so. It comes back in [PlayerSnapshot.media], in
     * [PlayerSnapshot.queue] and in [PlayerEvent.Opened], and a [PlayerMemento] keeps it. The media
     * session gives it to Android Auto and to a controller. Two items of a queue may have the same one.
     */
    public val id: String? = null,
    /**
     * Texts of the app's own that travel with the item wherever [id] does, except to the media
     * session (#1559). The player never reads them. A [PlayerMemento] writes them in every text form,
     * so keep no password here.
     */
    public val extras: Map<String, String> = emptyMap(),
    /**
     * The picture of this item, for a radio station, a podcast or a stream that carries none (#1681), or
     * null, the default, for the picture in the file. It shows wherever the file's own does: in
     * [KitePlayer.coverArt] and on the lock screen. See [CoverSource]. [KitePlayer.setItemCover] changes
     * it while the item plays.
     */
    public val cover: CoverSource? = null,
    /**
     * Chapters of the app's own for this item (#1682), such as a podcast's list or an intro to skip. They
     * take the place of the file's in [PlayerSnapshot.chapters], and so in every call that reads
     * chapters. [Chapters] reads the common forms of a list. The times count from the start of the item.
     * The player sorts and numbers them itself, and a chapter with no end lasts until the next one.
     * [KitePlayer.setItemChapters] gives a list while the item plays.
     */
    public val chapters: List<Chapter> = emptyList(),
    /**
     * Shows the file's own chapters beside [chapters], in the order of their times. Where both have one
     * that starts at the same time, the app's shows. False, the default, shows only the app's.
     */
    public val keepsFileChapters: Boolean = false,
    /**
     * How long a photo stays on the screen before the queue goes on (#1662), or null, the default, for
     * [PlayerConfig.stillDuration]. [Duration.INFINITE] keeps it until the viewer goes on. It is the
     * length of the item, so the position moves through it, a pause holds it and a seek moves in it. It
     * counts real time, whatever the speed. Only an item that is a single picture reads it: a film and a
     * song with a cover do not.
     */
    public val stillDuration: Duration? = null,
    /**
     * What the viewer may do with this item: no jump past the furthest place seen, no jump at all, or no faster
     * speed (#1810). The default allows everything.
     */
    public val viewerRules: ViewerRules = ViewerRules(),
    /**
     * How loud the whole item is (#1679), which [KitePlayer.setLoudnessTarget] and ReplayGain use for a file without a
     * gain. [KitePlayer.measureLoudness] and [PlayerEvent.LoudnessMeasured] give it, for the app to keep.
     */
    public val loudness: MeasuredLoudness? = null,
    /**
     * Other addresses of the same film, in the order to try them (#1743): a second server, or another format. When [uri]
     * does not open, or its connection breaks and stays broken, the player goes on with the next one, at the same position.
     * [PlaybackWarning.AddressFailed] tells each address that failed, [PlayerSnapshot.mirrorInUse] says which one plays, and
     * the item fails only after the last one.
     *
     * An address with a picture or a sound that no decoder here takes is passed over too, so the list can go by format, with
     * the best one first. The last address plays with what it has.
     */
    public val mirrors: List<MediaMirror> = emptyList(),
    /**
     * Whether this is a live channel or station that a server sends over one endless HTTP connection (#1893), such as a
     * transport stream of a channel list. Servers close such a connection now and then.
     *
     * With true, the end of a connection is never the end of the item. The player connects again, goes on where the
     * channel is now and sends [PlaybackWarning.SourceReconnecting] each time. After a silence of
     * [BufferPolicy.stallTimeout] it connects again too. A channel that stays gone ends with an error. With false, the item
     * ends where its connection ends, even when the server looks like a radio station. Null, the default, goes by the
     * headers of the answer, which only a radio station has.
     *
     * An HLS or DASH address needs none of this, because its playlist says it. A `MediaIo` of your own decides for itself.
     * A `MediaIoResolver` of your own does too, unless it is a `KtorMediaIoResolver`.
     */
    public val isLive: Boolean? = null,
    /**
     * The address of a chapter list beside the item (#1730), such as the JSON chapters file that a podcast feed names, or
     * null for none. [Chapters] says which forms of a list the player reads.
     *
     * The player reads it after the open. Its chapters then take the place of the file's in [PlayerSnapshot.chapters], with
     * [keepsFileChapters] beside them, and [chapters] goes before both. The times count from the start of the episode, so a
     * [clip] cuts the list too. A chapter that the list hides stays out of [PlayerSnapshot.chapters] and still changes
     * [KitePlayer.chapterPicture]. A list that cannot be read costs a [PlaybackWarning.ChaptersUnreadable].
     */
    public val chaptersUri: String? = null,
    /**
     * The files that play one after the other as this item (#1686), such as the two discs of a film or the pieces that a camera
     * cuts a recording into. Empty, the default, for an item of one file. [ofParts] makes such an item from its files.
     *
     * The position, the length, the seeks, the [clip], the chapters, the seek bar pictures and the subtitles run over all of
     * the files, in this order. The files can have another codec, size or container each, and a track goes on in the next file
     * with the track of its language. The tags and the cover are those of the first file.
     *
     * With files here, [uri] only names the item and [io] is not used. [formatHint], [openOptions] and [demux] count for every
     * file, and [headers] for each file on the server of [uri]. [mirrors] are not tried, and such an item cannot be recorded or downloaded.
     *
     * The open reads the start of every file to learn its length. A file that is missing fails the open with an error that
     * names it, and so does one before the last that does not state its length.
     */
    public val parts: List<MediaPart> = emptyList(),
) {
    public companion object {
        /**
         * An item that plays [parts] one after the other (#1686). See [MediaItem.parts]. The item has the address of the first
         * part. One part alone is an ordinary item with that part's clip, title and reader.
         *
         * @throws IllegalArgumentException when [parts] is empty.
         */
        @kotlin.jvm.JvmStatic
        @kotlin.jvm.JvmOverloads
        @Throws(IllegalArgumentException::class)
        public fun ofParts(parts: List<MediaPart>, title: String? = null): MediaItem {
            require(parts.isNotEmpty()) { "an item needs at least one part" }
            val first = parts.first()
            if (parts.size == 1) return MediaItem(first.uri, title = title ?: first.title, clip = first.clip, io = first.io)
            return MediaItem(first.uri, title = title, parts = parts.toList())
        }
    }

    /** The constructor from before [interstitials] and what follows it, kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @OptIn(KitePlayerLowLevelApi::class)
    @Throws(IllegalArgumentException::class)
    public constructor(
        uri: String,
        headers: Map<String, String> = emptyMap(),
        externalSubtitles: List<SubtitleSource> = emptyList(),
        videoFilter: String? = null,
        startPosition: Duration? = null,
        io: MediaIoFactory? = null,
        formatHint: String? = null,
        openOptions: Map<String, String> = emptyMap(),
        demux: DemuxPolicy = DemuxPolicy(),
        title: String? = null,
        artist: String? = null,
        album: String? = null,
        audioFilter: String? = null,
        audioContent: AudioContent = AudioContent.Automatic,
        clip: MediaClip? = null,
        growth: FileGrowth? = null,
        thumbnails: ThumbnailSource? = null,
        runsIntoNext: Boolean = false,
        externalAudio: List<AudioSource> = emptyList(),
        linkedFiles: List<LinkedFile> = emptyList(),
    ) : this(
        uri = uri,
        headers = headers,
        externalSubtitles = externalSubtitles,
        videoFilter = videoFilter,
        startPosition = startPosition,
        io = io,
        formatHint = formatHint,
        openOptions = openOptions,
        demux = demux,
        title = title,
        artist = artist,
        album = album,
        audioFilter = audioFilter,
        audioContent = audioContent,
        clip = clip,
        growth = growth,
        thumbnails = thumbnails,
        runsIntoNext = runsIntoNext,
        externalAudio = externalAudio,
        linkedFiles = linkedFiles,
        interstitials = emptyList(),
        thumbnailsFromVideo = null,
        replayGainDb = null,
        drm = null,
        id = null,
        extras = emptyMap(),
        cover = null,
        chapters = emptyList(),
        keepsFileChapters = false,
        stillDuration = null,
        viewerRules = ViewerRules(),
        loudness = null,
        mirrors = emptyList(),
        isLive = null,
        chaptersUri = null,
        parts = emptyList(),
    )

    /**
     * What [PlayerConfig.itemResolver] found for this item, where the app gave none (#1573). It says which
     * values the next answer replaces and a memento leaves out, and it is no part of the item's value.
     */
    internal var found: io.github.yuroyami.kiteplayer.internal.FoundWords? = null

    init {
        refuseSeekBreakingOptions()
    }

    @OptIn(KitePlayerLowLevelApi::class)
    private fun refuseSeekBreakingOptions() {
        require(stillDuration == null || stillDuration > Duration.ZERO) { "stillDuration must be positive, was $stillDuration" }
        require(parts.size != 1) { "parts holds one file: give the item its address and its clip instead" }
        require(replayGainDb == null || replayGainDb.isFinite()) { "replayGainDb must be finite, was $replayGainDb" }
        // MP3 seeking is only correct when the table of contents is used AND fast seek is unset.
        // Either key on its own gives seeking that lands in the wrong place, looks like a player
        // bug, and is invisible until somebody compares against another player. The engine owns
        // that strategy, so these two are refused rather than accepted and quietly ignored.
        openOptions["fflags"]?.let { flags ->
            require(flags.split(',', '+').none { it.trim() == "fastseek" }) {
                "openOptions fflags=$flags: fastseek breaks exact seeking and is never applied"
            }
        }
        require("usetoc" !in openOptions) {
            "openOptions usetoc: the engine owns MP3 seek strategy and this key is never applied"
        }
    }

    /**
     * A short label for logs and for a UI that has nothing better to show: the file name alone.
     * The query and the fragment are dropped, because that is where a signed URL keeps its
     * signature, and the lock screen shows this label when the item has no title.
     */
    public val label: String get() = redactUri(uri)

    /**
     * The item without its secrets: the URI cut to [label], and header and option names without
     * their values. An `Authorization` header or a signed URL in a printed item is a leaked
     * credential, and items get printed into logs.
     */
    @OptIn(KitePlayerLowLevelApi::class)
    override fun toString(): String = buildString {
        append("MediaItem(").append(label)
        if (headers.isNotEmpty()) append(", headers=").append(headers.keys)
        if (externalSubtitles.isNotEmpty()) append(", externalSubtitles=").append(externalSubtitles.size)
        if (externalAudio.isNotEmpty()) append(", externalAudio=").append(externalAudio.size)
        if (videoFilter != null) append(", videoFilter=").append(videoFilter)
        if (audioFilter != null) append(", audioFilter=").append(audioFilter)
        if (clip != null) append(", clip=").append(clip)
        if (startPosition != null) append(", startPosition=").append(startPosition)
        if (io != null) append(", io")
        if (formatHint != null) append(", formatHint=").append(formatHint)
        if (openOptions.isNotEmpty()) append(", openOptions=").append(openOptions.keys)
        if (demux != DemuxPolicy()) append(", demux=").append(demux)
        if (title != null) append(", title=").append(title)
        if (artist != null) append(", artist=").append(artist)
        if (album != null) append(", album=").append(album)
        if (runsIntoNext) append(", runsIntoNext")
        if (interstitials.isNotEmpty()) append(", interstitials=").append(interstitials.size)
        if (thumbnailsFromVideo != null) append(", thumbnailsFromVideo=").append(thumbnailsFromVideo)
        if (replayGainDb != null) append(", replayGainDb=").append(replayGainDb)
        if (drm != null) append(", drm")
        if (id != null) append(", id=").append(id)
        if (extras.isNotEmpty()) append(", extras=").append(extras.keys)
        if (cover != null) append(", cover=").append(redactUri(cover.uri))
        if (chapters.isNotEmpty()) append(", chapters=").append(chapters.size)
        if (keepsFileChapters) append(", keepsFileChapters")
        if (stillDuration != null) append(", stillDuration=").append(stillDuration)
        if (viewerRules != ViewerRules()) append(", viewerRules=").append(viewerRules)
        if (loudness != null) append(", loudness=").append(loudness)
        if (mirrors.isNotEmpty()) append(", mirrors=").append(mirrors.size)
        if (isLive != null) append(", isLive=").append(isLive)
        if (chaptersUri != null) append(", chaptersUri=").append(redactUri(chaptersUri))
        if (parts.isNotEmpty()) append(", parts=").append(parts.size)
        append(")")
    }

    /** [startPosition] in milliseconds, or null when there is none. For Java, which cannot read a [Duration] (#1241). */
    public val startPositionMillis: Long? get() = startPosition?.inWholeMilliseconds

    /** [stillDuration] in milliseconds, or null. [Long.MAX_VALUE] stands for no end. For Java, which cannot read a [Duration]. */
    public val stillDurationMillis: Long? get() = stillDuration?.inWholeMilliseconds

    @OptIn(KitePlayerLowLevelApi::class)
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaItem) return false
        return uri == other.uri &&
            headers == other.headers &&
            externalSubtitles == other.externalSubtitles &&
            videoFilter == other.videoFilter &&
            startPosition == other.startPosition &&
            io == other.io &&
            formatHint == other.formatHint &&
            openOptions == other.openOptions &&
            demux == other.demux &&
            title == other.title &&
            artist == other.artist &&
            album == other.album &&
            audioFilter == other.audioFilter &&
            audioContent == other.audioContent &&
            clip == other.clip &&
            growth == other.growth &&
            thumbnails == other.thumbnails &&
            runsIntoNext == other.runsIntoNext &&
            externalAudio == other.externalAudio &&
            linkedFiles == other.linkedFiles &&
            interstitials == other.interstitials &&
            thumbnailsFromVideo == other.thumbnailsFromVideo &&
            replayGainDb == other.replayGainDb &&
            drm == other.drm &&
            id == other.id &&
            extras == other.extras &&
            cover == other.cover &&
            chapters == other.chapters &&
            keepsFileChapters == other.keepsFileChapters &&
            stillDuration == other.stillDuration &&
            viewerRules == other.viewerRules &&
            loudness == other.loudness &&
            mirrors == other.mirrors &&
            isLive == other.isLive &&
            chaptersUri == other.chaptersUri &&
            parts == other.parts
    }

    @OptIn(KitePlayerLowLevelApi::class)
    override fun hashCode(): Int {
        var result = uri.hashCode()
        result = 31 * result + headers.hashCode()
        result = 31 * result + externalSubtitles.hashCode()
        result = 31 * result + videoFilter.hashCode()
        result = 31 * result + startPosition.hashCode()
        result = 31 * result + io.hashCode()
        result = 31 * result + formatHint.hashCode()
        result = 31 * result + openOptions.hashCode()
        result = 31 * result + demux.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + artist.hashCode()
        result = 31 * result + album.hashCode()
        result = 31 * result + audioFilter.hashCode()
        result = 31 * result + audioContent.hashCode()
        result = 31 * result + clip.hashCode()
        result = 31 * result + growth.hashCode()
        result = 31 * result + thumbnails.hashCode()
        result = 31 * result + runsIntoNext.hashCode()
        result = 31 * result + externalAudio.hashCode()
        result = 31 * result + linkedFiles.hashCode()
        result = 31 * result + interstitials.hashCode()
        result = 31 * result + thumbnailsFromVideo.hashCode()
        result = 31 * result + replayGainDb.hashCode()
        result = 31 * result + drm.hashCode()
        result = 31 * result + id.hashCode()
        result = 31 * result + extras.hashCode()
        result = 31 * result + cover.hashCode()
        result = 31 * result + chapters.hashCode()
        result = 31 * result + keepsFileChapters.hashCode()
        result = 31 * result + stillDuration.hashCode()
        result = 31 * result + viewerRules.hashCode()
        result = 31 * result + loudness.hashCode()
        result = 31 * result + mirrors.hashCode()
        result = 31 * result + isLive.hashCode()
        result = 31 * result + chaptersUri.hashCode()
        result = 31 * result + parts.hashCode()
        return result
    }

    /** Returns a copy of this value with the given properties replaced. */
    @OptIn(KitePlayerLowLevelApi::class)
    @Throws(IllegalArgumentException::class)
    public fun copy(
        uri: String = this.uri,
        headers: Map<String, String> = this.headers,
        externalSubtitles: List<SubtitleSource> = this.externalSubtitles,
        videoFilter: String? = this.videoFilter,
        startPosition: Duration? = this.startPosition,
        io: MediaIoFactory? = this.io,
        formatHint: String? = this.formatHint,
        openOptions: Map<String, String> = this.openOptions,
        demux: DemuxPolicy = this.demux,
        title: String? = this.title,
        artist: String? = this.artist,
        album: String? = this.album,
        audioFilter: String? = this.audioFilter,
        audioContent: AudioContent = this.audioContent,
        clip: MediaClip? = this.clip,
        growth: FileGrowth? = this.growth,
        thumbnails: ThumbnailSource? = this.thumbnails,
        runsIntoNext: Boolean = this.runsIntoNext,
        externalAudio: List<AudioSource> = this.externalAudio,
        linkedFiles: List<LinkedFile> = this.linkedFiles,
        interstitials: List<Interstitial> = this.interstitials,
        thumbnailsFromVideo: Boolean? = this.thumbnailsFromVideo,
        replayGainDb: Float? = this.replayGainDb,
        drm: DrmConfig? = this.drm,
        id: String? = this.id,
        extras: Map<String, String> = this.extras,
        cover: CoverSource? = this.cover,
        chapters: List<Chapter> = this.chapters,
        keepsFileChapters: Boolean = this.keepsFileChapters,
        stillDuration: Duration? = this.stillDuration,
        viewerRules: ViewerRules = this.viewerRules,
        loudness: MeasuredLoudness? = this.loudness,
        mirrors: List<MediaMirror> = this.mirrors,
        isLive: Boolean? = this.isLive,
        chaptersUri: String? = this.chaptersUri,
        parts: List<MediaPart> = this.parts,
    ): MediaItem = MediaItem(
        uri = uri,
        headers = headers,
        externalSubtitles = externalSubtitles,
        videoFilter = videoFilter,
        startPosition = startPosition,
        io = io,
        formatHint = formatHint,
        openOptions = openOptions,
        demux = demux,
        title = title,
        artist = artist,
        album = album,
        audioFilter = audioFilter,
        audioContent = audioContent,
        clip = clip,
        growth = growth,
        thumbnails = thumbnails,
        runsIntoNext = runsIntoNext,
        externalAudio = externalAudio,
        linkedFiles = linkedFiles,
        interstitials = interstitials,
        thumbnailsFromVideo = thumbnailsFromVideo,
        replayGainDb = replayGainDb,
        drm = drm,
        id = id,
        extras = extras,
        cover = cover,
        chapters = chapters,
        keepsFileChapters = keepsFileChapters,
        stillDuration = stillDuration,
        viewerRules = viewerRules,
        loudness = loudness,
        mirrors = mirrors,
        isLive = isLive,
        chaptersUri = chaptersUri,
        parts = parts,
    ).also { it.found = found }

    /** The copy from before [interstitials] and what follows it, kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @OptIn(KitePlayerLowLevelApi::class)
    @Throws(IllegalArgumentException::class)
    public fun copy(
        uri: String = this.uri,
        headers: Map<String, String> = this.headers,
        externalSubtitles: List<SubtitleSource> = this.externalSubtitles,
        videoFilter: String? = this.videoFilter,
        startPosition: Duration? = this.startPosition,
        io: MediaIoFactory? = this.io,
        formatHint: String? = this.formatHint,
        openOptions: Map<String, String> = this.openOptions,
        demux: DemuxPolicy = this.demux,
        title: String? = this.title,
        artist: String? = this.artist,
        album: String? = this.album,
        audioFilter: String? = this.audioFilter,
        audioContent: AudioContent = this.audioContent,
        clip: MediaClip? = this.clip,
        growth: FileGrowth? = this.growth,
        thumbnails: ThumbnailSource? = this.thumbnails,
        runsIntoNext: Boolean = this.runsIntoNext,
        externalAudio: List<AudioSource> = this.externalAudio,
        linkedFiles: List<LinkedFile> = this.linkedFiles,
    ): MediaItem = MediaItem(
        uri = uri,
        headers = headers,
        externalSubtitles = externalSubtitles,
        videoFilter = videoFilter,
        startPosition = startPosition,
        io = io,
        formatHint = formatHint,
        openOptions = openOptions,
        demux = demux,
        title = title,
        artist = artist,
        album = album,
        audioFilter = audioFilter,
        audioContent = audioContent,
        clip = clip,
        growth = growth,
        thumbnails = thumbnails,
        runsIntoNext = runsIntoNext,
        externalAudio = externalAudio,
        linkedFiles = linkedFiles,
        interstitials = interstitials,
        thumbnailsFromVideo = thumbnailsFromVideo,
        replayGainDb = replayGainDb,
        drm = drm,
        id = id,
        extras = extras,
        cover = cover,
        chapters = chapters,
        keepsFileChapters = keepsFileChapters,
        stillDuration = stillDuration,
        viewerRules = viewerRules,
        loudness = loudness,
        mirrors = mirrors,
        isLive = isLive,
        chaptersUri = chaptersUri,
        parts = parts,
    ).also { it.found = found }
}

/**
 * The part of a file a [MediaItem] plays, from [start] to [end] (#456). Both are positions of the
 * whole file, as the item would report them with no clip.
 *
 * A clipped item is an item of the clip's length. Every position and length the player reports for
 * it counts from [start]: [KitePlayer.position], [KitePlayer.progress], [PlayerSnapshot.duration],
 * [PlayerSnapshot.chapters], [PlayerSnapshot.abLoopA] and [PlayerSnapshot.abLoopB], the markers,
 * [SleepTimer.At], [PlayerEvent.SeekCompleted], [PlayerMemento.position] and [MediaItem.startPosition],
 * and every position the caller hands in is read the same way. A seek stays inside the clip. The
 * item ends at [end] as an item ends at the end of its file, and the queue moves on. Nothing from
 * before [start] or from [end] on is heard or shown, and a subtitle on screen at [end] leaves there.
 * A clip whose [end] lies past the end of the media ends where the media does, and one that starts
 * at or past the stated end of the media fails the open with [PlaybackError.ConfigurationInvalid].
 *
 * The subtitle and sound files beside an item count from the start of the media, not of the clip, also for an item of
 * several files, so one subtitle file for the whole film fits every clip of it.
 *
 * The timestamps of the media itself stay the file's: every [Pts], such as the audio clock, a
 * presented or captured frame, the audio tap and a scan, and the times of a subtitle cue. Add
 * [start] to a position to get the timestamp that plays there, and take it away to go back.
 *
 * Two items in a queue that are the same file, every field equal but the clip, the start position
 * and what the item is called, where the second clip starts exactly where the first one ends, play as one
 * stream: the player reads on through the boundary without opening the file again, so an album in
 * one file plays its tracks with no gap and no seam, even in a lossy format. See
 * `docs/gapless-queue.md`.
 *
 * @throws IllegalArgumentException when [start] is negative or not finite, or when [end] is not
 *         finite or not after [start].
 */
public data class MediaClip @Throws(IllegalArgumentException::class) constructor(
    /** Where the item starts in the file. */
    val start: Duration = Duration.ZERO,
    /** Where the item ends in the file, or null when it runs to the end of the file. */
    val end: Duration? = null,
) {
    init {
        require(start.isFinite() && start >= Duration.ZERO) { "a clip must start at a finite position from zero, was $start" }
        require(end == null || (end.isFinite() && end > start)) { "a clip must end after it starts, was $start to $end" }
    }

    /** [start] in milliseconds. For Java, which cannot read a [Duration] (#394). */
    public val startMillis: Long get() = start.inWholeMilliseconds

    /** [end] in milliseconds, or null when the clip runs to the end of the file. For Java (#394). */
    public val endMillis: Long? get() = end?.inWholeMilliseconds

    /** How long the clip is, or null when it runs to the end of the file, whose length decides. */
    public val length: Duration? get() = end?.minus(start)

    /** [length] in milliseconds, or null when there is none. For Java (#1241). */
    public val lengthMillis: Long? get() = length?.inWholeMilliseconds

    public companion object {
        /**
         * A clip from [startMillis] to [endMillis], or to the end of the file when [endMillis] is
         * null. For Java, which cannot make a [Duration] (#394).
         */
        @kotlin.jvm.JvmStatic
        @kotlin.jvm.JvmOverloads
        public fun ofMillis(startMillis: Long, endMillis: Long? = null): MediaClip =
            MediaClip(startMillis.milliseconds, endMillis?.milliseconds)
    }
}

/**
 * How a [MediaItem] whose file is still being written is played (#430).
 *
 * The item plays to the file's current end and on as it grows. At what looks like the end, the
 * player waits for more and reads again, and the item ends once the file has not grown for
 * [endsAfter]. Its length follows the file: [PlayerSnapshot.duration] is an estimate that grows
 * with it, as [PlayerSnapshot.durationIsEstimate] says, and a seek reaches any part already
 * written, not only the part that existed at the open. While playback waits at the end it buffers,
 * as it does for a slow network.
 *
 * The file is read through Kotlin rather than by FFmpeg's own file reader, which reports the end at
 * the first read that finds no more bytes. The item's [MediaItem.io] does that reading when it has
 * one, and the readers of `http`, SMB and NFS addresses ask the server again. A local path with none needs a provider that serves local files, which `kiteplayer-io`
 * installs on the JVM, Android, Apple and Linux; without one, the item plays as a complete file
 * and the player says so with [PlaybackWarning.GrowthUnavailable].
 *
 * mpv's `appending://` protocol plays such files the same way, and waits about two seconds, the
 * default here, before it calls the end.
 *
 * @throws IllegalArgumentException when [endsAfter] is not positive and finite.
 */
public class FileGrowth @Throws(IllegalArgumentException::class) constructor(
    /** How long the file must go without growing before the item ends. */
    public val endsAfter: Duration = 2.seconds,
) {
    init {
        require(endsAfter.isFinite() && endsAfter > Duration.ZERO) { "a growing file must end after a positive wait, was $endsAfter" }
    }

    /** [endsAfter] in milliseconds. For Java, which cannot read a [Duration]. */
    public val endsAfterMillis: Long get() = endsAfter.inWholeMilliseconds

    public companion object {
        /** Growth that ends after [endsAfterMillis] without new bytes. For Java, which cannot make a [Duration]. */
        @kotlin.jvm.JvmStatic
        public fun ofMillis(endsAfterMillis: Long): FileGrowth = FileGrowth(endsAfterMillis.milliseconds)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FileGrowth) return false
        return endsAfter == other.endsAfter
    }

    override fun hashCode(): Int = endsAfter.hashCode()

    override fun toString(): String =
        "FileGrowth(endsAfter=$endsAfter)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        endsAfter: Duration = this.endsAfter,
    ): FileGrowth = FileGrowth(
        endsAfter = endsAfter,
    )
}

/**
 * Makes a fresh [MediaIo] for one playback session.
 *
 * Called once per open, and opens happen more than once: a track switch, a loop, a recovery and a
 * queue wrap all reopen. Handing back the same reader every time means the second open is given
 * the one the first session already closed, and the media simply stops.
 *
 * A named interface rather than a bare lambda so a door can return one and this contract has
 * somewhere to be written down. Kotlin converts a lambda at the call site, so `io = { reader }`
 * keeps compiling exactly as it did.
 */
public fun interface MediaIoFactory {
    public suspend fun open(): MediaIo
}

/**
 * Reads media bytes from anywhere Kotlin can reach.
 *
 * This is how an application plays from its own HTTP client with its own authentication, from an
 * Android `content://` URI, from KiteTorrent, from an encrypted store, or from a byte array it
 * already holds.
 *
 * Threading: [read] and [seek] of one reader are called one at a time, never concurrently, so a
 * reader needs no lock for its own position. They may suspend. [openRelated] can be called while
 * another call to it, or a read of another reader, still runs, and on another thread: the backend
 * reads ahead, and the pictures of the seek bar are read on a lane of their own (#1365).
 *
 * Implemented by the FFmpeg backend since the custom AVIO bridge, and accepted at both
 * [MediaItem.io] and [SubtitleSource.io]. The demux worker waits on [read]. When no byte arrives
 * for `BufferPolicy.stallTimeout`, the engine interrupts the source and the session ends with
 * [PlaybackError.SourceStalled]. A backend interrupts a read by cancelling its coroutine, so
 * [read] and [seek] must suspend in a way that cancellation can end. A read that blocks its
 * thread instead cannot be stopped. The player goes on without it: it leaves the blocked thread
 * behind, warns [PlaybackWarning.ResourcesNotReleased], and closes the reader once the read returns.
 */
public interface MediaIo : AutoCloseable {
    public companion object {}

    /** Total size in bytes, or null when unknown, for example a live stream. */
    public val size: Long?

    /**
     * Releases whatever this reader holds. Called exactly once by the engine per reader it made,
     * and it must tolerate being called twice: an open that fails part way is unwound from both
     * sides, and a reader that throws on a second close turns a handled failure into a new one.
     */
    override fun close()

    /** False disables seeking in the player for this item. */
    public val seekable: Boolean

    /**
     * Reads at most [length] bytes into [into] starting at [offset].
     *
     * @return the number of bytes read, 0 if none are available yet but more may come, or -1 at
     *         the end of the stream. Returning 0 forever stalls playback, so a source with nothing
     *         more to give must return -1. On the web a reader must not answer 0: nothing there can
     *         wait for more on the reading thread, so a read that answers 0 a few times running
     *         fails the open with an error that says so (#899).
     */
    public suspend fun read(into: ByteArray, offset: Int, length: Int): Int

    /** Moves the read cursor. Only called when [seekable] is true. */
    public suspend fun seek(position: Long)

    /**
     * Where this reader reports a problem that it recovered from, such as a dropped connection
     * that it opened again. The engine installs its warning reporter here before the first read,
     * and the warnings reach [KitePlayer.events]. The sink may be called from any thread and must
     * stay cheap. The default ignores it, for a reader with nothing to report.
     */
    public fun setWarningSink(sink: (PlaybackWarning) -> Unit) {}

    /**
     * The address these bytes came from, after any redirect, or null when the reader has none.
     * The backend resolves the relative addresses inside the media against it, such as the
     * segments of an HLS playlist. A reader that sets it should implement [openRelated] too. While
     * it is null, the item's own address stands in for it (#1211).
     */
    public val location: String? get() = null

    /**
     * The media type the bytes arrived with, such as the `Content-Type` of an HTTP response, or
     * null when the reader does not know it. The backend uses it to recognise an HLS playlist
     * whose address does not end in `.m3u8`.
     */
    public val contentType: String? get() = null

    /**
     * True when the bytes are a whole file that arrives once, from its start to its end, as from a web server that
     * cannot send a part of a file, or from a pipe (#1800). Your reader answers false for [seekable] then. The player keeps the bytes of
     * such a file in memory up to [IoCachePolicy.wholeFileBytes], so the viewer can seek in it. Leave it false, the
     * default, for a live stream or a radio station, which has no end to wait for.
     */
    public val isForwardOnlyFile: Boolean get() = false

    /**
     * A new reader for [uri], an absolute address that this reader's media names, or null to
     * refuse it. An HLS playlist names its variant playlists, segments and keys this way, and the
     * backend opens each one through here. The addresses come from the media, which is untrusted
     * input, so open only the schemes and hosts you expect. The caller closes the reader. The
     * default refuses every address.
     *
     * The FFmpeg backend reads every address of an HLS stream through here and never by itself, so
     * an HLS item needs a reader that overrides this. With one that refuses, the open fails with
     * [PlaybackError.SourceUnavailable] (#1211).
     */
    public suspend fun openRelated(uri: String): MediaIo? = null

    /**
     * A new reader for the bytes of [uri] from [offset] on, [length] of them when the caller
     * knows how many it reads, already positioned at [offset] (#619). Null as [openRelated] is.
     *
     * A segment named by a byte range needs only that range, and a reader that sends its range
     * with its first request saves the probe [openRelated] then [seek] would cost, one request per
     * segment and on HTTP/1.1 a new connection. The default opens with [openRelated] and seeks, so
     * a reader that cannot do better answers the same bytes. Every reader that wraps another,
     * an application's own included, forwards this as it forwards [openRelated]. Otherwise the
     * wrapped reader's ranged opening is lost. The reader may hand back more than [length] bytes;
     * the caller stops reading where it means to.
     */
    public suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? {
        val opened = openRelated(uri) ?: return null
        if (offset != 0L) {
            try {
                opened.seek(offset)
            } catch (failure: Throwable) {
                opened.close()
                throw failure
            }
        }
        return opened
    }

    /**
     * How fast the network delivers this reader's bytes, in bits per second, or null when the
     * reader does not measure it or has not measured enough yet. The default answers null.
     *
     * Count the bytes of the readers that [openRelated] made too, and count only the time that a
     * download waits for the network. The time it waits for the player to read is not the
     * network's. The player steps an HLS stream up to a higher variant only on this figure, so
     * an HLS stream on a reader that answers null never steps up by itself.
     *
     * The player calls this from its own thread, unlike the other members, so it must be safe to
     * call while a read runs.
     */
    public fun networkBitsPerSecond(): Long? = null

    /**
     * How good the link of a live stream is, or null when this reader does not count it (#1372). The
     * default answers null. The player puts the answer in [PlaybackStats.transport]. It calls this
     * from its own thread, so it must be safe to call while a read runs, and it must not wait.
     */
    public fun transportStats(): TransportStats? = null

    /**
     * Tells the reader that the file is still being written, as [MediaItem.growth] says (#1482). The
     * player calls it once, before the first read. A reader that keeps the size of the open must then
     * look at the file again when a read reaches the end, and answer what was added since. [size]
     * follows. A reader that cannot do that sends [PlaybackWarning.GrowthUnavailable] to the sink of
     * [setWarningSink]. The default does nothing, for a reader that asks the file at every read.
     */
    public fun followGrowth() {}

    /**
     * The tags the bytes of the last [read] brought, or null, the default, when it brought none
     * (#423): above all the song an internet radio station names in a title block between its audio
     * bytes. The backend asks after every read that returned bytes, on the thread that read, and
     * the tags belong at the first byte of that read, so a reader that stops each read where its
     * next tags belong places them exactly.
     *
     * Report each change once. A station's fields keep the names FFmpeg's own `http` gives them,
     * `StreamTitle` and `StreamUrl`. Finding the titles is the reader's work: it sends
     * `Icy-MetaData: 1`, reads the block interval from `icy-metaint`, and takes every block out of
     * the bytes before [read] hands them over, so the demuxer never sees one.
     */
    public fun takeTags(): Map<String, String>? = null

    /**
     * A server's refusal of an address this reader, or one it opened, had been reading, once, or
     * null, the default (#453). A signed address that expired gets one: the server answers 401 or
     * 403 to the next segment, the next playlist reload or the next range of the file, after the
     * item had opened. The engine asks on its own passes and opens the item again through its
     * resolver or its `io` factory, which hand out a fresh address, at the position it reached.
     *
     * Report a refusal of the item's first open as a failure of that open instead, as always.
     */
    public fun takeRefusal(): SourceRefusal? = null

    /**
     * The stream runs this reader cuts its stream into, or null, the default, for a reader that
     * serves its stream whole (#706). A reader that wraps another forwards it, as it forwards
     * [openRelated].
     */
    @HiddenFromObjC
    @get:JvmSynthetic
    @KitePlayerInternalApi
    public val streamRuns: MediaIoRuns? get() = null
}

/**
 * What a reader that cuts its own stream into stream runs offers the backend (#706). See
 * [io.github.yuroyami.kiteplayer.spi.SourceRun].
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public interface MediaIoRuns {
    /**
     * Serves run [key] only, from its first segment to its end. The backend calls it at most once,
     * before the first read. False when the stream does not list [key]: the reader then serves its
     * default run, as it does when never asked. That is the first run of a finished stream, and
     * the one at the live edge of a live one.
     */
    public suspend fun startAt(key: String): Boolean

    /** The runs as they stand, or null while the stream lists one. A snapshot: no I/O and no lock, from any thread. */
    public fun runs(): io.github.yuroyami.kiteplayer.spi.SourceRuns?
}

/**
 * A server's answer [status], 401 or 403, to a request for [uri] that an open item's reader made
 * (#453). See [MediaIo.takeRefusal].
 */
public class SourceRefusal(public val uri: String, public val status: Int) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SourceRefusal) return false
        return uri == other.uri &&
            status == other.status
    }

    override fun hashCode(): Int {
        var result = uri.hashCode()
        result = 31 * result + status.hashCode()
        return result
    }

    override fun toString(): String =
        "SourceRefusal(uri=${redactUri(uri)}, status=$status)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        uri: String = this.uri,
        status: Int = this.status,
    ): SourceRefusal = SourceRefusal(
        uri = uri,
        status = status,
    )
}

/**
 * Turns a URI into a [MediaIo] when it knows how, at open time (the Ktor
 * half). Explicitly configured through [PlayerConfig.network] or supplied by an installed
 * optional provider. The engine consults it when a [MediaItem] has no [MediaItem.io] of its own.
 * Returning null from an explicit resolver passes the URI
 * through to the backend untouched, which is what keeps local files on FFmpeg's own fast
 * path.
 *
 * This is how https plays on phones: the engine's FFmpeg profile deliberately vendors no TLS
 * backend (its protocol list is pinned to file, fd, pipe, data, http, tcp, udp, rtp and rtmp, with
 * the rtsp and sdp demuxers over them, and no https), so a resolver such as
 * kiteplayer-network's Ktor one carries the bytes with the OS supplying TLS.
 */
public fun interface MediaIoResolver {
    /** A new [MediaIo] for [uri], or null when this resolver does not handle it. */
    public suspend fun resolve(uri: String): MediaIo?

    /**
     * Resolves [uri] with this item's HTTP request [headers]. Existing resolvers keep their
     * one-argument behavior unless they override this overload. Returning null deliberately
     * selects backend URI handling when this resolver was explicitly configured.
     */
    public suspend fun resolve(uri: String, headers: Map<String, String>): MediaIo? = resolve(uri)
}

/**
 * An external subtitle file added alongside a media item.
 *
 * The media backend supplies the reader, so the formats are its own. The FFmpeg backend reads
 * SubRip, WebVTT, ASS and SSA, TTML and DFXP, and LRC lyrics with the Kotlin parsers, and hands
 * every other file to FFmpeg's readers: SAMI, MicroDVD, SubViewer and SBV, MPL2, JACOsub, VPlayer,
 * PJS, RealText, Spruce STL, Scenarist SCC, and the image tracks of VobSub and Blu-ray `.sup`
 * files. A backend with no reader skips every entry with a warning. VobSub is two files, so its
 * `.idx` needs the `.sub` of the same name beside it. That one is read as an address of its own: on
 * disk, from the network, or through [NetworkConfig.ioResolver]. An address with no ending, such as a
 * `content:` one, names no second file, and [io] gives one file only (#1269).
 *
 * The files load at open: each becomes a selectable synthetic subtitle track
 * (a negative [io.github.yuroyami.kiteplayer.TrackId], labelled by [title] or the file name)
 * whose cues run through the same engine timing path container cues use. A file that cannot be
 * read or parsed warns typed and is skipped rather than failing the open.
 *
 * Where the bytes come from, in order: [io] when set; then, for an http or https [uri], the
 * network resolver; then [uri] as a local path.
 *
 * The network resolver gets the parent item's [MediaItem.headers] only when [uri] has the same
 * scheme, host and port as the item's own URI, so a subtitle beside a signed URL works. A subtitle
 * on another server gets no item header. To send headers to it, give it its own [io].
 *
 * The text's encoding is decided from the bytes unless [encoding] names it: a byte-order mark, then
 * UTF-8, then [SubtitleConfig.fallbackEncoding] when one is set, and otherwise a guess, which
 * [PlaybackWarning.SubtitleCharsetGuessed] reports. A track whose guess was wrong can be read again in
 * another encoding with [KitePlayer.reloadExternalSubtitle].
 *
 * @throws IllegalArgumentException when [encoding] is not one of [ENCODINGS] or a label for one.
 */
public class SubtitleSource @Throws(IllegalArgumentException::class) constructor(
    public val uri: String,
    /** Shown in a track menu. Defaults to the file name. */
    public val title: String? = null,
    public val language: String? = null,
    /** Selected as soon as it is loaded. */
    public val selectImmediately: Boolean = false,
    /**
     * Read the subtitle bytes through your own code.
     *
     * When null, [uri] is read as a film at that address would be: an address with a scheme through
     * [NetworkConfig.ioResolver] or the automatic resolver, a `file:` address as the path it
     * names, and a bare path as a local file. Subtitle files are small and are read whole, so this reader is asked for
     * everything at once and closed.
     */
    public val io: MediaIoFactory? = null,
    /**
     * The encoding the file is in, which is then used as it is, with no guess (#515). Null decides
     * from the bytes.
     *
     * One of [ENCODINGS], or any label the WHATWG Encoding Standard gives one of them, such as
     * `cp1250`, `latin2` or `sjis`, in any letter case. A file that is not in the encoding it is
     * given still loads, with its bytes read as told, so the viewer sees the result of the choice.
     * The five East Asian encodings are read by the backend's subtitle parser, which the FFmpeg
     * backend supplies; with a backend that has no table for the one named, the file does not load.
     */
    public val encoding: String? = null,
    /**
     * When the lines of this file show (#1762), for one that was made for another version of the film. It goes with
     * the file wherever it shows. [KitePlayer.setSubtitleDelay] and [KitePlayer.setSubtitleStretch] come on top of it.
     */
    public val timing: SubtitleTiming = SubtitleTiming(),
) {
    /** The constructor from before [timing], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public constructor(
        uri: String,
        title: String? = null,
        language: String? = null,
        selectImmediately: Boolean = false,
        io: MediaIoFactory? = null,
        encoding: String? = null,
    ) : this(uri, title, language, selectImmediately, io, encoding, SubtitleTiming())

    init {
        require(encoding == null || SubtitleEncodings.canonical(encoding) != null) {
            "$encoding is not an encoding a subtitle file can be read in; the names are ${ENCODINGS.joinToString()}"
        }
    }

    /**
     * True for a file that [KitePlayer.addExternalSubtitle] put in the item, whose [selectImmediately] is
     * the viewer's choice. One that the app put there keeps the app's. No part of [equals].
     */
    internal var isAdded: Boolean = false
        private set

    /** The lines of the app's own that this entry stands for (#1637), or null for a file. [uri] names them, so it is no part of [equals]. */
    internal var lines: SubtitleLineTrack? = null
        private set

    /** The entry of [track] in its item. */
    @Throws(IllegalArgumentException::class)
    internal constructor(track: SubtitleLineTrack, title: String, language: String?) : this(uri = track.uri, title = title, language = language) {
        lines = track
    }

    /** This file as one that was added while the item plays, and that shows or not. */
    internal fun asAdded(shows: Boolean): SubtitleSource = copy(selectImmediately = shows).also { it.isAdded = true }

    public companion object {
        /**
         * The encodings [encoding] accepts, by the names the WHATWG Encoding Standard gives them, in
         * the order a "Text encoding" menu would list them: Unicode, then the single-byte tables by
         * script, then the East Asian ones. They are also every name
         * [PlaybackWarning.SubtitleCharsetGuessed] can report.
         *
         * `UTF-8`, `UTF-16LE`, `UTF-16BE`; `windows-1252` (Western European), `windows-1250` and
         * `ISO-8859-2` (Central European), `windows-1257` (Baltic), `windows-1254` and `ISO-8859-9`
         * (Turkish), `windows-1258` (Vietnamese), `windows-1251` and `KOI8-R` (Cyrillic),
         * `windows-1253` (Greek), `windows-1255` (Hebrew), `windows-1256` (Arabic), `windows-874`
         * (Thai); `Shift_JIS` and `EUC-JP` (Japanese), `GBK` (Simplified Chinese), `Big5`
         * (Traditional Chinese) and `EUC-KR` (Korean).
         */
        public val ENCODINGS: List<String> = SubtitleEncodings.names
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SubtitleSource) return false
        return uri == other.uri &&
            title == other.title &&
            language == other.language &&
            selectImmediately == other.selectImmediately &&
            io == other.io &&
            encoding == other.encoding &&
            timing == other.timing
    }

    override fun hashCode(): Int {
        var result = uri.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + language.hashCode()
        result = 31 * result + selectImmediately.hashCode()
        result = 31 * result + io.hashCode()
        result = 31 * result + encoding.hashCode()
        result = 31 * result + timing.hashCode()
        return result
    }

    override fun toString(): String =
        "SubtitleSource(uri=${redactUri(uri)}, title=$title, language=$language, " +
            "selectImmediately=$selectImmediately, io=$io, encoding=$encoding, timing=$timing)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        uri: String = this.uri,
        title: String? = this.title,
        language: String? = this.language,
        selectImmediately: Boolean = this.selectImmediately,
        io: MediaIoFactory? = this.io,
        encoding: String? = this.encoding,
        timing: SubtitleTiming = this.timing,
    ): SubtitleSource = SubtitleSource(
        uri = uri,
        title = title,
        language = language,
        selectImmediately = selectImmediately,
        io = io,
        encoding = encoding,
        timing = timing,
    ).also {
        it.isAdded = isAdded
        // Another address is another subtitle.
        if (uri == this.uri) it.lines = lines
    }

    /** The copy from before [timing], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(IllegalArgumentException::class)
    public fun copy(
        uri: String = this.uri,
        title: String? = this.title,
        language: String? = this.language,
        selectImmediately: Boolean = this.selectImmediately,
        io: MediaIoFactory? = this.io,
        encoding: String? = this.encoding,
    ): SubtitleSource = copy(uri, title, language, selectImmediately, io, encoding, timing = this.timing)
}


/**
 * An audio file or stream that plays beside a media item (#392), named in [MediaItem.externalAudio].
 *
 * The player opens it with the item, through the same backend. Each of its audio tracks becomes a
 * track of the item, listed after the media's own, and its pictures and subtitles are left out. A
 * track plays on the item's timeline: its time zero is the item's time zero, and a seek moves both.
 * The player reads only the sound that is heard, so a track of another input starts within a moment
 * of [KitePlayer.selectTrack], with the picture going on, as an HLS audio rendition does.
 *
 * The item's length, tags and chapters stay those of [MediaItem.uri]. An input shorter than the
 * picture ends early and the picture plays on. An input that cannot open is left out with
 * [PlaybackWarning.AudioSourceUnreadable], and the item plays without it.
 *
 * Where the bytes come from, in order: [io] when set; then the network resolver, as for the item;
 * then [uri] through the backend. The resolver gets the item's [MediaItem.headers] only when [uri]
 * has the same scheme, host and port as the item's own URI. To send headers to another server, give
 * the input its own [io]. The item's [MediaItem.openOptions], [MediaItem.formatHint] and
 * [MediaItem.demux] do not apply to it.
 */
public class AudioSource(
    /** Where the audio is: a file path, or an address, as [MediaItem.uri] is. */
    public val uri: String,
    /** Shown in a track menu for each track of this input. Defaults to the track's own title, then the file name. */
    public val title: String? = null,
    /** The language of this input's tracks, in place of what the file says. */
    public val language: String? = null,
    /** Reads the bytes through your own code, as [MediaItem.io] does. A factory: each open asks for a fresh reader. */
    public val io: MediaIoFactory? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioSource) return false
        return uri == other.uri &&
            title == other.title &&
            language == other.language &&
            io == other.io
    }

    override fun hashCode(): Int {
        var result = uri.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + language.hashCode()
        result = 31 * result + io.hashCode()
        return result
    }

    override fun toString(): String =
        "AudioSource(uri=${redactUri(uri)}, title=$title, language=$language, io=$io)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        uri: String = this.uri,
        title: String? = this.title,
        language: String? = this.language,
        io: MediaIoFactory? = this.io,
    ): AudioSource = AudioSource(
        uri = uri,
        title = title,
        language = language,
        io = io,
    )
}

/**
 * A file that may hold a segment an ordered edition of the media links to (#501), such as a
 * season's shared opening. See [MediaItem.linkedFiles].
 *
 * The player opens it once to read its segment UID, and again when a range of it plays. Its bytes
 * come from [io] when set, and otherwise from [uri], through the network resolver for an address as
 * for the item. The resolver gets the item's [MediaItem.headers] only when [uri] has the same scheme,
 * host and port as the item's own URI. To send headers to another server, give the file its own
 * [io]. The item's [MediaItem.openOptions], [MediaItem.formatHint] and [MediaItem.demux] do not
 * apply to it.
 */
public class LinkedFile(
    /** Where the file is: a file path, or an address, as [MediaItem.uri] is. */
    public val uri: String,
    /** Reads the bytes through your own code, as [MediaItem.io] does. A factory: each open asks for a fresh reader. */
    public val io: MediaIoFactory? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LinkedFile) return false
        return uri == other.uri &&
            io == other.io
    }

    override fun hashCode(): Int {
        var result = uri.hashCode()
        result = 31 * result + io.hashCode()
        return result
    }

    override fun toString(): String =
        "LinkedFile(uri=${redactUri(uri)}, io=$io)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        uri: String = this.uri,
        io: MediaIoFactory? = this.io,
    ): LinkedFile = LinkedFile(
        uri = uri,
        io = io,
    )
}

/** How exact a seek needs to be, traded against how long it takes. */
public enum class SeekMode {
    /**
     * Land on a keyframe near the target without decoding forward to it: by default the last one
     * at or before the target, and [KeyframeChoice] picks another. One decode, always fast, and up
     * to a whole group of pictures away from where you asked.
     */
    Keyframe,

    /**
     * Decode forward from the keyframe and land exactly. Costs up to one group of pictures of
     * throwaway decoding, which on a long-GOP 4K file is noticeable.
     */
    Precise,

    /**
     * Shows the keyframe at once and then refines to the exact frame, which is what a seek bar
     * drag wants: the picture responds immediately and settles a moment later.
     *
     * The seek machine lands and PRESENTS the keyframe at
     * or before the target first, then runs an ordinary precise landing on the exact frame. The
     * reported position and [io.github.yuroyami.kiteplayer.PlayerEvent.SeekCompleted] carry the
     * exact landing, never the intermediate keyframe, and a keyframe that already sits on the
     * target skips the second phase. The refine pays its decode-forward from the keyframe a
     * second time; that cost buys the immediate picture, mpv's own trade.
     */
    KeyframeThenRefine,
}

/**
 * Which keyframe a [SeekMode.Keyframe] seek lands on, since it does not decode forward to the
 * exact target.
 *
 * In a file whose keyframes are far apart, such as a screen recording, a long-GOP encode or the
 * recording of a live stream, the choice decides whether a short jump forward goes anywhere: with
 * ten seconds between keyframes, a five second skip forward under [Before] lands where it started or even
 * earlier.
 * Set it with [PlayerConfig.keyframeChoice] or live with [KitePlayer.setKeyframeChoice]. The precise
 * modes are not affected: [SeekMode.KeyframeThenRefine] always shows the keyframe before the target
 * first, because that is where its decode forward starts.
 */
public enum class KeyframeChoice {
    /** The last keyframe at or before the target. Never lands past where you asked; the default. */
    Before,

    /**
     * The first keyframe at or after the target, or the last one before it when none follows,
     * so a seek near the end still lands rather than failing.
     */
    After,

    /**
     * Whichever of the keyframes either side of the target is nearer to it, the one before on a
     * tie or when none follows.
     */
    Closest,

    /**
     * [After] for a seek forward from the current position and [Before] for a seek backward, so a
     * skip button always moves the way it points. mpv applies the same rule to a relative keyframe seek.
     */
    InSeekDirection,
}
