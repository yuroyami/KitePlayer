package io.github.yuroyami.kiteplayer.output

import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.HwdecKind
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.HwdecStatus
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.spi.ChromaLocation
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.FrameShape
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.frameCrop
import io.github.yuroyami.kiteplayer.spi.frameSize
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.roundToLong

/** Color detected from MediaCodec plus whether container/codec output made it non-ambiguous. */
internal data class MediaCodecOutputColor(
    val colorSpace: ColorSpaceInfo,
    val reliable: Boolean,
)

/** Codec facts shared with the renderer target before a MediaCodec instance is selected. */
internal data class MediaCodecStreamRequirement(
    val mime: String,
    val profile: Int,
    val level: Int,
    val bitDepth: Int,
    val colorSpace: ColorSpaceInfo?,
)

/**
 * The output target's contract with MediaCodec.
 *
 * A native Surface normally preserves the coded output. A composited target may instead ask the
 * decoder to tone-map into a color space it can represent. Validation still happens against the
 * actual output format, so a vendor cannot silently ignore that request and feed HDR into SDR GL.
 */
internal data class MediaCodecOutputContract(
    val requestedColorTransfer: Int? = null,
    val trustedOutputColor: ColorSpaceInfo? = null,
    val validateOutput: ((MediaCodecOutputColor) -> Boolean)? = null,
)

internal fun interface MediaCodecOutputAdmission {
    fun admit(requirement: MediaCodecStreamRequirement): MediaCodecOutputContract?
}

private val DIRECT_SURFACE_ADMISSION = MediaCodecOutputAdmission { requirement ->
    directSurfaceOutputContract(requirement, toneMap = false)
}

/**
 * The direct Surface's contract with MediaCodec. The codec writes the source's own colour to the
 * Surface, and the system shows HDR as HDR on a display that can. With [toneMap] an HDR source
 * asks the codec for SDR output instead, from Android 12, where the request exists; the open fails
 * when the codec does not accept it, and the software decoder takes over.
 */
internal fun directSurfaceOutputContract(
    requirement: MediaCodecStreamRequirement,
    toneMap: Boolean,
    sdkInt: Int = Build.VERSION.SDK_INT,
): MediaCodecOutputContract? {
    val color = requirement.colorSpace
    if (!canRepresentMediaCodecColorExactly(color)) return null
    if (!toneMap || color == null || !color.isHdr || sdkInt < Build.VERSION_CODES.S) return MediaCodecOutputContract()
    return MediaCodecOutputContract(
        requestedColorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
        trustedOutputColor = ColorSpaceInfo(),
        validateOutput = { detected -> detected.reliable && !detected.colorSpace.isHdr },
    )
}

/**
 * The crop the container states, then the stereo eye's half (#697), when it leaves something of a
 * [size] picture (#497). MediaCodec's own crop is the bitstream's and is already out of [size]; this
 * is the one on top that nothing in the codec knows about. A crop that leaves nothing is dropped,
 * and the engine says so.
 */
internal fun PlayerStreamInfo.cropFitting(size: VideoSize): PictureCrop? =
    frameCrop(size)?.takeIf { !it.isEmpty && it.fits(size.width, size.height) }

/**
 * Why a direct Surface cannot show [stream] the right way round under the viewer's [transform], or
 * null when it can. MediaCodec turns what it writes to a Surface but has no way to mirror it, so a
 * picture that ends up mirrored decodes in software there. A target that turns the picture itself,
 * with [applyCodecRotation] false, mirrors it too.
 */
internal fun directSurfaceGeometryRefusal(
    stream: PlayerStreamInfo,
    applyCodecRotation: Boolean,
    transform: VideoTransform = VideoTransform.Identity,
): String? {
    if (!applyCodecRotation) return null
    // A mirrored stream that the viewer mirrors back shows unmirrored, and MediaCodec can draw that.
    if (!transform.orient(stream.rotationDegrees, stream.mirrored).mirrored) return null
    return if (transform.turnsOrMirrors) {
        "the direct Surface cannot mirror the picture as the viewer asked"
    } else {
        "the direct Surface cannot mirror a mirrored stream"
    }
}

/**
 * Why MediaCodec cannot decode [stream] into a picture that means anything, or null when it can.
 * A Dolby Vision stream whose base layer does not play alone, such as profile 5, needs every
 * frame composed with its RPU, and the HEVC and AV1 decoders hand back the base layer alone. The
 * FFmpeg decoder composes it instead, unless the device lists a `video/dolby-vision` decoder that
 * covers the stream, which the direct path then takes (#485).
 */
internal fun directSurfaceDolbyVisionRefusal(stream: PlayerStreamInfo): String? {
    val dolbyVision = stream.dolbyVision ?: return null
    if (dolbyVision.baseLayerPlaysAlone) return null
    return "Dolby Vision profile ${dolbyVision.profileName} needs each frame composed with its RPU, " +
        "and MediaCodec hands back the base layer alone"
}

/** A hardware decoder paired with the Surface target owned by one Android video renderer. */
internal class MediaCodecVideoDecoderFactory(
    private val target: MediaCodecSurfaceTarget,
    private val applyCodecRotation: Boolean = true,
    private val outputAdmission: MediaCodecOutputAdmission = DIRECT_SURFACE_ADMISSION,
    /**
     * The viewer's turn and mirrors (#428), read at each decoder's creation. Where MediaCodec turns
     * the picture, it turns it by the file's turn and the viewer's together, and a picture that ends
     * up mirrored, which MediaCodec cannot draw, decodes in software. A target that turns the
     * picture itself draws the viewer's choice as it draws the file's.
     */
    private val viewerTransform: () -> VideoTransform = { VideoTransform.Identity },
    /**
     * Whether a Dolby Vision stream whose base layer does not play alone may take a
     * `video/dolby-vision` decoder the device lists (#485). Only the direct path asks: on a GL
     * route the renderer's shaders are to compose such a stream instead (#459).
     */
    private val dolbyVisionDecoders: (() -> List<ListedDecoder>)? = null,
) : VideoDecoderFactory {
    override val name: String = "Android MediaCodec direct Surface"

    override suspend fun create(stream: PlayerStreamInfo, hwdec: HwdecPolicy): VideoDecoder? {
        if (stream.kind != TrackKind.Video || !hwdec.allowsMediaCodec()) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            refuseMediaCodec("direct MediaCodec output requires Android 10 or newer")
        }
        val viewer = viewerTransform()
        directSurfaceGeometryRefusal(stream, applyCodecRotation, viewer)?.let { refuseMediaCodec(it) }
        // What the Surface shows: the turn MediaCodec applies, or the file's own where the target turns.
        val shownRotation = if (applyCodecRotation) {
            viewer.orient(stream.rotationDegrees, stream.mirrored).rotationDegrees
        } else {
            normalizedQuarterTurn(stream.rotationDegrees)
        }
        // A device decoder for Dolby Vision takes the whole stream, its RPU included (#485).
        val dolbyVisionDecoder = directSurfaceDolbyVisionRefusal(stream)?.let { refusal ->
            val listed = dolbyVisionDecoders?.invoke().orEmpty()
            stream.dolbyVision?.let { chooseDolbyVisionDecoder(it, listed) }
                ?: refuseMediaCodec(refusal)
        }
        val size = stream.videoSize
            ?: refuseMediaCodec("the stream has no coded video size")
        if (size.width <= 0 || size.height <= 0) {
            refuseMediaCodec("the stream has invalid coded size ${size.width}x${size.height}")
        }

        val baseCodec = codecInput(stream, size) ?: refuseMediaCodec(
            "the ${stream.codec} configuration is missing, malformed, ambiguous, or outside Android's proved profiles",
        )
        // The Dolby Vision decoder takes the base layer's parameter sets as its codec-specific
        // data, with its own profile and level, in the form Media3 gives it.
        val codec = dolbyVisionDecoder?.let {
            baseCodec.copy(mime = MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION, androidProfile = it.profile, androidLevel = it.level)
        } ?: baseCodec
        if (!hasMediaCodecTierCapabilityProof(codec.highTier)) {
            refuseMediaCodec(
                "AV1 high-tier hardware admission requires peak bitrate metadata, " +
                    "which PlayerStreamInfo does not expose",
            )
        }
        val outputContract = outputAdmission.admit(codec.requirement) ?: refuseMediaCodec(
            "the output target cannot safely represent ${codec.colorSpace ?: "unspecified color"}",
        )
        val effectiveStream = if (codec.colorSpace == stream.colorSpace) {
            stream
        } else {
            stream.copy(colorSpace = codec.colorSpace)
        }
        if (
            outputContract.requestedColorTransfer != null &&
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S
        ) {
            refuseMediaCodec("decoder-side color conversion requires Android 12 or newer")
        }
        val decoderProbe = dolbyVisionDecoder?.let {
            MediaCodecDecoderProbe(listOf(MediaCodecDecoderCandidate(it.name, it.profile)), "")
        } ?: findHardwareDecoders(codec, stream, size)
        if (decoderProbe.decoders.isEmpty()) refuseMediaCodec(decoderProbe.reason)

        val configurationFailures = mutableListOf<String>()
        // Each decoder gets the full plan first, and then a plain format, for a device that refuses the plan.
        val attempts = decoderProbe.decoders.flatMap { listOf(it to true, it to false) }
        for ((candidate, planned) in attempts) {
            val format = mediaCodecFormat(
                codec = codec,
                stream = stream,
                size = size,
                outputContract = outputContract,
                configuredProfile = candidate.configuredProfile,
                applyCodecRotation = applyCodecRotation,
                codecRotation = shownRotation,
                planned = planned,
            )
            try {
                val decoder = MediaCodecVideoDecoder(
                    openCodec = { PlatformCodec(MediaCodec.createByCodecName(candidate.name)) },
                    openFallback = { createFallbackOutput(size) },
                    format = format,
                    codecInput = codec,
                    stream = effectiveStream,
                    target = target,
                    frameRotationDegrees = if (applyCodecRotation) {
                        0
                    } else {
                        normalizedQuarterTurn(stream.rotationDegrees)
                    },
                    frameMirrored = !applyCodecRotation && stream.mirrored,
                    outputContract = outputContract,
                    shownRotation = shownRotation,
                )
                return try {
                    target.publishGeometry(size, shownRotation, stream.cropFitting(size))
                    decoder
                } catch (failure: Throwable) {
                    decoder.close()
                    throw failure
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                configurationFailures += "${candidate.name}: " +
                    (failure.message ?: failure::class.simpleName.orEmpty())
            }
        }
        refuseMediaCodec(
            "accelerated decoders matched ${codec.mime} profile=${codec.androidProfile} " +
                "level=${codec.androidLevel}, but configuration failed: " +
                configurationFailures.joinToString(),
        )
    }
}

