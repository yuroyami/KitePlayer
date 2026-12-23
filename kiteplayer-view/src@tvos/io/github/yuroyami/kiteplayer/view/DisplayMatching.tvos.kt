@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import platform.AVFoundation.AVDisplayCriteria
import platform.AVKit.AVDisplayManagerModeSwitchEndNotification
import platform.AVKit.AVDisplayManagerModeSwitchStartNotification
import platform.AVKit.avDisplayManager
import platform.CoreFoundation.CFRelease
import platform.CoreMedia.CMVideoFormatDescriptionCreate
import platform.CoreMedia.CMVideoFormatDescriptionRefVar
import platform.CoreMedia.kCMVideoCodecType_H264
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSProcessInfo
import platform.UIKit.UIWindow
import platform.darwin.NSObjectProtocol

/**
 * Asks the television for the refresh rate of the video (#1446). The system does it only when the
 * viewer turned "Match Frame Rate" on. The criteria name a plain H.264 video: only the rate and the
 * dynamic range matter there, and the renderer shows standard range.
 */
internal actual fun displayMatching(player: KitePlayer): DisplayMatching? =
    // AVDisplayCriteria has an initializer that takes a rate since tvOS 17.
    if (NSProcessInfo.processInfo.operatingSystemVersion.useContents { majorVersion } < 17) null else TvosDisplayMatching(player)

private class TvosDisplayMatching(player: KitePlayer) : DisplayMatching {
    private val hold = ModeSwitchHold(
        playRequested = { player.state.value.playRequested },
        transportMark = { player.transportMark },
        pause = { refusable { player.pause() } },
        play = { refusable { player.play() } },
    )
    private val center = NSNotificationCenter.defaultCenter
    private val observers: List<NSObjectProtocol> = listOf(
        observe(AVDisplayManagerModeSwitchStartNotification) { hold.began() },
        observe(AVDisplayManagerModeSwitchEndNotification) { hold.ended() },
    )
    private var window: UIWindow? = null
    private var asked: DisplayWish = DisplayWish.Own

    override fun follow(window: UIWindow, snapshot: PlayerSnapshot) {
        this.window = window
        val wish = displayWish(snapshot)
        if (wish == DisplayWish.Keep || wish == asked) return
        asked = wish
        window.avDisplayManager().preferredDisplayCriteria = (wish as? DisplayWish.Match)?.let(::criteria)
    }

    override fun close() {
        observers.forEach(center::removeObserver)
        if (asked != DisplayWish.Own) window?.avDisplayManager()?.preferredDisplayCriteria = null
        asked = DisplayWish.Own
        window = null
        // The end of a change that still runs is not heard any more.
        hold.ended()
    }

    private fun observe(name: String?, block: () -> Unit): NSObjectProtocol =
        center.addObserverForName(name = name, `object` = null, queue = NSOperationQueue.mainQueue, usingBlock = { block() })

    /** A player that closed meanwhile refuses the call. */
    private inline fun refusable(block: () -> Unit) {
        try {
            block()
        } catch (_: IllegalStateException) {
        }
    }

    private fun criteria(match: DisplayWish.Match): AVDisplayCriteria? = memScoped {
        val description = alloc<CMVideoFormatDescriptionRefVar>()
        val status = CMVideoFormatDescriptionCreate(null, kCMVideoCodecType_H264, match.width, match.height, null, description.ptr)
        val made = description.value ?: return null
        try {
            if (status == 0) AVDisplayCriteria(match.frameRate, made) else null
        } finally {
            CFRelease(made)
        }
    }
}
