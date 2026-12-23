package io.github.yuroyami.kiteplayer.mobile

import io.github.yuroyami.kiteplayer.output.MetalVideoRenderer
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import io.github.yuroyami.kiteplayer.view.KitePlayerNSView
import io.github.yuroyami.kiteplayer.view.MacPlayerViewRendererFactory
import io.github.yuroyami.kiteplayer.view.PlayerViewRenderer
import platform.QuartzCore.CAMetalLayer

/** The default FFmpeg and Metal adapter for a [KitePlayerNSView]. */
public object DefaultMacPlayerViewRendererFactory : MacPlayerViewRendererFactory {
    override fun create(metalLayer: CAMetalLayer): PlayerViewRenderer =
        MacPlayerViewRenderer(MetalVideoRenderer(metalLayer, kiteFFmpegPictureResolver()))
}

private class MacPlayerViewRenderer(private val metal: MetalVideoRenderer) : PlayerViewRenderer, VideoRenderer by metal {
    override val presentedFrames: Long get() = metal.presentedFrames
    override val supersededFrames: Long get() = metal.supersededFrames
    override val failedFrames: Long get() = metal.failedFrames
}
