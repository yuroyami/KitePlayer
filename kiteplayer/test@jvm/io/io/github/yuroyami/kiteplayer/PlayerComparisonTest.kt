package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SoftwareReadableFrame
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * KitePlayer's half of the desktop comparison with mpv and VLC (#692), which
 * `scripts/player-comparison.sh` runs. It is not a test of anything and asserts nothing: it skips
 * unless `KITEPLAYER_COMPARISON_CLIP` names a clip, and writes one JSON line per reading to the
 * file `KITEPLAYER_COMPARISON_OUT` names. The method and its limits are in `docs/comparison.md`.
 *
 * The output matches what the other players are given there: a screen that takes each picture
 * and reads none of its pixels, as mpv's `--vo=null` and VLC's `vdummy` do, and a sound device
 * paced on the wall clock with no sound card, as their null audio outputs are. Decoding is
 * software only.
 */
class PlayerComparisonTest {

    private val clip: File? = System.getenv("KITEPLAYER_COMPARISON_CLIP")?.let(::File)?.takeIf { it.isFile }
    private val out: File? = System.getenv("KITEPLAYER_COMPARISON_OUT")?.let(::File)
    private val targets: List<Int> =
        System.getenv("KITEPLAYER_COMPARISON_TARGETS")?.split(' ')?.filter { it.isNotBlank() }?.map { it.toInt() }
            ?: listOf(5, 9, 13, 17, 21, 27, 33, 41, 47, 53)
    private val warmup = System.getenv("KITEPLAYER_COMPARISON_WARMUP")?.toInt() ?: 3
    private val samples = System.getenv("KITEPLAYER_COMPARISON_SAMPLES")?.toInt() ?: 5
    private val steadySeconds = System.getenv("KITEPLAYER_COMPARISON_STEADY_SECONDS")?.toInt() ?: 60

    /** Open to first picture and paused precise seeks, in one warm JVM: [warmup] rounds unrecorded, then [samples]. */
    @Test
    fun openAndSeekLatency() = runBlocking {
        val clip = clip
        assumeTrue("KITEPLAYER_COMPARISON_CLIP names no clip", clip != null && phase("latency"))
        repeat(warmup + samples) { round ->
            val sample = round - warmup
            withPlayer(clip!!, keepLuma = sample == 0) { player, screen ->
                val start = System.nanoTime()
                withTimeout(30.seconds) { player.open(MediaItem(clip.absolutePath)) }
                val first = screen.firstAfter(start)
                if (sample >= 0) record("open_to_first_frame_ms", sample, (first - start) / 1e6)
                for (target in targets) {
                    val asked = System.nanoTime()
                    withTimeout(30.seconds) { player.seek(target.seconds, SeekMode.Precise) }
                    val shown = screen.firstAfter(asked)
                    if (sample >= 0) {
                        record("seek_to_first_frame_ms", sample, (shown - asked) / 1e6, target)
                        // The frame on screen once the seek returned, against the target, in media time.
                        record("seek_landing_error_ms", sample, (screen.lastPts.get() - target * 1_000_000L) / 1e3, target)
                        // The picture itself, for the script to match against the clip's own frames.
                        val dir = out?.parentFile
                        if (sample == 0 && dir != null) {
                            screen.lastLuma.get()?.let { File(dir, "kiteplayer-seek-$target.y").writeBytes(it) }
                        }
                    }
                }
            }
        }
    }

    /** One run of [steadySeconds] of playback from the start, in a JVM the script starts for it alone. */
    @Test
    fun steadyPlayback() = runBlocking {
        val clip = clip
        assumeTrue("KITEPLAYER_COMPARISON_CLIP names no clip", clip != null && phase("steady"))
        val sample = System.getenv("KITEPLAYER_COMPARISON_SAMPLE")?.toInt() ?: 0
        withPlayer(clip!!) { player, screen ->
            val peak = AtomicLong(rssKib())
            val sampling = AtomicBoolean(true)
            val sampler = thread(isDaemon = true, name = "comparison-rss") {
                while (sampling.get()) {
                    peak.accumulateAndGet(rssKib(), ::maxOf)
                    Thread.sleep(200)
                }
            }
            val cpuBefore = cpuMillis()
            val start = System.nanoTime()
            withTimeout(30.seconds) { player.open(MediaItem(clip.absolutePath)) }
            player.play()
            delay(steadySeconds.seconds - ((System.nanoTime() - start) / 1_000_000).milliseconds)
            val cpu = cpuMillis() - cpuBefore
            val wall = (System.nanoTime() - start) / 1e6
            sampling.set(false)
            sampler.join()
            val stats = player.stats.value
            record("cpu_ms", sample, cpu.toDouble())
            record("cpu_percent_of_one_core", sample, 100.0 * cpu / wall)
            record("peak_rss_mib", sample, peak.get() / 1024.0)
            record("frames_shown", sample, screen.shown.get().toDouble())
            record("frames_late_over_one_interval", sample, screen.lateOverInterval.get().toDouble())
            record("dropped_late", sample, stats.droppedFramesLate.toDouble())
            record("dropped_decode", sample, stats.droppedFramesDecode.toDouble())
            record("decode_path", sample, if (stats.hardwareDecode == HwdecStatus.Software) 0.0 else 1.0)
        }
    }

