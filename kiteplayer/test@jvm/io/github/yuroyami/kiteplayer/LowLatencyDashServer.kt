package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A low-latency DASH server over HTTP on the loopback (#1406). [media] holds segments of
 * [SEGMENT_SECONDS] seconds, each made of fragments of [PART_SECONDS]. The media is live from
 * [historySeconds] before the server started. A segment is served from the moment its first
 * fragment exists, in chunks, each fragment written as its time has passed, and a request before
 * that gets a 404, as an origin gives one.
 *
 * With [lateSeconds] it is an ordinary live server instead, whose whole segments come that much later
 * than its manifest says (#1895).
 */
internal class LowLatencyDashServer(private val media: File, historySeconds: Int, private val lateSeconds: Double? = null, private val limits: String = "", private val rates: String = "") : AutoCloseable {
    /** While true no segment gets another byte, as over a link that is gone. */
    @Volatile
    var stuck = false

    private val startMillis = System.currentTimeMillis() - historySeconds * 1_000L

    /** The segments asked for, and the ones asked for before they existed. */
    val asked = CopyOnWriteArrayList<String>()
    val tooEarly = CopyOnWriteArrayList<String>()

    private val executor = Executors.newCachedThreadPool { task -> Thread(task, "ll-dash-fixture").apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange -> exchange.use { answer(it) } }
        this.executor = this@LowLatencyDashServer.executor
        start()
    }
    val root = "http://127.0.0.1:${server.address.port}"

    /** The media time that is being encoded now, in seconds. */
    fun nowSeconds(): Double = (System.currentTimeMillis() - startMillis) / 1_000.0

    private fun answer(exchange: HttpExchange) {
        val name = exchange.requestURI.path.removePrefix("/")
        when {
            name == "live.mpd" -> {
                exchange.responseHeaders.add("Content-Type", "application/dash+xml")
                whole(exchange, manifest().encodeToByteArray())
            }
            INIT.matches(name) -> whole(exchange, File(media, name).readBytes())
            else -> {
                val number = SEGMENT.matchEntire(name)?.groupValues?.get(1)?.toInt()
                val file = File(media, name)
                if (number == null || !file.isFile) return exchange.sendResponseHeaders(404, -1)
                asked += name
                val start = (number - 1) * SEGMENT_SECONDS.toDouble()
                if (nowSeconds() < start + if (lateSeconds == null) PART_SECONDS else SEGMENT_SECONDS + lateSeconds) {
                    tooEarly += name
                    return exchange.sendResponseHeaders(404, -1)
                }
                if (lateSeconds != null) return whole(exchange, file.readBytes())
                val parts = parts(file.readBytes())
                val finished = nowSeconds() >= start + SEGMENT_SECONDS
                exchange.sendResponseHeaders(200, if (finished) file.length() else 0L)
                val body = exchange.responseBody
                for ((index, part) in parts.withIndex()) {
                    val left = start + (index + 1) * PART_SECONDS - nowSeconds()
                    if (left > 0) Thread.sleep((left * 1_000).toLong() + 1)
                    while (stuck) Thread.sleep(20)
                    body.write(part)
                    body.flush()
                }
                body.close()
            }
        }
    }

    private fun whole(exchange: HttpExchange, body: ByteArray) {
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    /** [segment] cut after each `mdat`. */
    private fun parts(segment: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val bytes = ByteBuffer.wrap(segment)
        var from = 0
        var at = 0
        while (at + 8 <= segment.size) {
            val size = bytes.getInt(at)
            val data = segment.decodeToString(at + 4, at + 8) == "mdat"
            at += size
            if (data) {
                out += segment.copyOfRange(from, at)
                from = at
            }
        }
        return out
    }

    private fun manifest(): String {
        val template = """<SegmentTemplate timescale="1000000" duration="${SEGMENT_SECONDS * 1_000_000}" startNumber="1" """ +
            """initialization="i${'$'}RepresentationID$.mp4" media="s${'$'}RepresentationID$-${'$'}Number$.m4s" """ +
            if (lateSeconds == null) """availabilityTimeOffset="${SEGMENT_SECONDS - PART_SECONDS}" availabilityTimeComplete="false"/>""" else "/>"
        val delay = if (lateSeconds == null) """<ServiceDescription id="0"><Latency target="$TARGET_MILLIS" $limits/>$rates</ServiceDescription>""" else ""
        return """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic" availabilityStartTime="${Instant.ofEpochMilli(startMillis)}" """ +
            """minimumUpdatePeriod="PT500S" timeShiftBufferDepth="PT60S" ${if (lateSeconds == null) "" else """suggestedPresentationDelay="PT12S""""}>""" +
            """$delay<Period id="p" start="PT0S">""" +
            """<AdaptationSet id="0" contentType="video" mimeType="video/mp4">$template""" +
            """<Representation id="0" codecs="avc1.42c00d" bandwidth="300000" width="320" height="180"/>""" +
            """<Representation id="1" codecs="avc1.42c01e" bandwidth="600000" width="640" height="360"/></AdaptationSet>""" +
            """<AdaptationSet id="1" contentType="audio" mimeType="audio/mp4">$template""" +
            """<Representation id="2" codecs="mp4a.40.2" bandwidth="64000" audioSamplingRate="48000"/></AdaptationSet></Period></MPD>"""
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
        check(executor.awaitTermination(5, TimeUnit.SECONDS)) { "the low-latency DASH fixture executor did not stop" }
    }

    companion object {
        const val SEGMENT_SECONDS = 4
        const val PART_SECONDS = 0.5
        const val TARGET_MILLIS = 3_000

        private val INIT = Regex("""i\d\.mp4""")
        private val SEGMENT = Regex("""s\d-(\d+)\.m4s""")

        /**
         * Makes [seconds] of two sizes of one picture and a tone into [dir], with the `ffmpeg` on
         * PATH. False when there is none.
         */
        fun make(dir: File, seconds: Int): Boolean {
            if (File(dir, "made").isFile) return true
            dir.mkdirs()
            val command = listOf(
                "ffmpeg", "-v", "error", "-y",
                "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=30",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
                "-t", seconds.toString(), "-map", "0:v", "-map", "0:v", "-map", "1:a",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-g", "120", "-keyint_min", "120", "-sc_threshold", "0", "-bf", "0",
                "-b:v:0", "300k", "-b:v:1", "600k", "-s:v:1", "640x360", "-c:a", "aac", "-b:a", "64k",
                "-f", "dash", "-seg_duration", SEGMENT_SECONDS.toString(), "-frag_type", "duration", "-frag_duration", PART_SECONDS.toString(),
                "-use_template", "1", "-use_timeline", "0", "-adaptation_sets", "id=0,streams=v id=1,streams=a",
                "-init_seg_name", "i\$RepresentationID$.mp4", "-media_seg_name", "s\$RepresentationID$-\$Number$.m4s",
                File(dir, "made.mpd").path,
            )
            val process = try {
                ProcessBuilder(command).redirectErrorStream(true).redirectOutput(File(dir, "ffmpeg.log")).start()
            } catch (missing: java.io.IOException) {
                return false
            }
            check(process.waitFor(120, TimeUnit.SECONDS) && process.exitValue() == 0) {
                "ffmpeg did not make the segments: ${File(dir, "ffmpeg.log").readText()}"
            }
            check(File(dir, "made").createNewFile()) { "$dir was made twice at once" }
            return true
        }
    }
}