private fun mediaCodecFormat(
    codec: CodecInput,
    stream: PlayerStreamInfo,
    size: VideoSize,
    outputContract: MediaCodecOutputContract,
    configuredProfile: Int,
    applyCodecRotation: Boolean,
    /** The turn MediaCodec applies when [applyCodecRotation]: the file's and the viewer's together (#428). */
    codecRotation: Int = normalizedQuarterTurn(stream.rotationDegrees),
    /** False leaves out what only helps the codec to plan, for a device that refuses it. */
    planned: Boolean = true,
): MediaFormat = MediaFormat.createVideoFormat(codec.mime, size.width, size.height).apply {
    setInteger(MediaFormat.KEY_PROFILE, configuredProfile)
    if (codec.levelDeclared) setInteger(MediaFormat.KEY_LEVEL, codec.androidLevel)
    codec.csd?.let { data ->
        // An HEVC record can leave the parameter sets to the stream (#1506).
        if (data.csd0.isNotEmpty()) setByteBuffer("csd-0", ByteBuffer.wrap(data.csd0))
        data.csd1?.let { setByteBuffer("csd-1", ByteBuffer.wrap(it)) }
    }
    codec.opaqueCsd?.takeIf { it.isNotEmpty() }?.let {
        setByteBuffer("csd-0", ByteBuffer.wrap(it))
    }
    stream.frameRate?.takeIf { it.isFinite() && it > 0.0 && !isTimeBase(it) }?.let {
        setFloat(MediaFormat.KEY_FRAME_RATE, it.toFloat())
    }
    if (planned) {
        operatingRate(stream.frameRate, speed = 1.0)?.let { setFloat(MediaFormat.KEY_OPERATING_RATE, it) }
        setInteger(MediaFormat.KEY_PRIORITY, REALTIME_PRIORITY)
    }
    stream.bitrate?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.let {
        setInteger(MediaFormat.KEY_BIT_RATE, it.toInt())
    }
    applyColorHints(codec.colorSpace)
    // From the container too: a decoder reads this from the bitstream only when the encoder put it there.
    hdrStaticInfo(stream)?.let { setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, it) }
    outputContract.requestedColorTransfer?.let { requested ->
        setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, requested)
    }
    // A stream that changes its variant stays in this codec, so it gets room for the largest (#1411).
    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, codec.maxInputSize(size, stream.largestVideoSize))
    stream.largestVideoSize?.takeIf { planned }?.let { largest ->
        setInteger(MediaFormat.KEY_MAX_WIDTH, maxOf(size.width, largest.width))
        setInteger(MediaFormat.KEY_MAX_HEIGHT, maxOf(size.height, largest.height))
    }
    setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0)
    codecRotation.takeIf { applyCodecRotation && it != 0 }?.let {
        setInteger(MediaFormat.KEY_ROTATION, it)
    }
}

/** The `KEY_PRIORITY` of a codec that must keep up with playback. */
private const val REALTIME_PRIORITY = 0

/**
 * Says why MediaCodec does not take a stream, in the log and to the engine, which goes on to the next
 * decoder and gives the reason in `diagnosticsDump()` (#1409). Under `HwdecPolicy.Require` the open
 * fails with it.
 */
internal fun refuseMediaCodec(reason: String): Nothing {
    KiteLog.log(MEDIA_CODEC_LOG_TAG, reason)
    throw IllegalArgumentException(reason)
}

private const val MEDIA_CODEC_LOG_TAG: String = "KiteMediaCodec"

/** Android's AV1 constants omit tier; average bitrate cannot prove a high-tier capability bound. */
internal fun hasMediaCodecTierCapabilityProof(highTier: Boolean): Boolean = !highTier

/** Decoder-epoch sequence for MediaCodec's absolute timed Surface-release timestamps. */
internal class MediaCodecReleaseTimestampSequence {
    private var lastTimestampNanos: Long? = null

    fun normalize(requestedTimestampNanos: Long): Long {
        val previous = lastTimestampNanos
        val normalized = when {
            previous == null || requestedTimestampNanos > previous -> requestedTimestampNanos
            previous < Long.MAX_VALUE -> previous + 1L
            else -> throw IllegalStateException("timed Surface release timestamp overflow")
        }
        lastTimestampNanos = normalized
        return normalized
    }

    fun reset() {
        lastTimestampNanos = null
    }
}

internal data class CodecInput(
    val mime: String,
    val androidProfile: Int,
    /** What a decoder must cover: the declared level, or the lowest one that holds the stream. */
    val androidLevel: Int,
    /** False when [androidLevel] is computed. The format then names no level (#1505). */
    val levelDeclared: Boolean = true,
    val csd: CodecSpecificData? = null,
    /** True when the packets hold start codes already (#1506). */
    val annexB: Boolean = false,
    val opaqueCsd: ByteArray? = null,
    val colorSpace: ColorSpaceInfo? = null,
    val bitDepth: Int,
    val highTier: Boolean,
) {
    val requirement: MediaCodecStreamRequirement
        get() = MediaCodecStreamRequirement(
            mime = mime,
            profile = androidProfile,
            level = androidLevel,
            bitDepth = bitDepth,
            colorSpace = colorSpace,
        )

    /** A packet as MediaCodec takes it. A damaged one keeps the units before the damage (#1410). */
    fun packetUnits(bytes: ByteArray): PacketUnits {
        val lengthSize = csd?.nalLengthSize
        if (bytes.isEmpty() || annexB || lengthSize == null) return PacketUnits(bytes, damaged = false)
        return AnnexB.unitsBeforeDamage(bytes, lengthSize)
    }

    fun configBuffers(): List<ByteArray> = buildList {
        csd?.let { data ->
            data.csd0.takeIf { it.isNotEmpty() }?.let(::add)
            data.csd1?.let(::add)
        } ?: opaqueCsd?.takeIf { it.isNotEmpty() }?.let(::add)
    }

    /**
     * Decoder input allocation using the same conservative compression floors as Media3.
     * It is deliberately an upper bound: a dequeued input slot cannot be returned unfilled. With
     * [largest] it has room for the largest variant the stream can change to (#1411).
     */
    fun maxInputSize(size: VideoSize, largest: VideoSize? = null): Int {
        if (largest != null) return maxOf(maxInputSize(size), maxInputSize(largest))
        val pixels = when (mime) {
            MediaFormat.MIMETYPE_VIDEO_AVC -> {
                val blocksWide = (size.width.toLong() + 15L) / 16L
                val blocksHigh = (size.height.toLong() + 15L) / 16L
                blocksWide * blocksHigh * 16L * 16L
            }
            else -> size.width.toLong() * size.height.toLong()
        }
        val compression = when (mime) {
            MediaFormat.MIMETYPE_VIDEO_VP9 -> 4L
            else -> 2L
        }
        val estimated = pixels.coerceAtLeast(1L) * 3L / (2L * compression)
        val codecFloor = if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) HEVC_INPUT_FLOOR else 0L
        val initialization = configBuffers().sumOf { it.size.toLong() }
        return (maxOf(estimated, codecFloor) + initialization)
            .coerceIn(MIN_INPUT_SIZE, Int.MAX_VALUE.toLong())
            .toInt()
    }

    private companion object {
        const val HEVC_INPUT_FLOOR: Long = 2L * 1024L * 1024L
        const val MIN_INPUT_SIZE: Long = 64L * 1024L
    }
}

