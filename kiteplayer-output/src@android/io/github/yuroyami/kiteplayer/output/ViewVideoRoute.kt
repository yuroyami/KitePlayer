package io.github.yuroyami.kiteplayer.output

import android.os.Build
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.ProjectionKind
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.SphericalLens
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory
import kotlinx.coroutines.CancellationException

/**
 * Where the native view sends the pictures of one MediaCodec decoder (#562, #586).
 *
 * On the direct path MediaCodec releases each picture straight to the view's Surface, and no shader
 * of the player's sees it. On the GL path MediaCodec writes to a texture, and one GL pass draws the
 * picture into the view's Surface. Only the GL path can dim a flash or draw a view into the sphere.
 */
internal class ViewVideoRoute(
    /** True for the GL path, false for the direct path. */
    val glWindow: Boolean,
    /** The contract the decoder opens with, or null when MediaCodec must refuse the stream. */
    val contract: MediaCodecOutputContract?,
    /** Why the flash guard or the 360 degree view is unavailable for this stream, or null. */
    val unavailable: String?,
    private val direct: MediaCodecOutputContract? = null,
    private val wanted: String? = null,
) {
    /**
     * The route after the decoder refused to tone map. The GL path falls back to the direct path,
     * which keeps the source's HDR, and says what is unavailable. A direct decoder that refused its
     * request is refused, so the software decoder takes over as before.
     */
    fun afterToneMapRefusal(): ViewVideoRoute {
        if (!glWindow) return ViewVideoRoute(glWindow = false, contract = null, unavailable = unavailable)
        return ViewVideoRoute(
            glWindow = false,
            contract = direct,
            unavailable = "$wanted needs the picture drawn on the GPU in standard range, " +
                "and the decoder refused to tone map this HDR stream",
        )
    }
}

/**
 * Picks the route for a stream with [requirement]. A flat picture with the flash guard off goes
 * straight to the Surface, with the contract it has today. The guard, or a [projection] the GL pass
 * draws, sends the picture through the GL pass, where the decoder tone maps HDR. Where the decoder
 * cannot tone map (below Android 12), the picture stays direct and the route says what is lost.
 *
 * [toneMapDirect] is true under `HdrPolicy.ToneMap`, which asks a direct decoder for SDR too.
 */
@OptIn(KitePlayerInternalApi::class)
internal fun chooseViewVideoRoute(
    requirement: MediaCodecStreamRequirement,
    flashGuardOn: Boolean,
    projection: ProjectionKind?,
    toneMapDirect: Boolean,
    sdkInt: Int = Build.VERSION.SDK_INT,
): ViewVideoRoute {
    val direct = directSurfaceOutputContract(requirement, toneMapDirect, sdkInt)
    val wants = buildList {
        if (flashGuardOn) add("the flash guard")
        if (projection != null && SphericalLens.draws(projection)) add("the 360 degree view")
    }
    if (wants.isEmpty()) return ViewVideoRoute(glWindow = false, contract = direct, unavailable = null)
    val wanted = wants.joinToString(" and ")
    val gl = composeMediaCodecOutputContract(requirement, sdkInt)
        ?: return ViewVideoRoute(
            glWindow = false,
            contract = direct,
            unavailable = "$wanted needs the picture drawn on the GPU in standard range, " +
                "and this Android version cannot ask the decoder to tone map this stream",
        )
    return ViewVideoRoute(glWindow = true, contract = gl, unavailable = null, direct = direct, wanted = wanted)
}

/**
 * The native view's decoder factory (#562): the direct path while the flash guard is off, as
 * before, and the GL route while it is on. Where the GL route refuses the stream, which is what an
 * HDR stream does when the decoder cannot tone map, the picture goes the direct path and
 * [unavailable] hears why the guard does not reach it.
 *
 * [glDecoder] answers null when the GL route refuses, and may throw for the same reason.
 */
internal class ViewDecoderRoutes(
    /** True when [PlayerStreamInfo]'s pictures need the GL pass: the flash guard, or a 360 degree view. */
    private val wantsGl: (PlayerStreamInfo) -> Boolean,
    private val direct: suspend (PlayerStreamInfo, HwdecPolicy) -> VideoDecoder?,
    private val glDecoder: suspend (PlayerStreamInfo, HwdecPolicy) -> VideoDecoder?,
    private val unavailable: (String) -> Unit,
) : VideoDecoderFactory {
    override val name: String = "Android MediaCodec native view"

    override suspend fun create(stream: PlayerStreamInfo, hwdec: HwdecPolicy): VideoDecoder? {
        if (!wantsGl(stream)) return direct(stream, hwdec)
        val gl = try {
            glDecoder(stream, hwdec)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            unavailable("the flash guard or the 360 degree view needs the picture drawn on the GPU, and that failed: ${failure.message}")
            return direct(stream, hwdec)
        }
        if (gl != null) return gl
        unavailable("the flash guard or the 360 degree view needs the picture drawn on the GPU, and MediaCodec cannot decode this stream for it")
        return direct(stream, hwdec)
    }
}
