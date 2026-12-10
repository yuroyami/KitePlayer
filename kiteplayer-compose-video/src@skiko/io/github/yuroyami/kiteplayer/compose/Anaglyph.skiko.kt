package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeShader
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.impl.use

/** Skia always runs a runtime shader, on the desktop and on Apple's systems alike. */
internal actual val anaglyphsDrawable: Boolean = true

/** The program, compiled once for the process. Null when it does not compile, which the tests catch. */
private val anaglyphEffect: RuntimeEffect? by lazy {
    runCatching { RuntimeEffect.makeForShader(ANAGLYPH_PROGRAM) }.getOrNull()
}

/** Skia's anaglyph (#697), wrapped and let go as the view into a 360 degree picture is. */
internal actual fun DrawScope.drawAnaglyphRect(
    image: ImageBitmap,
    eyes: AnaglyphEyes,
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    filterQuality: FilterQuality,
    colorFilter: ColorFilter?,
): Boolean {
    val effect = anaglyphEffect ?: return false
    val sampling = if (filterQuality == FilterQuality.High) SamplingMode.CATMULL_ROM else SamplingMode.LINEAR
    Image.makeFromBitmap(image.asSkiaBitmap()).use { skiaImage ->
        skiaImage.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, sampling).use { picture ->
            RuntimeShaderBuilder(effect).use { builder ->
                builder.child(ANAGLYPH_PICTURE, picture)
                anaglyphUniforms(eyes, image.width, image.height, left, top, width, height) { name, values ->
                    builder.uniform(name, values[0], values[1], values[2], values[3])
                }
                builder.makeShader().use { shader ->
                    drawRect(
                        brush = FixedShaderBrush(shader.asComposeShader()),
                        topLeft = Offset(left, top),
                        size = Size(width, height),
                        colorFilter = colorFilter,
                    )
                }
            }
        }
    }
    return true
}
