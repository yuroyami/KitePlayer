package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.SubtitleTypesetter
import io.github.yuroyami.kiteplayer.spi.TypesetFrame
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.SubtitleSafeArea
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.Job

/** One mutation of the typesetter, staged on the actor and applied on the raster lane. */
internal sealed interface TypesetOp {
    class Header(val bytes: ByteArray) : TypesetOp
    class Document(val bytes: ByteArray) : TypesetOp
    class Font(val name: String, val data: ByteArray) : TypesetOp
    class Event(val payload: ByteArray, val startMillis: Long, val durationMillis: Long) : TypesetOp
    data object Clear : TypesetOp
}

/**
 * What one render should draw: the position, the geometry, and the cues the typesetter does NOT
 * own (the secondary lane, bitmap cues), which the platform rasterizer still draws beside it.
 */
internal class TypesetRequest(
    val timeMillis: Long,
    val frame: TypesetFrame,
    val otherCues: List<SubtitleCue>,
    /** The viewer's override, for [otherCues] and for the dialogue of the typeset track (#1350). */
    val style: SubtitleStyleOverride?,
    /** The safe area [otherCues] are laid out in; the typeset track keeps its author's placement. */
    val otherSafeArea: SubtitleSafeArea,
    /** The lane epoch this request belongs to; a withdrawal bumps it and orphans the request. */
    val epoch: Long,
)

/**
 * The typesetting half of one session: the engine, its staged mutations and the render job.
 *
 * Two threads touch it and they never share a field without a fence. The actor stages mutations
 * and posts requests; the raster lane applies the mutations, renders and publishes. Requests
 * COALESCE: the newest replaces an unrendered older one, so a slow render never builds a queue,
 * and the loop protocol in [PlaybackCore] guarantees a request posted while the job is winding
 * down is still rendered rather than lost.
 */
internal class TypesetLane(
    /** Which track this lane draws, `stream:<index>` or `external:<id>`, so a refresh can tell "same". */
    val key: String,
    val providerId: String,
    /** Makes the engine, or answers null where this build has none. Called once, on the raster lane. */
    private val create: () -> SubtitleTypesetter?,
    /** Set while an app's filter can change the lines: the engine then gives each event when it is due (#1638). Actor only. */
    val held: HeldEvents? = null,
) {
    /**
     * Raster lane only. Made by the first draw, because the first one of a process loads a native
     * library, which took the actor over 100 ms on a desktop, in the open or while a film played.
     */
    private var typesetter: SubtitleTypesetter? = null

    private val lock = SynchronizedObject()
    private var staged = ArrayList<TypesetOp>()

    /** The newest unrendered request, or null. Set by the actor, taken by the raster lane. */
    val requested = atomic<TypesetRequest?>(null)

    /** True while the render job owns the lane. The CAS on it is the whole handover protocol. */
    val running = atomic(false)

    /** Bumped by the actor on withdrawal and close; a request from an older epoch never publishes. */
    val epoch = atomic(0L)

    /** Set by the raster lane when the engine threw; the actor then falls back to the Kotlin tier. */
    val failed = atomic<Throwable?>(null)

    /** Raster lane only: what the typesetter drew last, whether for the glass or for a capture. */
    private var drawn: List<OverlayImage> = emptyList()

    /** Raster lane only: true when [drawn] may be a capture's, so "unchanged" says nothing of the glass. */
    private var captured = false
    private var closed = false

    /** Raster lane only: the viewer's style the typesetter was told last (#1350). */
    private var styled: SubtitleStyleOverride? = null

    /** The images of the last render that changed something, kept so unchanged frames republish them. */
    var lastImages: List<OverlayImage> = emptyList()

    /** Raster lane only: the other cues drawn last time, so a changed secondary lane republishes alone. */
    var publishedOthers: List<SubtitleCue>? = null

    /** Raster lane only: the safe area the other cues were drawn in last time, for the same reason. */
    var publishedSafeArea: SubtitleSafeArea? = null

    /** Raster lane only: the viewer's style the other cues were drawn in last time (#1346). */
    var publishedStyle: SubtitleStyleOverride? = null

    /** Actor only: what the last request asked for, to skip a pass that would ask the same. */
    var lastRequestMillis: Long = Long.MIN_VALUE
    var lastRequestFrame: TypesetFrame? = null
    var lastRequestOthers: List<SubtitleCue>? = null
    var lastRequestSafeArea: SubtitleSafeArea? = null
    var lastRequestStyle: SubtitleStyleOverride? = null

    /** The render job, actor-owned like every other session job. */
    var job: Job? = null

    /** True once this lane has put images on the glass, so a withdrawal knows to clear them. */
    val published = atomic(false)

    fun stage(op: TypesetOp) {
        synchronized(lock) { staged += op }
    }

    fun hasStaged(): Boolean = synchronized(lock) { staged.isNotEmpty() }

    /**
     * Raster lane only. Applies everything staged, then renders. Null means the picture is what
     * it was; a list is what the glass should show now.
     */
    fun renderNow(request: TypesetRequest): List<OverlayImage>? {
        val answered = draw(request.timeMillis, request.frame, request.style)
        // After a capture "unchanged" speaks of the captured picture, which the glass never showed.
        val shown = if (captured) drawn else answered
        captured = false
        return shown
    }

    /**
     * Raster lane only: the picture at [timeMillis] on a [frame] of a capture's own size (#1349). The
     * next render for the screen sets its own frame back. Empty once the lane is closed, or when the
     * typesetter fails: a capture is not worth the track.
     */
    fun captureNow(timeMillis: Long, frame: TypesetFrame, style: SubtitleStyleOverride?): List<OverlayImage> {
        if (closed) return emptyList()
        captured = true
        return try {
            draw(timeMillis, frame, style)
            drawn
        } catch (failure: Exception) {
            emptyList()
        }
    }

    private fun draw(timeMillis: Long, frame: TypesetFrame, style: SubtitleStyleOverride?): List<OverlayImage>? {
        val typesetter = typesetter ?: (create() ?: error("no engine for this platform")).also { typesetter = it }
        val ops = synchronized(lock) {
            val taken = staged
            staged = ArrayList()
            taken
        }
        ops.forEach { op ->
            when (op) {
                is TypesetOp.Header -> typesetter.openTrack(op.bytes)
                is TypesetOp.Document -> typesetter.openDocument(op.bytes)
                is TypesetOp.Font -> typesetter.addFont(op.name, op.data)
                is TypesetOp.Event -> typesetter.addEvent(op.payload, op.startMillis, op.durationMillis)
                TypesetOp.Clear -> typesetter.clearEvents()
            }
        }
        if (style != styled) {
            styled = style
            typesetter.setStyleOverride(style)
        }
        return typesetter.render(timeMillis, frame)?.also { drawn = it }
    }

    /** Raster lane only, after the job has ended. */
    fun close() {
        closed = true
        typesetter?.close()
    }
}

