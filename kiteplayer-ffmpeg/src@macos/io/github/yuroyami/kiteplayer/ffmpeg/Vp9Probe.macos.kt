@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import platform.CoreMedia.kCMVideoCodecType_VP9
import platform.VideoToolbox.VTIsHardwareDecodeSupported
import platform.VideoToolbox.VTRegisterSupplementalVideoDecoderIfAvailable

/**
 * VP9 is a supplemental decoder, so it is registered first, as FFmpeg does before it attaches.
 * Without the registration a Mac that decodes VP9 answers false. A MacBook Air M2 answers true.
 */
internal actual val videoToolboxDecodesVp9: Boolean by lazy {
    VTRegisterSupplementalVideoDecoderIfAvailable(kCMVideoCodecType_VP9)
    VTIsHardwareDecodeSupported(kCMVideoCodecType_VP9)
}
