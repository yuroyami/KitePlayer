package io.github.yuroyami.kiteplayer.sample.shared

import io.github.yuroyami.kiteplayer.DrmConfig
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.LoopMode
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerEvent
import io.github.yuroyami.kiteplayer.SubtitleSource
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.network.DownloadSelection
import io.github.yuroyami.kiteplayer.network.KiteDownloads
import io.github.yuroyami.kiteplayer.network.fileDownloadStore
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// The Kotlin examples of docs/from-exoplayer.md and docs/from-avplayer.md (#1547). `scripts/check-doc-examples.py`
// keeps them the same.

// example: address
fun playFilm(player: KitePlayer, scope: CoroutineScope) = scope.launch {
    // Comes back once the first picture is there, or throws. There is no prepare.
    player.open(MediaItem("https://example.com/film.m3u8", headers = mapOf("Authorization" to "Bearer 123")))
    player.seek(10.minutes)
    player.play()
}
// end

// example: queue
suspend fun playSeason(player: KitePlayer, addresses: List<String>, from: Int) {
    if (player.state.value.media != null) player.stop()
    player.openQueue(addresses.map { MediaItem(it, id = it) }, startIndex = from)
    player.setLoop(LoopMode.All)
    player.play()
    player.addToQueue(MediaItem("https://example.com/extra.mp4"))
}
// end

// example: tracks
suspend fun chooseTracks(player: KitePlayer) {
    val tracks = player.state.value.tracks
    tracks.audio.firstOrNull { it.isLanguage("fr") }?.let { player.selectTrack(TrackKind.Audio, it.id) }
    // No subtitles.
    player.selectTrack(TrackKind.Subtitle, null)
    // The automatic choice of quality stays on, below these limits.
    player.setVariantLimits(maxBitrate = 3_000_000, maxVideoHeight = 720)
}
// end

// example: subtitles
suspend fun playWithSubtitles(player: KitePlayer) {
    val french = SubtitleSource("https://example.com/film.fr.srt", title = "Français", language = "fr", selectImmediately = true)
    player.open(MediaItem("https://example.com/film.mp4", externalSubtitles = listOf(french)))
    player.play()
    // A file that the viewer finds later joins the film that plays.
    player.addExternalSubtitle(SubtitleSource("https://example.com/film.en.vtt", language = "en"))
}
// end

// example: errors
suspend fun openOrTell(player: KitePlayer, item: MediaItem, tell: (String) -> Unit) {
    try {
        player.open(item)
        player.play()
    } catch (failure: PlaybackException) {
        tell(
            when (val error = failure.error) {
                is PlaybackError.SourceUnavailable -> "The film cannot be reached: ${error.reason}"
                is PlaybackError.DrmUnsupported -> "This film is protected"
                else -> error.message
            },
        )
    }
}

/** What goes wrong after the open, and the end of the film. Both flows never end, so each has a coroutine. */
fun watch(player: KitePlayer, scope: CoroutineScope, tell: (String) -> Unit) {
    scope.launch { player.losslessEvents.collect { if (it is PlayerEvent.Failed) tell(it.error.message) } }
    scope.launch { player.state.collect { if (it.status == PlaybackStatus.Ended) tell("The end") } }
}
// end

// example: offline
suspend fun keepAndPlay(directory: String, film: MediaItem) {
    val store = checkNotNull(fileDownloadStore(directory)) { "this platform has no files" }
    KiteDownloads.download(film, DownloadSelection(maxVideoHeight = 720), store).collect { progress ->
        println("${progress.resourcesDone} of ${progress.resourcesTotal}")
    }
    val player = KitePlayer {
        network {
            downloadStore = store
            offline = true
        }
    }
    player.open(film)
    player.play()
}
// end

// example: keys
suspend fun playEncrypted(player: KitePlayer, keyId: String, key: String) {
    player.open(MediaItem("https://example.com/film.mpd", drm = DrmConfig(keys = mapOf(keyId to key))))
    player.play()
}
// end
