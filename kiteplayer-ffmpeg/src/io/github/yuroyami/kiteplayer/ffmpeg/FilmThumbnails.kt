@file:OptIn(KiteFFmpegLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.FFmpegException
import io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi
import io.github.yuroyami.kiteffmpeg.Rational
import io.github.yuroyami.kiteffmpeg.StreamInfo
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.StreamThumbnail
import io.github.yuroyami.kiteplayer.ThumbnailSet
import io.github.yuroyami.kiteplayer.spi.PlayerThumbnails
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlin.math.abs
import kotlin.time.Duration.Companion.microseconds

/**
 * Seek bar pictures made from the film itself, for an item that carries none (#1274). The first ask
 * opens [item] a second time, with a decoder of its own, so playback reads on undisturbed, and that
 * open stays until [close]. Each picture is the keyframe at or before the position, which one
 * packet decodes. [stream] is the video stream of the playing open, and tells the size.
 */
internal class FilmThumbnails(private val item: MediaItem, stream: StreamInfo) : PlayerThumbnails, AutoCloseable {

    override val set: ThumbnailSet = stream.video?.let { video ->
        val shape = shownGeometry(
            video.width, video.height, video.sampleAspectRatio.num, video.sampleAspectRatio.den,
            stream.shownAs(FILM_PICTURE_WIDTH).crop, stream.rotationDegrees, stream.mirrored, FILM_PICTURE_WIDTH,
        )
        ThumbnailSet(width = shape.width, height = shape.height)
    } ?: ThumbnailSet()

    override val newestOnly: Boolean get() = true

    /** The second open of the film and what decodes and encodes from it. */
    private class Film(val opened: OpenedItem, val pictures: ShownPictures, val writer: ImageWriter, val shown: ShownAs) {
        fun close() = closeInOrder(pictures::close, writer::close, opened.input::close)
    }

    /** One picture made, and the places known to have it as their keyframe: from [startUs] up to [untilUs]. */
    private class Made(val startUs: Long, var untilUs: Long, val picture: EncodedImage)

    /** Held by the one ask that works. Whoever holds it owns [film] and [made]. */
    private val lock = Mutex()
    private val closed = atomic(false)
    private var film: Film? = null
    private var refused = false
    private val made = ArrayList<Made>()

    override suspend fun at(position: Pts): StreamThumbnail? {
        lock.lock()
        try {
            if (closed.value || refused) return null
            return picture(position.micros.coerceAtLeast(0L))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure !is FFmpegException && failure !is PlaybackException && failure !is IllegalArgumentException && failure !is IllegalStateException) throw failure
            // A film that cannot be opened twice, or a stream no decoder here takes, stays without pictures.
            refused = true
            KiteLog.log("KiteFFmpeg", "no seek bar pictures from ${item.label}: ${failure.message}")
            return null
        } finally {
            lock.unlock()
            releaseIfClosed()
        }
    }

    private suspend fun picture(atUs: Long): StreamThumbnail? {
        val known = made.firstOrNull { atUs >= it.startUs && atUs < it.untilUs } ?: run {
            val film = film ?: open().also { film = it }
            // A microsecond apart is the same place: the time of a packet and of its picture round apart.
            val keyframe = film.pictures.keyframeAt(atUs) { at -> made.firstOrNull { abs(it.startUs - at) <= 1 }?.startUs }
                ?: return null
            val startUs = keyframe.startUs ?: atUs
            made.firstOrNull { it.startUs == startUs }?.also {
                keyframe.picture?.close()
                it.untilUs = maxOf(it.untilUs, atUs + 1)
            } ?: Made(startUs, maxOf(startUs, atUs) + 1, film.writer.write(checkNotNull(keyframe.picture), film.shown))
        }
        made.remove(known)
        made += known
        if (made.size > KEPT_FILM_PICTURES) made.removeAt(0)
        return StreamThumbnail(
            image = known.picture.bytes,
            mimeType = "image/jpeg",
            x = 0,
            y = 0,
            width = known.picture.width,
            height = known.picture.height,
            start = known.startUs.microseconds,
            end = known.untilUs.microseconds,
        )
    }

    private suspend fun open(): Film {
        val opened = openItem(item)
        var pictures: ShownPictures? = null
        try {
            val stream = opened.source.primaryVideo ?: throw IllegalArgumentException("it has no video stream")
            pictures = ShownPictures(opened.source, stream)
            val writer = browserImages?.writer(SnapshotFormat.Jpeg)
                ?: FFmpegImageWriter(SnapshotFormat.Jpeg, stream.video?.frameRate ?: Rational(25, 1))
            return Film(opened, pictures, writer, stream.shownAs(FILM_PICTURE_WIDTH))
        } catch (failure: Throwable) {
            closeInOrder({ pictures?.close() }, opened.input::close)
            throw failure
        }
    }

    /** Ends the second open: now, or as soon as the ask that works on it is done. Never waits. */
    override fun close() {
        closed.value = true
        releaseIfClosed()
    }

    private fun releaseIfClosed() {
        if (!closed.value || !lock.tryLock()) return
        try {
            film?.close()
            film = null
            made.clear()
        } finally {
            lock.unlock()
        }
    }

    internal companion object {
        /**
         * The pictures of [item] made from its video stream [stream], or null when it is to have none:
         * by [MediaItem.thumbnailsFromVideo], and by default for all but a file on this device.
         */
        fun of(item: MediaItem, stream: StreamInfo?, seekable: Boolean): FilmThumbnails? {
            if (stream == null || !seekable || item.growth != null) return null
            // A descriptor is shared by both opens, and only a regular file is read by position.
            if (item.uri == "fd:" && item.io == null) return null
            if (!(item.thumbnailsFromVideo ?: isLocal(item))) return null
            return FilmThumbnails(item, stream)
        }

        /** True for a file on this device. A path on a web page, which reads no files, names one of its server. */
        private fun isLocal(item: MediaItem): Boolean =
            fallbackScheme(item.uri) in LOCAL_SCHEMES && "file" in fallbackSchemes

        private val LOCAL_SCHEMES = setOf("file", "content")
    }
}

