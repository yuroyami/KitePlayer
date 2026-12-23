@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.AppKit.NSView
import platform.CoreGraphics.CGColorCreateGenericGray
import platform.CoreGraphics.CGColorRelease
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSize
import platform.CoreGraphics.CGSizeMake
import platform.QuartzCore.CAMetalLayer
import platform.QuartzCore.CATransaction
import platform.QuartzCore.kCAGravityResizeAspect

/**
 * Shows a [KitePlayer]'s picture in a native macOS app (#1268).
 *
 * ```kotlin
 * val view = KitePlayerNSView()
 * window.contentView = view
 * view.player = player
 * ```
 *
 * The view keeps its Metal layer at its own size and at the resolution of its screen, through a
 * resize and a move to another display. While it is in no window it holds no renderer, and playback
 * goes on. It draws no controls. Picture in picture needs a sample buffer layer, so an app that wants
 * it hosts one, as `AppKitWindow` does.
 *
 * All members must be used from the main thread.
 */
public class KitePlayerNSView : NSView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0)) {

    private val metalLayer = CAMetalLayer()
    private val missingRenderer = MissingRendererNotice("KitePlayerNSView")

    private var presentedBefore = 0L
    private var supersededBefore = 0L
    private var failedBefore = 0L

    /**
     * The renderer adapter for this view, or null for [PlayerViewDefaults.rendererFactory], which the
     * `kiteplayer` module sets. A view with neither shows no picture and logs that once.
     */
    public var rendererFactory: MacPlayerViewRendererFactory? = null
        set(value) {
            if (field === value) return
            field = value
            bind(fresh = true)
        }

    /** The renderer at work, and the player it is attached to. */
    private var renderer: PlayerViewRenderer? = null
    private var rendererOwner: KitePlayer? = null

    /**
     * Gives the player a renderer while there is a player and a window, and takes it back otherwise.
     * [fresh] makes a new one even when nothing of that changed.
     */
    private fun bind(fresh: Boolean = false) {
        val wanted = player.takeIf { window != null }
        if (!fresh && wanted === rendererOwner) return
        release()
        if (wanted == null) return
        rendererOwner = wanted
        val made = (rendererFactory ?: PlayerViewDefaults.rendererFactory ?: run { missingRenderer.note(); null })
            ?.create(metalLayer) ?: return
        renderer = made
        tellViewport(made)
        try {
            wanted.attachRenderer(made)
            withoutAnimation { metalLayer.hidden = false }
        } catch (refused: IllegalStateException) {
            // A closed player refuses every command, and the view then shows nothing.
            closeRenderer(made)
            if (!closedPlayerRefusal(refused)) throw refused
        }
    }

    private fun release() {
        val old = renderer
        val owner = rendererOwner
        rendererOwner = null
        if (old == null) return
        try {
            owner?.detachRenderer(expected = old)
        } catch (_: IllegalStateException) {
            // Closing the player first is the ordinary order, and it detached everything already.
        }
        closeRenderer(old)
    }

    private fun closeRenderer(old: PlayerViewRenderer) {
        renderer = null
        try {
            old.close()
        } finally {
            presentedBefore += old.presentedFrames
            supersededBefore += old.supersededFrames
            failedBefore += old.failedFrames
        }
    }

    /** The player whose picture this view shows, or null for none. Playback does not depend on it. */
    public var player: KitePlayer? = null
        set(value) {
            if (field === value) return
            field = value
            bind()
            if (value == null) {
                // The layer keeps its last picture, and a player set later must not start behind it.
                withoutAnimation { metalLayer.hidden = true }
            }
        }

    /** What VoiceOver calls this view. English by default; pass a translated one. */
    public var accessibilityVideoLabel: String = DEFAULT_VIDEO_ACCESSIBILITY_LABEL
        set(value) {
            field = value
            setAccessibilityLabel(value)
        }

    /** Frames delivered to this view, across every renderer it had. */
    public val presentedFrames: Long get() = presentedBefore + (renderer?.presentedFrames ?: 0L)

    /** Frames replaced by a newer one before they could be shown. */
    public val supersededFrames: Long get() = supersededBefore + (renderer?.supersededFrames ?: 0L)

    /** Frames that could not be shown for another reason. */
    public val failedFrames: Long get() = failedBefore + (renderer?.failedFrames ?: 0L)

    init {
        setWantsLayer(true)
        val black = CGColorCreateGenericGray(0.0, 1.0)
        layer?.backgroundColor = black
        CGColorRelease(black)
        // The picture kept while a resize settles keeps its shape instead of being stretched.
        metalLayer.contentsGravity = kCAGravityResizeAspect
        metalLayer.hidden = true
        layer?.addSublayer(metalLayer)
        setAccessibilityElement(true)
        setAccessibilityLabel(accessibilityVideoLabel)
    }

    override fun setFrameSize(newSize: CValue<CGSize>) {
        super.setFrameSize(newSize)
        placeLayer()
    }

    override fun viewDidChangeBackingProperties() {
        super.viewDidChangeBackingProperties()
        placeLayer()
    }

    override fun viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        placeLayer()
        bind()
    }

    /** Puts the layer over the whole view, with a drawable in the pixels of its screen. */
    private fun placeLayer() {
        val scale = window?.backingScaleFactor ?: metalLayer.contentsScale
        withoutAnimation {
            metalLayer.frame = bounds
            metalLayer.contentsScale = scale
            metalLayer.drawableSize = bounds.useContents {
                CGSizeMake((size.width * scale).coerceAtLeast(1.0), (size.height * scale).coerceAtLeast(1.0))
            }
        }
        renderer?.let(::tellViewport)
    }

    private fun tellViewport(renderer: PlayerViewRenderer) {
        bounds.useContents {
            renderer.setViewport(size.width.toInt(), size.height.toInt(), metalLayer.contentsScale.toFloat())
        }
    }

    private inline fun withoutAnimation(change: () -> Unit) {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        try {
            change()
        } finally {
            CATransaction.commit()
        }
    }
}
