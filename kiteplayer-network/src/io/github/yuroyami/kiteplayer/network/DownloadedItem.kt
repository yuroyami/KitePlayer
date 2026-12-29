@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.AudioSource
import io.github.yuroyami.kiteplayer.CoverSource
import io.github.yuroyami.kiteplayer.LoopMode
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerMemento
import io.github.yuroyami.kiteplayer.ThumbnailSource
import kotlin.time.Duration

/** One download of a store, as [KiteDownloads.downloaded] lists it (#1725). */
public class DownloadedItem(
    /**
     * The item, to give to an offline player as it is. It has the title, the artist, the album, the cover, the chapters, the
     * extras and the files of the item that was downloaded. It never has a login or a header, nor the settings that can hold
     * one, which are [MediaItem.openOptions], [MediaItem.drm] and [MediaItem.mirrors]. A download of an older version has its address alone.
     */
    public val item: MediaItem,
    /** How far the download has come, or null when that cannot be told. */
    public val progress: DownloadProgress?,
    /** How long the playlist or the manifest says it is, or null for a plain file, which only a player reads. */
    public val duration: Duration?,
) {
    /** [duration] in milliseconds. For Java. */
    public val durationMillis: Long? get() = duration?.inWholeMilliseconds

    override fun equals(other: Any?): Boolean =
        this === other || other is DownloadedItem && item == other.item && progress == other.progress && duration == other.duration

    override fun hashCode(): Int = (item.hashCode() * 31 + progress.hashCode()) * 31 + duration.hashCode()

    override fun toString(): String = "DownloadedItem(item=$item, progress=$progress, duration=$duration)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        item: MediaItem = this.item,
        progress: DownloadProgress? = this.progress,
        duration: Duration? = this.duration,
    ): DownloadedItem = DownloadedItem(item, progress, duration)
}

/** [uri] without the login in it. */
internal fun withoutLogin(uri: String): String = basicLogin(uri)?.uri ?: uri

/**
 * This item as a store keeps it: no login, no header and no reader of the app's own. A file that only such a reader gives
 * is left out, because the store cannot give it back. So are the advertisements, which are not downloaded.
 */
internal fun MediaItem.asKept(): MediaItem = MediaItem(
    uri = withoutLogin(uri),
    externalSubtitles = externalSubtitles.filter { it.io == null }.map { it.copy(uri = withoutLogin(it.uri)) },
    startPosition = startPosition,
    formatHint = formatHint,
    demux = demux,
    title = title,
    artist = artist,
    album = album,
    audioContent = audioContent,
    clip = clip,
    runsIntoNext = runsIntoNext,
    externalAudio = externalAudio.filter { it.io == null }.map { AudioSource(withoutLogin(it.uri), it.title, it.language) },
    linkedFiles = linkedFiles.filter { it.io == null }.map { it.copy(uri = withoutLogin(it.uri)) },
    thumbnails = thumbnails?.takeIf { it.io == null }?.let { ThumbnailSource(withoutLogin(it.uri)) },
    thumbnailsFromVideo = thumbnailsFromVideo,
    replayGainDb = replayGainDb,
    id = id,
    extras = extras,
    cover = cover?.takeIf { it.io == null }?.let { CoverSource(withoutLogin(it.uri), preferFile = it.preferFile) },
    chapters = chapters,
    keepsFileChapters = keepsFileChapters,
    chaptersUri = chaptersUri?.let(::withoutLogin),
    viewerRules = viewerRules,
    loudness = loudness,
)

/** Writes and reads one item, with the keys that [PlayerMemento.asProperties] gives an item of its queue. */
internal object KeptItem {
    private const val HEADER = "kite-download-item 1"
    private const val ITEM = "queue.0."

    fun encode(item: MediaItem): ByteArray {
        val kept = memento(item).asProperties().filterKeys { it.startsWith(ITEM) || it == "version" }
        return (listOf(HEADER) + kept.map { (key, value) -> escaped(key) + "\t" + escaped(value) }).joinToString("\n").encodeToByteArray()
    }

    /** The item in [record], or null for one that does not read, as from a later version. */
    fun decode(record: ByteArray): MediaItem? = runCatching {
        val lines = record.decodeToString().split('\n')
        require(lines.first() == HEADER)
        val kept = lines.drop(1).associate { line -> unescaped(line.substringBefore('\t')) to unescaped(line.substringAfter('\t')) }
        val rest = memento(MediaItem("none")).asProperties().filterKeys { !it.startsWith(ITEM) }
        PlayerMemento.fromProperties(rest + kept).queue.single()
    }.getOrNull()

    private fun memento(item: MediaItem) = PlayerMemento(
        queue = listOf(item),
        queueIndex = 0,
        position = Duration.ZERO,
        speed = 1.0,
        preservePitch = true,
        volume = 1f,
        muted = false,
        loop = LoopMode.Off,
        shuffle = false,
        subtitleDelay = Duration.ZERO,
        audioDelay = Duration.ZERO,
        audioLanguage = null,
        subtitleLanguage = null,
        subtitlesOff = false,
    )
}

/** [text] on one line, with no tab in it. */
internal fun escaped(text: String): String = text.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

/** What [escaped] was given. */
internal fun unescaped(text: String): String = buildString {
    var at = 0
    while (at < text.length) {
        val char = text[at++]
        if (char != '\\' || at == text.length) {
            append(char)
        } else {
            append(when (val next = text[at++]) { 't' -> '\t'; 'n' -> '\n'; else -> next })
        }
    }
}
