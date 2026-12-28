package io.github.yuroyami.kiteplayer.network

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking

/**
 * A local server for the download tests (#680). Each path answers with the file [put] last gave it,
 * with ranges and `If-Range`, and every request is kept in [asked].
 */
internal class FileServer : AutoCloseable {
    class Request(val path: String, val range: String?, val headers: Map<String, String>, val query: String = "")

    private class Served(val bytes: ByteArray, val type: String?, val tag: String?, val ranged: Boolean)

    private val files = MutableStateFlow(mapOf<String, Served>())
    val asked = MutableStateFlow(listOf<Request>())

    /** Runs before each answer. A status other than null is the whole answer. */
    var refusal: suspend (Request) -> HttpStatusCode? = { null }

    /** Runs after each part of a body, with the bytes sent so far of the path. One that throws cuts the connection there. */
    var pace: suspend (path: String, sent: Int) -> Unit = { _, _ -> }

    private val server = embeddedServer(CIO, port = 0) {
        routing { get("/{path...}") { answer(call) } }
    }.start(wait = false)

    val root: String = "http://127.0.0.1:${runBlocking { server.engine.resolvedConnectors().first().port }}"

    fun put(path: String, bytes: ByteArray, type: String? = null, tag: String? = null, ranged: Boolean = true) {
        files.update { it + (path to Served(bytes, type, tag, ranged)) }
    }

    fun put(path: String, text: String, tag: String? = null) = put(path, text.encodeToByteArray(), tag = tag)

    /** The paths asked for since the last call, in order. */
    fun take(): List<String> {
        val all = asked.value.map { it.path }
        asked.value = emptyList()
        return all
    }

    private suspend fun answer(call: ApplicationCall) {
        val path = call.request.uri.substringBefore('?')
        val request = Request(
            path,
            call.request.headers[HttpHeaders.Range],
            call.request.headers.entries().associate { it.key to it.value.joinToString() },
            call.request.uri.substringAfter('?', ""),
        )
        asked.update { it + request }
        refusal(request)?.let { return call.respond(it) }
        val file = files.value[path] ?: return call.respond(HttpStatusCode.NotFound)
        file.tag?.let { call.response.header(HttpHeaders.ETag, it) }
        val same = call.request.headers[HttpHeaders.IfRange]?.let { it == file.tag } ?: true
        val range = request.range?.removePrefix("bytes=")?.takeIf { file.ranged && same }
        val from = range?.substringBefore('-')?.toInt() ?: 0
        if (from > 0 && from >= file.bytes.size) return call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
        val end = range?.substringAfter('-')?.toIntOrNull()?.plus(1)?.coerceAtMost(file.bytes.size) ?: file.bytes.size
        if (range != null) call.response.header(HttpHeaders.ContentRange, "bytes $from-${end - 1}/${file.bytes.size}")
        call.respondBytesWriter(
            contentType = file.type?.let(ContentType::parse),
            status = if (range != null) HttpStatusCode.PartialContent else HttpStatusCode.OK,
            contentLength = (end - from).toLong(),
        ) {
            var at = from
            while (at < end) {
                val next = minOf(at + PART, end)
                writeFully(file.bytes, at, next)
                flush()
                at = next
                pace(path, at)
            }
        }
    }

    override fun close() = server.stop(100, 500)

    companion object {
        private const val PART = 64 * 1024
    }
}
