package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.PictureColors
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.PictureOrientation
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlin.math.pow

/** A small copy of one picture: [columns] by [rows] points of it in RGBA, and how the viewer sees it (#1668). */
internal class PictureSample(
    val columns: Int,
    val rows: Int,
    val rgba: ByteArray,
    /** The part of the points the viewer sees, as shares of the copy: left, top, right and bottom. */
    private val left: Float,
    private val top: Float,
    private val right: Float,
    private val bottom: Float,
    private val rotationDegrees: Int,
    private val mirrored: Boolean,
) {
    /** The mean light of each field of a grid over the picture as it is shown. */
    fun colors(across: Int, down: Int): PictureColors {
        // Two points each way or more, and as many as the copy has under a field.
        val stepsX = maxOf(2, COLUMNS_FOR_STEPS / across)
        val stepsY = maxOf(2, COLUMNS_FOR_STEPS / down)
        val sum = FloatArray(3)
        return PictureColors(
            across, down,
            IntArray(across * down) { field ->
                sum.fill(0f)
                for (sy in 0 until stepsY) for (sx in 0 until stepsX) {
                    val from = pointAt((field % across + (sx + 0.5f) / stepsX) / across, (field / across + (sy + 0.5f) / stepsY) / down)
                    for (channel in 0 until 3) sum[channel] += LIGHT_OF_CODE[rgba[from + channel].toInt() and 0xFF]
                }
                argbOfLight(sum, stepsX * stepsY)
            },
        )
    }

    /** Where the point at ([shownX], [shownY]) of the picture on the screen, each from 0 to 1, begins in [rgba]. */
    private fun pointAt(shownX: Float, shownY: Float): Int {
        val flatX: Float
        val flatY: Float
        when (rotationDegrees) {
            90 -> { flatX = shownY; flatY = 1f - shownX }
            180 -> { flatX = 1f - shownX; flatY = 1f - shownY }
            270 -> { flatX = 1f - shownY; flatY = shownX }
            else -> { flatX = shownX; flatY = shownY }
        }
        val storedX = left + (if (mirrored) 1f - flatX else flatX) * (right - left)
        val storedY = top + flatY * (bottom - top)
        val column = (storedX * columns).toInt().coerceIn(0, columns - 1)
        val row = (storedY * rows).toInt().coerceIn(0, rows - 1)
        return (row * columns + column) * 4
    }

    private companion object {
        /** How many points a whole row or column of fields reads. */
        const val COLUMNS_FOR_STEPS: Int = 96
    }
}

/** The light of each 8-bit sRGB code, from 0 to 1. */
private val LIGHT_OF_CODE: FloatArray = FloatArray(256) { code ->
    val encoded = code / 255f
    if (encoded <= 0.04045f) encoded / 12.92f else ((encoded + 0.055f) / 1.055f).pow(2.4f)
}

/** The colour `0xFFRRGGBB` of the mean of [count] lights whose sum is [sum]. */
private fun argbOfLight(sum: FloatArray, count: Int): Int {
    var argb = 0xFF
    for (channel in 0 until 3) {
        val light = sum[channel] / count
        val encoded = if (light <= 0.0031308f) light * 12.92f else 1.055f * light.pow(1f / 2.4f) - 0.055f
        argb = (argb shl 8) or (encoded * 255f + 0.5f).toInt().coerceIn(0, 255)
    }
    return argb
}

/** The mean light of [argb], each `0xFFRRGGBB`. */
internal fun averageOf(argb: IntArray): Int {
    val sum = FloatArray(3)
    for (colour in argb) for (channel in 0 until 3) sum[channel] += LIGHT_OF_CODE[(colour shr (16 - 8 * channel)) and 0xFF]
    return argbOfLight(sum, argb.size)
}

/**
 * Hands small copies of the shown pictures to whoever listens (#1668), and does nothing while nobody does. [offer] and
 * [shown] run on the video scheduler's lane around the hand-over of a picture, the listeners on their own.
 */
internal class PictureSamples(private val nanos: () -> Long, private val scope: CoroutineScope) {

    class Listener(val intervalNanos: Long) {
        val samples = MutableSharedFlow<PictureSample>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val dueAt = atomic(Long.MIN_VALUE)
    }

    private val listeners = atomic(emptyList<Listener>())

    /** The copy of a picture that stays long, such as a cover, for a listener that comes later. */
    private val still = atomic<PictureSample?>(null)

