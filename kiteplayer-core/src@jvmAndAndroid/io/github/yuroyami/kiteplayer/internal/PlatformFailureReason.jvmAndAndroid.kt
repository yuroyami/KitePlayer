package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.SourceFailureReason
import java.io.EOFException
import java.io.FileNotFoundException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

// The java.nio types are named by text, because Android has them only from 8.0.
internal actual fun platformFailureReason(failure: Throwable): SourceFailureReason? = when (failure) {
    is UnknownHostException -> SourceFailureReason.UnknownHost
    is CertificateException -> SourceFailureReason.CertificateNotTrusted
    // A connection that breaks inside a secure one arrives in the same type, on Android often with no cause at
    // all, so only a certificate in the causes says that the certificate is at fault.
    is SSLException -> if (failure is SSLPeerUnverifiedException || generateSequence(failure.cause) { it.cause }.take(8).any { it is CertificateException }) {
        SourceFailureReason.CertificateNotTrusted
    } else {
        SourceFailureReason.NoAnswer
    }
    is ConnectException, is NoRouteToHostException, is SocketException -> {
        // The system says so when no network is there at all.
        if (failure.message?.contains("unreachable", ignoreCase = true) == true) SourceFailureReason.NoNetwork else SourceFailureReason.NoAnswer
    }
    is SocketTimeoutException, is EOFException -> SourceFailureReason.NoAnswer
    // OkHttp's word for a body that ends before its stated length.
    is ProtocolException -> if (failure.message?.contains("unexpected end") == true) SourceFailureReason.NoAnswer else null
    // Java gives a file that may not be read the same type as a missing one.
    is FileNotFoundException ->
        if (failure.message?.contains("denied", ignoreCase = true) == true) SourceFailureReason.NoFileAccess else SourceFailureReason.NotFound
    is SecurityException -> SourceFailureReason.NoFileAccess
    else -> when (failure.javaClass.name) {
        "java.nio.file.NoSuchFileException" -> SourceFailureReason.NotFound
        "java.nio.file.AccessDeniedException" -> SourceFailureReason.NoFileAccess
        else -> null
    }
}