private fun codecInput(stream: PlayerStreamInfo, size: VideoSize): CodecInput? {
    val parsed = parseMediaCodecConfiguration(stream.codec, stream.codecExtradata, stream.vp9) ?: return null
    val declared = if (parsed.declaredColor == null) {
        stream.colorSpace
    } else {
        mergeMediaCodecColor(stream.colorSpace, parsed.declaredColor) ?: return null
    }
    val color = colorOrGuess(declared, size)
    val profile = mediaCodecProfileForColor(parsed.mime, parsed.profile, color)
    val level = parsed.level
        ?: lowestVp9Level(size.width, size.height, stream.frameRate?.takeUnless(::isTimeBase), stream.bitrate)
        ?: return null
    return CodecInput(
        mime = parsed.mime,
        androidProfile = profile,
        androidLevel = level,
        levelDeclared = parsed.level != null,
        csd = parsed.csd,
        annexB = parsed.annexB,
        opaqueCsd = parsed.opaqueCsd,
        colorSpace = color,
        bitDepth = parsed.bitDepth,
        highTier = parsed.highTier,
    )
}

/**
 * True for a frame rate no video has, such as the 1000 that a browser's recorder writes. The
 * container states its time base there, and not a rate.
 */
internal fun isTimeBase(frameRate: Double): Boolean = frameRate > MAX_FRAME_RATE

private const val MAX_FRAME_RATE = 240.0

/** The pictures a codec must decode each second at [speed], or null when the file states no frame rate. */
internal fun operatingRate(frameRate: Double?, speed: Double): Float? = frameRate
    ?.takeIf { it.isFinite() && it > 0.0 && !isTimeBase(it) }
    ?.let { (it * speed).toFloat() }

/** [declared], or this library's guess for a picture of [size] when it names no colour at all (#1422). */
internal fun colorOrGuess(declared: ColorSpaceInfo?, size: VideoSize): ColorSpaceInfo {
    val namesNothing = declared == null || declared.matrix == ColorMatrix.Unspecified &&
        declared.primaries == ColorPrimaries.Unspecified && declared.transfer == ColorTransfer.Unspecified
    if (declared != null && !namesNothing) return declared
    val guess = ColorSpaceInfo.guessFor(size.width, size.height)
    if (declared == null || !declared.rangeSpecified) return guess
    return guess.copy(fullRange = declared.fullRange, rangeSpecified = true)
}

/** Selects Android's HDR profile only when the stream declaration proves that stronger contract. */
internal fun mediaCodecProfileForColor(mime: String, baseProfile: Int, color: ColorSpaceInfo?): Int {
    val transfer = color?.transfer
    return when {
        mime == MediaFormat.MIMETYPE_VIDEO_HEVC &&
            baseProfile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 &&
            transfer == ColorTransfer.Pq -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
        mime == MediaFormat.MIMETYPE_VIDEO_VP9 && transfer == ColorTransfer.Pq &&
            baseProfile == MediaCodecInfo.CodecProfileLevel.VP9Profile2 ->
            MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR
        mime == MediaFormat.MIMETYPE_VIDEO_VP9 && transfer == ColorTransfer.Pq &&
            baseProfile == MediaCodecInfo.CodecProfileLevel.VP9Profile3 ->
            MediaCodecInfo.CodecProfileLevel.VP9Profile3HDR
        mime == MediaFormat.MIMETYPE_VIDEO_AV1 &&
            baseProfile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10 &&
            transfer == ColorTransfer.Pq -> MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10
        else -> baseProfile
    }
}

internal fun HwdecPolicy.allowsMediaCodec(): Boolean = when (this) {
    HwdecPolicy.Auto -> true
    HwdecPolicy.Require -> true
    HwdecPolicy.Off -> false
    // Android has one hardware kind, and the view's own decoder is its first route (#1412).
    is HwdecPolicy.Prefer -> HwdecKind.MediaCodec in order
}

private data class MediaCodecDecoderCandidate(
    val name: String,
    val configuredProfile: Int,
)

private data class MediaCodecDecoderProbe(
    val decoders: List<MediaCodecDecoderCandidate>,
    val reason: String,
)

/** What to ask Android of one decoder. A null field is left out of the question. */
internal data class DecoderQuestion(val width: Int, val height: Int, val frameRate: Int?, val bitrate: Int?)

/**
 * The questions to ask Android about a decoder for a picture of [size], in order: the first yes takes
 * it (#1407). `isFormatSupported` answers by strict arithmetic. A rate of 60.02 needs 61 to be in
 * range, and a size that is not a multiple of the decoder's alignment is refused, though the decoder
 * plays both. So the rate is rounded down, a time base in its place is left out, and the size is
 * rounded up to the alignment, as the codec does with its own buffers.
 *
 * The last question names neither rate nor bitrate. A stream above the decoder's figures would go to
 * the backend's route otherwise, which is the same decoder with a copy of each picture on top.
 */
internal fun decoderQuestions(
    size: VideoSize,
    frameRate: Double?,
    bitrate: Long?,
    widthAlignment: Int,
    heightAlignment: Int,
): List<DecoderQuestion> {
    fun aligned(value: Int, step: Int): Int = if (step <= 1) value else (value + step - 1) / step * step
    val plain = DecoderQuestion(aligned(size.width, widthAlignment), aligned(size.height, heightAlignment), null, null)
    val exact = plain.copy(
        frameRate = frameRate?.takeIf { it.isFinite() && it >= 1.0 && !isTimeBase(it) }?.toInt(),
        bitrate = bitrate?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt(),
    )
    return listOf(exact, plain).distinct()
}

private fun DecoderQuestion.toFormat(codec: CodecInput, profile: Int): MediaFormat =
    MediaFormat.createVideoFormat(codec.mime, width, height).also { format ->
        format.setInteger(MediaFormat.KEY_PROFILE, profile)
        if (codec.levelDeclared) format.setInteger(MediaFormat.KEY_LEVEL, codec.androidLevel)
        frameRate?.let { format.setInteger(MediaFormat.KEY_FRAME_RATE, it) }
        bitrate?.let { format.setInteger(MediaFormat.KEY_BIT_RATE, it) }
    }