/** Whether a container codec name is one the typesetter owns. */
internal fun isTypesetCodec(codec: String?): Boolean =
    codec.equals("ass", ignoreCase = true) || codec.equals("ssa", ignoreCase = true)

/**
 * The space between a surface and the picture drawn on it, as (top, bottom, left, right) margins.
 *
 * [VideoScale.Fit] leaves bars, which are positive margins. [VideoScale.Fill] crops the picture, and
 * the part cut off on a side is a negative margin (#1343): libass then keeps the shape of the script
 * and its place on the picture, and moves ordinary dialogue into the part that shows.
 * [VideoScale.Stretch] pulls the script as it pulls the picture, so it has none.
 */
internal fun fittedMargins(
    surfaceWidth: Int,
    surfaceHeight: Int,
    videoWidth: Int,
    videoHeight: Int,
    scale: VideoScale,
): IntArray {
    if (scale == VideoScale.Stretch || videoWidth <= 0 || videoHeight <= 0) return IntArray(4)
    // In Long: a 4K frame against a 4K surface multiplies past Int on the cross terms.
    val surfaceWide = surfaceWidth.toLong() * videoHeight.toLong() > videoWidth.toLong() * surfaceHeight.toLong()
    // The picture is bound by the height on a wider surface when it fits, and by the width when it fills.
    return if (surfaceWide == (scale == VideoScale.Fit)) {
        val shownWidth = (videoWidth.toLong() * surfaceHeight.toLong() / videoHeight.toLong()).toInt()
        val bar = surfaceWidth - shownWidth
        intArrayOf(0, 0, bar / 2, bar - bar / 2)
    } else {
        val shownHeight = (videoHeight.toLong() * surfaceWidth.toLong() / videoWidth.toLong()).toInt()
        val bar = surfaceHeight - shownHeight
        intArrayOf(bar / 2, bar - bar / 2, 0, 0)
    }
}
