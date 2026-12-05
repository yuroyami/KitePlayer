package io.github.yuroyami.kiteplayer.output

import android.os.Build
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.ProjectionKind
import io.github.yuroyami.kiteplayer.spi.SphericalLens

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
