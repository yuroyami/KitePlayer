@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.CoverArt
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerWorker
import io.github.yuroyami.kiteplayer.PauseReason
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.internal.viewerMayGoBack
import io.github.yuroyami.kiteplayer.internal.viewerMayLeave
import io.github.yuroyami.kiteplayer.internal.viewerPlace
import io.github.yuroyami.kiteplayer.internal.viewerReach
import io.github.yuroyami.kiteplayer.internal.viewerStep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.js.JsAny
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Mirrors [player] into the browser's media session and routes its buttons back.
 *
 * That session is what the operating system's media overlay, the keyboard's media keys and a
 * headset read for a page. Whether a browser shows it for KitePlayer, which plays through Web Audio,
 * depends on the browser (#1324). Chrome shows it while the page's sound can be heard. Safari shows it
 * once the page has set `navigator.audioSession.type` to `"playback"` (#1096). Firefox before version
 * 163 shows it only while an `audio` or `video` element plays.
 *
 * Artwork is a URL here, because that is the only form a browser takes. The item's own cover shows
 * when the page sets none, from a URL made for its bytes (#425). Close it with the player.
 * A button press that arrives after the player closed does nothing.
 *
 * @param skipInterval how far the skip back and skip forward actions move when the browser names no
 *        offset of its own. Positive.
 */
public class KitePlayerMediaSession internal constructor(
    private val player: WebSessionPlayer,
    session: JsAny?,
    private val skipInterval: Duration,
) : AutoCloseable {

    public constructor(
        player: KitePlayer,
        session: JsAny? = navigatorMediaSession(),
        skipInterval: Duration = 15.seconds,
    ) : this(PageSessionPlayer(player), session, skipInterval)

    /** The same for a player in a Web Worker, whose page holds the browser's session (#1337). */
    public constructor(
        player: KitePlayerWorker,
        session: JsAny? = navigatorMediaSession(),
        skipInterval: Duration = 15.seconds,
    ) : this(WorkerSessionPlayer(player), session, skipInterval)

    init {
        require(skipInterval.isPositive()) { "the skip interval must be positive, was $skipInterval" }
    }

    private val bridge: WebMediaSessionBridge? = session?.let(::WebMediaSessionBridge)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val artwork = MutableStateFlow<String?>(null)

    /** A URL for the item's own cover, made for its bytes and let go with the next (#425). */
    private val fileArtwork = MutableStateFlow<String?>(null)

    /** False when this browser has no media session. Nothing is mirrored then. */
    public val isAvailable: Boolean = bridge != null

    /** The browser has no token to hand out. Always null. */
    public val platformToken: Any? = null

    init {
        bridge?.let(::start)
    }

    /** The picture the overlay shows, as a URL the page can serve. Null removes it. */
    public fun setArtwork(url: String?) {
        artwork.value = url
    }

    private fun start(bridge: WebMediaSessionBridge) {
        fun press(name: String, act: (Double, Double) -> Unit) = bridge.onAction(name) { time, offset ->
            player.reportViewerAct()
            act(time, offset)
        }
        press("play") { _, _ -> val _ = runCatching { player.play() } }
        press("pause") { _, _ -> val _ = runCatching { player.pause() } }
        press("stop") { _, _ -> val _ = runCatching { player.pause() } }
        press("nexttrack") { _, _ -> if (viewerMayLeave(now, sampled)) scope.launch { val _ = runCatching { player.next() } } }
        press("previoustrack") { _, _ -> if (viewerMayGoBack(now, sampled)) scope.launch { val _ = runCatching { player.previousOrRestart() } } }
        press("seekforward") { _, offset -> skipBy(if (offset > 0.0) offset.seconds else skipInterval) }
        press("seekbackward") { _, offset -> skipBy(-(if (offset > 0.0) offset.seconds else skipInterval)) }
        press("seekto") { time, _ ->
            val to = if (time >= 0.0) viewerPlace(now, sampled, sampled.position, time.seconds) else null
            if (to != null) scope.launch { val _ = runCatching { player.seek(to) } }
        }
        val mirror = MediaSessionMirror<String>(bridge::publishMetadata, bridge::publishPlayback)
        scope.launch {
            combine(player.state, player.progress, artwork, fileArtwork) { snapshot, progress, url, file ->
                snapshot.toMediaSessionState(progress) to (url ?: file)
            }.collect { (state, url) -> mirror.update(state, url) }
        }
        scope.launch {
            player.coverArt.collect { cover ->
                fileArtwork.value?.let(::revokeObjectUrl)
                fileArtwork.value = cover?.let { picture ->
                    // Each byte as one character, which a direct call carries as it is (#425).
                    val latin1 = CharArray(picture.bytes.size) { (picture.bytes[it].toInt() and 0xFF).toChar() }.concatToString()
                    objectUrlOf(latin1, picture.mimeType ?: "image/jpeg")
                }
            }
        }
    }

    private val now get() = player.state.value
    private val sampled get() = player.progress.value

    private fun skipBy(by: Duration) {
        if (viewerReach(now, sampled, sampled.position) == null) {
            val _ = runCatching { player.requestSeekBy(by) }
        } else {
            val to = viewerStep(now, sampled, sampled.position, by) ?: return
            scope.launch { val _ = runCatching { player.seek(to) } }
        }
    }

    override fun close() {
        scope.cancel()
        bridge?.clear()
        fileArtwork.value?.let(::revokeObjectUrl)
        fileArtwork.value = null
    }

    /** Closes this session once [player] is asked to close. */
    internal fun closeWithPlayer() {
        scope.launch {
            player.awaitClose()
            val _ = runCatching { close() }
        }
    }
}

/**
 * Creates the media session for this player and returns it. It closes itself when the player
 * closes. See [KitePlayerMediaSession] for what a browser shows.
 */
public fun KitePlayer.attachMediaSession(skipInterval: Duration = 15.seconds): KitePlayerMediaSession =
    KitePlayerMediaSession(this, skipInterval = skipInterval).also { it.closeWithPlayer() }

/**
 * Creates the media session for this player and returns it, as `KitePlayer.attachMediaSession`
 * does for a player on the page (#1337). It closes itself when the player closes.
 */
public fun KitePlayerWorker.attachMediaSession(skipInterval: Duration = 15.seconds): KitePlayerMediaSession =
    KitePlayerMediaSession(this, skipInterval = skipInterval).also { it.closeWithPlayer() }

/** What the media session reads and calls, of a player on the page or in a worker (#1337). */
internal interface WebSessionPlayer {
    val state: StateFlow<PlayerSnapshot>
    val progress: StateFlow<Progress>
    val coverArt: StateFlow<CoverArt?>
    fun reportViewerAct()
    fun play()
    fun pause()
    suspend fun next()
    suspend fun previousOrRestart()
    suspend fun seek(to: Duration)
    fun requestSeekBy(by: Duration)
    suspend fun awaitClose()
}

private class PageSessionPlayer(private val player: KitePlayer) : WebSessionPlayer {
    override val state get() = player.state
    override val progress get() = player.progress
    override val coverArt get() = player.coverArt
    override fun reportViewerAct() = player.reportViewerAct()
    override fun play() = player.play()
    override fun pause() = player.pause(PauseReason.Remote)
    override suspend fun next() = player.next()
    override suspend fun previousOrRestart() = player.previousOrRestart()
    override suspend fun seek(to: Duration) = player.seek(to)
    override fun requestSeekBy(by: Duration) = player.requestSeekBy(by)
    override suspend fun awaitClose() = player.awaitClose()
}

private class WorkerSessionPlayer(private val player: KitePlayerWorker) : WebSessionPlayer {
    override val state get() = player.state
    override val progress get() = player.progress
    override val coverArt get() = player.coverArt
    override fun reportViewerAct() = player.reportViewerAct()
    override fun play() = player.play()
    override fun pause() = player.pause(PauseReason.Remote)
    override suspend fun next() = player.next()
    override suspend fun previousOrRestart() = player.previousOrRestart()
    override suspend fun seek(to: Duration) = player.seek(to)
    override fun requestSeekBy(by: Duration) = player.requestSeekBy(by)
    override suspend fun awaitClose() = player.awaitClose()
}

/** A URL for the bytes that [latin1] holds one to a character, as [type]. */
@JsFun(
    """(s, type) => {
      const bytes = new Uint8Array(s.length);
      for (let i = 0; i < s.length; i++) bytes[i] = s.charCodeAt(i);
      return URL.createObjectURL(new Blob([bytes], { type: type }));
    }""",
)
private external fun objectUrlOf(latin1: String, type: String): String

@JsFun("(url) => URL.revokeObjectURL(url)")
private external fun revokeObjectUrl(url: String)
