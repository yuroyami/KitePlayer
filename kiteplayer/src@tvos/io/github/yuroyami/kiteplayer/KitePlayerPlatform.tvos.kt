package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.output.AppleOutputBackend

internal actual val platformKitePlayerDefaults: KitePlayerPlatformDefaults =
    TvosKitePlayerPlatformDefaults

/**
 * tvOS plays through the FFmpeg backend and the Apple output, as iOS does. It has no player view
 * yet, so the app draws with an Apple renderer of `kiteplayer-output`, and there is no picture in
 * picture.
 */
private object TvosKitePlayerPlatformDefaults : KitePlayerPlatformDefaults {
    override val availability: KitePlayerAvailability = KitePlayerAvailability.Available
    override val supportsPictureInPicture: Boolean = false

    override fun installViewDefaults() = Unit

    override fun viewsShowFramesOf(backend: io.github.yuroyami.kiteplayer.spi.MediaBackend): Boolean =
        backend is KiteFFmpegMediaBackend

    override fun backendsOrNull(): Backends = Backends(
        backend = KiteFFmpegMediaBackend(),
        output = AppleOutputBackend,
    )
}
