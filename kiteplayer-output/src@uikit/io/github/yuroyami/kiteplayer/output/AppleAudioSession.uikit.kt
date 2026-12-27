@file:OptIn(kotlinx.cinterop.BetaInteropApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryAmbient
import platform.AVFAudio.AVAudioSessionCategoryOptionAllowBluetoothA2DP
import platform.AVFAudio.AVAudioSessionCategoryOptionDuckOthers
import platform.AVFAudio.AVAudioSessionCategoryOptionInterruptSpokenAudioAndMixWithOthers
import platform.AVFAudio.AVAudioSessionCategoryOptionMixWithOthers
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionModeDefault
import platform.AVFAudio.AVAudioSessionModeMoviePlayback
import platform.AVFAudio.AVAudioSessionModeSpokenAudio
import platform.AVFAudio.AVAudioSessionModeVoicePrompt
import platform.AVFAudio.AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation
import platform.AVFAudio.maximumOutputNumberOfChannels
import platform.AVFAudio.setActive
import platform.AVFAudio.setPreferredOutputNumberOfChannels
import platform.AVFAudio.setSupportsMultichannelContent
import platform.Foundation.NSError

internal actual fun platformAppleAudioSessionController(): AppleAudioSessionController =
    IosAppleAudioSessionController

private object IosAppleAudioSessionController : AppleAudioSessionController {
    private val session: AVAudioSession get() = AVAudioSession.sharedInstance()

    override fun setCategory(shape: AppleSessionShape) {
        call("configuring AVAudioSession for playback") { error ->
            session.setCategory(
                category = when (shape.category) {
                    AppleSessionCategory.Playback -> AVAudioSessionCategoryPlayback
                    AppleSessionCategory.Ambient -> AVAudioSessionCategoryAmbient
                    AppleSessionCategory.PlayAndRecord -> AVAudioSessionCategoryPlayAndRecord
                },
                mode = when (shape.mode) {
                    AppleSessionMode.Default -> AVAudioSessionModeDefault
                    AppleSessionMode.SpokenAudio -> AVAudioSessionModeSpokenAudio
                    AppleSessionMode.MoviePlayback -> AVAudioSessionModeMoviePlayback
                    AppleSessionMode.VoicePrompt -> AVAudioSessionModeVoicePrompt
                },
                options = shape.options.fold(0uL) { bits, option ->
                    bits or when (option) {
                        AppleSessionOption.MixWithOthers -> AVAudioSessionCategoryOptionMixWithOthers
                        AppleSessionOption.DuckOthers -> AVAudioSessionCategoryOptionDuckOthers
                        AppleSessionOption.InterruptSpokenAudio -> AVAudioSessionCategoryOptionInterruptSpokenAudioAndMixWithOthers
                        AppleSessionOption.BluetoothA2dp -> AVAudioSessionCategoryOptionAllowBluetoothA2DP
                    }
                },
                error = error,
            )
        }
    }

    override fun setActive(active: Boolean, notifyOthers: Boolean) {
        val action = if (active) "activating" else "deactivating"
        call("$action AVAudioSession") { error ->
            if (notifyOthers) {
                session.setActive(
                    active = active,
                    withOptions = AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation,
                    error = error,
                )
            } else {
                session.setActive(active = active, error = error)
            }
        }
    }

    override fun setMultichannelContent(offered: Boolean) {
        call("declaring multichannel content to AVAudioSession") { error ->
            session.setSupportsMultichannelContent(offered, error = error)
        }
    }

    override fun maximumOutputChannels(): Int = session.maximumOutputNumberOfChannels.toInt()

    override fun preferOutputChannels(channels: Int) {
        call("asking AVAudioSession for output channels") { error ->
            session.setPreferredOutputNumberOfChannels(channels.toLong(), error = error)
        }
    }

    private inline fun call(
        action: String,
        operation: (kotlinx.cinterop.CPointer<ObjCObjectVar<NSError?>>) -> Boolean,
    ) {
        memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            error.value = null
            if (!operation(error.ptr)) {
                val detail = error.value?.localizedDescription
                throw IllegalStateException(
                    if (detail.isNullOrBlank()) "$action failed" else "$action failed: $detail",
                )
            }
        }
    }
}
