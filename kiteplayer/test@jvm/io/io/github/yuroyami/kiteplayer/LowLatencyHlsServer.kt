package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil

/**
 * A low-latency HLS server over HTTP on the loopback (#458), which publishes the fMP4 parts in
 * [media] one at a time, at the pace they play. [media] holds `init.mp4`, the parts `p0.m4s` on, and
 * `parts.txt`, each part's duration in seconds on a line of its own. [PARTS_PER_SEGMENT] parts make
 * a segment, served at `seg-N.m4s` as their bytes one after another.
 *
 * [history] parts are published when the server starts, and one more each time the last one has
 * played. `live.m3u8` lists the last [window] segments. With [lowLatency] it lists the parts of the
 * last two segments and of the segment in progress, hints at the next part, and holds a request that
 * asks for a later part with `_HLS_msn` and `_HLS_part` until that part is published, as RFC 8216bis
 * asks of a server that can block a reload. Without it the playlist is a plain live one, of whole
 * segments only. A request for a part or a segment not published yet waits for it too.
 *
 * Every request is kept in [asked], with its query.
 */
internal class LowLatencyHlsServer(
    private val media: File,
    private val lowLatency: Boolean,
    private val history: Int,
    /** How many requests for a part that is not published yet get a 404, as a dropped part does (#1089). */
    refusedEarly: Int = 0,
    /** The segments a playlist lists. */
    private val window: Int = WINDOW,
) : AutoCloseable {
    private val refusals = AtomicInteger(refusedEarly)

    /** The parts whose early request got a 404. */
    val refused = CopyOnWriteArrayList<Int>()
    val asked = CopyOnWriteArrayList<String>()
    private val durations = File(media, "parts.txt").readLines().filter { it.isNotBlank() }.map { it.trim().toDouble() }
    private val started = System.nanoTime()

    /** Each part's start on the media timeline, in seconds, and the end of the last one at the end. */
    private val starts = durations.runningFold(0.0) { at, duration -> at + duration }
    private val segments = durations.size / PARTS_PER_SEGMENT
    val partTarget: Double = durations.max()

    private val executor = Executors.newCachedThreadPool { task -> Thread(task, "ll-hls-fixture").apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange -> exchange.use { answer(it) } }
        this.executor = this@LowLatencyHlsServer.executor
        start()
    }
    val root = "http://127.0.0.1:${server.address.port}"

    /** The parts published now: [history], and each part since whose time has come. */
    fun published(): Int {
        val since = (System.nanoTime() - started) / 1e9
        val first = starts[history.coerceAtMost(durations.size)]
        var count = history
        while (count < durations.size && starts[count + 1] - first <= since) count++
        return count
    }

    /** The parts asked for by name, each as many times as it was asked. */
    fun partRequests(): List<String> = asked.map { it.substringBefore('?') }.filter { it.startsWith("p") && it.endsWith(".m4s") }

    private fun answer(exchange: HttpExchange) {
        val path = exchange.requestURI.path.removePrefix("/")
        val query = exchange.requestURI.rawQuery
        asked += if (query == null) path else "$path?$query"
        val body = when {
            path == "live.m3u8" -> playlist(query)
            path == "init.mp4" -> File(media, path).readBytes()
            path.startsWith("p") && path.endsWith(".m4s") -> path.removePrefix("p").removeSuffix(".m4s").toIntOrNull()
                ?.takeIf { it in durations.indices && !refusesEarly(it) && awaitPart(it, 5_000) }
                ?.let { File(media, path).readBytes() }
            path.startsWith("seg-") && path.endsWith(".m4s") -> path.removePrefix("seg-").removeSuffix(".m4s").toIntOrNull()
                ?.takeIf { it in 0 until segments && awaitPart((it + 1) * PARTS_PER_SEGMENT - 1, 5_000) }
                ?.let { segment -> segmentBytes(segment) }
            else -> null
        }
        if (body == null) {
            exchange.sendResponseHeaders(404, -1)
            return
        }
        if (path.endsWith(".m3u8")) exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun refusesEarly(index: Int): Boolean {
        if (published() > index || refusals.getAndDecrement() <= 0) return false
        refused += index
        return true
    }

    /** Waits until part [index] is published, for at most [limitMillis]. True when it is. */
    private fun awaitPart(index: Int, limitMillis: Long): Boolean {
        val deadline = System.nanoTime() + limitMillis * 1_000_000
        while (published() <= index) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(5)
        }
        return true
    }

    private fun segmentBytes(segment: Int): ByteArray =
        (segment * PARTS_PER_SEGMENT until (segment + 1) * PARTS_PER_SEGMENT)
            .map { File(media, "p$it.m4s").readBytes() }
            .fold(ByteArray(0)) { all, part -> all + part }

    private fun playlist(query: String?): ByteArray {
        val asks = query.orEmpty().split('&').mapNotNull { pair ->
            pair.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] }
        }.toMap()
        val msn = asks["_HLS_msn"]?.toIntOrNull()
        if (lowLatency && msn != null) {
            val part = asks["_HLS_part"]?.toIntOrNull()
            // The part asked for, or the last part of the segment asked for. A server answers within
            // three target durations at most; this one gives up after three seconds.
            val wanted = if (part == null) (msn + 1) * PARTS_PER_SEGMENT - 1 else msn * PARTS_PER_SEGMENT + part
            awaitPart(wanted.coerceAtMost(durations.size - 1), 3_000)
        }
        val count = published()
        val complete = count / PARTS_PER_SEGMENT
        val first = (complete - window).coerceAtLeast(0)
        val ended = count == durations.size
        return buildString {
            append("#EXTM3U\n")
            if (lowLatency) {
                append("#EXT-X-VERSION:9\n#EXT-X-TARGETDURATION:").append(ceil(segmentSeconds(0)).toInt()).append('\n')
                append("#EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES,PART-HOLD-BACK=").append(PART_HOLD_BACK).append('\n')
                append("#EXT-X-PART-INF:PART-TARGET=").append(partTarget).append('\n')
            } else {
                append("#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:").append(ceil(segmentSeconds(0)).toInt()).append('\n')
            }
            append("#EXT-X-MEDIA-SEQUENCE:").append(first).append('\n')
            append("#EXT-X-MAP:URI=\"init.mp4\"\n")
            for (segment in first until complete) {
                if (lowLatency && segment >= complete - 2) parts(segment * PARTS_PER_SEGMENT, (segment + 1) * PARTS_PER_SEGMENT)
                append("#EXTINF:").append(segmentSeconds(segment)).append(",\nseg-").append(segment).append(".m4s\n")
            }
            if (lowLatency) {
                parts(complete * PARTS_PER_SEGMENT, count)
                if (!ended) append("#EXT-X-PRELOAD-HINT:TYPE=PART,URI=\"p").append(count).append(".m4s\"\n")
            }
            if (ended) append("#EXT-X-ENDLIST\n")
        }.encodeToByteArray()
    }

    private fun StringBuilder.parts(from: Int, until: Int) {
        for (index in from until until) {
            append("#EXT-X-PART:DURATION=").append(durations[index]).append(",URI=\"p").append(index).append(".m4s\",INDEPENDENT=YES\n")
        }
    }

    private fun segmentSeconds(segment: Int): Double =
        starts[(segment + 1) * PARTS_PER_SEGMENT] - starts[segment * PARTS_PER_SEGMENT]

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
        check(executor.awaitTermination(5, TimeUnit.SECONDS)) { "the low-latency HLS fixture executor did not stop" }
    }

    companion object {
        const val PARTS_PER_SEGMENT = 6
        const val WINDOW = 6
        const val PART_HOLD_BACK = 1.0

        /**
         * Makes [seconds] of a 30 fps picture with a tone into [dir] as 333 ms fMP4 parts, each
         * starting on a keyframe, with the `ffmpeg` on PATH. False when there is none.
         */
        fun make(dir: File, seconds: Int): Boolean {
            if (File(dir, "parts.txt").isFile) return true
            dir.mkdirs()
            val command = listOf(
                "ffmpeg", "-v", "error", "-y",
                "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=30",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                "-t", seconds.toString(),
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-g", "10", "-keyint_min", "10", "-sc_threshold", "0", "-bf", "0",
                "-c:a", "aac", "-b:a", "64k",
                "-f", "hls", "-hls_time", "0.3333", "-hls_segment_type", "fmp4", "-hls_playlist_type", "vod",
                "-hls_fmp4_init_filename", "init.mp4", "-hls_segment_filename", File(dir, "p%d.m4s").path,
                File(dir, "parts.m3u8").path,
            )
            val process = try {
                ProcessBuilder(command).redirectErrorStream(true).redirectOutput(File(dir, "ffmpeg.log")).start()
            } catch (missing: java.io.IOException) {
                return false
            }
            check(process.waitFor(120, TimeUnit.SECONDS) && process.exitValue() == 0) {
                "ffmpeg did not make the parts: ${File(dir, "ffmpeg.log").readText()}"
            }
            val durations = File(dir, "parts.m3u8").readLines().filter { it.startsWith("#EXTINF:") }
                .map { it.removePrefix("#EXTINF:").substringBefore(',') }
            File(dir, "parts.txt").writeText(durations.joinToString("\n", postfix = "\n"))
            return true
        }
    }
}
