@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.view.DBusPath
import io.github.yuroyami.kiteplayer.view.DBusSessionBus
import io.github.yuroyami.kiteplayer.view.DBusStrings
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PauseReason
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.internal.ViewerPresses
import io.github.yuroyami.kiteplayer.internal.viewerTopSpeed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.awt.Image
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.nio.channels.ByteChannel
import java.nio.file.Files
import javax.imageio.ImageIO
import javax.swing.ImageIcon
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Mirrors [player] into the media controls of the desktop and routes their buttons back.
 *
 * - **Linux**: the media controls and the media keys of GNOME, KDE and the others, which all read
 *   MPRIS on the session bus. It needs Java 16 or later, whose JDK opens the bus's socket.
 * - **Windows and macOS**: nothing yet. The system media controls and the now playing centre are
 *   calls into system frameworks, which this library does not make on the JVM. A native Mac app has
 *   its own session.
 *
 * Where there is nothing, [isAvailable] is false and every member does nothing, so shared code keeps
 * one call per platform. The controls show the name of the packaged application, or `KitePlayer` for
 * one started from its classes. Close it with the player.
 */
public class KitePlayerMediaSession internal constructor(
    private val player: KitePlayer,
    channel: ByteChannel?,
) : AutoCloseable {

    /** @param skipInterval accepted and dropped: the desktops name the distance of each skip themselves. */
    public constructor(
        player: KitePlayer,
        @Suppress("UNUSED_PARAMETER") skipInterval: Duration = 15.seconds,
    ) : this(player, DBusSessionBus.connect())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val ownArtwork = MutableStateFlow<ArtworkFile?>(null)
    private val fileArtwork = MutableStateFlow<ArtworkFile?>(null)
    private val server: MprisServer? = channel?.let { MprisServer(it, DesktopPlayer(), applicationName()) }

    @Volatile private var closed = false

    /** True on Linux with Java 16 or later and a session bus. False where nothing is mirrored. */
    public val isAvailable: Boolean = server != null

    /** Nothing to hand out. Always null. */
    public val platformToken: Any? = null

    init {
        if (server != null) {
            thread(name = "kiteplayer-mpris", isDaemon = true) { serve(server) }
        }
    }

    /** The picture the controls show in place of the item's own cover. Null shows the cover again. */
    public fun setArtwork(image: Image?) {
        if (server == null || closed) return
        scope.launch {
            replace(ownArtwork, image?.let { picture -> artworkFile(".png") { ImageIO.write(picture.toBuffered(), "png", it) } })
        }
    }

    private fun serve(server: MprisServer) {
        try {
            server.open(DBusSessionBus.userNumber())
        } catch (failure: IOException) {
            KiteLog.log("KitePlayer", "the desktop's media controls cannot be reached: ${failure.message}")
            server.close()
            return
        }
        mirror(server)
        server.run()
    }

    private fun mirror(server: MprisServer) {
        val mirror = MediaSessionMirror<TrackFace>(
            writeMetadata = { _, _ -> server.changed(listOf("Metadata")) },
            writePlayback = {
                server.changed(listOf("PlaybackStatus", "Rate", "MaximumRate", "CanGoNext", "CanGoPrevious", "CanSeek"))
                server.seeked()
            },
        )
        scope.launch {
            combine(player.state, player.progress, ownArtwork, fileArtwork) { snapshot, progress, own, file ->
                snapshot.toMediaSessionState(progress) to TrackFace(snapshot.trackPath(), (own ?: file)?.url)
            }.collect { (state, face) -> mirror.update(state, face) }
        }
        scope.launch {
            player.state.map { it.volume }.distinctUntilChanged().collect { server.changed(listOf("Volume")) }
        }
        scope.launch {
            player.coverArt.collect { cover ->
                replace(fileArtwork, cover?.let { picture -> artworkFile(".img") { it.writeBytes(picture.bytes) } })
            }
        }
    }

    private fun replace(held: MutableStateFlow<ArtworkFile?>, next: ArtworkFile?) {
        val before = held.value
        held.value = next
        before?.delete()
        // close() cancels the scope and does not wait for a picture that is being written.
        if (closed) next?.delete()
    }

    override fun close() {
        if (closed) return
        closed = true
        scope.cancel()
        server?.close()
        ownArtwork.value?.delete()
        fileArtwork.value?.delete()
    }

    /** Closes this session once [player] is asked to close. */
    internal fun closeWithPlayer() {
        if (server == null) return
        scope.launch {
            player.awaitClose()
            close()
        }
    }

    /** What the metadata carries besides the state every platform shows. */
    private data class TrackFace(val track: String, val artwork: String?)

    /** The desktop's view of [player]. A press after the player closed does nothing. */
    private inner class DesktopPlayer : MprisPlayer {
        private val presses = ViewerPresses(player)
        private val snapshot get() = player.state.value
        private val shown get() = snapshot.toMediaSessionState(player.progress.value)

        // The interface has no word for a player that waits for its data.
        override val status get() = when (shown.phase) {
            MediaSessionPhase.Playing, MediaSessionPhase.Buffering -> "Playing"
            MediaSessionPhase.Paused -> "Paused"
            MediaSessionPhase.Stopped -> "Stopped"
        }
        override val rate get() = snapshot.speed
        override val rates get() = KitePlayer.SPEED_MIN..viewerTopSpeed(snapshot)
        override val volume get() = snapshot.volume.toDouble()
        override val positionMicros get() = runCatching { player.position() }.getOrDefault(Duration.ZERO).inWholeMicroseconds
        override val canGoNext get() = shown.hasNext
        override val canGoPrevious get() = shown.offersPrevious
        override val canSeek get() = shown.canSeek

        override val metadata: Map<String, Any> get() {
            val state = shown
            return buildMap {
                put("mpris:trackid", DBusPath(snapshot.trackPath()))
                state.duration?.let { put("mpris:length", it.inWholeMicroseconds) }
                (ownArtwork.value ?: fileArtwork.value)?.let { put("mpris:artUrl", it.url) }
                state.title?.let { put("xesam:title", it) }
                state.artist?.let { put("xesam:artist", DBusStrings(listOf(it))) }
                state.album?.let { put("xesam:album", it) }
                state.trackNumber?.let { put("xesam:trackNumber", it) }
            }
        }

        override fun play() = press { player.play() }
        override fun pause() = press { player.pause(PauseReason.Remote) }
        override fun playPause() = press { if (snapshot.playRequested) player.pause(PauseReason.Remote) else player.play() }
        override fun stop() = press { player.pause(PauseReason.Remote) }
        override fun next() = wait { presses.next() }
        override fun previous() = wait { presses.previousOrRestart() }
        override fun seekBy(micros: Long) = press { presses.requestSeekBy(micros.microseconds) }
        override fun setPosition(track: String, micros: Long) {
            // The interface says to ignore a position for a track that is over, or outside this one.
            val duration = snapshot.duration
            if (track != snapshot.trackPath() || micros < 0 || (duration != null && micros.microseconds > duration)) return
            wait { presses.seek(micros.microseconds) }
        }
        override fun setRate(value: Double) = press {
            // A rate of zero is a pause, by the interface.
            if (value == 0.0) player.pause(PauseReason.Remote) else if (value.isFinite()) presses.setSpeed(value.coerceIn(rates))
        }
        override fun setVolume(value: Double) = press {
            if (value.isFinite()) player.setVolume(value.toFloat().coerceIn(0f, 1f))
        }

        private inline fun press(action: () -> Unit) {
            player.reportViewerAct()
            val _ = runCatching(action)
        }

        private fun wait(action: suspend () -> Unit) {
            player.reportViewerAct()
            // Beside the scope's one lane, which a slow seek would hold.
            val _ = scope.launch(Dispatchers.Default) { val _ = runCatching { action() } }
        }
    }

    public companion object {
        /**
         * Creates the media session of [player], as the Kotlin extension `attachMediaSession` does,
         * for Java, which cannot call a function that takes a [Duration] (#1222). The skip interval
         * is in milliseconds and may be left out.
         */
        @JvmStatic
        @JvmOverloads
        public fun attach(player: KitePlayer, skipIntervalMillis: Long = 15_000): KitePlayerMediaSession =
            player.attachMediaSession(skipIntervalMillis.milliseconds)
    }
}