/**
 * The pictures of an item in several stream runs, each run's made from an open of that run (#1824). [ofRun] makes them, for a run
 * that is [playing] too, and their times count from the start of the first run.
 */
internal class RunThumbnails(
    private val runs: List<io.github.yuroyami.kiteplayer.spi.SourceRun>,
    playing: Int,
    private val first: FilmThumbnails,
    private val ofRun: (key: String) -> FilmThumbnails?,
) : PlayerThumbnails, AutoCloseable {
    override val set: ThumbnailSet get() = first.set
    override val newestOnly: Boolean get() = true

    private val closed = atomic(false)
    private val lock = Mutex()
    private val made = arrayOfNulls<FilmThumbnails>(runs.size).also { it[playing] = first }

    override suspend fun at(position: Pts): StreamThumbnail? {
        var atUs = 0L
        var index = 0
        while (index < runs.lastIndex) {
            val next = atUs + (runs[index].duration?.micros ?: return null)
            if (position.micros < next) break
            atUs = next
            index++
        }
        lock.lock()
        val pictures = try {
            if (closed.value) return null
            made[index] ?: ofRun(runs[index].key)?.also { made[index] = it }
        } finally {
            lock.unlock()
            releaseIfClosed()
        }
        val picture = pictures?.at(Pts(position.micros - atUs)) ?: return null
        return StreamThumbnail(
            image = picture.image, mimeType = picture.mimeType, x = picture.x, y = picture.y, width = picture.width, height = picture.height,
            start = picture.start + atUs.microseconds, end = picture.end + atUs.microseconds,
        )
    }

    override fun close() {
        closed.value = true
        first.close()
        releaseIfClosed()
    }

    private fun releaseIfClosed() {
        if (!closed.value || !lock.tryLock()) return
        try {
            for (pictures in made) pictures?.close()
        } finally {
            lock.unlock()
        }
    }
}

/** The widest a picture made from the film is, as [Thumbnails.at] has it by default. */
private const val FILM_PICTURE_WIDTH = 320

/** How many made pictures are kept, about 15 kB each. */
private const val KEPT_FILM_PICTURES = 48
