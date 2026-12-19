package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.mobile.MobileApplePlayerViewRendererFactory
import io.github.yuroyami.kiteplayer.output.AppleOutputBackend
import io.github.yuroyami.kiteplayer.view.PlayerViewDefaults

internal actual val platformKitePlayerDefaults: KitePlayerPlatformDefaults =
    TvosKitePlayerPlatformDefaults

/**
 * tvOS plays through the FFmpeg backend and the Apple output, as iOS does. `KitePlayerUIView` shows
 * the picture, with controls for the focus engine and the remote. There is no picture in picture.
 */
private object TvosKitePlayerPlatformDefaults : KitePlayerPlatformDefaults {
    override val availability: KitePlayerAvailability = KitePlayerAvailability.Available
    override val supportsPictureInPicture: Boolean = false

    override fun installViewDefaults() {
        if (PlayerViewDefaults.rendererFactory == null) {
            PlayerViewDefaults.rendererFactory = MobileApplePlayerViewRendererFactory
        }
    }

    override fun viewsShowFramesOf(backend: io.github.yuroyami.kiteplayer.spi.MediaBackend): Boolean =
        backend is KiteFFmpegMediaBackend

    override fun backendsOrNull(): Backends = Backends(
        backend = KiteFFmpegMediaBackend(),
        output = AppleOutputBackend,
    )
}
