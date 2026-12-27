@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.DemuxPolicy
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.MediaItemResolver
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/** An item as it opens: what the app's lookup answered for it, and when the address ends (#1573). */
internal class LookedUpItem(val item: MediaItem, val ends: AddressEnd?)

/**
 * When an address ends. Two clocks tell it, because the player's own clock stands still while a phone
 * sleeps, and the clock of the wall can be set back.
 */
internal class AddressEnd(private val atNanos: Long, private val at: Instant) {
    fun isPast(nowNanos: Long): Boolean = nowNanos >= atNanos || Clock.System.now() >= at
}

/** Asks this resolver for [asked]. [nowNanos] reads the player's clock. Every failure is a [PlaybackException]. */
internal suspend fun MediaItemResolver.lookUp(asked: MediaItem, nowNanos: () -> Long): LookedUpItem = try {
    val answer = resolve(asked)
    val life = validFor(answer)?.takeIf { it.isFinite() }?.coerceAtLeast(Duration.ZERO)
    LookedUpItem(answer.openedFor(asked), life?.let { AddressEnd(nowNanos() + it.inWholeNanoseconds, Clock.System.now() + it) })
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
    val demux = if (sent.demux == DemuxPolicy()) asked.demux else sent.demux.copy(
        variant = asked.demux.variant ?: sent.demux.variant,
        program = asked.demux.program ?: sent.demux.program,
        edition = asked.demux.edition ?: sent.demux.edition,
        liveStart = asked.demux.liveStart ?: sent.demux.liveStart,
    )
    return asked.copy(
        uri = sent.uri,
        headers = sent.headers,
        io = sent.io ?: asked.io.takeIf { sent.uri == asked.uri },
        openOptions = sent.openOptions,
        formatHint = sent.formatHint,
        externalSubtitles = subtitles,
        externalAudio = sent.externalAudio.ifEmpty { asked.externalAudio },
        linkedFiles = sent.linkedFiles.ifEmpty { asked.linkedFiles },
        demux = demux,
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
        thumbnails = asked.thumbnails ?: sent.thumbnails,
    )
}

/** This item of the queue with the words and pictures that the lookup found for it, where it has none. */
internal fun MediaItem.describedBy(opened: MediaItem): MediaItem = copy(
    title = opened.title,
    artist = opened.artist,
    album = opened.album,
    cover = opened.cover,
    chapters = opened.chapters,
    keepsFileChapters = opened.keepsFileChapters,
    thumbnails = opened.thumbnails,
)
