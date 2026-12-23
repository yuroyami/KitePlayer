@file:OptIn(ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.compose

import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoAdjustments
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VideoTransform
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.JsFun
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

/** A picture above the largest texture of the GPU is drawn smaller, not left out (#1444). */
class WebTextureLimitTest {

    @Test
    fun aPictureAboveTheTextureLimitIsDrawnSmaller() {
        val gl = limitedGl(CANVAS, CANVAS, LIMIT) ?: fail("this browser gives no WebGL2 context")
        val pass = WebGlVideoPass(gl)
        try {
            pass.failure?.let { fail("the web pass could not start: $it") }
            val picture = WebStagedPicture(
                generation = 1,
                pixels = redThenBlue(SIDE),
                size = VideoSize(SIDE, SIDE),
                rotationDegrees = 0,
                mirrored = false,
                crop = null,
                dim = 1f,
                pts = Pts(0),
            )
            pass.draw(CANVAS, CANVAS, picture, null, WebLook(VideoScale.Fit, VideoTransform.Identity, VideoAdjustments.Identity, 0))
            assertNull(pass.uploadFailure)
            assertEquals(LIMIT, textureAsked(gl), "the texture is not the largest the GPU takes")
            assertEquals("255,0,0", limitedGlPixel(gl, CANVAS / 4, CANVAS / 2))
            assertEquals("0,0,255", limitedGlPixel(gl, CANVAS * 3 / 4, CANVAS / 2))
        } finally {
            pass.release()
            limitedGlDone(gl)
        }
    }

    private companion object {
        const val CANVAS = 64
        const val LIMIT = 128
        const val SIDE = 512
    }
}

/** A WebGL2 context that says it takes no texture above [limit] a side, and remembers the widest it was asked for. */
@JsFun(
    """(w, h, limit) => {
      if (typeof OffscreenCanvas === 'undefined') return null;
      const gl = new OffscreenCanvas(w, h).getContext('webgl2', { antialias: false, premultipliedAlpha: true });
      if (!gl) return null;
      const ask = gl.getParameter.bind(gl);
      gl.getParameter = (name) => name === gl.MAX_TEXTURE_SIZE ? limit : ask(name);
      const image = gl.texImage2D.bind(gl);
      gl.widest = 0;
      gl.texImage2D = (...a) => {
        const width = a.length >= 9 ? a[3] : a[5].width;
        gl.widest = Math.max(gl.widest, width);
        return image(...a);
      };
      return gl;
    }""",
)
private external fun limitedGl(width: Int, height: Int, limit: Int): JsAny?

@JsFun("(gl) => gl.widest")
private external fun textureAsked(gl: JsAny): Int

@JsFun(
    """(side) => {
      const p = new Uint8Array(side * side * 4);
      for (let i = 0; i < side * side; i++) { p[i * 4 + (i % side < side / 2 ? 0 : 2)] = 255; p[i * 4 + 3] = 255; }
      return p;
    }""",
)
private external fun redThenBlue(side: Int): JsAny

@JsFun(
    """(gl, x, y) => {
      const p = new Uint8Array(4);
      gl.bindFramebuffer(gl.FRAMEBUFFER, null);
      gl.readPixels(x, y, 1, 1, gl.RGBA, gl.UNSIGNED_BYTE, p);
      return p[0] + ',' + p[1] + ',' + p[2];
    }""",
)
private external fun limitedGlPixel(gl: JsAny, x: Int, y: Int): String

@JsFun("(gl) => { const lose = gl.getExtension('WEBGL_lose_context'); if (lose) lose.loseContext(); }")
private external fun limitedGlDone(gl: JsAny)
