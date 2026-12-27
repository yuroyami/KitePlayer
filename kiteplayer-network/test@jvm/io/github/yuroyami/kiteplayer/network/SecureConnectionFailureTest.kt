package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.SourceFailureReason
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Only a certificate that is at fault ends a film for good. A secure connection that breaks is made again (#1802). */
class SecureConnectionFailureTest {

    @Test
    fun aBrokenSecureConnectionIsNoFaultOfTheCertificate() {
        val untrusted = SSLHandshakeException("refused").apply { initCause(CertificateException("no path to a known root")) }
        val expected = mapOf(
            // The words of Android's own library for a connection that the change of a network cut, with no cause.
            SSLException("Read error: ssl=0x7b1c: I/O error during system call, Software caused connection abort") to SourceFailureReason.NoAnswer,
            SSLHandshakeException("connection closed") to SourceFailureReason.NoAnswer,
            untrusted to SourceFailureReason.CertificateNotTrusted,
            SSLPeerUnverifiedException("another host") to SourceFailureReason.CertificateNotTrusted,
        )
        for ((failure, reason) in expected) {
            val said = assertIs<KtorMediaIoException>(failure.inOwnWords("film.mkv", null))
            assertEquals(reason, said.reason, failure.message)
            assertEquals(reason == SourceFailureReason.NoAnswer, said.retryable, failure.message)
        }
    }
}
