package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteffmpeg.FFmpeg
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.mobile.DefaultMacPlayerViewRendererFactory
import io.github.yuroyami.kiteplayer.output.AppleOutputBackend
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.view.PlayerViewDefaults
import platform.AVKit.AVPictureInPictureController

internal actual val platformKitePlayerDefaults: KitePlayerPlatformDefaults =
    MacosKitePlayerPlatformDefaults

/**
 * The macOS native stack: the FFmpeg backend paired with the CoreAudio sink and the CoreText
 * subtitle rasterizer.
 *
 * Availability is FFmpeg's own identity gate, the same question the backend asks at the first open.
 * The picture shows in a `KitePlayerNSView`, or through a renderer from `kiteplayer-output` that the
 * application attaches to the player.
 */
private object MacosKitePlayerPlatformDefaults : KitePlayerPlatformDefaults {
    override val availability: KitePlayerAvailability by lazy {
        val identity = FFmpeg.identity
        if (identity.isAcceptable) {
            KitePlayerAvailability.Available
        } else {
            KitePlayerAvailability.Unavailable(identity.provisioning)
        }
    }

    /**
     * The system's own answer. The window also needs the sample buffer surface: an `AppKitWindow`
     * built with it, a `SampleBufferVideoRenderer` over its layer, and a
     * `KitePlayerPictureInPicture` over the same layer.
     */
    override val supportsPictureInPicture: Boolean
        get() = AVPictureInPictureController.isPictureInPictureSupported()

    override fun backendsOrNull(): Backends? = if (availability.isAvailable) {
        Backends(backend = KiteFFmpegMediaBackend(), output = AppleOutputBackend)
    } else {
        null
    }

    override fun installViewDefaults() {
        if (PlayerViewDefaults.rendererFactory == null) {
            PlayerViewDefaults.rendererFactory = DefaultMacPlayerViewRendererFactory
        }
    }

    override fun viewsShowFramesOf(backend: MediaBackend): Boolean = backend is KiteFFmpegMediaBackend
}
