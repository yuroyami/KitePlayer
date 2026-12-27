package io.github.yuroyami.kiteplayer.network

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.github.yuroyami.kiteplayer.SourceFailureReason
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateException
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A server whose certificate nobody signed (#1802). */
class UntrustedCertificateTest {

    @Test
    fun aCertificateThatNobodySignedIsNotTrusted(): Unit = runBlocking {
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(context())
            start()
        }
        try {
            KtorMediaIoResolver().use { resolver ->
                val failure = assertFailsWith<KtorMediaIoException> { resolver.resolve("https://localhost:${server.address.port}/film.mkv") }
                assertEquals(SourceFailureReason.CertificateNotTrusted, failure.reason, failure.stackTraceToString())
                assertTrue("certificate" in failure.message!!, failure.message)
            }
        } finally {
            server.stop(0)
        }
    }

    /** `localhost` has two addresses on a Mac, and the server listens at one of them. */
    @Test
    fun aCertificateBehindTheSecondAddressOfAHostIsNotTrusted() {
        val dead = ConnectException("Failed to connect to localhost/[0:0:0:0:0:0:0:1]:443")
        assertNull(engineFailureReason(dead))
        dead.addSuppressed(SSLHandshakeException("PKIX path building failed").apply { initCause(CertificateException("no path")) })
        val failure = assertIs<KtorMediaIoException>(IOException("wrapped", dead).inOwnWords("film.mkv", null))
        assertEquals(SourceFailureReason.CertificateNotTrusted, failure.reason)
        assertFalse(failure.retryable)
    }

    private fun context(): SSLContext {
        val folder = Files.createTempDirectory("kite-untrusted").toFile()
        try {
            val store = File(folder, "own.p12")
            val made = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "own", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "2", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost",
                "-keystore", store.path, "-storetype", "PKCS12", "-storepass", "changeit", "-keypass", "changeit",
            ).redirectErrorStream(true).start()
            val said = made.inputStream.bufferedReader().readText()
            check(made.waitFor() == 0) { said }
            val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, "changeit".toCharArray()) } }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, "changeit".toCharArray()) }
            return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        } finally {
            folder.deleteRecursively()
        }
    }
}
