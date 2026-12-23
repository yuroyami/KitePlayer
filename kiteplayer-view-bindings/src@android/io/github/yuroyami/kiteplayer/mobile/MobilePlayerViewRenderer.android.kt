package io.github.yuroyami.kiteplayer.mobile

import android.view.Surface
import io.github.yuroyami.kiteplayer.DisplayRateMatch
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegVideoFrame
import io.github.yuroyami.kiteplayer.ffmpeg.SoftwareConverter
import io.github.yuroyami.kiteplayer.output.AndroidSurfaceVideoRenderer
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import io.github.yuroyami.kiteplayer.view.AndroidPlayerViewRenderer
import io.github.yuroyami.kiteplayer.view.AndroidPlayerViewRendererFactory
import io.github.yuroyami.kiteplayer.view.KitePlayerView

/** The default KiteFFmpeg/output adapter for an Android [KitePlayerView]. */
public object MobileAndroidPlayerViewRendererFactory : AndroidPlayerViewRendererFactory {
    override fun create(
        onOverlay: (SubtitleOverlay?) -> Unit,
        onVideoGeometry: (VideoSize, Int, PictureCrop?) -> Unit,
        onScaleMode: (VideoScale) -> Unit,
    ): AndroidPlayerViewRenderer = create(onOverlay, onVideoGeometry, onScaleMode, onTransform = null)

    override fun create(
        onOverlay: (SubtitleOverlay?) -> Unit,
        onVideoGeometry: (VideoSize, Int, PictureCrop?) -> Unit,
        onScaleMode: (VideoScale) -> Unit,
        onTransform: ((VideoTransform) -> Unit)?,
    ): AndroidPlayerViewRenderer = MobileAndroidPlayerViewRenderer(
        AndroidSurfaceVideoRenderer(
            convert = reusingConverter(),
            onOverlay = onOverlay,
            onVideoGeometry = onVideoGeometry,
            toneMapped = { frame -> SoftwareConverter.toneMapsHdr(frame.colorSpace) },
        ).also { it.onVideoTransform = onTransform },
        onScaleMode,
    )
}

/** Installs the default mobile renderer adapter without making the reusable View depend on it. */
public fun KitePlayerView.installMobileRenderer() {
    rendererFactory = MobileAndroidPlayerViewRendererFactory
}

private class MobileAndroidPlayerViewRenderer(
    private val delegate: AndroidSurfaceVideoRenderer,
    private val onScaleMode: (VideoScale) -> Unit,
) : AndroidPlayerViewRenderer, VideoRenderer by delegate {
    override val presentedFrames: Long get() = delegate.presentedFrames
    override val supersededFrames: Long get() = delegate.supersededFrames
    override val failedFrames: Long get() = delegate.failedFrames

    override fun setSurface(surface: Surface?) {
        delegate.setSurface(surface)
    }

    override fun setDisplayRefreshRate(hz: Float) {
        delegate.setDisplayRefreshRate(hz)
    }

    override fun setDisplayHdr(types: IntArray, headroom: Float) {
        delegate.setDisplayHdr(types, headroom)
    }

    override fun setDisplayRateMatch(match: DisplayRateMatch) {
        delegate.setDisplayRateMatch(match)
    }

    /**
     * The software path frames the picture itself; the MediaCodec path cannot, because the codec
     * writes straight into the Surface. So the view is told too, and it sizes that Surface.
     */
    override fun setScaleMode(mode: VideoScale) {
        delegate.setScaleMode(mode)
        onScaleMode(mode)
    }
}

/**
 * The converter one renderer uses, holding the arrays it converted the last frame with. The renderer
 * converts on its one worker and is done with the bytes of a picture when it asks for the next one, so
 * the arrays are free again by then.
 */
private fun reusingConverter(): (io.github.yuroyami.kiteplayer.spi.VideoFrame) -> ByteArray {
    val buffers = SoftwareConverter.Buffers()
    return { frame -> SoftwareConverter.toRgba(frame as KiteFFmpegVideoFrame, buffers) }
}
