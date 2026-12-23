@file:OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.sample

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.mobile.installMobileRenderer
import io.github.yuroyami.kiteplayer.mobile.mobileBackends
import io.github.yuroyami.kiteplayer.view.KitePlayerUIView
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readValue
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemAccessLogEvent
import platform.AVFoundation.AVPlayerLayer
import platform.AVFoundation.accessLog
import platform.AVFoundation.currentItem
import platform.AVFoundation.currentTime
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.kCMTimeZero
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSLog
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask
import platform.UIKit.UIApplication
import platform.UIKit.UIColor
import platform.UIKit.UIDevice
import platform.UIKit.UIViewController
import platform.darwin.KERN_SUCCESS
import platform.darwin.TASK_VM_INFO
import platform.darwin.integer_tVar
import platform.darwin.mach_msg_type_number_tVar
import platform.darwin.mach_task_self_
import platform.darwin.task_info
import platform.darwin.task_vm_info_data_t
import platform.posix.RUSAGE_SELF
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.getrusage
import platform.posix.rusage
import kotlin.coroutines.resume
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * `--compare avplayer` or `--compare kiteplayer`: plays Documents/clip.mp4 through one player as
 * `docs/comparison-phones.md` describes, writes one JSON line per recorded round to
 * Documents/comparison.jsonl, and exits. `--warmup`, `--samples` and `--steady` take a number each,
 * and `--fresh` empties the results file first. scripts/comparison-iphone.py drives it.
 */
internal fun comparisonRequested(): Boolean = NSProcessInfo.processInfo.arguments.contains(COMPARE_ARGUMENT)

internal class ComparisonController : UIViewController(nibName = null, bundle = null) {

    private val scope = MainScope()
    private var started = false

