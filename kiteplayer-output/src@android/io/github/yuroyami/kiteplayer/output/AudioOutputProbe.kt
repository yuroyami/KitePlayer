package io.github.yuroyami.kiteplayer.output

import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.Spatializer
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.github.yuroyami.kiteplayer.AudioContent
import java.util.concurrent.Executor
import android.media.AudioFormat as PlatformAudioFormat

/**
 * What the sink asks the system about the output before it opens a track, behind a seam so the
 * host suite can answer with a fake. Production is [PlatformAudioOutputProbe], which needs an
 * `AudioManager` and so a `Context`; a sink made without one has no probe and opens what the
 * engine asks, as before.
 */
internal interface AudioOutputProbe {
    /** The channels of the route media plays through, or null when Android does not say (#466). */
    fun routeChannelCount(): Int?

    /**
     * Whether the system would place a track of [channels] around the listener (#699): Android's
     * `Spatializer`, from API 32, is available, turned on, and says it can take that layout for
     * [content]. False on older Android.
     */
    fun spatializes(sampleRate: Int, channels: Int, content: AudioContent): Boolean

    /**
     * Calls [onChange] when the answers above may have changed: spatial audio turned on or off, or
     * an output added or removed. Returns what stops the watch.
     */
    fun watch(onChange: () -> Unit): () -> Unit

    /** `Build.VERSION.SDK_INT`, for the bit-perfect rule (#432). */
    val sdkInt: Int get() = 0

    /** The connected USB outputs and the mixer formats Android lists for each (#432, #1200). */
    fun usbRoutes(): List<UsbRoute> = emptyList()

    /** Asks Android to mix media to [route] in [format]; false when it refuses (#432). */
    fun preferMixer(route: UsbRoute, format: MixerFormat): Boolean = false

    /** Gives [route] back to the system's own mixer (#432). */
    fun clearMixer(route: UsbRoute) {}
}

/** How many channels the sink opens for a request, and whether the system places them (#699). */
internal data class ChannelPlan(val channels: Int, val spatialized: Boolean)

/**
 * The channels a track opens with for a request of [requested] channels (#699).
 *
 * The counts `AudioTrack` has masks for (1, 2, 6 and 8) open as asked and anything else as stereo,
 * as before. A surround request on a two-channel route, which is headphones, a headset or the
 * phone's speaker, opens with its surround layout only when [spatializes] says the system places
 * it around the listener. Otherwise it opens as stereo, and the engine folds the mix itself, with
 * its own downmix or the binaural one when that is asked for. A route of more channels, or one
 * Android says nothing about, opens what is asked, so a receiver gets every channel.
 */
internal fun planOutputChannels(requested: Int, routeChannels: Int?, spatializes: (Int) -> Boolean): ChannelPlan {
    val supported = when (requested) {
        1, 2, 6, 8 -> requested
        else -> 2
    }
    if (supported <= 2 || routeChannels != 2) return ChannelPlan(supported, spatialized = false)
    return if (spatializes(supported)) ChannelPlan(supported, spatialized = true) else ChannelPlan(2, spatialized = false)
}

/**
 * The `AudioTrack` channel mask for [channels]. 5.1 and 7.1-surround use the platform orders that
 * match FFmpeg's native interleave (FL FR FC LFE BL BR [SL SR]), so the engine's samples reach the
 * right speakers without a remap.
 */
internal fun channelMaskFor(channels: Int): Int = when (channels) {
    1 -> PlatformAudioFormat.CHANNEL_OUT_MONO
    2 -> PlatformAudioFormat.CHANNEL_OUT_STEREO
    6 -> PlatformAudioFormat.CHANNEL_OUT_5POINT1
    8 -> PlatformAudioFormat.CHANNEL_OUT_7POINT1_SURROUND
    else -> PlatformAudioFormat.CHANNEL_OUT_STEREO
}

/**
 * The attributes media plays with, which the bit-perfect mixer preference is set for (#432). A
 * function, not a file-level value: a value here would build Android objects when the file's class
 * loads, which the pure functions above share, and a host JVM has only stubs for them.
 */
