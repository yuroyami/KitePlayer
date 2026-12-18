package io.github.yuroyami.kiteplayer.comparison

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.view.SurfaceView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.media3.common.MediaLibraryInfo
import androidx.media3.common.MediaItem as Media3Item
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.mobile.installMobileRenderer
import io.github.yuroyami.kiteplayer.view.KitePlayerView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.time.Duration.Companion.milliseconds

/**
 * Plays one clip through one player, as `docs/comparison-phones.md` describes, and writes each
 * reading to `results.jsonl` in the app's external files folder.
 *
 * Extras: `player` (`media3` or `kiteplayer`), `warmup` (3), `samples` (5), `steady` seconds (60)
 * and `hold` seconds (2). In the first recorded round it holds each seek's picture for `hold`
 * seconds and logs `SEEK_SHOWN`, so the host script can take a screenshot of it.
 */
class ComparisonActivity : Activity() {

    private val scope = MainScope()
    private lateinit var frame: FrameLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 29) window.decorView.isForceDarkAllowed = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        frame = FrameLayout(this)
        setContentView(frame)
        // No bars over the picture, so a screenshot holds only the video and its black edges.
        WindowCompatBars.hide(this)

        val which = intent.getStringExtra("player") ?: "kiteplayer"
        val plan = Plan(
            warmup = intent.getIntExtra("warmup", 3),
            samples = intent.getIntExtra("samples", 5),
            steadyMs = intent.getIntExtra("steady", 60) * 1000L,
            holdMs = intent.getIntExtra("hold", 2) * 1000L,
        )
        val folder = getExternalFilesDir(null) ?: filesDir
        val clip = File(folder, "clip.mp4")
        val out = File(folder, "results.jsonl")
        scope.launch {
            val probe = when (which) {
                "media3" -> Media3Probe()
                else -> KitePlayerProbe()
            }
            log("START player=$which version=${probe.version} clip=${clip.path}")
            try {
                for (round in 0 until plan.warmup + plan.samples) {
                    val recorded = round >= plan.warmup
                    val reading = runRound(probe, clip, plan, holdSeeks = round == plan.warmup)
                    if (recorded) {
                        reading.put("player", which).put("version", probe.version)
                            .put("round", round - plan.warmup).put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                            .put("android", Build.VERSION.RELEASE)
                        out.appendText(reading.toString() + "\n")
                    }
                    log("ROUND ${round + 1} of ${plan.warmup + plan.samples} recorded=$recorded $reading")
                }
                log("DONE")
            } catch (failure: Throwable) {
                log("FAILED $failure")
            }
        }
    }

    private suspend fun runRound(probe: Probe, clip: File, plan: Plan, holdSeeks: Boolean): JSONObject {
        val reading = JSONObject()
        try {
            val openStart = SystemClock.elapsedRealtimeNanos()
            probe.open(this, frame, clip)
            reading.put("open_ms", (SystemClock.elapsedRealtimeNanos() - openStart) / 1e6)

            val seeks = JSONArray()
            for (target in SEEK_TARGETS_MS) {
                val seekStart = SystemClock.elapsedRealtimeNanos()
                probe.seek(target)
                seeks.put(JSONObject().put("target_ms", target).put("ms", (SystemClock.elapsedRealtimeNanos() - seekStart) / 1e6))
                if (holdSeeks) {
                    log("SEEK_SHOWN target=$target")
                    delay(plan.holdMs)
                }
            }
            reading.put("seeks", seeks)

            probe.seek(0)
            val droppedBefore = probe.dropped()
            val cpuBefore = processCpuMs()
            var peakPssKb = 0L
            probe.play()
            val steadyEnd = SystemClock.elapsedRealtime() + plan.steadyMs
            while (SystemClock.elapsedRealtime() < steadyEnd) {
                peakPssKb = maxOf(peakPssKb, Debug.getPss())
                delay(minOf(PSS_PERIOD_MS, steadyEnd - SystemClock.elapsedRealtime()).coerceAtLeast(1))
            }
            peakPssKb = maxOf(peakPssKb, Debug.getPss())
            reading.put("dropped", probe.dropped() - droppedBefore)
            reading.put("cpu_ms", processCpuMs() - cpuBefore)
            reading.put("peak_pss_kb", peakPssKb)
        } finally {
            probe.close()
        }
        return reading
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private class Plan(val warmup: Int, val samples: Int, val steadyMs: Long, val holdMs: Long)

    /** One player behind the calls a round makes. Each round makes a new one. */
    private interface Probe {
        val version: String

        /** Returns once the first picture is on screen. */
        suspend fun open(activity: Activity, frame: FrameLayout, clip: File)

        /** A precise seek while paused. Returns once the target picture is on screen. */
        suspend fun seek(targetMs: Long)
        fun play()

        /** The pictures the player itself counts as dropped or skipped so far. */
        fun dropped(): Long
        fun close()
    }

    private class Media3Probe : Probe {
        override val version: String = "media3 ${MediaLibraryInfo.VERSION}"
        private var player: ExoPlayer? = null
        private var view: SurfaceView? = null
        private var frameShown: CompletableDeferred<Unit>? = null

        override suspend fun open(activity: Activity, frame: FrameLayout, clip: File) {
            val surface = SurfaceView(activity).also { frame.addView(it, FrameLayout.LayoutParams(-1, -1)) }
            view = surface
            val made = ExoPlayer.Builder(activity).build()
            player = made
            made.setSeekParameters(SeekParameters.EXACT)
            made.setVideoSurfaceView(surface)
            made.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    frameShown?.complete(Unit)
                }
            })
            made.playWhenReady = false
            made.setMediaItem(Media3Item.fromUri(clip.toURI().toString()))
            awaitFrame { made.prepare() }
        }

        override suspend fun seek(targetMs: Long) {
            val made = checkNotNull(player)
            awaitFrame { made.seekTo(targetMs) }
        }

        private suspend fun awaitFrame(action: () -> Unit) {
            val shown = CompletableDeferred<Unit>()
            frameShown = shown
            action()
            withTimeout(WAIT_LIMIT_MS) { shown.await() }
        }

        override fun play() {
            player?.play()
        }

        override fun dropped(): Long {
            val counters = player?.videoDecoderCounters ?: return 0
            counters.ensureUpdated()
            return (counters.droppedBufferCount + counters.skippedOutputBufferCount).toLong()
        }

        override fun close() {
            player?.release()
            player = null
            view?.let { (it.parent as? FrameLayout)?.removeView(it) }
            view = null
        }
    }

    private class KitePlayerProbe : Probe {
        override val version: String = "kiteplayer ${BuildConfig.KITEPLAYER_VERSION}"
        private var player: KitePlayer? = null
        private var view: KitePlayerView? = null

        override suspend fun open(activity: Activity, frame: FrameLayout, clip: File) {
            val made = KitePlayer()
            player = made
            val shown = KitePlayerView(activity).apply { installMobileRenderer() }
            view = shown
            frame.addView(shown, FrameLayout.LayoutParams(-1, -1))
            shown.player = made
            withTimeout(WAIT_LIMIT_MS) { made.open(MediaItem(clip.path)) }
        }

        override suspend fun seek(targetMs: Long) {
            withTimeout(WAIT_LIMIT_MS) { checkNotNull(player).seek(targetMs.milliseconds, SeekMode.Precise) }
        }

        override fun play() {
            player?.play()
        }

        override fun dropped(): Long {
            val stats = player?.stats?.value ?: return 0
            return stats.droppedFramesLate + stats.droppedFramesDecode
        }

        override fun close() {
            view?.let {
                it.release()
                (it.parent as? FrameLayout)?.removeView(it)
            }
            view = null
            player?.close()
            player = null
        }
    }

    private companion object {
        const val TAG = "KiteCompare"

        /** The desktop script's targets, each one second past a keyframe of the clip. */
        val SEEK_TARGETS_MS = longArrayOf(5_000, 9_000, 13_000, 17_000, 21_000, 27_000, 33_000, 41_000, 47_000, 53_000)
        const val PSS_PERIOD_MS = 5_000L
        const val WAIT_LIMIT_MS = 15_000L

        fun log(line: String) {
            Log.i(TAG, line)
        }

        /** This process's user and system time, from `/proc/self/stat` fields 14 and 15. */
        fun processCpuMs(): Long {
            val fields = File("/proc/self/stat").readText().substringAfterLast(')').trim().split(' ')
            // The text after the name starts at field 3, so field 14 is index 11.
            val ticks = fields[11].toLong() + fields[12].toLong()
            return ticks * 1000 / Os.sysconf(OsConstants._SC_CLK_TCK)
        }
    }
}

/** Hides the status and navigation bars on every Android version the app supports. */
private object WindowCompatBars {
    fun hide(activity: Activity) {
        if (Build.VERSION.SDK_INT >= 30) {
            activity.window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            activity.window.decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }
}