    override fun viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor.blackColor
        // A run outlives the auto-lock timer, and a locked phone suspends the app.
        UIApplication.sharedApplication.idleTimerDisabled = true
    }

    override fun viewDidAppear(animated: Boolean) {
        super.viewDidAppear(animated)
        if (started) return
        started = true
        scope.launch { run() }
    }

    private suspend fun run() {
        val arguments = NSProcessInfo.processInfo.arguments.map { it.toString() }
        fun number(name: String, default: Int) =
            arguments.indexOf(name).takeIf { it >= 0 }?.let { arguments.getOrNull(it + 1)?.toIntOrNull() } ?: default
        val which = arguments.getOrNull(arguments.indexOf(COMPARE_ARGUMENT) + 1) ?: "kiteplayer"
        val warmup = number("--warmup", 3)
        val samples = number("--samples", 5)
        val steadyMs = number("--steady", 60) * 1000L
        val documents = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
            .firstOrNull() as? String ?: error("the application has no Documents directory")
        val clip = "$documents/clip.mp4"
        // --fresh starts a new results file; without it, a second player's rounds join the first's.
        val mode = if (arguments.contains("--fresh")) "w" else "a"
        val out = fopen("$documents/comparison.jsonl", mode) ?: error("cannot open comparison.jsonl")
        val device = "${UIDevice.currentDevice.model} iOS ${UIDevice.currentDevice.systemVersion}"
        try {
            for (round in 0 until warmup + samples) {
                val probe: Probe = if (which == "avplayer") AvPlayerProbe(this) else KitePlayerProbe(this)
                val reading = try {
                    measure(probe, clip, steadyMs)
                } finally {
                    probe.close()
                }
                val line = "{\"player\":\"$which\",\"version\":\"${probe.version}\",\"round\":${round - warmup}," +
                    "\"device\":\"$device\",$reading}"
                if (round >= warmup) {
                    fputs(line + "\n", out)
                    fflush(out)
                }
                NSLog("KiteCompare ROUND %d recorded=%d %@", round + 1, if (round >= warmup) 1 else 0, line)
            }
            NSLog("KiteCompare DONE")
        } catch (failure: Throwable) {
            NSLog("KiteCompare FAILED %@", failure.toString())
        } finally {
            fclose(out)
            exitProcess(0)
        }
    }

    /** One round as the inside of a JSON object: open, ten seeks, then a steady run. */
    private suspend fun measure(probe: Probe, clip: String, steadyMs: Long): String {
        val openTime = TimeSource.Monotonic.markNow()
        withTimeout(WAIT_LIMIT) { probe.open(clip) }
        val openMs = openTime.elapsedNow().inWholeMicroseconds / 1000.0
        val seeks = buildString {
            append('[')
            for ((index, target) in SEEK_TARGETS_MS.withIndex()) {
                val seekTime = TimeSource.Monotonic.markNow()
                withTimeout(WAIT_LIMIT) { probe.seek(target) }
                val ms = seekTime.elapsedNow().inWholeMicroseconds / 1000.0
                if (index > 0) append(',')
                append("{\"target_ms\":$target,\"ms\":$ms,\"landed_ms\":${probe.positionMs()}}")
            }
            append(']')
        }
        withTimeout(WAIT_LIMIT) { probe.seek(0) }
        val droppedBefore = probe.dropped() ?: 0
        val cpuBefore = processCpuMs()
        var peak = footprintBytes()
        probe.play()
        val steady = TimeSource.Monotonic.markNow()
        while (steady.elapsedNow().inWholeMilliseconds < steadyMs) {
            delay(minOf(FOOTPRINT_PERIOD_MS, steadyMs - steady.elapsedNow().inWholeMilliseconds).coerceAtLeast(1))
            peak = maxOf(peak, footprintBytes())
        }
        return "\"open_ms\":$openMs,\"seeks\":$seeks,\"dropped\":${probe.dropped()?.minus(droppedBefore)}," +
            "\"cpu_ms\":${processCpuMs() - cpuBefore},\"peak_footprint_kb\":${peak / 1024}"
    }

    /** One player behind the calls a round makes. Each round makes a new one. */
    private interface Probe {
        val version: String

        /** Returns once the first picture is on screen, paused. */
        suspend fun open(path: String)

        /** A precise seek while paused. Returns once the player says the target is shown. */
        suspend fun seek(targetMs: Long)

        /** Where the player itself says it is, in milliseconds of media time. */
        fun positionMs(): Double
        fun play()

        /** The pictures the player itself counts as dropped so far, or null when it does not count them. */
        fun dropped(): Long?
        suspend fun close()
    }

    private class AvPlayerProbe(private val host: UIViewController) : Probe {
        override val version: String = "AVPlayer, iOS ${UIDevice.currentDevice.systemVersion}"
        private var player: AVPlayer? = null
        private var layer: AVPlayerLayer? = null

        override suspend fun open(path: String) {
            val item = AVPlayerItem(uRL = NSURL.fileURLWithPath(path))
            val made = AVPlayer(playerItem = item)
            player = made
            val shown = AVPlayerLayer.playerLayerWithPlayer(made)
            shown.setFrame(host.view.bounds)
            host.view.layer.addSublayer(shown)
            layer = shown
            // The layer has no callback for its first picture, so it is polled every millisecond.
            while (!shown.isReadyForDisplay()) delay(1.milliseconds)
        }

        override suspend fun seek(targetMs: Long) {
            val made = checkNotNull(player)
            suspendCancellableCoroutine { done ->
                made.seekToTime(CMTimeMake(targetMs, 1000), kCMTimeZero.readValue(), kCMTimeZero.readValue()) { _ ->
                    done.resume(Unit)
                }
            }
        }

        override fun positionMs(): Double = player?.currentTime()?.let { CMTimeGetSeconds(it) * 1000.0 } ?: -1.0

        override fun play() {
            player?.play()
        }

        // The access log belongs to network playback. A file on the phone has none, and no log is not
        // a count of zero (#1280).
        override fun dropped(): Long? = player?.currentItem?.accessLog()?.events
            ?.sumOf { (it as AVPlayerItemAccessLogEvent).numberOfDroppedVideoFrames }

        override suspend fun close() {
            player?.pause()
            player?.replaceCurrentItemWithPlayerItem(null)
            layer?.removeFromSuperlayer()
            player = null
            layer = null
        }
    }

    private class KitePlayerProbe(private val host: UIViewController) : Probe {
        override val version: String = "KitePlayer"
        private var player: KitePlayer? = null
        private var view: KitePlayerUIView? = null

        override suspend fun open(path: String) {
            val made = KitePlayer.create(PlayerConfig(backends = mobileBackends()))
            player = made
            val shown = KitePlayerUIView().apply { installMobileRenderer() }
            shown.setFrame(host.view.bounds)
            host.view.addSubview(shown)
            view = shown
            shown.player = made
            made.open(MediaItem(path))
        }

        override suspend fun seek(targetMs: Long) {
            checkNotNull(player).seek(targetMs.milliseconds, SeekMode.Precise)
        }

        // Not `progress`: it updates every 200 ms and holds the target while a seek runs (#1280).
        override fun positionMs(): Double = player?.position()?.inWholeMicroseconds?.let { it / 1000.0 } ?: -1.0

        override fun play() {
            player?.play()
        }

        override fun dropped(): Long {
            val stats = player?.stats?.value ?: return 0
            return stats.droppedFramesLate + stats.droppedFramesDecode
        }

        override suspend fun close() {
            view?.player = null
            view?.removeFromSuperview()
            view = null
            player?.closeAndAwait()
            player = null
        }
    }
}

/** This process's user and system time. */
private fun processCpuMs(): Long = memScoped {
    val usage = alloc<rusage>()
    getrusage(RUSAGE_SELF, usage.ptr)
    fun ms(seconds: Long, micros: Int) = seconds * 1000 + micros / 1000
    ms(usage.ru_utime.tv_sec, usage.ru_utime.tv_usec) + ms(usage.ru_stime.tv_sec, usage.ru_stime.tv_usec)
}

/** The memory iOS charges to this process, the figure that Xcode's memory gauge shows. */
private fun footprintBytes(): Long = memScoped {
    val info = alloc<task_vm_info_data_t>()
    val count = alloc<mach_msg_type_number_tVar>()
    count.value = (sizeOf<task_vm_info_data_t>() / sizeOf<integer_tVar>()).toUInt()
    val result = task_info(mach_task_self_, TASK_VM_INFO.toUInt(), info.ptr.reinterpret(), count.ptr)
    if (result == KERN_SUCCESS) info.phys_footprint.toLong() else 0L
}

private const val COMPARE_ARGUMENT = "--compare"

/** The desktop script's targets, each one second past a keyframe of the clip. */
private val SEEK_TARGETS_MS = longArrayOf(5_000, 9_000, 13_000, 17_000, 21_000, 27_000, 33_000, 41_000, 47_000, 53_000)
private const val FOOTPRINT_PERIOD_MS = 5_000L
private val WAIT_LIMIT = 15_000.milliseconds
