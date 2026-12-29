package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.PictureOrientation
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.PictureArea
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import io.github.yuroyami.kiteplayer.subtitle.BitmapRegion
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Cuts edges from every picture before a renderer takes it (#1649): the ones an app names, or the black bars that
 * [BlackBars] finds. The cut goes on top of the crop that the file itself asks for, and renderers see one crop.
 *
 * [prepare] and [shown] run on the video scheduler's lane, the settings come from the actor.
 */
internal class PictureCut(private val nanos: () -> Long, private val scope: CoroutineScope) {
    /** The app's own cut, in stored pixels of what the file shows. It stands before the bars. */
    private val wanted = atomic<PictureCrop?>(null)
    private val findsBars = atomic(false)

    private val lock = SynchronizedObject()
    private val bars = BlackBars()
    private var dueAt = Long.MIN_VALUE
    private val renderersTurn = atomic(false)

    /** The film whose bars these are, so that a copy of the film before finds none in this one. */
    private val film = atomic<Any?>(null)

    private val cutNow = atomic<PictureCrop?>(null)

    /** What is cut from the picture handed over last, in its stored pixels, or null for nothing. */
    val current: PictureCrop? get() = cutNow.value

    fun crop(value: PictureCrop?) {
        wanted.value = value?.takeUnless { it.isEmpty }
    }

    fun findBars(on: Boolean) {
        if (findsBars.getAndSet(on) != on) reset()
    }

    private fun reset() = synchronized(lock) {
        bars.reset()
        dueAt = Long.MIN_VALUE
    }

    /**
     * Looks for bars in [frame], when that is due, and cuts it. Answers what only the renderer can read, for [shown].
     *
     * [film] tells the films of a queue apart, because the bars of each are its own. [isFlat] is false for a picture that
     * nothing can be cut from, such as a 360 degree film.
     */
    fun prepare(frame: VideoFrame, film: Any?, isFlat: Boolean): Question? {
        if (this.film.getAndSet(film) != film) reset()
        if (!isFlat) {
            cutNow.value = null
            return null
        }
        val wanted = wanted.value
        val looks = findsBars.value && wanted == null
        if (!looks && wanted == null) {
            cutNow.value = null
            return null
        }
        val question = if (looks) look(frame) else null
        val part = Part.of(frame)
        val cut = when {
            wanted != null -> wanted.takeIf { it.fits(part.width, part.height) }
            else -> synchronized(lock) { bars.bars }.takeUnless { it.isEmpty }?.let(part::cropOf)
        }
        val taken = cut?.takeUnless { it.isEmpty }
        cutNow.value = if (taken != null && frame.cropTo(part.with(taken))) taken else null
        return question
    }

    private fun look(frame: VideoFrame): Question? {
        val now = nanos()
        if (now < dueAt) return null
        dueAt = now + BlackBars.INTERVAL_NANOS
        val part = Part.of(frame)
        if (part.width < BlackBars.POINTS || part.height < BlackBars.POINTS) return null
        val question = Question(part, PictureOrientation(frame.rotationDegrees, frame.mirrored), film.value)
        val lines = frame.sampledRgba(BlackBars.POINTS, question.lines) ?: return question
        val stacks = frame.sampledRgba(question.stacks, BlackBars.POINTS) ?: return question
        take(question, lines, stacks)
        return null
    }

    /** Asks [renderer] for the copies that the frame could not give. The answer cuts the pictures after it. */
    fun shown(question: Question, renderer: VideoRenderer) {
        if (!renderersTurn.compareAndSet(expect = false, update = true)) return
        val _ = scope.launch {
            try {
                // A copy that is turned a quarter has the stored rows as its columns.
                val turned = question.own.isQuarterTurn
                val first = renderer.sampleShown(BlackBars.POINTS, question.lines) ?: return@launch
                if (first.isCropped) return@launch
                val lines = if (first.isTurned && turned) renderer.sampleShown(question.lines, BlackBars.POINTS) ?: return@launch else first
                val stacks = (if (first.isTurned && turned) renderer.sampleShown(BlackBars.POINTS, question.stacks)
                else renderer.sampleShown(question.stacks, BlackBars.POINTS)) ?: return@launch
                fun stored(rgba: ByteArray, columns: Int, rows: Int) = if (first.isTurned) asStored(rgba, columns, rows, question.own) else rgba
                take(question, stored(lines.rgba, BlackBars.POINTS, question.lines), stored(stacks.rgba, question.stacks, BlackBars.POINTS))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A Surface that left in between has no picture to read, and a later picture asks again.
            } finally {
                renderersTurn.value = false
            }
        }
    }

    private fun take(question: Question, lines: ByteArray, stacks: ByteArray) = synchronized(lock) {
        if (question.film != film.value) return@synchronized
        val part = question.part
        // Only what the file shows is looked at, so that the crop it asks for is no bar.
        val firstLine = part.top * question.lines / part.storedHeight
        val lastLine = ((part.top + part.height) * question.lines + part.storedHeight - 1) / part.storedHeight
        val firstStack = part.left * question.stacks / part.storedWidth
        val lastStack = ((part.left + part.width) * question.stacks + part.storedWidth - 1) / part.storedWidth
        val across = lastStack - firstStack
        val seenStacks = if (across == question.stacks) stacks else ByteArray(across * BlackBars.POINTS * 4).also { cut ->
            for (row in 0 until BlackBars.POINTS) {
                val from = (row * question.stacks + firstStack) * 4
                stacks.copyInto(cut, row * across * 4, from, from + across * 4)
            }
        }
        val seenLines = lines.copyOfRange(firstLine * BlackBars.POINTS * 4, lastLine * BlackBars.POINTS * 4)
        bars.look(seenLines, lastLine - firstLine, seenStacks, across)
    }

    /** One picture that waits for the renderer's copies. */
    class Question(val part: Part, val own: PictureOrientation, val film: Any?) {
        val lines: Int = minOf(part.storedHeight, MOST_POINTS)
        val stacks: Int = minOf(part.storedWidth, MOST_POINTS)
    }

    /** The part of a stored picture that its file shows. */
    class Part(val storedWidth: Int, val storedHeight: Int, private val own: PictureCrop?) {
        val left: Int = own?.left ?: 0
        val top: Int = own?.top ?: 0
        val width: Int = storedWidth - left - (own?.right ?: 0)
        val height: Int = storedHeight - top - (own?.bottom ?: 0)

        /** [bars] in pixels, even ones, so that the colour samples stay whole. */
        fun cropOf(bars: BarShares): PictureCrop {
            fun side(share: Float, of: Int) = (share * of + 0.5f).toInt() / 2 * 2
            return PictureCrop(
                top = side(bars.top, height), bottom = side(bars.bottom, height), left = side(bars.left, width), right = side(bars.right, width),
            )
        }

        fun with(cut: PictureCrop): PictureCrop = PictureCrop(
            top = top + cut.top, bottom = (own?.bottom ?: 0) + cut.bottom, left = left + cut.left, right = (own?.right ?: 0) + cut.right,
        )

        companion object {
            fun of(frame: VideoFrame): Part =
                Part(frame.size.width, frame.size.height, frame.crop?.takeIf { !it.isEmpty && it.fits(frame.size.width, frame.size.height) })
        }
    }

    private companion object {
        /** Every second row of a 4K picture is enough to find an edge. */
        const val MOST_POINTS: Int = 1920
    }
}

/** [rgba], a copy of a picture as it is shown, with the points where [columns] by [rows] of the stored picture have them. */
internal fun asStored(rgba: ByteArray, columns: Int, rows: Int, own: PictureOrientation): ByteArray {
    val stored = ByteArray(columns * rows * 4)
    val shownColumns = if (own.isQuarterTurn) rows else columns
    for (row in 0 until rows) for (column in 0 until columns) {
        val x = if (own.mirrored) columns - 1 - column else column
        val from = when (own.rotationDegrees) {
            90 -> x * shownColumns + (rows - 1 - row)
            180 -> (rows - 1 - row) * shownColumns + (columns - 1 - x)
            270 -> (columns - 1 - x) * shownColumns + row
            else -> row * shownColumns + x
        }
        rgba.copyInto(stored, (row * columns + column) * 4, from * 4, from * 4 + 4)
    }
    return stored
}

/** What [cut] of a stored picture takes from each side of it once it is mirrored and turned as [own] says. */
internal fun shownSidesOf(cut: PictureCrop, own: PictureOrientation): PictureCrop {
    var sides = if (own.mirrored) PictureCrop(top = cut.top, bottom = cut.bottom, left = cut.right, right = cut.left) else cut
    repeat(own.rotationDegrees / 90) {
        sides = PictureCrop(top = sides.left, bottom = sides.right, left = sides.bottom, right = sides.top)
    }
    return sides
}

/**
 * [cues] with each picture subtitle moved into the part that a cut leaves of its picture (#1649): discs often put their lines
 * into the black bar. [picture] is where the whole picture lies in an output of [width] by [height], past its edges where it
 * is cut. The pictures of one cue keep their places to each other.
 */
internal fun intoView(cues: List<SubtitleCue>, picture: PictureArea, width: Int, height: Int): List<SubtitleCue> = cues.map { cue ->
    if (cue !is SubtitleCue.Bitmap || cue.regions.isEmpty() || picture.width <= 0 || picture.height <= 0) return@map cue
    val canvas = cue.regions.first()
    if (canvas.canvasWidth <= 0 || canvas.canvasHeight <= 0) return@map cue
    val dx = shiftIntoView(cue.regions.minOf { it.x }, cue.regions.maxOf { it.x + it.width }, canvas.canvasWidth, picture.left, picture.width, width)
    val dy = shiftIntoView(cue.regions.minOf { it.y }, cue.regions.maxOf { it.y + it.height }, canvas.canvasHeight, picture.top, picture.height, height)
    if (dx == 0 && dy == 0) cue else cue.copy(
        regions = cue.regions.map { BitmapRegion(it.x + dx, it.y + dy, it.width, it.height, it.canvasWidth, it.canvasHeight, it.bitmap, it.forced) },
    )
}

/** How far a line from [from] to [to] on a canvas of [canvas] points moves to lie in what an output of [view] pixels shows of it. */
private fun shiftIntoView(from: Int, to: Int, canvas: Int, offset: Int, length: Int, view: Int): Int {
    val scale = length.toDouble() / canvas
    val first = ceil(maxOf(0, -offset) / scale).toInt()
    val last = floor(minOf(length, view - offset) / scale).toInt()
    return when {
        // It does not fit, so it stays where its author put it.
        to - from > last - first -> 0
        from < first -> first - from
        to > last -> last - to
        else -> 0
    }
}

/** This size without what [cut] takes from it. */
internal fun VideoSize.withoutEdges(cut: PictureCrop?): VideoSize = if (cut == null || !cut.fits(width, height)) this else cropped(cut)

/**
 * Takes what [sides] cut from a picture off the [margins] around the rest of it, in the order top, bottom, left and right. The
 * rest is [storageWidth] by [storageHeight] stored pixels, turned as shown, in an output of [width] by [height].
 */
internal fun addCutTo(margins: IntArray, sides: PictureCrop, width: Int, height: Int, storageWidth: Int, storageHeight: Int) {
    val across = (width - margins[2] - margins[3]).toDouble() / storageWidth
    val down = (height - margins[0] - margins[1]).toDouble() / storageHeight
    margins[0] -= (sides.top * down).roundToInt()
    margins[1] -= (sides.bottom * down).roundToInt()
    margins[2] -= (sides.left * across).roundToInt()
    margins[3] -= (sides.right * across).roundToInt()
}