    /** The viewer's turn and mirrors, which the copy of each picture is read with. */
    private val transform = atomic(VideoTransform.Identity)

    private val renderersTurn = atomic(false)

    /** A stream of copies, at most one each [intervalNanos]. [redraw] asks for a held picture once more. */
    fun follow(intervalNanos: Long, redraw: () -> Unit): Flow<PictureSample> = flow {
        val listener = Listener(intervalNanos)
        still.value?.let { listener.samples.tryEmit(it) }
        listeners.update { it + listener }
        try {
            if (listener.samples.replayCache.isEmpty()) redraw()
            emitAll(listener.samples)
        } finally {
            listeners.update { it - listener }
        }
    }

    fun turn(value: VideoTransform) {
        transform.value = value
    }

    /** Forgets the kept copy, when its picture leaves the screen. */
    fun clear() {
        still.value = null
    }

    /**
     * Takes the copy of [frame] while it is still the caller's. [stays] is true for a picture that no other follows soon,
     * and [always] while the player is paused, where the last picture of a drag must not be left out. Answers what only the
     * renderer can read, for [shown] after the hand-over, or null.
     */
    fun offer(frame: VideoFrame, stays: Boolean, always: Boolean): Facts? {
        still.value = null
        val now = nanos()
        val due = listeners.value.filter { always || stays || now >= it.dueAt.value }
        if (due.isEmpty() && !stays) return null
        val facts = Facts(frame.size.width, frame.size.height, frame.crop, PictureOrientation(frame.rotationDegrees, frame.mirrored), transform.value, due)
        for (listener in due) {
            // One interval after the last, so that the rate holds, and never in a burst after a wait.
            val last = listener.dueAt.value
            listener.dueAt.value = if (last == Long.MIN_VALUE || now - last > listener.intervalNanos) now + listener.intervalNanos else last + listener.intervalNanos
        }
        val rgba = frame.sampledRgba(COLUMNS, ROWS)
        if (rgba == null) return facts.takeIf { due.isNotEmpty() }
        val sample = facts.sampleOf(rgba, turned = false, cropped = false)
        if (stays) still.value = sample
        for (listener in due) listener.samples.tryEmit(sample)
        return null
    }

    /** Asks [renderer] for the copy that the frame itself could not give. One question at a time. */
    fun shown(facts: Facts, renderer: VideoRenderer) {
        if (!renderersTurn.compareAndSet(expect = false, update = true)) return
        val _ = scope.launch {
            try {
                val answer = renderer.sampleShown(COLUMNS, ROWS) ?: return@launch
                val sample = facts.sampleOf(answer.rgba, answer.isTurned, answer.isCropped)
                for (listener in facts.due) listener.samples.tryEmit(sample)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A Surface that left in between has no picture to read, and the next picture asks again.
            } finally {
                renderersTurn.value = false
            }
        }
    }

    /** What the copy of one picture means, read before the picture is handed over. */
    class Facts(
        private val width: Int,
        private val height: Int,
        private val crop: PictureCrop?,
        private val own: PictureOrientation,
        private val transform: VideoTransform,
        val due: List<Listener>,
    ) {
        /** [turned] and [cropped] say what the copy already has of the file's own turn and crop. */
        fun sampleOf(rgba: ByteArray, turned: Boolean, cropped: Boolean): PictureSample {
            val cut = crop?.takeIf { !cropped && !it.isEmpty && it.fits(width, height) }
            // The shares that the crop takes from each side of the copy: left, top, right and bottom.
            var sides = if (cut == null) FloatArray(4) else floatArrayOf(
                cut.left.toFloat() / width, cut.top.toFloat() / height, cut.right.toFloat() / width, cut.bottom.toFloat() / height,
            )
            if (turned) {
                if (own.mirrored) sides = floatArrayOf(sides[2], sides[1], sides[0], sides[3])
                repeat(((own.rotationDegrees % 360) + 360) % 360 / 90) { sides = floatArrayOf(sides[3], sides[0], sides[1], sides[2]) }
            }
            val shown = if (turned) transform.orient(0, false) else transform.orient(own.rotationDegrees, own.mirrored)
            return PictureSample(
                COLUMNS, ROWS, rgba, sides[0], sides[1], 1f - sides[2], 1f - sides[3], shown.rotationDegrees, shown.mirrored,
            )
        }
    }

    companion object {
        /** The points of a copy: about nine each way in a field of an 8 by 6 grid or more. */
        const val COLUMNS: Int = 128
        const val ROWS: Int = 72
    }
}
