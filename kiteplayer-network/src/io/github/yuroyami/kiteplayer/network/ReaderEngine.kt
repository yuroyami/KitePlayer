package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.github.yuroyami.kiteplayer.SourceFailure
import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.callContext
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A client whose requests are answered by the app's own [reader] and never by a connection of this module (#1529). The
 * download store, the playlists and the manifests are read by the same code as online, and what the store lacks comes from
 * the app's network code.
 */
internal fun readerClient(reader: MediaIoResolver): HttpClient = HttpClient(
    object : HttpClientEngineFactory<HttpClientEngineConfig> {
        override fun create(block: HttpClientEngineConfig.() -> Unit): HttpClientEngine =
            ReaderEngine(HttpClientEngineConfig().apply(block), reader)
    },
)

internal class ReaderEngine(override val config: HttpClientEngineConfig, private val reader: MediaIoResolver) : HttpClientEngineBase("kite-reader") {

    /** The first reader the app gave, which is the item's own. It opens the addresses inside the item, so it stays until the end. */
    private var root: MediaIo? = null
    private val opening = Mutex()
    private var closed = false

    @InternalAPI
    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val context = callContext()
        val uri = data.url.toString()
        val asked = askedRange(data.headers[HttpHeaders.Range])
        val io = try {
            open(uri, asked, itemHeaders(data.headers))
        } catch (failure: Exception) {
            val status = statusOf(failure) ?: throw failure
            val retryAfter = known(failure)?.retryAfterMillis
            return HttpResponseData(
                status, GMTDate(),
                Headers.build { if (retryAfter != null) append(HttpHeaders.RetryAfter, ((retryAfter + 999) / 1000).toString()) },
                HttpProtocolVersion.HTTP_1_1, ByteReadChannel.Empty, context,
            )
        }
        val size = io.size
        val first = asked?.first ?: 0L
        val ranged = asked != null && size != null && io.answersRanges()
        if (ranged && first >= size) {
            release(io)
            val none = Headers.build { append(HttpHeaders.ContentRange, "bytes */$size") }
            return HttpResponseData(HttpStatusCode.RequestedRangeNotSatisfiable, GMTDate(), none, HttpProtocolVersion.HTTP_1_1, ByteReadChannel.Empty, context)
        }
        val last = if (ranged) minOf(asked.last, size - 1) else size?.minus(1)
        val headers = Headers.build {
            io.contentType?.let { append(HttpHeaders.ContentType, it) }
            io.location?.takeIf { it != uri }?.let { append(LANDED_HEADER, it) }
            if (ranged) append(HttpHeaders.ContentRange, "bytes $first-$last/$size")
            if (last != null) append(HttpHeaders.ContentLength, (last - (if (ranged) first else 0L) + 1).toString())
        }
        var started = false
        val body = CoroutineScope(context).writer(autoFlush = true) {
            started = true
            try {
                // A reader that was opened at the range stands there already, and a seek to the same place is free.
                if (ranged) io.seek(first)
                var left = last?.let { it - (if (ranged) first else 0L) + 1 } ?: Long.MAX_VALUE
                val buffer = ByteArray(BUFFER_BYTES)
                while (left > 0) {
                    val got = io.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                    if (got < 0) break
                    if (got == 0) delay(EMPTY_READ_MILLIS)
                    channel.writeFully(buffer, 0, got)
                    left -= got
                }
            } finally {
                release(io)
            }
        }
        // A request that is given up before the copy begins never runs the block above.
        body.job.invokeOnCompletion { if (!started) runCatching { release(io) } }
        val status = if (ranged) HttpStatusCode.PartialContent else HttpStatusCode.OK
        return HttpResponseData(status, GMTDate(), headers, HttpProtocolVersion.HTTP_1_1, body.channel, context)
    }

    /** A reader of [uri] from the item's own reader, as online, or else from the app's resolver. */
    private suspend fun open(uri: String, asked: LongRange?, headers: Map<String, String>): MediaIo {
        val parent = opening.withLock {
            root ?: (reader.resolve(uri, headers) ?: throw refused(uri)).also {
                if (closed) it.close() else root = it
                return it
            }
        }
        val length = asked?.takeIf { it.last != Long.MAX_VALUE }?.let { it.last - it.first + 1 }
        val related = if (asked == null) parent.openRelated(uri) else parent.openRelated(uri, asked.first, length)
        // Such a reader stands at the range and cannot say so, so its bytes would pass for the start of the file.
        if (related != null && asked != null && (asked.first > 0L || length != null) && !related.answersRanges()) {
            related.close()
            return parent.openRelated(uri) ?: reader.resolve(uri, headers) ?: throw refused(uri)
        }
        return related ?: reader.resolve(uri, headers) ?: throw refused(uri)
    }

    private fun MediaIo.answersRanges(): Boolean = (size ?: 0L) > 0L && seekable

    private fun refused(uri: String) = KtorMediaIoException("the app's own reader does not open ${shownUri(uri)}")

    private fun release(io: MediaIo) {
        if (io !== root) io.close()
    }

    override fun close() {
        super.close()
        closed = true
        root?.close()
        root = null
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
        const val EMPTY_READ_MILLIS = 10L

        /** What the reader of this module adds to a request, which is not a header of the item. */
        val OWN_HEADERS = setOf("range", "accept", "accept-charset", "accept-encoding", "user-agent", "icy-metadata", "if-range", "if-none-match", "if-modified-since")

        fun itemHeaders(headers: Headers): Map<String, String> =
            headers.entries().filter { it.key.lowercase() !in OWN_HEADERS }.associate { it.key to it.value.joinToString(",") }

        /** The bytes a `Range` of one part asks for, to the end when it names none. */
        fun askedRange(header: String?): LongRange? {
            val (first, last) = Regex("bytes=(\\d+)-(\\d*)").matchEntire(header ?: return null)?.destructured ?: return null
            return (first.toLongOrNull() ?: return null)..(last.toLongOrNull() ?: Long.MAX_VALUE)
        }

        fun known(failure: Throwable): SourceFailure? = generateSequence(failure) { it.cause }.take(8).firstNotNullOfOrNull { it as? SourceFailure }

        /** The answer that a failure of the app's reader stands for, or null for one that is no answer of a server. */
        fun statusOf(failure: Throwable): HttpStatusCode? {
            val known = known(failure) ?: return null
            known.httpStatus?.takeIf { it in 400..599 }?.let { return HttpStatusCode.fromValue(it) }
            return if (known.reason == SourceFailureReason.NotFound) HttpStatusCode.NotFound else null
        }
    }
}
