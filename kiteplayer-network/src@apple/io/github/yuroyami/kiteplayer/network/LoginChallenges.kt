@file:OptIn(InternalAPI::class, kotlinx.cinterop.UnsafeNumber::class)

package io.github.yuroyami.kiteplayer.network

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.darwin.DarwinClientEngineConfig
import io.ktor.client.engine.darwin.DarwinHttpRequestException
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSURLAuthenticationChallenge
import platform.Foundation.NSURLAuthenticationMethodDefault
import platform.Foundation.NSURLAuthenticationMethodHTTPBasic
import platform.Foundation.NSURLAuthenticationMethodHTTPDigest
import platform.Foundation.NSURLErrorCancelled
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLErrorFailingURLStringErrorKey
import platform.Foundation.NSURLSessionAuthChallengeCancelAuthenticationChallenge
import platform.Foundation.NSURLSessionAuthChallengePerformDefaultHandling

/**
 * The Darwin engine, which gives a refused login as the response it is.
 *
 * NSURLSession sends each request that a server answers with a login challenge a second time, whatever its delegate says,
 * so a wrong password counted twice (#1562). Only a cancelled challenge stops that. The request then fails, and the
 * refusal comes from the challenge. Its body is empty.
 */
internal object DarwinWithoutSecondRequest : HttpClientEngineFactory<DarwinClientEngineConfig> {
    override fun create(block: DarwinClientEngineConfig.() -> Unit): HttpClientEngine {
        val refusals = Refusals()
        val darwin = Darwin.create {
            handleChallenge { _, _, challenge, answer ->
                val kept = challenge.protectionSpace.authenticationMethod in LOGIN_METHODS && refusals.keep(challenge)
                answer(if (kept) NSURLSessionAuthChallengeCancelAuthenticationChallenge else NSURLSessionAuthChallengePerformDefaultHandling, null)
            }
            block()
        }
        return Engine(darwin, refusals)
    }

    private class Engine(private val darwin: HttpClientEngine, private val refusals: Refusals) : HttpClientEngine by darwin {
        // The one of Darwin would send the requests past this engine.
        override fun install(client: HttpClient) = super<HttpClientEngine>.install(client)

        override suspend fun execute(data: HttpRequestData): HttpResponseData {
            val asked = GMTDate()
            return try {
                darwin.execute(data)
            } catch (failure: DarwinHttpRequestException) {
                val refusal = failure.origin?.let(refusals::take) ?: throw failure
                HttpResponseData(
                    HttpStatusCode.fromValue(refusal.statusCode.toInt()), asked, headersOf(refusal), HttpProtocolVersion.HTTP_1_1,
                    ByteReadChannel.Empty, currentCoroutineContext() + Job(),
                )
            }
        }
    }

    /** The headers of [refusal] without the ones about the body, which is not here. */
    private fun headersOf(refusal: NSHTTPURLResponse): Headers = Headers.build {
        for ((name, value) in refusal.allHeaderFields) {
            if (BODY_HEADERS.none { it.equals(name.toString(), ignoreCase = true) }) append(name.toString(), value.toString())
        }
    }

    /** The refusals whose requests have not failed yet, by address. Two requests of one address get the same kind of answer. */
    private class Refusals : SynchronizedObject() {
        private val waiting = HashMap<String, ArrayDeque<NSHTTPURLResponse>>()

        /** Keeps the refusal of [challenge]. False when it holds none, and the system then goes on as it does. */
        fun keep(challenge: NSURLAuthenticationChallenge): Boolean {
            val refusal = challenge.failureResponse as? NSHTTPURLResponse ?: return false
            val address = refusal.URL?.absoluteString ?: return false
            synchronized(this) {
                // A request that its caller cancelled takes its refusal never, so a few old ones can stay.
                if (waiting.size > MOST) waiting.clear()
                waiting.getOrPut(address) { ArrayDeque() }.addLast(refusal)
            }
            return true
        }

        /** The refusal that made [error], or null when the request failed for another reason. */
        fun take(error: NSError): NSHTTPURLResponse? {
            if (error.domain != NSURLErrorDomain || error.code.toLong() != NSURLErrorCancelled.toLong()) return null
            val address = error.userInfo[NSURLErrorFailingURLStringErrorKey] as? String ?: return null
            return synchronized(this) {
                val list = waiting[address] ?: return null
                list.removeLastOrNull().also { if (list.isEmpty()) waiting.remove(address) }
            }
        }
    }

    private const val MOST = 64
    private val LOGIN_METHODS = listOf(NSURLAuthenticationMethodDefault, NSURLAuthenticationMethodHTTPBasic, NSURLAuthenticationMethodHTTPDigest)
    private val BODY_HEADERS = listOf(HttpHeaders.ContentLength, HttpHeaders.ContentEncoding, HttpHeaders.TransferEncoding)
}
