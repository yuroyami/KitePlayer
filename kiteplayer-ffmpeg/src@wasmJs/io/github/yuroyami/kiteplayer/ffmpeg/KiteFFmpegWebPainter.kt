@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.FrameInfo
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
    public fun paint(frame: VideoFrame, destination: JsAny): Boolean {
        // Read first: an asynchronous frame may give its picture away.
        val wide = frame.colorSpace.isWideStandardRange
        val size = frame.size
        val painted = when (frame) {
            is AsyncWebVideoFrame -> frame.paintInto(destination)
            is KiteFFmpegVideoFrame -> (converter ?: WebRgbaConverter().also { converter = it }).copyInto(frame.frame, destination)
                .also { if (it) dropAlpha(frame.frame.info, destination) }
            else -> false
        }
        // The module's converter changes the primaries of HDR alone (#1404).
        if (painted && wide) {
            wideToStandard(gamutTables ?: makeGamutTables().also { gamutTables = it }, destination, size.width * size.height * 4)
        }
        return painted
    }

    private var gamutTables: JsAny? = null

    override fun close() {
        converter?.close()
        converter = null
    }
}

/**
 * Makes the RGBA of a picture with an alpha plane opaque, as every other target draws it. A
 * transparent WebM would show the page through the picture otherwise.
 */
internal fun dropAlpha(info: FrameInfo, rgba: JsAny) {
    if (info.pixelFormat.name.startsWith("yuva")) fillAlpha(rgba, info.width * info.height * 4)
}

@JsFun("(rgba, length) => { for (let at = 3; at < length; at += 4) rgba[at] = 255; }")
private external fun fillAlpha(rgba: JsAny, length: Int)

/**
 * The two tables of [StandardGamut]: a byte to light, and light to a byte. The second is the table of
 * [LightBytes], read by the first bits of the light, so both sides cut each byte at the same light.
 */
@JsFun(
    """() => {
      const toLight = (v) => v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
      const decode = new Float32Array(256), encode = new Uint8Array(20 << 10);
      for (let c = 0; c < 256; c++) decode[c] = toLight(c / 255);
      const light = new Float32Array(1), bits = new Int32Array(light.buffer);
      let entry = 0;
      for (let byte = 1; byte < 256; byte++) {
        const from = toLight((byte - 0.5) / 255);
        for (; entry < encode.length; entry++) {
          bits[0] = ((entry + (107 << 10)) << 13) | (1 << 12);
          if (light[0] >= from) break;
          encode[entry] = byte - 1;
        }
      }
      encode.fill(255, entry);
      return { decode, encode };
    }""",
)
internal external fun makeGamutTables(): JsAny

/**
 * [StandardGamut] over the first [length] bytes of a JavaScript array of RGBA. In JavaScript because
 * a loop over pixels costs several times more on this side of the boundary. Each step is rounded to
 * 32 bits, as the Kotlin law rounds it.
 */
@JsFun(
    """(tables, rgba, length) => {
      const { decode, encode } = tables, f = Math.fround;
      const light = new Float32Array(1), bits = new Int32Array(light.buffer), last = encode.length - 1;
      const rr = f(1.6605), rg = f(0.5876), rb = f(0.0728), gr = f(-0.1246), gg = f(1.1329), gb = f(0.0083);
      const br = f(-0.0182), bg = f(0.1006), bb = f(1.1187);
      const byte = (value) => {
        light[0] = value;
        const at = (bits[0] >> 13) - (107 << 10);
        return encode[at < 0 ? 0 : at > last ? last : at];
      };
      for (let at = 0; at < length; at += 4) {
        const r = rgba[at], g = rgba[at + 1], b = rgba[at + 2];
        if (r === g && g === b) continue;
        const lr = decode[r], lg = decode[g], lb = decode[b];
        rgba[at] = byte(f(f(f(rr * lr) - f(rg * lg)) - f(rb * lb)));
        rgba[at + 1] = byte(f(f(f(gr * lr) + f(gg * lg)) - f(gb * lb)));
        rgba[at + 2] = byte(f(f(f(br * lr) - f(bg * lg)) + f(bb * lb)));
      }
    }""",
)
internal external fun wideToStandard(tables: JsAny, rgba: JsAny, length: Int)
