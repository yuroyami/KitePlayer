@file:OptIn(KiteFFmpegLowLevelApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.AsyncFrame
import io.github.yuroyami.kiteffmpeg.AsyncMediaRuntime
import io.github.yuroyami.kiteffmpeg.AsyncMediaSource
import io.github.yuroyami.kiteffmpeg.AsyncPacket
import io.github.yuroyami.kiteffmpeg.AsyncStreamDecoder
import io.github.yuroyami.kiteffmpeg.FFmpegException
import io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi
import io.github.yuroyami.kiteffmpeg.WebAsyncRgbaConverter
import io.github.yuroyami.kiteffmpeg.dsl.DecoderOptions
import io.github.yuroyami.kiteffmpeg.dsl.DecoderSkip
import io.github.yuroyami.kiteplayer.DeinterlacePolicy
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.HwdecStatus
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.AudioBuffer
import io.github.yuroyami.kiteplayer.spi.AudioDecoder
import io.github.yuroyami.kiteplayer.spi.AudioDecoderFactory
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HdrStaticMetadata
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.frameCrop
import io.github.yuroyami.kiteplayer.spi.frameSize
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.js.JsAny

/**
 * FFmpeg's video decoders over the async runtime (#568). There is no hardware route on the web, and
 * the runtime has no filter graph, so a stream decodes in software as it came.
 */
internal class AsyncVideoDecoderFactory(
    private val owner: KiteFFmpegSource,
    private val source: AsyncMediaSource,
    private val runtime: AsyncMediaRuntime,
    private val scope: CoroutineScope,
) : VideoDecoderFactory {
    override val name: String = "KiteFFmpeg FFmpeg"

    override suspend fun create(stream: PlayerStreamInfo, hwdec: HwdecPolicy): VideoDecoder? =
        create(stream, hwdec, DeinterlacePolicy.Off)

    override suspend fun create(stream: PlayerStreamInfo, hwdec: HwdecPolicy, deinterlace: DeinterlacePolicy): VideoDecoder? {
        if (stream.kind != TrackKind.Video) return null
        if (platformDecoderSelection(stream.codec, hwdec).requiresHardware) return null
        if (owner.videoFilterDescription != null) {
            throw PlaybackException(
                PlaybackError.ConfigurationInvalid("MediaItem.videoFilter needs FFmpeg filter graphs, and this item is read without them"),
            )
        }
        // Not for a stream of unknown order, which nothing says needed it (#1306).
        if (deinterlace == DeinterlacePolicy.Always || deinterlace == DeinterlacePolicy.Auto && stream.fieldOrder.isInterlaced) {
            owner.onWarning(PlaybackWarning.DeinterlaceUnavailable(stream.codec, "this build has no bwdif filter"))
        }
        val decoder = source.openDecoder(
            owner.kiteStream(stream.index),
            lowDelay = owner.videoLowDelay,
            options = owner.videoDecoderOptions.takeIf { it.isNotEmpty() }?.let { DecoderOptions(options = it) },
        )
        return AsyncVideoDecoder(
            decoder = decoder,
            stream = stream,
            mapper = owner.mapper,
            converter = WebAsyncRgbaConverter(runtime),
            openingSkip = openingSkip(owner.videoDecoderOptions["skip_frame"]),
            warn = { owner.onWarning(it) },
            scope = scope,
        )
    }
}

/**
 * One stream's video decoder. Each picture is converted to RGBA as it is decoded, inside the
 * runtime's codec module, into a JavaScript array the frame then holds. The renderer draws without
 * calling into the module, so a frame paints while a read waits for the network, when the module
 * takes no call. The arrays are kept for the next pictures of the same size.
 */
private class AsyncVideoDecoder(
    private val decoder: AsyncStreamDecoder,
    private val stream: PlayerStreamInfo,
    private val mapper: TimestampMapper,
    private val converter: WebAsyncRgbaConverter,
    private val openingSkip: DecoderSkip,
    private val warn: (PlaybackWarning) -> Unit,
    private val scope: CoroutineScope,
) : VideoDecoder {

    private val continuity = VideoDecoderContinuity()
    private val pool = RgbaPool()
    private var generation: Generation = Generation.Initial

    /** The skip level the engine asked for, set on the decoder before the next packet goes in. */
    private var skip: DecoderSkip = openingSkip
    private var skipApplied: DecoderSkip = openingSkip

    /** Whether the engine asked to skip, whatever level the decoder was opened with. */
    private var skipping = false

    /** The newest packet that went in while the engine skipped: no picture up to it is shown (#1315). */
    private var unseenUntil: Pts? = null

    private var closed = false

    override val hardware: HwdecStatus get() = HwdecStatus.Software

    override val isDrained: Boolean get() = decoder.isDrained

    private val damage = DecoderDamage()

    override val damagedInputs: Long get() = damage.count

    override fun skipNonReferenceFrames(skip: Boolean) {
        skipping = skip
        if (openingSkip >= DecoderSkip.NonReference) return
        this.skip = if (skip) DecoderSkip.NonReference else openingSkip
    }

    override suspend fun send(packet: PlayerPacket?): Boolean {
        if (skip != skipApplied) {
            decoder.setSkipFrame(skip)
            skipApplied = skip
        }
        val own = (packet as AsyncPlayerPacket?)?.packet
        val taken = decoder.send(own?.native)
        damage.update(decoder.corruptDataSkipped, atJoint = taken && own?.isAtJoint == true)
        val at = packet?.pts
        if (taken && skipping && at != null) unseenUntil = maxOf(at, unseenUntil ?: at)
        return taken
    }

    override suspend fun receive(): VideoFrame? {
        val frame = decoder.receive().also { damage.update(decoder.corruptDataSkipped) } ?: return null
        try {
            return stage(frame)
        } finally {
            frame.close()
        }
    }

    private suspend fun stage(frame: AsyncFrame): VideoFrame {
        val info = frame.info
        val duration = mapper.mapDuration(frame.durationMicros)
        val pts = continuity.timestamp(
            real = mapper.mapTimestamp(frame.ptsMicros, decoder.stream.index),
            duration = duration,
            frameRate = stream.frameRate,
            isKeyframe = info.isKeyframe,
        )
        if (stream.dolbyVision?.baseLayerPlaysAlone == false && continuity.claimDolbyVisionWarning()) {
            warn(
                PlaybackWarning.ColorApproximated(
                    "Dolby Vision profile ${stream.dolbyVision?.profileName} on stream ${stream.index} is not composed " +
                        "on the web, so its base layer is shown as it is",
                ),
            )
        }
        val stored = VideoSize(
            width = info.width,
            height = info.height,
            pixelAspectNumerator = info.sampleAspectRatio.num,
            pixelAspectDenominator = info.sampleAspectRatio.den,
        )
        val bytes = info.width.toLong() * info.height * 4
        // The engine closes a picture before the target of a seek without showing it, so it gets none.
        val seen = unseenUntil.let { it == null || pts > it }
        val rgba = if (seen && info.width > 0 && info.height > 0 && bytes <= Int.MAX_VALUE) pool.take(bytes.toInt()) else null
        val painted = rgba != null && try {
            converter.copyInto(frame, rgba).also { if (it) dropAlpha(info, rgba) }
        } catch (failure: FFmpegException) {
            false
        }
        if (rgba != null && !painted) pool.give(rgba)
        val captions = try {
            frame.closedCaptions()
        } catch (unreadable: FFmpegException) {
            null
        }
        return AsyncWebVideoFrame(
            rgba = rgba?.takeIf { painted },
            pool = pool,
            pts = pts,
            duration = duration,
            generation = generation,
            size = stream.frameSize(stored),
            pixelFormat = info.pixelFormat.toPlayerFormat(),
            colorSpace = info.color.withKnownNames(info.width, info.height).toPlayerColorSpace(info.pixelFormat),
            hdr = info.hdr?.toPlayerHdr() ?: stream.hdr,
            rotationDegrees = stream.rotationDegrees,
            mirrored = stream.mirrored,
            crop = stream.frameCrop(stored)?.takeIf { it.fits(info.width, info.height) },
            closedCaptions = captions,
        )
    }

    override suspend fun flush(newGeneration: Generation) {
        decoder.flush()
        damage.reset()
        generation = newGeneration
        unseenUntil = null
        continuity.resetEpoch()
    }

    override fun close() {
        if (closed) return
        closed = true
        pool.clear()
        scope.launch {
            try {
                decoder.close()
            } finally {
                converter.close()
            }
        }
    }
}

/**
 * A picture already converted to RGBA, held in a JavaScript array (#568). [paintInto] copies it to
 * the renderer's array in one call.
 */
internal class AsyncWebVideoFrame(
    private var rgba: JsAny?,
    private val pool: RgbaPool,
    override val pts: Pts,
    override val duration: Pts?,
    override val generation: Generation,
    override val size: VideoSize,
    override val pixelFormat: PlayerPixelFormat,
    override val colorSpace: ColorSpaceInfo,
    override val hdr: HdrStaticMetadata?,
    override val rotationDegrees: Int,
    override val mirrored: Boolean,
    crop: PictureCrop?,
    override val closedCaptions: ByteArray?,
) : VideoFrame {
    override var crop: PictureCrop? = crop
        private set

    override fun cropTo(crop: PictureCrop): Boolean {
        this.crop = crop
        return true
    }

    override val hardwareSurface: HwSurfaceKind? get() = null

    /** False for a picture before the target of a seek, which nothing shows (#1315). */
    val hasPicture: Boolean get() = rgba != null

    /** Copies the picture into [destination], an array of the same length. False when there is none to copy. */
    fun paintInto(destination: JsAny): Boolean {
        val picture = rgba ?: return false
        if (rgbaLength(destination) != rgbaLength(picture)) return false
        copyRgba(destination, picture)
        return true
    }

    override fun close() {
        val picture = rgba ?: return
        rgba = null
        pool.give(picture)
    }
}

/** The RGBA arrays of one decoder, kept for the next pictures of the same size. */
internal class RgbaPool {
    private val free = ArrayDeque<JsAny>()
    private var length = -1
    private var closed = false

    fun take(bytes: Int): JsAny {
        if (bytes != length) {
            free.clear()
            length = bytes
        }
        return free.removeFirstOrNull() ?: newRgba(bytes)
    }

    fun give(array: JsAny) {
        if (closed || rgbaLength(array) != length || free.size >= MAX_KEPT) return
        free.addLast(array)
    }

    fun clear() {
        closed = true
        free.clear()
    }

    private companion object {
        /** Enough for the pictures between decode and display. A 1080p picture is 8.3 MB. */
        const val MAX_KEPT = 4
    }
}

private fun newRgba(length: Int): JsAny = js("new Uint8ClampedArray(length)")

private fun rgbaLength(array: JsAny): Int = js("array.length")

private fun copyRgba(destination: JsAny, source: JsAny): Unit = js("destination.set(source)")

/** FFmpeg's audio decoders over the async runtime (#568). */
internal class AsyncAudioDecoderFactory(
    private val owner: KiteFFmpegSource,
    private val source: AsyncMediaSource,
    private val scope: CoroutineScope,
) : AudioDecoderFactory {
    override val name: String = "KiteFFmpeg FFmpeg"

    override suspend fun create(stream: PlayerStreamInfo): AudioDecoder? {
        if (stream.kind != TrackKind.Audio) return null
        val kiteStream = owner.kiteStream(stream.index)
        // Low delay: a player waits on these frames, and holding them back for reordering costs latency.
        val decoder = source.openDecoder(kiteStream, lowDelay = true)
        val reopen: suspend (DecoderOptions) -> AsyncStreamDecoder = { source.openDecoder(kiteStream, lowDelay = true, options = it) }
        return AsyncAudioDecoder(decoder, reopen, stream, owner.mapper, kiteStream.audio?.channelLayoutMask, scope)
    }
}

/**
 * One stream's audio decoder. It dates buffers as the blocking one does: from the frame's own time,
 * or counted on in samples from the last one that had a time.
 */
private class AsyncAudioDecoder(
    private var decoder: AsyncStreamDecoder,
    private val reopen: suspend (DecoderOptions) -> AsyncStreamDecoder,
    stream: PlayerStreamInfo,
    private val mapper: TimestampMapper,
    declaredChannelLayoutMask: Long?,
    private val scope: CoroutineScope,
) : AudioDecoder {

    private var generation: Generation = Generation.Initial
    private var anchorMicros: Long = 0
    private var samplesSinceAnchor: Long = 0
    private var closed = false

    override var outputFormat: AudioFormat = audioFormat(
        sampleRate = stream.sampleRate ?: 48_000,
        sourceChannels = stream.channels ?: 2,
        mask = declaredChannelLayoutMask,
    )
        private set

    override val isDrained: Boolean get() = decoder.isDrained

    private val damage = DecoderDamage()

    override val damagedInputs: Long get() = damage.count

    override suspend fun send(packet: PlayerPacket?): Boolean {
        val own = (packet as AsyncPlayerPacket?)?.packet
        if (own != null && dolby.isStale) changeDecoder()
        val taken = decoder.send(own?.native)
        damage.update(decoder.corruptDataSkipped, atJoint = taken && own?.isAtJoint == true)
        if (taken && own != null && dolby.applies) {
            if (dolby.reads) dolby.read(own.header(DolbyGain.HEADER_BYTES))
            val copy = own.native.copy()
            dropLast()
            lastPacket = copy
        }
        return taken
    }

    private val dolby = DolbyGain(stream.codec)

    /** The last packet of a Dolby sound, which a decoder that takes over hears first (#1820). */
    private var lastPacket: AsyncPacket? = null

    override fun setDynamicRange(strength: Float, night: Boolean) = dolby.want(strength, night)

    /** As the blocking decoder does it. FFmpeg's own Dolby decoder holds nothing back, so the old one owes nothing. */
    private suspend fun changeDecoder() {
        val next = reopen(dolby.takeOptions())
        val old = decoder
        decoder = next
        scope.launch { old.close() }
        try {
            lastPacket?.let { next.send(it) }
            while (true) (next.receive() ?: break).close()
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Throwable) {
            // A damaged packet was the old decoder's to report.
        }
        damage.restart(next.corruptDataSkipped)
    }

    private fun dropLast() {
        val last = lastPacket ?: return
        lastPacket = null
        scope.launch { last.close() }
    }

    override suspend fun receive(): AudioBuffer? {
        val frame = decoder.receive().also { damage.update(decoder.corruptDataSkipped) } ?: return null
        try {
            val info = frame.info
            if (info.sampleRate > 0 && info.channelCount > 0) {
                val candidate = audioFormat(info.sampleRate, info.channelCount, info.channelLayoutMask)
                if (candidate != outputFormat) {
                    // The sample count is in the old rate, so it is turned into time before the rate changes.
                    val oldRate = outputFormat.sampleRate
                    if (oldRate > 0 && samplesSinceAnchor > 0) {
                        anchorMicros += samplesSinceAnchor * 1_000_000L / oldRate
                        samplesSinceAnchor = 0
                    }
                    outputFormat = candidate
                }
            }
            val mapped = mapper.mapTimestamp(frame.ptsMicros, decoder.stream.index)
            val pts = if (mapped != null) {
                anchorMicros = mapped.micros
                samplesSinceAnchor = 0
                mapped
            } else {
                val rate = if (info.sampleRate > 0) info.sampleRate else outputFormat.sampleRate
                if (rate > 0) Pts(anchorMicros + samplesSinceAnchor * 1_000_000L / rate) else Pts(anchorMicros)
            }
            samplesSinceAnchor += info.sampleCount
            // The planes are read from the module's memory, which works while a read is parked.
            val samples = decodeToFloat(frame.copyPlanesToByteArray(), info, outputFormat.channels)
            return FloatAudioBuffer(samples, info.sampleCount, pts, generation, outputFormat, dolby.narrowsForNight)
        } finally {
            frame.close()
        }
    }

    override suspend fun flush(newGeneration: Generation) {
        decoder.flush()
        damage.reset()
        dropLast()
        generation = newGeneration
        anchorMicros = 0
        samplesSinceAnchor = 0
    }

    override fun close() {
        if (closed) return
        closed = true
        dropLast()
        scope.launch { decoder.close() }
    }
}

/** Decoded samples, interleaved at [format]'s channel count. */
private class FloatAudioBuffer(
    private val samples: FloatArray,
    override val frameCount: Int,
    override val pts: Pts,
    override val generation: Generation,
    override val format: AudioFormat,
    override val isNightCompressed: Boolean,
) : AudioBuffer {
    override fun copyChannel(channel: Int, into: FloatArray, offset: Int) {
        val channels = format.channels
        val source = if (channel < channels) channel else 0
        for (i in 0 until frameCount) into[offset + i] = samples[i * channels + source]
    }

    override fun copyInterleaved(into: FloatArray, offset: Int) {
        samples.copyInto(into, offset, 0, frameCount * format.channels)
    }

    override fun close() {}
}
