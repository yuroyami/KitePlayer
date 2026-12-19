@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.WebRgbaConverter
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlin.js.JsAny

/**
 * Paints this backend's video frames into a web destination as RGBA, inside the codec module.
 *
 * It holds a scratch buffer sized to the largest frame it has seen, 24.9 MB for 4K, and that memory
 * belongs to the codec module rather than to any collector that could reclaim it, so close it with
 * the renderer that owns it.
 */
public class KiteFFmpegWebPainter : AutoCloseable {

    /** Made at the first frame of the page's own codec module. The web worker's frames bring their RGBA with them (#568). */
    private var converter: WebRgbaConverter? = null

    /**
     * Converts [frame] into [destination], a JavaScript array the size of the frame's RGBA. False
     * for a frame from another backend, which the renderer counts as a drop.
     */
    public fun paint(frame: VideoFrame, destination: JsAny): Boolean = when (frame) {
        is AsyncWebVideoFrame -> frame.paintInto(destination)
        is KiteFFmpegVideoFrame -> (converter ?: WebRgbaConverter().also { converter = it }).copyInto(frame.frame, destination)
        else -> false
    }

    override fun close() {
        converter?.close()
        converter = null
    }
}
