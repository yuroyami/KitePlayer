package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.FFmpeg
import io.github.yuroyami.kiteffmpeg.FFmpegLogLevel
import io.github.yuroyami.kiteplayer.KiteLog
import kotlinx.atomicfu.atomic

/**
 * Routes FFmpeg's own log lines, warnings and worse, into [KiteLog] with the tag `ffmpeg`.
 *
 * KiteLog is silent until an application installs a sink, so FFmpeg prints nothing by default,
 * and with a sink its lines arrive beside the player's own. The first backend that opens an item
 * adds this once as a KiteFFmpeg log listener, so a sink the application gives `FFmpeg.setLogSink`
 * keeps running beside it, before or after the first open (#670).
 */
internal object FFmpegLogForwarding {
    private val installed = atomic(false)

    fun install() {
        if (!installed.compareAndSet(expect = false, update = true)) return
        try {
            // Never closed: the forwarding lasts as long as the process.
            val _ = FFmpeg.addLogListener(FFmpegLogLevel.Warning) { level, component, message ->
                val line = if (component.isEmpty()) message else "[$component] $message"
                MissingKeys.hear(message)
                KiteLog.log(TAG, line, mapOf("level" to level.name))
            }
        } catch (refused: Exception) {
            // An FFmpeg that does not match KiteFFmpeg refuses every call; the open reports that.
            installed.value = false
        }
    }

    const val TAG: String = "ffmpeg"
}