private fun media(): AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()

/** The production probe, over the application's `AudioManager`. */
internal class PlatformAudioOutputProbe(private val audioManager: AudioManager) : AudioOutputProbe {

    override fun routeChannelCount(): Int? = runCatching { mediaRouteChannelCount(audioManager) }.getOrNull()

    override fun spatializes(sampleRate: Int, channels: Int, content: AudioContent): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S_V2) return false
        return runCatching {
            val spatializer = audioManager.spatializer
            spatializer.immersiveAudioLevel != Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE &&
                spatializer.isAvailable &&
                spatializer.isEnabled &&
                spatializer.canBeSpatialized(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(contentType(content))
                        .build(),
                    PlatformAudioFormat.Builder()
                        .setEncoding(PlatformAudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMaskFor(channels))
                        .build(),
                )
        }.getOrDefault(false)
    }

    override val sdkInt: Int get() = Build.VERSION.SDK_INT

    override fun usbRoutes(): List<UsbRoute> {
        val playing = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            null
        } else {
            runCatching { audioManager.getAudioDevicesForAttributes(media()).map { it.id } }.getOrNull()
        }
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
            .map { usbRouteOf(it, playing?.contains(it.id)) }
    }

    private fun usbRouteOf(usb: AudioDeviceInfo, playsMedia: Boolean?): UsbRoute {
        val name = usb.productName?.toString()?.takeIf { it.isNotBlank() } ?: "USB audio device"
        if (Build.VERSION.SDK_INT < BIT_PERFECT_SDK) return UsbRoute(name, emptyList(), usb, playsMedia)
        val formats = audioManager.getSupportedMixerAttributes(usb).mapNotNull { attributes ->
            val format = attributes.format
            val encoding = when (format.encoding) {
                PlatformAudioFormat.ENCODING_PCM_16BIT -> DriverEncoding.Pcm16Exact
                PlatformAudioFormat.ENCODING_PCM_24BIT_PACKED -> DriverEncoding.Pcm24Packed
                PlatformAudioFormat.ENCODING_PCM_32BIT -> DriverEncoding.Pcm32
                PlatformAudioFormat.ENCODING_PCM_FLOAT -> DriverEncoding.Float
                else -> return@mapNotNull null
            }
            MixerFormat(
                sampleRate = format.sampleRate,
                channels = format.channelCount,
                encoding = encoding,
                bitPerfect = attributes.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT,
                handle = attributes,
            )
        }
        return UsbRoute(name, formats, usb, playsMedia)
    }

    override fun preferMixer(route: UsbRoute, format: MixerFormat): Boolean {
        if (Build.VERSION.SDK_INT < BIT_PERFECT_SDK) return false
        val device = route.handle as? AudioDeviceInfo ?: return false
        val attributes = format.handle as? AudioMixerAttributes ?: return false
        return audioManager.setPreferredMixerAttributes(media(), device, attributes)
    }

    override fun clearMixer(route: UsbRoute) {
        if (Build.VERSION.SDK_INT < BIT_PERFECT_SDK) return
        val device = route.handle as? AudioDeviceInfo ?: return
        audioManager.clearPreferredMixerAttributes(media(), device)
    }

    override fun watch(onChange: () -> Unit): () -> Unit {
        val devices = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = onChange()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = onChange()
        }
        val handler = Handler(Looper.getMainLooper())
        audioManager.registerAudioDeviceCallback(devices, handler)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S_V2) {
            return { audioManager.unregisterAudioDeviceCallback(devices) }
        }
        val spatializer = audioManager.spatializer
        val direct = Executor { it.run() }
        val state = object : Spatializer.OnSpatializerStateChangedListener {
            override fun onSpatializerEnabledChanged(spat: Spatializer, enabled: Boolean) = onChange()
            override fun onSpatializerAvailableChanged(spat: Spatializer, available: Boolean) = onChange()
        }
        spatializer.addOnSpatializerStateChangedListener(direct, state)
        return {
            audioManager.unregisterAudioDeviceCallback(devices)
            spatializer.removeOnSpatializerStateChangedListener(state)
        }
    }
}