private fun findHardwareDecoders(codec: CodecInput, stream: PlayerStreamInfo, size: VideoSize): MediaCodecDecoderProbe {
    val accepted = mutableListOf<MediaCodecDecoderCandidate>()
    val candidates = mutableListOf<String>()
    for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
        if (info.isEncoder || !info.isHardwareAccelerated) continue
        if (info.supportedTypes.none { it.equals(codec.mime, ignoreCase = true) }) continue
        var advertised = "unreadable capabilities"
        val acceptedProfile = try {
            val capabilities = info.getCapabilitiesForType(codec.mime)
            advertised = capabilities.profileLevels.joinToString(",") { "${it.profile}/${it.level}" }
            val profiles = capabilities.profileLevels
                .filter { advertised ->
                    advertisedProfileLevelSupports(
                        mime = codec.mime,
                        advertisedProfile = advertised.profile,
                        advertisedLevel = advertised.level,
                        requiredProfile = codec.androidProfile,
                        requiredLevel = codec.androidLevel,
                    )
                }
                .map { it.profile }
                .distinct()
                .sortedBy { if (it == codec.androidProfile) 0 else 1 }
            val video = capabilities.videoCapabilities
            val questions = decoderQuestions(
                size = size,
                frameRate = stream.frameRate,
                bitrate = stream.bitrate,
                widthAlignment = video?.widthAlignment ?: 1,
                heightAlignment = video?.heightAlignment ?: 1,
            )
            profiles.firstOrNull { advertisedProfile ->
                // Constrained AVC profiles are subsets. Some vendors advertise only the parent
                // Baseline or High capability, which is proof of support but isFormatSupported
                // compares profiles for exact equality. Probe and configure the advertised parent.
                questions.any { capabilities.isFormatSupported(it.toFormat(codec, advertisedProfile)) }
            }
        } catch (_: Exception) {
            null
        }
        if (acceptedProfile != null) {
            accepted += MediaCodecDecoderCandidate(info.name, acceptedProfile)
        } else {
            candidates += "${info.name}[$advertised]"
        }
    }
    if (accepted.isNotEmpty()) return MediaCodecDecoderProbe(accepted, "")
    val requirement = "${codec.mime} profile=${codec.androidProfile} level=${codec.androidLevel} " +
        "depth=${codec.bitDepth}"
    val reason = if (candidates.isEmpty()) {
        "no accelerated decoder advertises $requirement"
    } else {
        "no accelerated decoder accepts $requirement; candidates=${candidates.joinToString()}"
    }
    return MediaCodecDecoderProbe(emptyList(), reason)
}

/** The device's decoders as `MediaCodecList` lists them, for the Dolby Vision choice (#485). */
internal fun listedMediaCodecDecoders(): List<ListedDecoder> =
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.map { info ->
        ListedDecoder(info.name, info.isEncoder, info.supportedTypes.toList()) { mime ->
            info.getCapabilitiesForType(mime).profileLevels.map { it.profile to it.level }
        }
    }

private fun normalizedQuarterTurn(degrees: Int): Int {
    val normalized = ((degrees % 360) + 360) % 360
    return normalized.takeIf { it == 0 || it == 90 || it == 180 || it == 270 } ?: 0
}

/** The Surface a codec writes to while there is no display one, and what empties and closes it. */
internal class FallbackOutput(
    val surface: android.view.Surface,
    val drain: () -> Unit,
    val close: () -> Unit,
)

private fun createFallbackOutput(size: VideoSize): FallbackOutput {
    val reader = ImageReader.newInstance(
        size.width,
        size.height,
        ImageFormat.PRIVATE,
        3,
        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
    )
    return FallbackOutput(
        surface = reader.surface,
        drain = {
            while (true) {
                val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: break
                image.close()
            }
        },
        close = reader::close,
    )
}

private const val REPORT_THREAD = "kiteplayer-rendered"

/** The part of [MediaCodec] that [MediaCodecVideoDecoder] drives, so a host test can script it. */
internal interface CodecPort {
    val inputFormat: MediaFormat
    val outputFormat: MediaFormat
    fun configure(format: MediaFormat, surface: android.view.Surface)
    fun start()
    fun flush()

    /** Back to the state before [configure], from any state, a failed one included. */
    fun reset()
    fun stop()
    fun release()
    fun dequeueInputBuffer(timeoutUs: Long): Int
    fun getInputBuffer(index: Int): ByteBuffer?
    fun queueInputBuffer(index: Int, size: Int, ptsUs: Long, flags: Int)
    fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int
    fun releaseOutputBuffer(index: Int, render: Boolean)
    fun releaseOutputBuffer(index: Int, renderNanos: Long)
    fun setOutputSurface(surface: android.view.Surface)
    fun scaleToFit()

    /** Writes the size of the input buffers to ask for into [format]. */
    fun askInputSize(format: MediaFormat, bytes: Int)

    /** The pictures each second that a running codec plans for. */
    fun setOperatingRate(rate: Float)

    /** Calls [report], on a thread of the codec's own, with the time stamp of each frame that was shown, and when. */
    fun reportRendered(report: (ptsUs: Long, atNanos: Long) -> Unit)
}

private class PlatformCodec(private val codec: MediaCodec) : CodecPort {
    /**
     * The thread of the rendered reports. With no handler MediaCodec posts them to the main thread,
     * because the worker that makes the codec has no Looper, and a busy app would delay them (#1419).
     */
    private var reports: HandlerThread? = null

    override val inputFormat: MediaFormat get() = codec.inputFormat
    override val outputFormat: MediaFormat get() = codec.outputFormat
    override fun configure(format: MediaFormat, surface: android.view.Surface) = codec.configure(format, surface, null, 0)
    override fun start() = codec.start()
    override fun flush() = codec.flush()
    override fun reset() = codec.reset()
    override fun askInputSize(format: MediaFormat, bytes: Int) = format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bytes)
    override fun stop() = codec.stop()
    override fun release() = try {
        codec.release()
    } finally {
        reports?.quitSafely()
        reports = null
    }
    override fun dequeueInputBuffer(timeoutUs: Long): Int = codec.dequeueInputBuffer(timeoutUs)
    override fun getInputBuffer(index: Int): ByteBuffer? = codec.getInputBuffer(index)
    override fun queueInputBuffer(index: Int, size: Int, ptsUs: Long, flags: Int) =
        codec.queueInputBuffer(index, 0, size, ptsUs, flags)
    override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int =
        codec.dequeueOutputBuffer(info, timeoutUs)
    override fun releaseOutputBuffer(index: Int, render: Boolean) = codec.releaseOutputBuffer(index, render)
    override fun releaseOutputBuffer(index: Int, renderNanos: Long) = codec.releaseOutputBuffer(index, renderNanos)
    override fun setOutputSurface(surface: android.view.Surface) = codec.setOutputSurface(surface)
    override fun scaleToFit() = codec.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT)
    override fun setOperatingRate(rate: Float) =
        codec.setParameters(Bundle().apply { putFloat(MediaFormat.KEY_OPERATING_RATE, rate) })
    override fun reportRendered(report: (ptsUs: Long, atNanos: Long) -> Unit) {
        val thread = reports ?: HandlerThread(REPORT_THREAD).also {
            it.start()
            reports = it
        }
        codec.setOnFrameRenderedListener({ _, ptsUs, atNanos -> report(ptsUs, atNanos) }, Handler(thread.looper))
    }
}

/**
 * Synchronous MediaCodec state. Decode operations run on KitePlayer's video worker. Surface swaps
 * are the sole cross-thread call and share [codecLock] with every codec operation, so a
 * `surfaceDestroyed` callback can synchronously move the producer before Android disconnects it.
 */
