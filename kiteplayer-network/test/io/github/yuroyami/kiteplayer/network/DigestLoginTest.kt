package io.github.yuroyami.kiteplayer.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Digest challenges and their answers (#1562), on the examples of RFC 7616 and RFC 1321. */
class DigestLoginTest {
    private val md5 = """Digest realm="http-auth@example.org", qop="auth, auth-int", algorithm=MD5, """ +
        """nonce="7ypf/xlj9XXwfDPEoM4URrv/xwf94BcCAzFZH4GiTo0v", opaque="FQhe/qaU925kfnzjCev0ciny7QMkPqMAFRtzCUYo5tdS""""
    private val sha256 = md5.replace("MD5", "SHA-256")

    private fun answer(challenge: String): Map<String, String> {
        val answer = assertNotNull(digestChallenge(parseChallenges(listOf(challenge)))).answer(
            "Mufasa", "Circle of Life", "GET", "/dir/index.html", 1, "f2/wE4q74E6zIJEtWaHKaf5wv/H5QzzpXusqGemxURZJ",
        )
        return parseChallenges(listOf(answer)).single().parameters
    }

    @Test
    fun theExamplesOfTheSpecificationHaveTheirAnswers() {
        assertEquals("8ca523f5e9506fed4657c9700eebdbec", answer(md5)["response"])
        val strong = answer(sha256)
        assertEquals("753927fa0e85d155564e2e272a28d1802ca10daf4496794697cf8db5856cb6c1", strong["response"])
        assertEquals("SHA-256", strong["algorithm"])
        assertEquals("00000001", strong["nc"])
        assertEquals("auth", strong["qop"])
        assertEquals("FQhe/qaU925kfnzjCev0ciny7QMkPqMAFRtzCUYo5tdS", strong["opaque"])
        assertEquals("Mufasa", strong["username"])
    }

    @Test
    fun anOldServerGetsAnAnswerWithNoCount() {
        // RFC 2069, with the answer that its errata give.
        val answer = assertNotNull(digestChallenge(parseChallenges(listOf("""Digest realm="testrealm@host.com", nonce="dcd98b7102dd2f0e8b11d0f600bfb0c093"""")))).answer(
            "Mufasa", "CircleOfLife", "GET", "/dir/index.html", 1, "x",
        )
        val read = parseChallenges(listOf(answer)).single().parameters
        assertEquals("1949323746fe6a43ef61f9606e7febea", read["response"])
        assertTrue("qop" !in read && "nc" !in read && "cnonce" !in read && "algorithm" !in read)
    }

    @Test
    fun md5HasTheValuesOfItsSpecification() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", md5Hex(ByteArray(0)))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", md5Hex("abc".encodeToByteArray()))
        assertEquals(
            "57edf4a22be3c955ac49da2e2107b67a",
            md5Hex("12345678901234567890123456789012345678901234567890123456789012345678901234567890".encodeToByteArray()),
        )
    }

    @Test
    fun severalChallengesOfOneLineAreReadApart() {
        val read = parseChallenges(listOf("""Newauth realm="a, b=\"c\"", type=1, Basic realm = "x", $md5""", "Negotiate", sha256))
        assertEquals(listOf("Newauth", "Basic", "Digest", "Negotiate", "Digest"), read.map { it.scheme })
        assertEquals("a, b=\"c\"", read[0].parameters["realm"])
        assertEquals("x", read[1].parameters["realm"])
        assertEquals("SHA-256", digestChallenge(read)?.algorithm)
    }

    @Test
    fun aChallengeThatThePlayerCannotAnswerIsLeft() {
        for (header in listOf("Digest", "Basic realm=\"x\"", """Digest realm="a", nonce="b", algorithm=SHA-512-256""", """Digest realm="a", nonce="b", qop="auth-int"""", """Digest realm="a"""")) {
            assertNull(digestChallenge(parseChallenges(listOf(header))), header)
        }
    }

    @Test
    fun aNameOutsideAsciiHasItsOwnSpelling() {
        val answer = assertNotNull(digestChallenge(parseChallenges(listOf(sha256)))).answer("J\u00E4s\u00F8n", "p", "GET", "/", 1, "c")
        assertTrue("username*=UTF-8''J%C3%A4s%C3%B8n," in answer, answer)
        assertTrue(answer.all { it.code < 128 })
    }
}
