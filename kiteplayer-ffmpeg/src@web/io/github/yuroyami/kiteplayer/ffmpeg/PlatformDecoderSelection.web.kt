package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteffmpeg.DecoderId

/**
 * Software only: this names the decoders of FFmpeg, which is WebAssembly here and has no hardware
 * route, and on js KiteFFmpeg has no decoder at all. The browser's own decoder is WebCodecs, and the
 * renderer offers that one ahead of FFmpeg's through `webCodecsDecoderFactory` (#642).
 */
internal actual fun platformDecoderSelection(codec: String, policy: HwdecPolicy): DecoderSelection =
    decoderSelection(policy, route = null)

/**
 * The browser's audio decoder is WebCodecs `AudioDecoder`, which is not an FFmpeg decoder name.
 * It would come as a decoder of its own, not as a name handed to this one.
 */
internal actual fun platformAudioDecoder(codec: String): DecoderId? = null