internal class MediaCodecVideoDecoder(
    openCodec: () -> CodecPort,
    openFallback: () -> FallbackOutput,
    private val format: MediaFormat,
    private val codecInput: CodecInput,
    private val stream: PlayerStreamInfo,
    private val target: MediaCodecSurfaceTarget,
    private val frameRotationDegrees: Int,
    private val frameMirrored: Boolean,
    private val outputContract: MediaCodecOutputContract,
    /** The turn the Surface shows, which the view sizes the Surface for (#428). */
    private val shownRotation: Int,
) : VideoDecoder, MediaCodecFrameOwner, MediaCodecSurfaceTarget.Switcher {
    override val hardware: HwdecStatus = HwdecStatus.HardwareZeroCopy(HwdecKind.MediaCodec)

    /** Every frame is a codec buffer for a Surface, with no copy in main memory. */
    override val output: FrameShape = FrameShape.Surface(HwSurfaceKind.MediaCodecBuffer, PlayerPixelFormat.Opaque)

    private val configuredSize: VideoSize = requireNotNull(stream.videoSize)
    private val fallback: FallbackOutput = openFallback()
    private val fallbackSurface: android.view.Surface = fallback.surface
    private val codec: CodecPort = try {
        openCodec()
    } catch (failure: Throwable) {
        fallback.close()
        throw failure
    }
    private val codecLock = Any()
    private val bufferInfo = MediaCodec.BufferInfo()
    private val readyFrames = ArrayDeque<VideoFrame>()
    private val releaseCommands = ConcurrentLinkedQueue<MediaCodecReleaseCommand>()
    private val outstanding = mutableMapOf<Int, Long>()
    private val pendingConfig = ArrayDeque<ByteArray>()
    private val releaseTimestamps = MediaCodecReleaseTimestampSequence()

    /** Present only where MediaCodec reports every rendered frame; see [mediaCodecReportsEveryRender]. */
    private val displayLedger: MediaCodecDisplayLedger? =
        if (mediaCodecReportsEveryRender()) MediaCodecDisplayLedger() else null
    private var pendingInput: PendingInput? = null

    private var generation: Generation = Generation.Initial
    private var decoderEpoch: Long = 0L
    private var drainQueued: Boolean = false
    private var eosOutputSeen: Boolean = false
    private var outputEstablished: Boolean = false
    @Volatile private var drained: Boolean = false
    @Volatile private var closed: Boolean = false
    private var codecReleased: Boolean = false
    @Volatile private var fatalFailure: Throwable? = null
    private var nextSyntheticPtsUs: Long = 0L
    private var outputSize: VideoSize = configuredSize
    private var outputColor: ColorSpaceInfo = outputContract.trustedOutputColor ?: stream.colorSpace
        ?: ColorSpaceInfo.guessFor(configuredSize.width, configuredSize.height)
    private var outputColorValidated: Boolean = outputContract.validateOutput == null ||
        (outputContract.trustedOutputColor ?: stream.colorSpace)?.let { declared ->
            outputContract.validateOutput.invoke(MediaCodecOutputColor(declared, reliable = true))
        } == true
    private var configuredSurface: android.view.Surface = fallbackSurface
    private var configuredSurfaceVersion: Long? = null

    /**
     * The source transfer the codec rolls off when it was asked for SDR output from a PQ or HLG
     * source. The open fails when the codec does not accept that request, and no frame leaves before
     * its output colour is validated, so every frame of such a decoder is tone mapped.
     */
    private val toneMappedFrom: String? = stream.colorSpace
        ?.takeIf { outputContract.requestedColorTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO && it.isHdr }
        ?.transfer?.name

    override val isDrained: Boolean get() = drained

    @Volatile private var damaged: Long = 0L
    override val damagedInputs: Long get() = damaged

    /** True from a damaged packet the codec got in part until the codec started again after it. */
    private var damageOffered: Boolean = false

    /** The largest packet so far, and whether the codec ends to start again with buffers that hold it (#1411). */
    private var inputNeeded: Int = 0
    private var grownTo: Int = 0
    private var growing: Boolean = false
    private var growDeadlineNanos: Long = 0L

    /** An input buffer the codec gave that nothing filled yet. */
    private var spareInput: Int? = null

    /** True while the codec, started again, can take only a keyframe. */
    private var waitingForKeyframe: Boolean = false

    init {
        try {
            synchronized(codecLock) {
                configureLocked(fallbackSurface)
            }
            target.bind(this)
        } catch (failure: Throwable) {
            target.unbind(this)
            synchronized(codecLock) {
                val _ = runCatching { codec.stop() }
                val _ = runCatching { codec.release() }
                codecReleased = true
            }
            val _ = runCatching { fallback.close() }
            throw failure
        }
    }

    /** Configures the codec for [surface] and starts it. Caller holds [codecLock]. */
    private fun configureLocked(surface: android.view.Surface) {
        codec.configure(format, surface)
        displayLedger?.let { ledger -> codec.reportRendered(ledger::rendered) }
        outputContract.requestedColorTransfer?.let { requested ->
            val accepted = codec.inputFormat.intOrNull(MediaFormat.KEY_COLOR_TRANSFER_REQUEST)
            check(accepted == requested) {
                "MediaCodec rejected output transfer request $requested (reported $accepted)"
            }
        }
        codec.start()
    }

    /**
     * Starts the codec again on the Surface it has. The pictures it still held are gone, and it can
     * begin only at a keyframe.
     */
    private fun restart() {
        while (true) readyFrames.pollFirst()?.close() ?: break
        rejectReleaseCommands()
        decoderEpoch += 1L
        outstanding.clear()
        displayLedger?.clear()
        drainQueued = false
        eosOutputSeen = false
        growing = false
        spareInput = null
        outputEstablished = false
        pendingConfig.clear()
        synchronized(codecLock) {
            ensureCodecHealthyLocked()
            try {
                codec.reset()
                configureLocked(configuredSurface)
            } catch (failure: Throwable) {
                abortCodecLocked(failure)
                throw failure
            }
        }
    }

    /**
     * Runs a call into the codec. A codec that fails on a packet that was damaged starts again at
     * the next keyframe, once for each run of damage, and [otherwise] is the answer (#1410).
     */
    private inline fun <T> outlivingDamage(otherwise: T, call: () -> T): T = try {
        call()
    } catch (failure: IllegalStateException) {
        if (!damageOffered || closed || fatalFailure != null) throw failure
        damageOffered = false
        val ending = drainQueued || pendingInput?.eos == true
        waitingForKeyframe = true
        restart()
        // The end was offered already and is not offered again, so it stays.
        pendingInput = if (ending) PendingInput(bytes = EMPTY_INPUT, ptsUs = 0L, eos = true) else null
        otherwise
    }

    override suspend fun send(packet: PlayerPacket?): Boolean {
        check(!closed) { "MediaCodec decoder is closed" }
        fatalFailure?.let { throw IllegalStateException("MediaCodec decoder failed", it) }
        outlivingDamage(Unit) { pumpInput() }
        if (packet == null && (drainQueued || pendingInput?.eos == true)) return true
        if (pendingInput != null) return false
        check(packet == null || !drainQueued) { "a packet was offered after MediaCodec drain started" }

        // Copy once and take ownership immediately. MediaCodec may transiently expose no input slot;
        // retaining the AU here keeps that ordinary state out of the SPI's stricter false-send path.
        if (packet != null && waitingForKeyframe && !packet.isKeyframe) return true
        val units = packet?.let { codecInput.packetUnits(it.copyBytes()) }
        if (units?.damaged == true) {
            // One broken packet does not end the decoder. The units before the damage still count (#1410).
            damaged += 1L
            if (units.bytes.isNotEmpty()) damageOffered = true
        }
        val payload = units?.bytes
        if (payload?.isEmpty() == true) return true
        if (packet != null) waitingForKeyframe = false
        pendingInput = if (payload == null) {
            PendingInput(bytes = EMPTY_INPUT, ptsUs = 0L, eos = true)
        } else {
            PendingInput(
                bytes = payload,
                ptsUs = requireNotNull(packet).let(::packetPts),
                eos = false,
                keyframe = packet.isKeyframe,
            )
        }
        outlivingDamage(Unit) { pumpInput() }
        return true
    }

    override suspend fun receive(): VideoFrame? {
        check(!closed) { "MediaCodec decoder is closed" }
        fatalFailure?.let { throw IllegalStateException("MediaCodec decoder failed", it) }
        val frame = outlivingDamage(null) {
            maintainCodec()
            pumpInput()
            readyFrames.pollFirst() ?: run {
                pumpOutput()
                readyFrames.pollFirst()
            }
        }
        if (frame != null) return frame
        if (eosOutputSeen && !growing) drained = true
        return null
    }

    override suspend fun flush(newGeneration: Generation) {
        check(!closed) { "MediaCodec decoder is closed" }
        while (true) readyFrames.pollFirst()?.close() ?: break
        // Seeking invalidates every queued timed release. Rendering one here would publish an old
        // generation after the new timeline has already started.
        rejectReleaseCommands()
        val replayCodecConfig = !outputEstablished
        codecCall { flush() }
        displayLedger?.clear()
        decoderEpoch += 1L
        releaseTimestamps.reset()
        outstanding.clear()
        rejectReleaseCommands()
        generation = newGeneration
        drainQueued = false
        eosOutputSeen = false
        growing = false
        spareInput = null
        drained = false
        nextSyntheticPtsUs = 0L
        pendingInput = null
        damageOffered = false
        pendingConfig.clear()
        if (replayCodecConfig) codecInput.configBuffers().forEach { pendingConfig.addLast(it) }
        drainFallbackImages()
    }

    override fun release(command: MediaCodecReleaseCommand) {
        if (closed) {
            command.complete(rendered = false)
            return
        }
        releaseCommands.add(command)
        if (closed && releaseCommands.remove(command)) command.complete(rendered = false)
    }

    /** The codec plans for the pictures of each second it must decode, more at a higher speed (#1413). */
    override fun setSpeed(speed: Double) {
        val rate = operatingRate(stream.frameRate, speed) ?: return
        // A plan that a codec refuses costs nothing but the plan.
        val _ = runCatching {
            codecCall { setOperatingRate(rate) }
            // For a codec that starts again.
            format.setFloat(MediaFormat.KEY_OPERATING_RATE, rate)
        }.onFailure { KiteLog.log(MEDIA_CODEC_LOG_TAG, "the codec refused an operating rate of $rate: ${it.message}") }
    }

    override fun close() {
        if (closed) return
        closed = true
        while (true) readyFrames.pollFirst()?.close() ?: break
        if (!codecReleased) {
            // Close is a discard boundary, not a final presentation opportunity.
            val _ = runCatching { rejectReleaseCommands() }
            outstanding.keys.toList().forEach { index ->
                val _ = runCatching { codecCall { releaseOutputBuffer(index, false) } }
            }
        }
        outstanding.clear()
        rejectReleaseCommands()
        try {
            synchronized(codecLock) {
                if (!codecReleased) {
                    val _ = runCatching { codec.stop() }
                    val _ = runCatching { codec.release() }
                    codecReleased = true
                }
            }
        } finally {
            displayLedger?.clear()
            val _ = runCatching { drainFallbackImages() }
            val _ = runCatching { fallback.close() }
            target.unbind(this)
        }
    }

    private fun pumpInput() {
        if (growing && !finishGrowing()) return
        val bytes = pendingConfig.firstOrNull() ?: pendingInput?.bytes ?: return
        val index = spareInput ?: acquireInputOrStageOutput() ?: return
        spareInput = null
        synchronized(codecLock) {
            ensureCodecHealthyLocked()
            val input = requireNotNull(codec.getInputBuffer(index)) {
                "MediaCodec returned a null input buffer in synchronous byte-buffer mode"
            }
            input.clear()
            if (pendingConfig.isEmpty() && !fits(requireNotNull(pendingInput), input.remaining(), index)) return
            check(bytes.size <= input.remaining()) {
                "MediaCodec input holds ${input.remaining()} bytes, codec data needs ${bytes.size}"
            }
            input.put(bytes)
            if (pendingConfig.isNotEmpty()) {
                codec.queueInputBuffer(index, bytes.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                pendingConfig.removeFirst()
            } else {
                val offered = requireNotNull(pendingInput)
                val flags = if (offered.eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                codec.queueInputBuffer(index, bytes.size, offered.ptsUs, flags)
                if (offered.eos) drainQueued = true else commitPacketPts(offered.ptsUs)
                pendingInput = null
            }
        }
    }

    /**
     * False when [offered] is larger than the codec's buffers, which come from the size at the open
     * (#1411). A keyframe then waits while the codec gives its last pictures, and starts it again with
     * larger buffers. Any other packet is dropped and counted, and the next keyframe does the same.
     * [index] stays with this decoder, because a codec takes no buffer back unfilled.
     */
    private fun fits(offered: PendingInput, capacity: Int, index: Int): Boolean {
        inputNeeded = maxOf(inputNeeded, offered.bytes.size)
        if (inputNeeded <= capacity) return true
        if (offered.keyframe && inputNeeded > grownTo) {
            codec.queueInputBuffer(index, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            growing = true
            growDeadlineNanos = System.nanoTime() + GROW_WAIT_NANOS
            return false
        }
        // A keyframe that fits no buffer after that is an error, which the caller finds.
        if (offered.bytes.size <= capacity || offered.keyframe) return true
        spareInput = index
        damaged += 1L
        pendingInput = null
        return false
    }

    /** True once the codec has started again with buffers of [inputNeeded] bytes. */
    private fun finishGrowing(): Boolean {
        maintainCodec()
        if (readyFrames.isNotEmpty()) return false
        if (!eosOutputSeen && pumpOutput()) return false
        // The pictures out there belong to the codec that ends, so they are shown first. A paused
        // player keeps them for as long as it likes, and then they are given up.
        val finished = eosOutputSeen && outstanding.isEmpty()
        if (!finished && System.nanoTime() < growDeadlineNanos) return false
        grownTo = inputNeeded + inputNeeded / 2
        codec.askInputSize(format, grownTo)
        restart()
        return true
    }

    /** One bounded codec poll. Null means the caller must receive before retrying the same packet. */
    private fun acquireInputOrStageOutput(): Int? {
        if (readyFrames.isNotEmpty()) return null
        maintainCodec()
        val index = codecCall { dequeueInputBuffer(DEQUEUE_POLL_US) }
        if (index >= 0) return index
        pumpOutput()
        return null
    }

    /** Returns true only when a real frame was added to [readyFrames]. */
    private fun pumpOutput(): Boolean {
        while (true) {
            val index = codecCall { dequeueOutputBuffer(bufferInfo, 0L) }
            when {
                index >= 0 -> {
                    outputEstablished = true
                    check(outputColorValidated) {
                        "MediaCodec did not report color metadata safe for this output target"
                    }
                    val flags = bufferInfo.flags
                    val eos = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val config = flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (config || bufferInfo.size <= 0) {
                        codecCall { releaseOutputBuffer(index, false) }
                        if (eos) eosOutputSeen = true
                        continue
                    }
                    val epoch = decoderEpoch
                    outstanding[index] = epoch
                    readyFrames.addLast(
                        MediaCodecBufferFrame(
                            owner = this,
                            outputIndex = index,
                            decoderEpoch = epoch,
                            target = target,
                            pts = Pts(bufferInfo.presentationTimeUs),
                            duration = frameDuration(),
                            generation = generation,
                            size = stream.frameSize(outputSize),
                            colorSpace = outputColor,
                            rotationDegrees = frameRotationDegrees,
                            mirrored = frameMirrored,
                            crop = stream.cropFitting(outputSize),
                            toneMappedFrom = toneMappedFrom,
                        ),
                    )
                    if (eos) eosOutputSeen = true
                    return true
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    outputEstablished = true
                    updateOutputFormat(codecCall { outputFormat })
                    codecCall { scaleToFit() }
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                else -> return false
            }
        }
    }

    private fun maintainCodec() {
        processReleaseCommands()
        drainFallbackImages()
    }

    private fun processReleaseCommands() {
        while (true) {
            val command = releaseCommands.poll() ?: break
            val ownedEpoch = outstanding[command.outputIndex]
            if (ownedEpoch == null || command.decoderEpoch != decoderEpoch || ownedEpoch != command.decoderEpoch) {
                command.complete(rendered = false)
                continue
            }
            outstanding.remove(command.outputIndex)

            target.withSnapshotCompletion(command::complete) { display ->
                var rendered = false
                val requestedVersion = command.displayVersion
                val renderNanos = command.renderNanos
                val render = renderNanos != null &&
                    requestedVersion != null &&
                    requestedVersion == display.version &&
                    display.isDisplayable
                synchronized(codecLock) {
                    ensureCodecHealthyLocked()
                    val targetsConfiguredDisplay = configuredSurface === display.surface &&
                        configuredSurfaceVersion == display.version
                    if (render && targetsConfiguredDisplay) {
                        val timestamp = try {
                            releaseTimestamps.normalize(requireNotNull(renderNanos)).also {
                                command.beforeRender(it)
                            }
                        } catch (prepareFailure: Throwable) {
                            try {
                                codec.releaseOutputBuffer(command.outputIndex, false)
                            } catch (discardFailure: Throwable) {
                                prepareFailure.addSuppressed(discardFailure)
                            }
                            throw prepareFailure
                        }
                        try {
                            codec.releaseOutputBuffer(command.outputIndex, timestamp)
                        } catch (releaseFailure: Throwable) {
                            try {
                                command.onRenderFailed(timestamp)
                            } catch (cancelFailure: Throwable) {
                                releaseFailure.addSuppressed(cancelFailure)
                            }
                            throw releaseFailure
                        }
                        rendered = true
                        // After the release, never before: a release that threw must not wait for an
                        // answer. The display needs at least a refresh, so the callback cannot win.
                        command.displayReport?.let { report -> displayLedger?.released(command.ptsUs, report) }
                    } else {
                        codec.releaseOutputBuffer(command.outputIndex, false)
                    }
                }
                rendered
            }
        }
    }

    private fun rejectReleaseCommands() {
        while (true) {
            val command = releaseCommands.poll() ?: return
            command.complete(rendered = false)
        }
    }

    override fun switchTo(snapshot: MediaCodecSurfaceTarget.Snapshot) {
        synchronized(codecLock) {
            // Closing: this waited for the codec to let go of the old Surface, and that is all (#1391).
            if (codecReleased) return
            ensureCodecHealthyLocked()
            val desired = snapshot.surface?.takeIf { snapshot.isDisplayable } ?: fallbackSurface
            val desiredVersion = snapshot.version.takeIf { desired !== fallbackSurface }
            if (desired === configuredSurface && desiredVersion == configuredSurfaceVersion) return
            try {
                codec.setOutputSurface(desired)
                configuredSurface = desired
                configuredSurfaceVersion = desiredVersion
            } catch (switchFailure: Throwable) {
                if (desired !== fallbackSurface) {
                    try {
                        codec.setOutputSurface(fallbackSurface)
                        configuredSurface = fallbackSurface
                        configuredSurfaceVersion = null
                        // The private surface only drains safely. It is not a successful display
                        // switch, so surface recovery must rebuild this decoder rather than leave
                        // playback black while the codec appears healthy.
                        fatalFailure = switchFailure
                    } catch (fallbackFailure: Throwable) {
                        switchFailure.addSuppressed(fallbackFailure)
                        abortCodecLocked(switchFailure)
                    }
                } else {
                    abortCodecLocked(switchFailure)
                }
                throw switchFailure
            }
        }
    }

    private inline fun <T> codecCall(block: CodecPort.() -> T): T = synchronized(codecLock) {
        ensureCodecHealthyLocked()
        codec.block()
    }

    private fun ensureCodecHealthyLocked() {
        fatalFailure?.let { throw IllegalStateException("MediaCodec decoder failed", it) }
        check(!codecReleased) { "MediaCodec decoder is released" }
    }

    /** Stops a codec that could not detach from a dying display Surface. Caller holds [codecLock]. */
    private fun abortCodecLocked(failure: Throwable) {
        fatalFailure = failure
        if (codecReleased) return
        val _ = runCatching { codec.stop() }
        val _ = runCatching { codec.release() }
        codecReleased = true
    }

    private fun drainFallbackImages() = fallback.drain()

    private fun packetPts(packet: PlayerPacket): Long {
        val declared = packet.pts ?: packet.dts
        return declared?.micros ?: nextSyntheticPtsUs
    }

    private fun commitPacketPts(ptsUs: Long) {
        nextSyntheticPtsUs = ptsUs + frameDurationMicros()
    }

    private fun frameDuration(): Pts? = frameDurationMicros().takeIf { it > 0L }?.let(::Pts)

    private fun frameDurationMicros(): Long = stream.frameRate
        ?.takeIf { it.isFinite() && it > 0.0 }
        ?.let { (1_000_000.0 / it).roundToLong().coerceAtLeast(1L) }
        ?: 33_333L

    private fun updateOutputFormat(format: MediaFormat) {
        val width = format.intOrNull(MediaFormat.KEY_CROP_RIGHT)
            ?.let { right -> right - (format.intOrNull(MediaFormat.KEY_CROP_LEFT) ?: 0) + 1 }
            ?: format.intOrNull(MediaFormat.KEY_WIDTH)
            ?: outputSize.width
        val height = format.intOrNull(MediaFormat.KEY_CROP_BOTTOM)
            ?.let { bottom -> bottom - (format.intOrNull(MediaFormat.KEY_CROP_TOP) ?: 0) + 1 }
            ?: format.intOrNull(MediaFormat.KEY_HEIGHT)
            ?: outputSize.height
        val detectedColor = mediaCodecOutputColorFromCodes(
            standard = format.intOrNull(MediaFormat.KEY_COLOR_STANDARD),
            transferCode = format.intOrNull(MediaFormat.KEY_COLOR_TRANSFER),
            range = format.intOrNull(MediaFormat.KEY_COLOR_RANGE),
            fallback = outputColor,
            outputContract = outputContract,
            sourceColorDeclared = stream.colorSpace != null,
        )
        outputContract.validateOutput?.let { validate ->
            check(validate(detectedColor)) {
                "MediaCodec reported color metadata this output target cannot represent: " +
                    detectedColor.colorSpace
            }
        }
        outputColor = detectedColor.colorSpace
        outputColorValidated = true
        if (width > 0 && height > 0) {
            outputSize = VideoSize(
                width = width,
                height = height,
                pixelAspectNumerator = configuredSize.pixelAspectNumerator,
                pixelAspectDenominator = configuredSize.pixelAspectDenominator,
            )
            target.publishGeometry(outputSize, shownRotation, stream.cropFitting(outputSize))
        }
    }

    private companion object {
        private const val DEQUEUE_POLL_US: Long = 2_000L

        /** How long a codec that must start again waits for the pictures it gave to be shown. */
        private const val GROW_WAIT_NANOS: Long = 1_000_000_000L
        private val EMPTY_INPUT: ByteArray = ByteArray(0)
    }
}

private data class PendingInput(val bytes: ByteArray, val ptsUs: Long, val eos: Boolean, val keyframe: Boolean = false)

private fun MediaFormat.intOrNull(key: String): Int? =
    if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null

private fun MediaFormat.applyColorHints(color: ColorSpaceInfo?) {
    val hints = color?.let(::mediaCodecColorHints) ?: return
    hints.standard?.let { setInteger(MediaFormat.KEY_COLOR_STANDARD, it) }
    hints.transfer?.let { setInteger(MediaFormat.KEY_COLOR_TRANSFER, it) }
    hints.range?.let { setInteger(MediaFormat.KEY_COLOR_RANGE, it) }
}

private val BT601_MATRICES = setOf(ColorMatrix.Bt601, ColorMatrix.Bt470bg, ColorMatrix.Smpte170m)

internal data class MediaCodecColorHints(
    val standard: Int?,
    val transfer: Int?,
    val range: Int?,
)

/**
 * Only emits Android keys that are exact representations of the stream declaration, or of this
 * library's guess for a stream that declares nothing (#1401). For a decoder the standard is only the
 * default for a bitstream that says nothing, and Android's own default is another one: BT.2020 for
 * 4K. A guess names no standard for an HDR stream.
 */
internal fun mediaCodecColorHints(color: ColorSpaceInfo): MediaCodecColorHints = MediaCodecColorHints(
    standard = when {
        !color.matrixSpecified && !color.primariesSpecified && color.isHdr -> null
        color.matrix == ColorMatrix.Bt709 && color.primaries == ColorPrimaries.Bt709 ->
            MediaFormat.COLOR_STANDARD_BT709
        // Matrix 5 and matrix 6 of ITU-T H.273 are the same numbers, so the primaries choose the key (#1408).
        color.matrix in BT601_MATRICES -> when (color.primaries) {
            ColorPrimaries.Bt470bg -> MediaFormat.COLOR_STANDARD_BT601_PAL
            ColorPrimaries.Smpte170m -> MediaFormat.COLOR_STANDARD_BT601_NTSC
            // The guess for standard definition. Both keys have its matrix.
            ColorPrimaries.Bt601 -> MediaFormat.COLOR_STANDARD_BT601_NTSC.takeUnless { color.primariesSpecified }
            else -> null
        }
        color.matrix == ColorMatrix.Bt2020Ncl && color.primaries == ColorPrimaries.Bt2020 ->
            MediaFormat.COLOR_STANDARD_BT2020
        else -> null
    },
    transfer = when (color.transfer) {
        ColorTransfer.Bt601,
        ColorTransfer.Bt709,
        ColorTransfer.Bt2020Ten,
        ColorTransfer.Bt2020Twelve,
        -> MediaFormat.COLOR_TRANSFER_SDR_VIDEO
        ColorTransfer.Linear -> MediaFormat.COLOR_TRANSFER_LINEAR
        ColorTransfer.Pq -> MediaFormat.COLOR_TRANSFER_ST2084
        ColorTransfer.Hlg -> MediaFormat.COLOR_TRANSFER_HLG
        ColorTransfer.Srgb,
        ColorTransfer.Gamma22,
        ColorTransfer.Gamma28,
        ColorTransfer.Unspecified,
        ColorTransfer.Smpte240m,
        ColorTransfer.Log,
        ColorTransfer.LogSqrt,
        ColorTransfer.Iec6196624,
        ColorTransfer.Bt1361Ecg,
        ColorTransfer.SmpteSt428,
        -> null
    },
    range = if (!color.rangeSpecified) null else if (color.fullRange) {
        MediaFormat.COLOR_RANGE_FULL
    } else {
        MediaFormat.COLOR_RANGE_LIMITED
    },
)

/**
 * The stream's static HDR metadata as `MediaFormat.KEY_HDR_STATIC_INFO` takes it: the CTA-861.3
 * Static Metadata Descriptor, type 1, in 25 little-endian bytes. Byte 0 is the type, then the red,
 * green and blue primaries and the white point as x and y in units of 0.00002, the mastering peak in
 * nits, the mastering black in units of 0.0001 nits, MaxCLL and MaxFALL, each an unsigned 16-bit
 * value. A field the stream does not state is 0, which the descriptor reads as unknown. Null for a
 * stream that is not PQ or states nothing.
 */
internal fun hdrStaticInfo(stream: PlayerStreamInfo): ByteBuffer? {
    val hdr = stream.hdr ?: return null
    if (stream.colorSpace?.transfer != ColorTransfer.Pq) return null
    fun unsigned16(value: Float): Short = (value + 0.5f).toInt().coerceIn(0, 0xFFFF).toShort()
    val primaries = hdr.masteringPrimaries
    val chromaticities = listOf(
        primaries?.redX, primaries?.redY, primaries?.greenX, primaries?.greenY,
        primaries?.blueX, primaries?.blueY, primaries?.whiteX, primaries?.whiteY,
    )
    val buffer = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN)
    buffer.put(0)
    chromaticities.forEach { buffer.putShort(unsigned16((it ?: 0f) * 50_000f)) }
    buffer.putShort(unsigned16(hdr.masteringMaxNits ?: 0f))
    buffer.putShort(unsigned16((hdr.masteringMinNits ?: 0f) * 10_000f))
    buffer.putShort(unsigned16((hdr.maxContentLightNits ?: 0).toFloat()))
    buffer.putShort(unsigned16((hdr.maxFrameAverageNits ?: 0).toFloat()))
    buffer.rewind()
    return buffer
}

/**
 * Whether MediaCodec can show [color] as well as the software path does.
 *
 * A standard range stream whose tags have no Android key is taken with no key (#1408): the codec
 * reads the tags from the bitstream, and the software path ignores the primaries and the standard
 * range transfer. What Android has no conversion for stays in software, such as BT.2020 constant
 * luminance and the camera log curves. An HDR stream needs its exact key.
 */
internal fun canRepresentMediaCodecColorExactly(color: ColorSpaceInfo?): Boolean {
    color ?: return true
    when (color.matrix) {
        ColorMatrix.Bt2020Cl,
        ColorMatrix.ICtCp,
        ColorMatrix.Identity,
        ColorMatrix.YCgCo,
        ColorMatrix.Smpte240m,
        -> return false
        else -> Unit
    }
    when (color.transfer) {
        ColorTransfer.Log,
        ColorTransfer.LogSqrt,
        ColorTransfer.SmpteSt428,
        -> return false
        else -> Unit
    }
    if (!color.isHdr) return true
    // A matrix and primaries that are both a guess are no declaration the codec has to be told.
    val standardDeclared = (color.matrixSpecified || color.primariesSpecified) &&
        (color.matrix != ColorMatrix.Unspecified || color.primaries != ColorPrimaries.Unspecified)
    return !standardDeclared || mediaCodecColorHints(color).standard != null
}

internal fun isRecognizedMediaCodecColorStandard(value: Int?): Boolean = when (value) {
    MediaFormat.COLOR_STANDARD_BT601_NTSC,
    MediaFormat.COLOR_STANDARD_BT601_PAL,
    MediaFormat.COLOR_STANDARD_BT2020,
    MediaFormat.COLOR_STANDARD_BT709,
    -> true
    else -> false
}

internal fun isRecognizedMediaCodecColorTransfer(value: Int?): Boolean = when (value) {
    MediaFormat.COLOR_TRANSFER_LINEAR,
    MediaFormat.COLOR_TRANSFER_ST2084,
    MediaFormat.COLOR_TRANSFER_HLG,
    MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
    -> true
    else -> false
}

internal fun isRecognizedMediaCodecColorRange(value: Int?): Boolean = when (value) {
    MediaFormat.COLOR_RANGE_FULL,
    MediaFormat.COLOR_RANGE_LIMITED,
    -> true
    else -> false
}

/** Resolves only recognized public color keys; an accepted transfer request proves transfer only. */
internal fun mediaCodecOutputColorFromCodes(
    standard: Int?,
    transferCode: Int?,
    range: Int?,
    fallback: ColorSpaceInfo,
    outputContract: MediaCodecOutputContract,
    sourceColorDeclared: Boolean,
): MediaCodecOutputColor {
    val recognizedStandard = standard.takeIf(::isRecognizedMediaCodecColorStandard)
    val recognizedTransfer = transferCode.takeIf(::isRecognizedMediaCodecColorTransfer)
    val recognizedRange = range.takeIf(::isRecognizedMediaCodecColorRange)
    // configure() verified that inputFormat echoed this request. Some codecs omit the redundant
    // SDR transfer key from their output format; that handshake never proves the color standard.
    val effectiveTransfer = recognizedTransfer ?: outputContract.requestedColorTransfer
    val requestedOutputFallback = if (
        outputContract.requestedColorTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO
    ) {
        // Android's decoder-side HDR conversion contract is limited-range BT.709 SDR. This fills
        // omitted transfer/range dimensions.
        ColorSpaceInfo()
    } else {
        fallback
    }
    val color = colorSpaceFromCodes(
        standard = recognizedStandard,
        transferCode = effectiveTransfer,
        range = recognizedRange,
        fallback = requestedOutputFallback,
    )
    val reliable = outputContract.trustedOutputColor != null ||
        (recognizedStandard != null && effectiveTransfer != null) ||
        sourceColorDeclared
    return MediaCodecOutputColor(color, reliable)
}

internal fun colorSpaceFromCodes(
    standard: Int?,
    transferCode: Int?,
    range: Int?,
    fallback: ColorSpaceInfo,
): ColorSpaceInfo {
    val matrix = when (standard) {
        MediaFormat.COLOR_STANDARD_BT601_NTSC -> ColorMatrix.Smpte170m
        MediaFormat.COLOR_STANDARD_BT601_PAL -> ColorMatrix.Bt470bg
        MediaFormat.COLOR_STANDARD_BT2020 -> ColorMatrix.Bt2020Ncl
        MediaFormat.COLOR_STANDARD_BT709 -> ColorMatrix.Bt709
        else -> fallback.matrix
    }
    val primaries = when (standard) {
        MediaFormat.COLOR_STANDARD_BT601_NTSC -> ColorPrimaries.Smpte170m
        MediaFormat.COLOR_STANDARD_BT601_PAL -> ColorPrimaries.Bt470bg
        MediaFormat.COLOR_STANDARD_BT2020 -> ColorPrimaries.Bt2020
        MediaFormat.COLOR_STANDARD_BT709 -> ColorPrimaries.Bt709
        else -> fallback.primaries
    }
    val transfer = when (transferCode) {
        MediaFormat.COLOR_TRANSFER_LINEAR -> ColorTransfer.Linear
        MediaFormat.COLOR_TRANSFER_ST2084 -> ColorTransfer.Pq
        MediaFormat.COLOR_TRANSFER_HLG -> ColorTransfer.Hlg
        MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> when (standard) {
            MediaFormat.COLOR_STANDARD_BT601_NTSC,
            MediaFormat.COLOR_STANDARD_BT601_PAL,
            -> ColorTransfer.Bt601
            MediaFormat.COLOR_STANDARD_BT2020 -> ColorTransfer.Bt2020Ten
            MediaFormat.COLOR_STANDARD_BT709 -> ColorTransfer.Bt709
            else -> when (fallback.transfer) {
                ColorTransfer.Bt601,
                ColorTransfer.Bt709,
                ColorTransfer.Bt2020Ten,
                ColorTransfer.Bt2020Twelve,
                -> fallback.transfer
                else -> ColorTransfer.Bt709
            }
        }
        else -> fallback.transfer
    }
    return ColorSpaceInfo(
        matrix = matrix,
        primaries = primaries,
        transfer = transfer,
        fullRange = when (range) {
            MediaFormat.COLOR_RANGE_FULL -> true
            MediaFormat.COLOR_RANGE_LIMITED -> false
            else -> fallback.fullRange
        },
        chromaLocation = fallback.chromaLocation,
        rangeSpecified = isRecognizedMediaCodecColorRange(range) || fallback.rangeSpecified,
        // These three follow rangeSpecified above and are not optional to set: they DEFAULT to
        // true, so leaving them out makes an unrecognized code claim the source declared it, which
        // is the opposite of what an unrecognized code means. MediaCodec's COLOR_STANDARD carries
        // matrix and primaries together, so both derive from the same recognition.
        matrixSpecified = isRecognizedMediaCodecColorStandard(standard) || fallback.matrixSpecified,
        primariesSpecified = isRecognizedMediaCodecColorStandard(standard) || fallback.primariesSpecified,
        transferSpecified = isRecognizedMediaCodecColorTransfer(transferCode) || fallback.transferSpecified,
    )
}
