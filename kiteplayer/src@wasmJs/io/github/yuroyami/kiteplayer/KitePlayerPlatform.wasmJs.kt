@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegAsyncMediaBackend
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.output.WebOutputBackend
import io.github.yuroyami.kiteffmpeg.FFmpeg
import io.github.yuroyami.kiteffmpeg.KiteFFmpegWeb

internal actual val platformKitePlayerDefaults: KitePlayerPlatformDefaults =
    WebKitePlayerPlatformDefaults

/**
 * The web stack: the FFmpeg backend over KiteFFmpeg's wasm build, paired with the web
 * clock and browser audio, with a silent paced fallback where Web Audio is absent.
 *
 * Availability asks a question no other platform has to. Everywhere else the codec is linked into
 * the binary and `FFmpeg.identity` can be read at any time; here it is a separate wasm module the
 * page fetches, so this reports Unavailable with the fix in the message until
 * `KiteFFmpegWeb.load` or `attach` has completed. That is deliberately not lazy-cached: a consumer
 * may load the codec after first asking, and a cached "unavailable" would be wrong forever.
 */
private object WebKitePlayerPlatformDefaults : KitePlayerPlatformDefaults {

    override val availability: KitePlayerAvailability
        get() {
            if (!KiteFFmpegWeb.isLoaded) {
                return KitePlayerAvailability.Unavailable(
                    "The KiteFFmpeg wasm module is not loaded. Call KiteFFmpegWeb.load(url), or " +
                        "attach(module) if a bundler rewrites your dynamic imports, and await it " +
                        "before creating a player.",
                )
            }
            return runCatching { FFmpeg.identity }.fold(
                onSuccess = { identity ->
                    if (identity.isAcceptable) {
                        KitePlayerAvailability.Available
                    } else {
                        KitePlayerAvailability.Unavailable(identity.provisioning)
                    }
                },
                onFailure = { failure ->
                    KitePlayerAvailability.Unavailable(
                        failure.message ?: "the KiteFFmpeg wasm module could not be read",
                    )
                },
            )
        }

    /**
     * Whether this browser has either feature `KitePlayerPictureInPicture` can use: the document
     * window, or the picture in picture of a video element. False in node, which has neither.
     */
    override val supportsPictureInPicture: Boolean
        get() = webHasPictureInPicture()

    // With an async codec module loaded, items are read through it and a network item plays (#906).
    override fun backendsOrNull(): Backends? = if (availability.isAvailable) {
        val reads = KiteWebModules.asyncRuntime
        Backends(
            backend = if (reads != null) KiteFFmpegAsyncMediaBackend(reads) else KiteFFmpegMediaBackend(),
            output = WebOutputBackend,
        )
    } else {
        null
    }
}

/** The two features `KitePlayerPictureInPicture.createOrNull` looks for, asked of the page's globals. */
@JsFun(
    "() => !!globalThis.documentPictureInPicture || " +
        "(typeof document !== 'undefined' && document.pictureInPictureEnabled === true)",
)
private external fun webHasPictureInPicture(): Boolean
