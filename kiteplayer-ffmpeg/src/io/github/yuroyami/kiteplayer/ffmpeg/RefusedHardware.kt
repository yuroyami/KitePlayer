package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The hardware decoders that refused a stream of an item, for as long as the item stays open (#1852).
 *
 * Each pass of a loop, each return from an advertisement and each change of quality opens the item again.
 * A decoder that refused it a moment ago refuses it again, and on some computers that takes long enough to
 * be heard. A refusal can also have a passing reason, such as a decoder in use elsewhere, so an item that
 * was closed for [KEPT_FOR] asks the hardware again, and a decoder that already gave a picture of the item is
 * always asked: one that serves a single stream refuses the next pass only while this one still plays.
 */
internal class RefusedHardware(private val elapsedMicros: () -> Long = TimeSource.Monotonic.markNow().let { began -> { began.elapsedNow().inWholeMicroseconds } }) {

    internal data class Shape(val codec: String, val width: Int?, val height: Int?, val profile: Int?, val setup: Int, val route: HardwareRoute)

    internal class Item {
        var open = 0
        var closedAt = 0L
        internal val refused = HashSet<Shape>()
        internal val worked = HashSet<Shape>()
    }

    private val lock = SynchronizedObject()
    private val items = HashMap<String, Item>()

    /** An open of [media], which has to be closed. */
    fun begin(media: MediaItem): Opened = synchronized(lock) {
        val now = elapsedMicros()
        items.entries.removeAll { (_, item) -> item.open == 0 && now - item.closedAt >= KEPT_FOR.inWholeMicroseconds }
        Opened(items.getOrPut(media.uri) { Item() }.also { it.open++ })
    }

    inner class Opened internal constructor(private val item: Item) {
        private var closed = false

        fun refuses(stream: PlayerStreamInfo, route: HardwareRoute): Boolean =
            synchronized(lock) { shapeOf(stream, route) in item.refused }

        fun refused(stream: PlayerStreamInfo, route: HardwareRoute) {
            synchronized(lock) {
                val shape = shapeOf(stream, route)
                if (shape !in item.worked) item.refused += shape
            }
        }

        /** [route] gave a picture of [stream]. */
        fun worked(stream: PlayerStreamInfo, route: HardwareRoute) {
            val _ = synchronized(lock) { item.worked.add(shapeOf(stream, route)) }
        }

        fun close(): Unit = synchronized(lock) {
            if (closed) return@synchronized
            closed = true
            item.open--
            item.closedAt = elapsedMicros()
        }
    }

    /** The profile and the setup data tell a stream of 10 bits from one of 8 with the same size. */
    private fun shapeOf(stream: PlayerStreamInfo, route: HardwareRoute) = Shape(
        stream.codec, stream.videoSize?.width, stream.videoSize?.height, stream.codecProfile, stream.codecExtradata.contentHashCode(), route,
    )

    private companion object {
        val KEPT_FOR = 10.seconds
    }
}
