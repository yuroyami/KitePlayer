package io.github.yuroyami.kiteplayer.view

import android.util.AttributeSet

/** What a [KitePlayerView] shows its picture in (#1445). Chosen when the view is made. */
public enum class VideoSurfaceKind {
    /**
     * A `SurfaceView`: the system puts the picture on the screen itself, under the window. The best for
     * normal playback, and the default. It takes no rotation, and before Android 14 no alpha between 0
     * and 1.
     */
    Overlay,

    /**
     * A `TextureView`: the picture is drawn in the window like any other view, so it fades, turns and
     * clips with the views around it.
     *
     * It costs one more copy on the GPU for each frame, and its frames follow the window's drawing, so
     * their timing is looser. It shows no HDR, so an adaptive stream keeps its standard range variant.
     * It asks the display for no frame rate, whatever [KitePlayerView.displayRateMatch] says, and
     * [KitePlayerView.secure] does nothing: set `FLAG_SECURE` on the window instead.
     */
    Texture,
}

/** The kind that `surfaceKind="texture"` or `"overlay"` in a layout asks for. The attribute has no prefix. */
internal fun surfaceKindOf(attribute: String?): VideoSurfaceKind =
    VideoSurfaceKind.entries.firstOrNull { it.name.equals(attribute, ignoreCase = true) } ?: VideoSurfaceKind.Overlay

internal fun surfaceKindOf(attributes: AttributeSet?): VideoSurfaceKind =
    surfaceKindOf(attributes?.getAttributeValue(null, "surfaceKind"))
