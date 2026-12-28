package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteffmpeg.DecoderId

/**
 * Native Linux decodes every codec in software, by choice. KiteFFmpeg has VA-API there, and the desktop
 * JVM uses it through `linuxRoutes` (#695). This target has no output of its own that could show a
 * hardware frame, and no route has run on a GPU here, so it claims none. A route would go here.
 */
internal actual fun platformDecoderSelection(codec: String, policy: HwdecPolicy): DecoderSelection =
    decoderSelection(policy, route = null)

/**
 * Linux has no platform audio decoder: there is no OS codec service to name.
 */
internal actual fun platformAudioDecoder(codec: String): DecoderId? = null

/** Every codec decodes on the processor here (#1695). */
internal actual suspend fun platformDecodesInHardware(codec: String, decoder: String, width: Int, height: Int): Boolean? = false
