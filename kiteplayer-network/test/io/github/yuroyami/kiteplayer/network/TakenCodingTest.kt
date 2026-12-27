@file:OptIn(io.ktor.utils.io.InternalAPI::class)

package io.github.yuroyami.kiteplayer.network

import io.ktor.client.utils.dropCompressionHeaders
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.headersOf
import io.ktor.util.Attributes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A packed copy is known as one where Ktor hides its coding, as it does on Apple (#1916). */
class TakenCodingTest {

    private val attributes = Attributes()

    @Test
    fun aCodingThatKtorTookOutIsStillKnown() {
        val headers = HeadersBuilder().apply {
            append(HttpHeaders.ContentEncoding, "gzip")
            append(HttpHeaders.ContentLength, "900")
            append(HttpHeaders.ContentRange, "bytes 0-899/900")
            dropCompressionHeaders(HttpMethod.Get, attributes)
        }.build()
        assertNull(headers[HttpHeaders.ContentEncoding])
        val coding = contentCoding(headers, attributes)
        assertEquals("gzip", coding?.name)
        assertEquals(true, coding?.unpacked, "the client below undid it, so it is not undone again")
        val named = contentCoding(headersOf(HttpHeaders.ContentEncoding, "GZIP"), Attributes())
        assertEquals(listOf<Any?>("gzip", false), listOf(named?.name, named?.unpacked))
    }

    /** A redirect with a packed page shares its attributes with the film behind it. */
    @Test
    fun aPackedRedirectSaysNothingOfTheFilmBehindIt() {
        HeadersBuilder().apply { append(HttpHeaders.ContentEncoding, "gzip") }.dropCompressionHeaders(HttpMethod.Get, attributes)
        assertNull(contentCoding(headersOf(HttpHeaders.ContentLength, "900"), attributes))
    }

    @Test
    fun plainBytesHaveNoCoding() {
        assertNull(contentCoding(headersOf(HttpHeaders.ContentEncoding, "identity"), attributes))
        assertNull(contentCoding(headersOf(), attributes))
    }
}
