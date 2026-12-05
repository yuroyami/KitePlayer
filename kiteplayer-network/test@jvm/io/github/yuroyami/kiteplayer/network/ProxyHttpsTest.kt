package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.IoCachePolicy
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.NetworkConfig
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import java.util.Collections
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * An https item plays through the proxy's CONNECT tunnel, after the proxy's 407 (#703). The TLS
 * server has a certificate for a host that only the proxy knows, made with the JDK's keytool.
 */
class ProxyHttpsTest {

    @Test
    fun anHttpsItemPlaysThroughTheTunnelOfTheProxy(): Unit = runBlocking {
        val body = ByteArray(40_000) { (it * 13).toByte() }
        val tls = tlsContext()
        val asked = Collections.synchronizedList(mutableListOf<String>())
        val server = tls.serverSocketFactory.createServerSocket(0, 8, InetAddress.getLoopbackAddress()) as SSLServerSocket
        val serving = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                socket.use {
                    val reader = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val request = reader.readLine() ?: return@use
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    asked += request.split(' ')[1]
                    val out = it.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nContent-Type: application/octet-stream\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(body)
                    out.flush()
                }
            }
        }
        val proxy = TestProxy(mapOf("origin.kite.test:443" to server.localPort), "ana", "s3cret")
        proxyClientTuning = { sslSocketFactory(tls.socketFactory, tls.trust) }
        var received: ByteArray? = null
        val backend = object : MediaBackend {
            override suspend fun open(media: MediaItem): BackendSession {
                val io = checkNotNull(media.io).open()
                val bytes = ByteArray(body.size)
                var at = 0
                while (at < bytes.size) {
                    val count = io.read(bytes, at, bytes.size - at)
                    check(count > 0) { "short body" }
                    at += count
                }
                received = bytes
                error("fixture has no decoder")
            }
        }
        val player = KitePlayer.create(
            PlayerConfig(
                backends = Backends(backend, NoOutput),
                network = NetworkConfig(
                    ioCache = IoCachePolicy(enabled = false),
                    proxy = NetworkProxy("http://127.0.0.1:${proxy.port}", "ana", "s3cret"),
                ),
            ),
        )
        try {
            withTimeout(30_000) {
                val _ = runCatching { player.open(MediaItem("https://origin.kite.test/clip.bin")) }
            }
            assertContentEquals(body, checkNotNull(received) { "the backend got no reader; proxy log ${proxy.log}" })
            assertEquals(listOf("407 CONNECT origin.kite.test:443", "CONNECT origin.kite.test:443"), proxy.log)
            assertEquals(listOf("/clip.bin"), asked.toList())
        } finally {
            player.closeAndAwait()
            proxyClientTuning = null
            proxy.close()
            server.close()
            serving.join(2_000)
        }
    }

    private class Tls(val context: SSLContext, val trust: X509TrustManager) {
        val serverSocketFactory get() = context.serverSocketFactory
        val socketFactory get() = context.socketFactory
    }

    /** A TLS context with a fresh certificate for origin.kite.test, and a trust manager that trusts only it. */
    private fun tlsContext(): Tls {
        val folder = Files.createTempDirectory("kite-proxy-tls").toFile()
        val store = File(folder, "origin.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val process = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "origin", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
            "-dname", "CN=origin.kite.test", "-ext", "SAN=dns:origin.kite.test",
            "-keystore", store.path, "-storetype", "PKCS12", "-storepass", "changeit", "-keypass", "changeit",
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "keytool failed: $output" }
        val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, "changeit".toCharArray()) } }
        folder.deleteRecursively()
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keys, "changeit".toCharArray()) }.keyManagers
        val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(keys) }.trustManagers
        val context = SSLContext.getInstance("TLS").apply { init(keyManagers, trustManagers, null) }
        return Tls(context, trustManagers.filterIsInstance<X509TrustManager>().first())
    }

    private object NoOutput : OutputBackend {
        override val clock: MonotonicClock = MonotonicClock.System
        override val audioSink: AudioSinkFactory = object : AudioSinkFactory {
            override val name: String = "unused test output"
            override suspend fun create(): AudioSink = error("fixture never decodes")
        }
    }
}
