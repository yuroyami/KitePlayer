package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.AudioRoute
import io.github.yuroyami.kiteplayer.AudioRouteKind
import platform.AVFAudio.AVAudioSessionPortUSBAudio
import platform.AVFAudio.AVAudioSessionPortLineOut
import platform.AVFAudio.AVAudioSessionPortHDMI
import platform.AVFAudio.AVAudioSessionPortBuiltInSpeaker
import platform.AVFAudio.AVAudioSessionPortBuiltInReceiver
import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import platform.AVFAudio.AVAudioSessionPortAirPlay
import io.github.yuroyami.kiteplayer.AudioOutputDevice
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionPortBluetoothA2DP
import platform.AVFAudio.AVAudioSessionPortBluetoothLE
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionPortHeadphones
import platform.AVFAudio.AVAudioSessionMediaServicesWereResetNotification
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.currentRoute
import platform.AVFAudio.maximumOutputNumberOfChannels
import platform.AVFAudio.outputLatency
import platform.Foundation.NSNotificationCenter

/**
 * iOS has no device list and no default device of its own: the audio session owns the route, and
 * RemoteIO follows it. Route changes reach the player through the session's route notice instead.
 */
internal actual fun platformAppleOutputDevices(): AppleOutputDevices = object : AppleOutputDevices {
    override fun watchDefaultOutput(onChange: (detail: String) -> Unit): AutoCloseable? = null

    /** Nothing is ever bound on iOS, so there is no device to watch. */
    override fun watchDevice(device: UInt, onLost: (detail: String) -> Unit): AutoCloseable? = null

    /** The outputs of the current route, which are the only devices an app on iOS can name. */
    override fun devices(): List<AudioOutputDevice> =
        AVAudioSession.sharedInstance().currentRoute.outputs.mapNotNull { output ->
            (output as? AVAudioSessionPortDescription)?.let {
                AudioOutputDevice(id = it.UID, name = it.portName, isDefault = true)
            }
        }

    /** 0 for an output of the current route, which needs no binding, and null for anything else. */
    override fun deviceFor(id: String): UInt? = if (devices().any { it.id == id }) 0u else null

    /** What the current route can carry: two for headphones or the speaker, more for a surround receiver. */
    override fun outputChannelCount(): Int? =
        AVAudioSession.sharedInstance().maximumOutputNumberOfChannels.toInt().takeIf { it > 0 }

    /** Spatial audio as the user set it for an output of the current route (iOS 15 and later). */
    override fun spatialAudio(device: UInt): Boolean =
        AVAudioSession.sharedInstance().currentRoute.outputs.any {
            (it as? AVAudioSessionPortDescription)?.spatialAudioEnabled == true
        }

    /** The kind of each output of the current route, by the port that the session names. */
    override fun headphones(device: UInt): Boolean? {
        val ports = AVAudioSession.sharedInstance().currentRoute.outputs.mapNotNull { (it as? AVAudioSessionPortDescription)?.portType }
        if (ports.isEmpty()) return null
        return ports.any { it == AVAudioSessionPortHeadphones || it == AVAudioSessionPortBluetoothA2DP || it == AVAudioSessionPortBluetoothLE }
    }

    /** The first output of the current route, by the port that the session names. */
    override fun audioRoute(device: UInt): AudioRoute? {
        val port = AVAudioSession.sharedInstance().currentRoute.outputs.firstNotNullOfOrNull { it as? AVAudioSessionPortDescription } ?: return null
        val kind = when (port.portType) {
            AVAudioSessionPortBuiltInSpeaker, AVAudioSessionPortBuiltInReceiver -> AudioRouteKind.Speaker
            AVAudioSessionPortHeadphones, AVAudioSessionPortLineOut -> AudioRouteKind.Wired
            AVAudioSessionPortBluetoothA2DP, AVAudioSessionPortBluetoothLE, AVAudioSessionPortBluetoothHFP -> AudioRouteKind.Bluetooth
            AVAudioSessionPortUSBAudio -> AudioRouteKind.Usb
            AVAudioSessionPortHDMI -> AudioRouteKind.Hdmi
            AVAudioSessionPortAirPlay -> AudioRouteKind.AirPlay
            else -> AudioRouteKind.Other
        }
        return AudioRoute(port.UID, port.portName, kind)
    }

    /** The session's output latency for the current route, which is the only route there is. */
    override fun outputLatencyNanos(device: UInt): Long? =
        latencySecondsToNanos(AVAudioSession.sharedInstance().outputLatency)

    /** The session's route notice: headphones connecting or leaving change the latency. */
    override fun watchRoute(device: UInt, onChange: () -> Unit): AutoCloseable? {
        val center = NSNotificationCenter.defaultCenter
        val observer = center.addObserverForName(AVAudioSessionRouteChangeNotification, null, null) { _ -> onChange() }
        return AutoCloseable { center.removeObserver(observer) }
    }

    /** The session's reset notice: the audio unit and every session setting are gone (#837). */
    override fun watchServicesReset(onReset: () -> Unit): AutoCloseable? {
        val center = NSNotificationCenter.defaultCenter
        val observer = center.addObserverForName(AVAudioSessionMediaServicesWereResetNotification, null, null) { _ -> onReset() }
        return AutoCloseable { center.removeObserver(observer) }
    }
}
