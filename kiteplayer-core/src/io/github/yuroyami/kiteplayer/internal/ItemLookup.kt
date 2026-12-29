@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.CoverSource
import io.github.yuroyami.kiteplayer.DemuxPolicy
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.MediaItemResolver
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.ThumbnailSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * An item as it opens: what the app's lookup answered for it, and when the address ends (#1573). [rules] are
 * the reading rules of the answer alone, because those of [item] hold the viewer's choices of that moment.
 */
internal class LookedUpItem(val item: MediaItem, val ends: AddressEnd?, val rules: DemuxPolicy = item.demux)

/**
 * When an address ends. Two clocks tell it, because the player's own clock stands still while a phone
 * sleeps, and the clock of the wall can be set back.
 */
internal class AddressEnd(private val atNanos: Long, private val at: Instant) {
    fun isPast(nowNanos: Long): Boolean = nowNanos >= atNanos || Clock.System.now() >= at
}

/** Asks this resolver for `asked`. [nowNanos] reads the player's clock. Every failure is a [PlaybackException]. */
internal suspend fun MediaItemResolver.lookUp(item: MediaItem, nowNanos: () -> Long): LookedUpItem {
    // What an earlier lookup found goes first, because its picture addresses end as the item's does.
    val asked = item.ownWords()
    return answerFor(asked, nowNanos)
}

private suspend fun MediaItemResolver.answerFor(asked: MediaItem, nowNanos: () -> Long): LookedUpItem = try {
    val answer = resolve(asked)
    val life = validFor(answer)?.takeIf { it.isFinite() }?.coerceAtLeast(Duration.ZERO)
    LookedUpItem(answer.openedFor(asked), life?.let { AddressEnd(nowNanos() + it.inWholeNanoseconds, Clock.System.now() + it) }, answer.demux.without(asked.demux))
} catch (failure: Throwable) {
    // A time limit in the app's own code is a cancellation too, and only a real one ends the open.
    if (failure is CancellationException && !currentCoroutineContext().isActive) throw failure
    if (failure is PlaybackException) throw failure
    throw PlaybackException(
        PlaybackError.SourceUnavailable(
            asked.uri, failure, "the item resolver gave no address${failure.message?.let { ": ${redactUrisIn(it)}" }.orEmpty()}",
        ),
    )
}

/**
 * This answer, with what it does not say taken from [asked], the item of the queue. What the engine reads
 * from the queue's own item, its clip and its start, is always that item's.
 */
internal fun MediaItem.openedFor(asked: MediaItem): MediaItem {
    if (this == asked) return asked
    val sent = this
    // A file the viewer added while the item played stays beside the ones the lookup lists.
    val subtitles = if (sent.externalSubtitles.isEmpty()) {
        asked.externalSubtitles
    } else {
        sent.externalSubtitles + asked.externalSubtitles.filter { added -> added.isAdded && sent.externalSubtitles.none { it.uri == added.uri } }
    }
    return asked.copy(
        uri = sent.uri,
        headers = sent.headers,
        io = (sent.io ?: asked.io.takeIf { sent.uri == asked.uri }).takeIf { sent.parts.isEmpty() && asked.parts.isEmpty() },
        parts = sent.parts.ifEmpty { asked.parts },
        openOptions = sent.openOptions,
        formatHint = sent.formatHint,
        externalSubtitles = subtitles,
        externalAudio = sent.externalAudio.ifEmpty { asked.externalAudio },
        linkedFiles = sent.linkedFiles.ifEmpty { asked.linkedFiles },
        demux = sent.demux.openedFor(asked.demux),
        drm = sent.drm ?: asked.drm,
        growth = sent.growth ?: asked.growth,
        videoFilter = sent.videoFilter ?: asked.videoFilter,
        audioFilter = sent.audioFilter ?: asked.audioFilter,
        audioContent = if (sent.audioContent == AudioContent.Automatic) asked.audioContent else sent.audioContent,
        replayGainDb = sent.replayGainDb ?: asked.replayGainDb,
        stillDuration = sent.stillDuration ?: asked.stillDuration,
        title = asked.title ?: sent.title,
        artist = asked.artist ?: sent.artist,
        album = asked.album ?: sent.album,
        cover = asked.cover ?: sent.cover,
        chapters = asked.chapters.ifEmpty { sent.chapters },
        keepsFileChapters = if (asked.chapters.isEmpty()) sent.keepsFileChapters else asked.keepsFileChapters,
        chaptersUri = asked.chaptersUri ?: sent.chaptersUri,
        thumbnails = asked.thumbnails ?: sent.thumbnails,
    )
}

/** These reading rules of an answer, without the choices it only handed back from [asked]. */
private fun DemuxPolicy.without(asked: DemuxPolicy): DemuxPolicy = copy(
    variant = variant.takeIf { it != asked.variant },
    program = program.takeIf { it != asked.program },
    edition = edition.takeIf { it != asked.edition },
    liveStart = liveStart.takeIf { it != asked.liveStart },
    streamRun = streamRun.takeIf { it != asked.streamRun },
    maxBitrate = maxBitrate.takeIf { it != asked.maxBitrate },
)

