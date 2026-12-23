package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegVideoFrame
import io.github.yuroyami.kiteplayer.ffmpeg.SoftwareConverter
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import org.jetbrains.skia.Image

/** The live images of [LiveFrames], the same seam as the Apple and Android software paths. */
internal actual class FrameImagePool actual constructor() {
    private val frames = LiveFrames()

    actual fun imageFor(rgba: ByteArray, width: Int, height: Int): FrameImage {
        val image = frames.imageFor(rgba, width, height)
        // The far end of the measured upload window. Off, this is one volatile read.
        KiteVideoUploadProfiler.frameFinished()
        return image
    }

    actual fun release() = frames.release()
}

/**
 * The measured software path and nothing else: the JVM target has no Metal or MediaCodec
 * reader, so every frame goes through KiteFFmpeg's CPU converter. A frame from any other
 * backend is refused with UnsupportedFrameType, reported once and then not attempted again.
 */
internal actual fun kiteCodecRgbaConverter(): FrameConverter {
    var buffers = SoftwareConverter.Buffers()
    return FrameConverter(trim = { buffers = SoftwareConverter.Buffers() }, toRgba = { frame ->
        // The near end of the measured upload window, before any pixel is read.
        KiteVideoUploadProfiler.frameStarted()
        val rgba = SoftwareConverter.toRgba(frame.asKiteFFmpegFrame(), buffers)
        KiteVideoUploadProfiler.frameConverted()
        rgba
    })
}

internal actual fun kiteCodecToneMaps(frame: VideoFrame): Boolean = SoftwareConverter.toneMapsHdr(frame.colorSpace)

@Composable
internal actual fun rememberKiteVideoFrameCommitter(
    state: KiteVideoState,
): KiteVideoFrameCommitter = object : KiteVideoFrameCommitter {
    private val owner = Any()

    /**
     * True, and on desktop the reason is not the one the name suggests.
     *
     * There is no hardware image on this path: `kiteCodecFrameToRgba` converts on the CPU and
     * `Image.makeRaster` COPIES those bytes into Skia, so the decoded frame is free the instant the
     * image exists and there is nothing left for a fence to wait on. The Apple twin answers true
     * because it really can obtain a completion proof; this one answers true because the question
     * does not arise. When the YUV image path lands and a frame's planes are uploaded rather
     * than copied, this has to be re-decided rather than inherited.
     */
    override val canDrawCommitFencedFrames: Boolean get() = true

    override fun frameRecorded(frame: KiteVideoFrame?) = state.frameCommitted(owner, frame)
}

/** The one place the backend pairing is checked, so all three actuals refuse the same way. */
private fun VideoFrame.asKiteFFmpegFrame(): KiteFFmpegVideoFrame = this as? KiteFFmpegVideoFrame
    ?: throw UnsupportedFrameType(
        actual = this::class.simpleName ?: "an unnamed frame type",
        expected = "KiteFFmpegVideoFrame",
    )