    private fun phase(name: String) = (System.getenv("KITEPLAYER_COMPARISON_PHASE") ?: name) == name

    private suspend fun withPlayer(clip: File, keepLuma: Boolean = false, body: suspend (KitePlayer, NullScreen) -> Unit) {
        val output = CapturingOutput()
        val screen = NullScreen(keepLuma)
        val player = KitePlayer.create(
            PlayerConfig(
                backends = Backends(KiteFFmpegMediaBackend(), output),
                hardwareDecode = HwdecPolicy.Off,
            ),
        )
        try {
            withTimeout(15.seconds) { player.attachRendererAndAwait(screen) }
            body(player, screen)
        } finally {
            val _ = runCatching { withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } } }
            output.close()
            screen.close()
            check(clip.isFile)
        }
    }

    private fun record(metric: String, sample: Int, value: Double, target: Int? = null) {
        val line = buildString {
            append("{\"player\":\"kiteplayer\",\"metric\":\"").append(metric)
            append("\",\"sample\":").append(sample)
            if (target != null) append(",\"target\":").append(target)
            append(",\"value\":").append(value).append('}')
        }
        println(line)
        out?.appendText(line + "\n")
    }

    private suspend fun NullScreen.firstAfter(since: Long): Long {
        withTimeout(30.seconds) { while (lastAt.get() < since) delay(1) }
        return firstAt.get().takeIf { it >= since } ?: lastAt.get()
    }

    /**
     * Resident memory of this JVM in KiB: from `/proc` on Linux, and from `ps` where there is no
     * `/proc`, as on macOS. `ps` runs as a child, so its own cost is not counted here.
     */
    private fun rssKib(): Long {
        val status = File("/proc/self/status")
        if (status.isFile) {
            return status.readLines().first { it.startsWith("VmRSS:") }.split(Regex("\\s+"))[1].toLong()
        }
        val ps = ProcessBuilder("ps", "-o", "rss=", "-p", ProcessHandle.current().pid().toString())
            .redirectErrorStream(true).start()
        return ps.inputStream.bufferedReader().readText().trim().toLongOrNull() ?: 0L
    }

    /** User and system time of every thread of this JVM, which the JDK reads on Linux and macOS alike. */
    private fun cpuMillis(): Long =
        ProcessHandle.current().info().totalCpuDuration().map { it.toMillis() }
            .orElseThrow { IllegalStateException("this platform reports no processor time for the JVM") }

    /**
     * A screen that takes each picture and reads none of it, as mpv's null video output does. With
     * [keepLuma] it copies the brightness plane of each picture, without row padding, after noting
     * the time, so the seek rounds that keep pictures pay for the copy after their reading.
     */
    private class NullScreen(private val keepLuma: Boolean) : VideoRenderer {
        val lastLuma = AtomicReference<ByteArray?>(null)
        val shown = AtomicLong()
        val lateOverInterval = AtomicLong()
        val lastPts = AtomicLong(Long.MIN_VALUE)
        val lastAt = AtomicLong(Long.MIN_VALUE)
        val firstAt = AtomicLong(Long.MIN_VALUE)
        private val previous = AtomicReference<Long?>(null)
        override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> = emptySet()
        override fun supports(format: PlayerPixelFormat): Boolean = format != PlayerPixelFormat.Opaque
        override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean = frame.use {
            val now = System.nanoTime()
            shown.incrementAndGet()
            if (now - targetNanos > FRAME_INTERVAL_NANOS) lateOverInterval.incrementAndGet()
            lastPts.set(frame.pts.micros)
            // The first picture after a quiet spell marks the start of an open or a seek.
            val before = previous.getAndSet(now)
            if (before == null || now - before > QUIET_NANOS) firstAt.set(now)
            val decoded = frame as? SoftwareReadableFrame
            if (keepLuma && decoded != null) {
                val stride = decoded.planeStride(0)
                val rows = frame.size.height
                val width = frame.size.width
                val plane = ByteArray(stride * decoded.planeHeight(0))
                decoded.copyPlane(0, plane)
                val luma = ByteArray(width * rows)
                for (row in 0 until rows) System.arraycopy(plane, row * stride, luma, row * width, width)
                lastLuma.set(luma)
            }
            // Set last, so a reader woken by it finds this picture's plane already kept.
            lastAt.set(now)
            true
        }
        override fun vsyncIntervalNanos(): Long? = null
        override fun setViewport(width: Int, height: Int, scale: Float) = Unit
        override suspend fun setOverlay(overlay: SubtitleOverlay?) = Unit
        override val events: Flow<RendererEvent> = emptyFlow()
        override fun close() = Unit
    }

    private companion object {
        const val FRAME_INTERVAL_NANOS = 33_333_333L
        const val QUIET_NANOS = 5_000_000L
    }
}
