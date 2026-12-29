package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoFactory
import io.github.yuroyami.kiteplayer.MediaIoRuns
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.SourceRun
import io.github.yuroyami.kiteplayer.spi.SourceRuns
import io.github.yuroyami.kiteplayer.uri.FileUri
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException

/** One recording inside a file: its bytes from [start] to before [end], and how long it plays. */
internal class JoinedPart(val start: Long, val end: Long, val lengthUs: Long)

/** The bytes of [file] from [start] to before [end], as a file of their own. */
internal open class FilePartIo(private val file: PlainFile, protected var start: Long, protected var end: Long) : MediaIo {
    private var position = 0L
    override val size: Long get() = end - start
    override val seekable: Boolean get() = true

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val count = minOf(length.toLong(), size - position).toInt()
        if (count <= 0) return -1
        val read = file.readAt(start + position, into, offset, count)
        if (read <= 0) return -1
        position += read
        return read
    }

    override suspend fun seek(position: Long) {
        require(position in 0..size) { "Seek position $position is outside 0..$size" }
        this.position = position
    }

    override fun close() = file.close()
}

/**
 * Reads a file that holds several recordings one after the other, each as a stream run of its own (#1824), so that the engine
 * lays them on one timeline, seeks in all of them, and plays from one to the next.
 */
internal class JoinedMediaIo(file: PlainFile, private val parts: List<JoinedPart>) : FilePartIo(file, parts[0].start, parts[0].end), MediaIoRuns {
    private var playing = 0
    private val listed = parts.map { SourceRun("bytes ${it.start}", Pts(it.lengthUs)) }

    /** The size of the whole file, where [size] is that of the part that plays. */
    val fileSize: Long = parts.last().end

    override val streamRuns: MediaIoRuns get() = this

    override suspend fun startAt(key: String): Boolean {
        val index = listed.indexOfFirst { it.key == key }
        if (index < 0) return false
        playing = index
        start = parts[index].start
        end = parts[index].end
        return true
    }

    override fun runs(): SourceRuns = SourceRuns(listed, playing, endsAt = listed[playing].duration, live = false)
}

/** What was found in a file, for the opens of its other parts. */
private class Known(val path: String, val size: Long, val parts: List<JoinedPart>?)

private val known = atomic(emptyList<Known>())

/**
 * A reader for [item] when it is a file on this device that holds several recordings (#1824), and null for any other item. The
 * first open looks for the joins and opens each part once, for its length.
 */
internal suspend fun joinedReader(item: MediaItem): MediaIo? {
    if (item.io != null || item.growth != null || item.formatHint != null) return null
    val path = FileUri.localPath(item.uri) ?: return null
    val file = openPlainFile(path) ?: return null
    var isUsed = false
    try {
        val before = known.value.firstOrNull { it.path == path && it.size == file.size }
        // A run is asked for by an open that follows the first one. A new open looks again: the file can have changed.
        val parts = if (before != null && item.demux.streamRun != null) before.parts else {
            joinedParts(item, file).also { found -> known.update { (it.filter { old -> old.path != path } + Known(path, file.size, found)).takeLast(KNOWN_FILES) } }
        } ?: return null
        isUsed = true
        return JoinedMediaIo(file, parts)
    } finally {
        if (!isUsed) file.close()
    }
}

private suspend fun joinedParts(item: MediaItem, file: PlainFile): List<JoinedPart>? {
    val starts = findJoins(file) ?: return null
    val ends = starts.drop(1) + file.size
    return starts.zip(ends).map { (start, end) ->
        val slice = item.copy(
            io = MediaIoFactory { FilePartIo(openPlainFile(checkNotNull(FileUri.localPath(item.uri))) ?: error("the file is gone"), start, end) },
            demux = item.demux.copy(streamRun = null),
        )
        val lengthUs = try {
            openItem(slice, readsPackets = false).input.let { input -> try { input.durationMicros } finally { input.close() } }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            io.github.yuroyami.kiteplayer.KiteLog.log("KiteFFmpeg", "the part of ${item.label} at byte $start does not open alone: ${failure.message}")
            null
        }
        // With one part of no known length there is no timeline, and the file plays as it did.
        JoinedPart(start, end, lengthUs?.takeIf { it > 0 } ?: return null)
    }
}

private const val KNOWN_FILES = 8