/** These reading rules of an answer, with the choices of [asked], the item of the queue. */
internal fun DemuxPolicy.openedFor(asked: DemuxPolicy): DemuxPolicy = if (this == DemuxPolicy()) asked else copy(
    variant = asked.variant ?: variant,
    program = asked.program ?: program,
    edition = asked.edition ?: edition,
    liveStart = asked.liveStart ?: liveStart,
    streamRun = asked.streamRun ?: streamRun,
    // The player can lower the ceiling while the item plays, and an answer may only lower it further.
    maxBitrate = listOfNotNull(asked.maxBitrate, maxBitrate).minOrNull(),
)

/**
 * This item of the queue with the words and pictures that the lookup found for it, where the app gave none.
 * The item remembers what was found, so that the next answer takes the place of this one (#1573).
 */
internal fun MediaItem.describedBy(opened: MediaItem): MediaItem {
    val own = ownWords()
    return copy(
        title = opened.title,
        artist = opened.artist,
        album = opened.album,
        cover = opened.cover,
        chapters = opened.chapters,
        keepsFileChapters = opened.keepsFileChapters,
        chaptersUri = opened.chaptersUri,
        thumbnails = opened.thumbnails,
    ).also {
        it.found = FoundWords(
            title = opened.title.takeIf { own.title == null },
            artist = opened.artist.takeIf { own.artist == null },
            album = opened.album.takeIf { own.album == null },
            cover = opened.cover.takeIf { own.cover == null },
            chapters = opened.chapters.takeIf { own.chapters.isEmpty() }.orEmpty(),
            chaptersUri = opened.chaptersUri.takeIf { own.chaptersUri == null },
            thumbnails = opened.thumbnails.takeIf { own.thumbnails == null },
        ).takeIf { found -> found != FoundWords() }
    }
}

/** What a lookup found for an item that the app gave no words or pictures of its own. */
internal data class FoundWords(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val cover: CoverSource? = null,
    val chapters: List<Chapter> = emptyList(),
    val chaptersUri: String? = null,
    val thumbnails: ThumbnailSource? = null,
)

/** This item with only the words and pictures that the app gave, without what a lookup found (#1573). */
internal fun MediaItem.ownWords(): MediaItem {
    val found = found ?: return this
    val foundChapters = chapters.isNotEmpty() && chapters == found.chapters
    return copy(
        title = title.takeIf { it != found.title },
        artist = artist.takeIf { it != found.artist },
        album = album.takeIf { it != found.album },
        cover = cover.takeIf { it != found.cover },
        chapters = if (foundChapters) emptyList() else chapters,
        keepsFileChapters = keepsFileChapters && !foundChapters,
        chaptersUri = chaptersUri.takeIf { it != found.chaptersUri },
        thumbnails = thumbnails.takeIf { it != found.thumbnails },
    ).also { it.found = null }
}

/** This error with [asked] as its address when it names [opened], which a lookup gave and which can hold a token. */
internal fun PlaybackError.at(opened: String, asked: String): PlaybackError = if (opened == asked) this else when (this) {
    is PlaybackError.SourceUnavailable -> if (uri == opened) copy(uri = asked) else this
    is PlaybackError.SchemeUnsupported -> if (uri == opened) copy(uri = asked) else this
    is PlaybackError.SourceNotSeekable -> if (uri == opened) copy(uri = asked) else this
    is PlaybackError.SourceStalled -> if (uri == opened) copy(uri = asked) else this
    is PlaybackError.DrmUnsupported -> if (uri == opened) copy(uri = asked) else this
    is PlaybackError.DrmKeyMissing -> if (uri == opened) copy(uri = asked) else this
    is PlaybackError.NotDownloaded -> if (uri == opened) copy(uri = asked) else this
    is PlaybackError.NotMedia -> if (uri == opened) copy(uri = asked) else this
    else -> this
}

/** Runs [reach], and says a failure to reach [item], which a reader words in its own exception, as the player does (#1633). */
internal inline fun <T> reaching(item: MediaItem, reach: () -> T): T = try {
    reach()
} catch (failure: Exception) {
    if (failure is kotlinx.coroutines.CancellationException || failure is PlaybackException) throw failure
    throw PlaybackException(PlaybackError.SourceUnavailable(item.uri, failure, failure.message))
}

/** Runs [open], which reads [opened], and names [asked] in the error that it fails with (#1573). */
internal inline fun <T> namingAsked(asked: MediaItem, opened: MediaItem, open: () -> T): T = try {
    open()
} catch (failure: PlaybackException) {
    val error = failure.error.at(opened.uri, asked.uri)
    throw if (error == failure.error) failure else PlaybackException(error)
}
