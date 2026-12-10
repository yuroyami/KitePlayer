package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.Stereo3dLayout
import io.github.yuroyami.kiteplayer.StereoEye
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.frameCrop
import io.github.yuroyami.kiteplayer.spi.frameSize

/** True where this platform runs the program that draws a red and cyan anaglyph (#697). */
internal expect val anaglyphsDrawable: Boolean

/**
 * Draws the anaglyph of [image]'s two [eyes] over the rectangle at [left], [top] of [width] by
 * [height] in the draw's own space, or answers false when this platform cannot, having drawn
 * nothing.
 */
internal expect fun DrawScope.drawAnaglyphRect(
    image: ImageBitmap,
    eyes: AnaglyphEyes,
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    filterQuality: FilterQuality,
    colorFilter: ColorFilter?,
): Boolean

/**
 * Where each eye's view lies in a whole stereo picture, and the size one of them shows at (#697):
 * the crops of the left and the right eye, as the engine would cut each one, and the left eye's
 * size, stretched back when it was packed at half its size.
 */
internal class AnaglyphEyes(val left: PictureCrop, val right: PictureCrop, val shown: VideoSize)

/**
 * The eyes of a picture of [size] whose container crop is [crop], laid out as [layout], or null
 * when the layout gives no two halves to blend. The halves and the stretch come from the same
 * helpers the decoders cut one eye with, so an anaglyph and one eye show the same shape.
 */
internal fun anaglyphEyes(layout: Stereo3dLayout, size: VideoSize, crop: PictureCrop?): AnaglyphEyes? {
    fun stream(eye: StereoEye) = PlayerStreamInfo(
        index = 0,
        kind = TrackKind.Video,
        codec = "",
        crop = crop,
        stereo3d = layout.copy(primaryEye = eye),
    )
    val leftStream = stream(StereoEye.Left)
    val left = leftStream.frameCrop(size) ?: return null
    val right = stream(StereoEye.Right).frameCrop(size) ?: return null
    if (left == right) return null
    return AnaglyphEyes(left, right, leftStream.frameSize(size).cropped(left))
}

/**
 * The program that blends the two views: Dubois' least squares red and cyan matrix, the one
 * FFmpeg's `stereo3d` filter applies for `arcd`, with its coefficients over 65536, on the encoded
 * values as FFmpeg does. Each point of the drawn rectangle reads the same place in both views.
 */
internal const val ANAGLYPH_PROGRAM: String = """
uniform shader picture;
uniform float4 uDst;
uniform float4 uLeft;
uniform float4 uRight;

half4 main(float2 p) {
    float2 t = (p - uDst.xy) / uDst.zw;
    float3 l = float3(picture.eval(uLeft.xy + t * uLeft.zw).rgb);
    float3 r = float3(picture.eval(uRight.xy + t * uRight.zw).rgb);
    float3 o = float3(
        dot(l, float3(29884.0, 32768.0, 11534.0)) + dot(r, float3(-2818.0, -5767.0, -131.0)),
        dot(l, float3(-2621.0, -2490.0, -1049.0)) + dot(r, float3(24773.0, 48103.0, -1180.0)),
        dot(l, float3(-983.0, -1376.0, -328.0)) + dot(r, float3(-4719.0, -7406.0, 80347.0))
    ) / 65536.0;
    return half4(half3(clamp(o, 0.0, 1.0)), 1.0);
}
"""

/** The name the program gives the picture it reads. */
internal const val ANAGLYPH_PICTURE: String = "picture"

/**
 * The program's values for [eyes] of an image drawn over the rectangle at [left], [top] of
 * [width] by [height]: that rectangle, then each eye's rectangle in the image's pixels.
 */
internal fun anaglyphUniforms(
    eyes: AnaglyphEyes,
    imageWidth: Int,
    imageHeight: Int,
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    set: (name: String, values: FloatArray) -> Unit,
) {
    fun rect(crop: PictureCrop) = floatArrayOf(
        crop.left.toFloat(),
        crop.top.toFloat(),
        (imageWidth - crop.left - crop.right).toFloat(),
        (imageHeight - crop.top - crop.bottom).toFloat(),
    )
    set("uDst", floatArrayOf(left, top, width, height))
    set("uLeft", rect(eyes.left))
    set("uRight", rect(eyes.right))
}