/**
 * Creates the media session for this player, which closes itself when the player closes. See
 * [KitePlayerMediaSession] for the desktops that show it.
 */
public fun KitePlayer.attachMediaSession(skipInterval: Duration = 15.seconds): KitePlayerMediaSession =
    KitePlayerMediaSession(this, skipInterval).also { it.closeWithPlayer() }

/** A picture in a file of its own, which is how the desktop reads one. */
private class ArtworkFile(private val file: File) {
    val url: String = file.toURI().toString().replaceFirst("file:/", "file:///")

    fun delete() {
        val _ = file.delete()
    }
}

private fun artworkFile(suffix: String, write: (File) -> Unit): ArtworkFile? = try {
    val file = Files.createTempFile("kiteplayer-art", suffix).toFile()
    file.deleteOnExit()
    write(file)
    ArtworkFile(file)
} catch (failure: IOException) {
    KiteLog.log("KitePlayer", "the cover cannot be written for the desktop's media controls: ${failure.message}")
    null
}

private fun Image.toBuffered(): BufferedImage {
    if (this is BufferedImage) return this
    // The icon waits until the picture has loaded.
    val loaded = ImageIcon(this)
    if (loaded.iconWidth <= 0 || loaded.iconHeight <= 0) throw IOException("the picture did not load")
    val drawn = BufferedImage(loaded.iconWidth, loaded.iconHeight, BufferedImage.TYPE_INT_ARGB)
    val graphics = drawn.createGraphics()
    graphics.drawImage(loaded.image, 0, 0, null)
    graphics.dispose()
    return drawn
}

private fun PlayerSnapshot.trackPath(): String =
    if (queueIndex >= 0 && media != null) "/io/github/yuroyami/kiteplayer/track/$queueIndex" else MprisServer.NO_TRACK

/** The packaged application's own name, which jpackage tells the program it starts. */
private fun applicationName(): String =
    System.getProperty("jpackage.app-path")?.let { File(it).name }?.takeIf { it.isNotBlank() } ?: "KitePlayer"
