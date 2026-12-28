package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.coroutines.await
import kotlin.js.Promise

/** The browser answers, and calls a picture that its chip decodes power efficient (#1695). */
internal actual suspend fun platformDecodesInHardware(codec: String, decoder: String, width: Int, height: Int): Boolean? =
    when (decodesEfficiently("video/mp4; codecs=\"$codec\"", width, height, width.toDouble() * height * 3).await<JsNumber>().toInt()) {
        1 -> true
        0 -> false
        else -> null
    }

/** 1 for yes, 0 for no and -1 when the browser has no answer. */
@JsFun(
    """(type, width, height, bitrate) => {
    const asks = globalThis.navigator && globalThis.navigator.mediaCapabilities;
    if (!asks || !asks.decodingInfo) return Promise.resolve(-1);
    const video = { contentType: type, width: width, height: height, bitrate: bitrate, framerate: 30 };
    return asks.decodingInfo({ type: "media-source", video: video }).then(a => (a.supported && a.powerEfficient ? 1 : 0), () => -1);
}""",
)
private external fun decodesEfficiently(type: String, width: Int, height: Int, bitrate: Double): Promise<JsNumber>
