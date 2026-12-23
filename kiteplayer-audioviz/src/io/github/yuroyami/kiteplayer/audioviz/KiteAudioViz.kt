package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSurface
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * Draws the sound the player is playing, with the drawing, palette and director in [state].
 *
 * Show it instead of the video when [isAudioOnly] is true. [post] lays the finishing pass over the
 * drawing: glow, darker corners and grain.
 *
 * One [state] may be shown by several views, a mini player beside a full one (#674). The largest of
 * them draws, and the others show its picture, finishing pass included, scaled to cover them. When
 * the view that draws leaves, the largest one left goes on with the same picture (#950).
 */
@Composable
public fun KiteAudioViz(state: AudioVizState, modifier: Modifier = Modifier, post: Boolean = true) {
    // The largest view leads the state: it steps and draws its drawings, and the others show what it
    // drew. The lead follows the live views, so when that view leaves, another takes it over (#950).
    val view = remember(state) { ShownView(state) }
    val leads by remember(state, view) { derivedStateOf { ShownStates.leads(state, view) } }
    val alone by remember(state) { derivedStateOf { ShownStates.count(state) <= 1 } }
    val sized = modifier.onSizeChanged {
        view.area = it.width.toLong() * it.height
        state.wake()
    }
    if (!leads) {
        MirroredSurface(state, sized)
        return
    }
    // Once per state and display frame: a second loop allocated a second blended frame, and the
    // event cursor gave the frame's events to the first call alone (#950).
    // A hidden picture needs no analysis, unless a browser shows its tiles over it (#1304).
    if (state.visible || state.browsers > 0) {
        LaunchedEffect(state) {
            while (true) {
                withFrameNanos { state.nextFrame(it) }
                // The clock of a paused player has no event to wait for, so it is asked now and then.
                while (state.resting && !state.movedOn()) delay(REST_POLL_MILLIS)
            }
        }
        LaunchedEffect(
            state.boundFeed, state.drawing, state.directed, state.palette, state.switches, state.reducedMotion,
            state.visible, state.framesPerSecond, state.displayDelay, post, state.browsers,
        ) { state.wake() }
    }
    // The surface below tells the feed what its drawings read, and the analyser fills only that (#949).
    CompositionLocalProvider(LocalAnalyserFeed provides state.boundFeed) {
        VizSurface(
            director = if (state.directed) state.director else null,
            drawing = state.drawing,
            memory = state.surface,
            // This surface may draw less often than the display refreshes, so it reads through a source
            // of its own. Reading state.frame would lose the events of the display frames it skips.
            frame = { state.surfaceSource.take() },
            palette = state.palette,
            modifier = if (alone) sized else sized.then(sharedPicture(state)),
            future = state.future,
            post = post,
            switches = state.switches,
            stats = state.stats,
            quality = state.quality,
            reducedMotion = state.reducedMotion,
            visible = state.visible,
            framesPerSecond = state.framesPerSecond,
            rest = { state.awaitMotion() },
        )
    }
}

/** Returns at once with false while the picture moves, and otherwise with true when it moves again. */
internal suspend fun AudioVizState.awaitMotion(): Boolean {
    if (!resting) return false
    snapshotFlow { resting }.first { !it }
    return true
}

/** How often a picture at rest looks whether the player goes on, short enough that nobody sees the wait. */
private const val REST_POLL_MILLIS = 50L

/** Records each frame of the leading view of [state], for [MirroredSurface] to show. */
@Composable
private fun sharedPicture(state: AudioVizState): Modifier {
    val picture = rememberGraphicsLayer()
    DisposableEffect(state, picture) {
        state.surface.picture = picture
        onDispose { if (state.surface.picture === picture) state.surface.picture = null }
    }
    return Modifier.drawWithContent {
        state.surface.clock.tick
        picture.record { this@drawWithContent.drawContent() }
        drawLayer(picture)
    }
}

/**
 * A further view of [state] (#674): the picture of the leading view, scaled to cover this one. A
 * drawing keeps a history and a form of its own, so a copy of it showed another picture (#1203).
 */
@Composable
private fun MirroredSurface(state: AudioVizState, modifier: Modifier) {
    val background = state.palette.background
    Canvas(modifier.fillMaxSize()) {
        val quality = state.quality
        val started = quality.now()
        // Each step of the leading view redraws this one.
        state.surface.clock.tick
        val picture = state.surface.picture
        drawRect(background)
        if (picture == null || picture.isReleased || picture.size.width <= 0 || picture.size.height <= 0) return@Canvas
        val wide = picture.size.width.toFloat()
        val tall = picture.size.height.toFloat()
        val scale = maxOf(size.width / wide, size.height / tall)
        clipRect {
            withTransform({
                translate((size.width - wide * scale) / 2f, (size.height - tall * scale) / 2f)
                scale(scale, scale, Offset.Zero)
            }) { drawLayer(picture) }
        }
        // Part of the same frame, so the governor decides on what all the views cost together.
        quality.charge(quality.now() - started, 0)
    }
}

/**
 * One view of a state while its composition holds it (#950). It counts from the moment Compose
 * keeps the composition, and stops counting when Compose forgets it or abandons a composition that
 * never applied, which a registration made during composition and undone in a disposal missed.
 */
internal class ShownView(private val state: AudioVizState) : RememberObserver {
    /** Its size in square pixels, 0 before the first layout. */
    var area by mutableLongStateOf(0L)

    override fun onRemembered() = ShownStates.add(state, this)
    override fun onForgotten() = ShownStates.remove(state, this)
    override fun onAbandoned() = ShownStates.remove(state, this)
}

/**
 * The views that show each state now, in the order they arrived, so that only one draws the state's
 * drawings (#674). Snapshot state, so a view recomposes when the lead passes to it.
 */
internal object ShownStates {
    private val shown = mutableStateMapOf<AudioVizState, List<ShownView>>()

    fun add(state: AudioVizState, view: ShownView) {
        val views = shown[state].orEmpty()
        if (views.none { it === view }) shown[state] = views + view
    }

    fun remove(state: AudioVizState, view: ShownView) {
        val left = (shown[state] ?: return).filterNot { it === view }
        if (left.isEmpty()) shown.remove(state) else shown[state] = left
    }

    /**
     * Whether [view] leads [state]: it is the largest of its views, the first of them when several
     * are, or it is not counted yet and no view is, as when it is composed for the first time and alone.
     */
    fun leads(state: AudioVizState, view: ShownView): Boolean {
        val views = shown[state].orEmpty()
        return if (views.any { it === view }) views.maxBy { it.area } === view else views.isEmpty()
    }

    /** The views of [state] now, for a test. */
    fun count(state: AudioVizState): Int = shown[state]?.size ?: 0
}
