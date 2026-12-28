package io.github.yuroyami.kiteplayer.network

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Servers that take a login as HTTP digest only (#1562). */
class KtorMediaIoDigestTest {
    private val servers = mutableListOf<EmbeddedServer<*, *>>()
    private val bytes = ByteArray(300_000) { (it * 7).toByte() }

    @AfterTest
    fun cleanup() {
        servers.forEach { it.stop(100, 500) }
        servers.clear()
    }

    /** A server for the login user and pass. Each entry of [seen] is what one request brought and got. */
    private inner class Server(val algorithm: String = "MD5", val alsoBasic: Boolean = false, val away: String = "") {
        val seen = mutableListOf<String>()
        var nonce = "n1"
        var saysStale = true
        private val counts = mutableSetOf<String>()

        private fun hash(text: String) = text.encodeToByteArray().let { if (algorithm.startsWith("SHA")) sha256Hex(it) else md5Hex(it) }

        /** What is wrong with [authorization] for [uri], or null. */
        private fun fault(authorization: String?, uri: String): String? {
            if (authorization == null) return "none"
            if (authorization.startsWith("Basic")) return "basic"
            val values = parseChallenges(listOf(authorization)).single().parameters
            if (values["nonce"] != nonce) return "stale"
            check(counts.add(values.getValue("nonce") + values["nc"])) { "a count was used twice" }
            val expected = hash("${hash("user:cam:pass")}:$nonce:${values["nc"]}:${values["cnonce"]}:auth:${hash("GET:$uri")}")
            return if (values["response"] == expected && values["uri"] == uri) null else "wrong"
        }

        val port: Int = embeddedServer(CIO, port = 0) {
            routing {
                get("/{path...}") {
                    val uri = call.request.uri
                    val fault = fault(call.request.headers[HttpHeaders.Authorization], uri)
                    synchronizedAdd(fault ?: "ok")
                    if (fault != null) {
                        if (alsoBasic) call.response.header(HttpHeaders.WWWAuthenticate, "Basic realm=\"cam\"")
                        val stale = if (fault == "stale" && saysStale) ", stale=true" else ""
                        call.response.header(HttpHeaders.WWWAuthenticate, """Digest realm="cam", nonce="$nonce", qop="auth", algorithm=$algorithm$stale""")
                        call.respondBytes(ByteArray(50) { 1 }, status = HttpStatusCode.Unauthorized)
                        return@get
                    }
                    if (uri == "/moved") return@get call.respondRedirect("/film?x=1")
                    if (uri == "/away") return@get call.respondRedirect(away)
                    val range = call.request.headers[HttpHeaders.Range]
                    if (range == null) {
                        call.respondBytes(bytes)
                    } else {
                        val from = range.removePrefix("bytes=").substringBefore('-').toInt()
                        call.response.header(HttpHeaders.ContentRange, "bytes $from-${bytes.size - 1}/${bytes.size}")
                        call.respondBytes(bytes.copyOfRange(from, bytes.size), status = HttpStatusCode.PartialContent)
                    }
                }
            }
        }.start(wait = false).also { servers += it }.let { server -> runBlocking { server.engine.resolvedConnectors().first().port } }

        private fun synchronizedAdd(what: String) {
            seen += what
        }

        fun address(path: String = "/film?a=b%20c", password: String = "pass") = "http://user:$password@127.0.0.1:$port$path"
    }

    private suspend fun KtorMediaIo.readAt(position: Long, count: Int): ByteArray {
        seek(position)
        val out = ByteArray(count)
        var read = 0
        while (read < count) read += read(out, read, count - read).also { check(it > 0) }
        return out
    }

    @Test
    fun aFileAndItsRangesOpen() = runBlocking {
        for (algorithm in listOf("MD5", "SHA-256")) {
            val server = Server(algorithm)
            KtorMediaIo.open(server.address()).use { io ->
                assertEquals(bytes.size.toLong(), io.size)
                assertContentEquals(bytes.copyOfRange(0, 5000), io.readAt(0, 5000))
                assertContentEquals(bytes.copyOfRange(200_000, 205_000), io.readAt(200_000, 5000))
            }
            assertEquals(listOf("basic", "ok", "ok"), server.seen.toList(), algorithm)
        }
    }

    @Test
    fun theSegmentsUseTheChallengeOfThePlaylist() = runBlocking {
        val server = Server()
        KtorMediaIo.open(server.address("/list.m3u8")).use { io ->
            for (n in 1..3) io.openRelated("http://127.0.0.1:${server.port}/seg$n.ts")!!.close()
        }
        assertEquals(listOf("basic", "ok", "ok", "ok", "ok"), server.seen.toList())
    }

    @Test
    fun anOldNonceGetsANewAnswer() = runBlocking {
        for (stale in listOf(true, false)) {
            val server = Server()
            server.saysStale = stale
            KtorMediaIo.open(server.address()).use { io ->
                server.nonce = "n2"
                assertContentEquals(bytes.copyOfRange(200_000, 200_100), io.readAt(200_000, 100))
            }
            assertEquals(listOf("basic", "ok", "stale", "ok"), server.seen.toList())
        }
    }

    @Test
    fun aWrongPasswordFailsOnce() = runBlocking {
        val server = Server()
        val failure = assertFailsWith<KtorMediaIoException> { KtorMediaIo.open(server.address(password = "no")).close() }
        assertEquals(HttpStatusCode.Unauthorized, failure.status)
        assertEquals(listOf("basic", "wrong"), server.seen.toList())
        // A server that takes Basic too has refused the login already.
        val both = Server(alsoBasic = true)
        assertFailsWith<KtorMediaIoException> { KtorMediaIo.open(both.address(password = "no")).close() }
        assertEquals(listOf("basic"), both.seen.toList())
    }

    @Test
    fun aRedirectIsAnsweredForItsOwnAddressAndOnItsOwnServer() = runBlocking {
        val other = Server()
        val server = Server(away = "http://localhost:${other.port}/film")
        KtorMediaIo.open(server.address("/moved")).use { assertEquals(bytes.size.toLong(), it.size) }
        assertEquals(listOf("basic", "ok", "ok"), server.seen.toList())
        server.nonce = "n2"
        assertFailsWith<KtorMediaIoException> { KtorMediaIo.open(server.address("/away")).close() }
        assertEquals(listOf("none"), other.seen.toList())
    }
}
