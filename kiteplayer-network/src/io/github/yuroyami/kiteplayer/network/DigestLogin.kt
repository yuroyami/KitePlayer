package io.github.yuroyami.kiteplayer.network

import io.ktor.client.HttpClient
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.Sender
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.fullPath
import io.ktor.util.AttributeKey
import io.ktor.util.decodeBase64Bytes
import io.ktor.util.generateNonce
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** On a request of a reader, the address whose server may see its login. */
private val LOGIN_FOR = AttributeKey<Url>("io.github.yuroyami.kiteplayer.network.LoginFor")

private val KNOWN_CHALLENGES = AttributeKey<KnownChallenges>("io.github.yuroyami.kiteplayer.network.KnownChallenges")

private const val BASIC = "Basic "

/** How many servers a client remembers the challenge of. */
private const val MAX_KNOWN_CHALLENGES = 32

/** How often one request goes out again with an answer to a challenge. */
private const val MAX_DIGEST_ANSWERS = 2

/** Lets this request, whose address is set, answer a digest challenge of its server with its Basic login (#1562). */
internal fun HttpRequestBuilder.mayAnswerDigest() {
    attributes.put(LOGIN_FOR, url.build())
}

/**
 * Sends [request], and answers a server that wants its login as HTTP digest (RFC 7616, #1562).
 *
 * The reader sends the login of an item as Basic. A server that refuses that with a digest challenge
 * gets the answer in a second request. [client] remembers the challenge, so the next request to that
 * server carries an answer at once, and no longer the password. A challenge that ran out is answered
 * again, and a login that the server refuses after an answer is not sent another time.
 *
 * [request] keeps its Basic login, because Ktor builds the next request of a redirect from it, and
 * the answer is good for one address only.
 */
internal suspend fun Sender.executeWithLogin(client: HttpClient, request: HttpRequestBuilder): HttpClientCall {
    val basic = request.headers[HttpHeaders.Authorization]
    val server = request.attributes.getOrNull(LOGIN_FOR)
    val address = request.url.build()
    if (basic == null || server == null || !basic.startsWith(BASIC, ignoreCase = true) || !sameServer(server, address)) return execute(request)
    val login = runCatching { basic.substring(BASIC.length).trim().decodeBase64Bytes().decodeToString() }.getOrNull()
        ?.takeIf { ':' in it } ?: return execute(request)
    val known = client.attributes.computeIfAbsent(KNOWN_CHALLENGES) { KnownChallenges() }
    val key = originOf(address) to login

    suspend fun send(answer: String?): HttpClientCall {
        if (answer == null) return execute(request)
        request.headers[HttpHeaders.Authorization] = answer
        try {
            return execute(request)
        } finally {
            request.headers[HttpHeaders.Authorization] = basic
        }
    }

    val method = request.method.value
    val target = address.fullPath
    var remembered = known.answer(key, method, target)
    var call = send(remembered)
    var sentBasic = remembered == null
    var answers = 0
    while (call.response.status == HttpStatusCode.Unauthorized) {
        val challenges = parseChallenges(call.response.headers.getAll(HttpHeaders.WWWAuthenticate).orEmpty())
        // A server that takes Basic has just said that the login is wrong.
        val refused = sentBasic && challenges.any { it.scheme.equals("Basic", ignoreCase = true) }
        val challenge = digestChallenge(challenges)
        val again = challenge != null && !refused && answers < MAX_DIGEST_ANSWERS &&
            // A fresh answer that failed is a wrong login, unless the server says that only its time ran out.
            (answers == 0 || challenge.stale)
        if (!again) {
            known.forget(key)
            break
        }
        call.response.cancel()
        known.remember(key, challenge)
        remembered = known.answer(key, method, target)
        call = send(remembered)
        sentBasic = false
        answers++
    }
    if (!sentBasic) {
        call.response.headers["Authentication-Info"]?.let { info ->
            parseParameters(info)["nextnonce"]?.let { known.next(key, it) }
        }
    }
    return call
}

/** The digest challenges that the servers of one client gave, by server and login. */
private class KnownChallenges {
    private class Known(val challenge: DigestChallenge) {
        var count = 0
    }

    private val lock = Mutex()
    private val known = LinkedHashMap<Pair<String, String>, Known>()

    suspend fun remember(key: Pair<String, String>, challenge: DigestChallenge) = lock.withLock {
        known.remove(key)
        known[key] = Known(challenge)
        if (known.size > MAX_KNOWN_CHALLENGES) known.remove(known.keys.first())
    }

    suspend fun next(key: Pair<String, String>, nonce: String) {
        val now = lock.withLock { known[key]?.challenge } ?: return
        if (now.nonce != nonce) remember(key, now.copy(nonce = nonce))
    }

    suspend fun forget(key: Pair<String, String>) {
        lock.withLock { known.remove(key) }
    }

    /** The `Authorization` for one request to [target], or null when the server never gave a challenge. */
    suspend fun answer(key: Pair<String, String>, method: String, target: String): String? = lock.withLock {
        val entry = known[key] ?: return null
        entry.count++
        entry.challenge.answer(
            user = key.second.substringBefore(':'),
            password = key.second.substringAfter(':'),
            method = method,
            target = target,
            count = entry.count,
            clientNonce = generateNonce(),
        )
    }
}

/** One challenge of a `WWW-Authenticate` header. */
internal class AuthChallenge(val scheme: String, val parameters: Map<String, String>)

/** A digest challenge that the player can answer. */
internal data class DigestChallenge(
    val realm: String,
    val nonce: String,
    val opaque: String?,
    /** The name as the server wrote it, or null when it named none, which means MD5. */
    val algorithm: String?,
    /** Whether the answer counts its requests, which every server since 1999 asks for. */
    val counted: Boolean,
    val stale: Boolean,
) {
    private val sha256: Boolean get() = algorithm?.startsWith("SHA-256", ignoreCase = true) == true

    private fun hash(text: String): String =
        text.encodeToByteArray().let { if (sha256) sha256Hex(it) else md5Hex(it) }

    /** The value of the `Authorization` header (RFC 7616, 3.4). */
    fun answer(user: String, password: String, method: String, target: String, count: Int, clientNonce: String): String {
        val session = algorithm?.endsWith("-sess", ignoreCase = true) == true
        val nc = count.toString(16).padStart(8, '0')
        val secret = hash("$user:$realm:$password").let { if (session) hash("$it:$nonce:$clientNonce") else it }
        val request = hash("$method:$target")
        val response = hash(if (counted) "$secret:$nonce:$nc:$clientNonce:auth:$request" else "$secret:$nonce:$request")
        return buildString {
            append("Digest ")
            // A header holds ASCII only, and RFC 7616 has a second spelling for other names.
            if (user.all { it.code in 0x20..0x7E }) {
                append("username=").append(quoted(user))
            } else {
                append("username*=UTF-8''").append(percentEncoded(user))
            }
            append(", realm=").append(quoted(realm))
            append(", nonce=").append(quoted(nonce))
            append(", uri=").append(quoted(target))
            append(", response=\"").append(response).append('"')
            algorithm?.let { append(", algorithm=").append(it) }
            opaque?.let { append(", opaque=").append(quoted(it)) }
            if (counted) append(", qop=auth, nc=").append(nc)
            if (counted || session) append(", cnonce=").append(quoted(clientNonce))
        }
    }
}

private fun quoted(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

private fun percentEncoded(text: String): String = buildString {
    for (byte in text.encodeToByteArray()) {
        val code = byte.toInt() and 0xFF
        val char = code.toChar()
        if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "-._~") {
            append(char)
        } else {
            append('%').append(code.toString(16).uppercase().padStart(2, '0'))
        }
    }
}

/** The strongest digest challenge of [challenges] that the player can answer, or null. */
internal fun digestChallenge(challenges: List<AuthChallenge>): DigestChallenge? = challenges
    .filter { it.scheme.equals("Digest", ignoreCase = true) }
    .mapNotNull { challenge ->
        val values = challenge.parameters
        val algorithm = values["algorithm"]
        if (algorithm != null && ALGORITHMS.none { it.equals(algorithm, ignoreCase = true) }) return@mapNotNull null
        val protections = values["qop"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (protections.isNotEmpty() && protections.none { it.equals("auth", ignoreCase = true) }) return@mapNotNull null
        DigestChallenge(
            realm = values["realm"] ?: return@mapNotNull null,
            nonce = values["nonce"] ?: return@mapNotNull null,
            opaque = values["opaque"],
            algorithm = algorithm,
            counted = protections.isNotEmpty(),
            stale = values["stale"].equals("true", ignoreCase = true),
        )
    }
    .maxByOrNull { if (it.algorithm?.startsWith("SHA", ignoreCase = true) == true) 1 else 0 }

private val ALGORITHMS = listOf("MD5", "MD5-sess", "SHA-256", "SHA-256-sess")

/**
 * The challenges of the `WWW-Authenticate` lines [headers]. One line can hold several, with a comma
 * between two challenges as between two parameters, so a word with no `=` behind it starts the next.
 */
internal fun parseChallenges(headers: List<String>): List<AuthChallenge> {
    val out = mutableListOf<AuthChallenge>()
    for (header in headers) {
        var scheme: String? = null
        var parameters = mutableMapOf<String, String>()
        for (part in splitOutsideQuotes(header)) {
            val name = part.substringBefore('=').trim()
            val space = name.indexOfFirst { it == ' ' || it == '\t' }
            val starts = '=' !in part || space > 0
            var rest = part
            if (starts) {
                scheme?.let { out += AuthChallenge(it, parameters) }
                val end = part.indexOfFirst { it == ' ' || it == '\t' }.let { if (it < 0) part.length else it }
                scheme = part.substring(0, end)
                parameters = mutableMapOf()
                rest = part.substring(end)
            }
            readParameter(rest, parameters)
        }
        scheme?.let { out += AuthChallenge(it, parameters) }
    }
    return out
}

/** The parameters of a header that is a list of them, such as `Authentication-Info`. */
internal fun parseParameters(header: String): Map<String, String> =
    mutableMapOf<String, String>().apply { splitOutsideQuotes(header).forEach { readParameter(it, this) } }

private fun readParameter(part: String, into: MutableMap<String, String>) {
    val equals = part.indexOf('=')
    if (equals < 0) return
    val name = part.substring(0, equals).trim().lowercase()
    val value = part.substring(equals + 1).trim()
    if (name.isEmpty()) return
    into[name] = if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) {
        value.substring(1, value.length - 1).replace(Regex("\\\\(.)"), "$1")
    } else {
        value
    }
}

private fun splitOutsideQuotes(text: String): List<String> {
    val out = mutableListOf<String>()
    val part = StringBuilder()
    var quoted = false
    var escaped = false
    for (char in text) {
        if (char == ',' && !quoted) {
            out += part.toString().trim()
            part.clear()
            continue
        }
        part.append(char)
        when {
            escaped -> escaped = false
            quoted && char == '\\' -> escaped = true
            char == '"' -> quoted = !quoted
        }
    }
    out += part.toString().trim()
    return out.filter { it.isNotEmpty() }
}

/** The MD5 digest of [input] in hex (RFC 1321). Digest sign in needs it, and nothing here relies on its strength. */
internal fun md5Hex(input: ByteArray): String {
    val length = (input.size + 8) / 64 * 64 + 64
    val message = input.copyOf(length)
    message[input.size] = 0x80.toByte()
    val bits = input.size * 8L
    for (i in 0 until 8) message[length - 8 + i] = (bits ushr (8 * i)).toByte()
    val state = intArrayOf(0x67452301, 0xefcdab89.toInt(), 0x98badcfe.toInt(), 0x10325476)
    val words = IntArray(16)
    for (block in 0 until length step 64) {
        for (i in 0 until 16) {
            words[i] = (0 until 4).fold(0) { word, at -> word or ((message[block + 4 * i + at].toInt() and 0xFF) shl (8 * at)) }
        }
        var (a, b, c, d) = state
        for (i in 0 until 64) {
            val (mix, word) = when (i / 16) {
                0 -> ((b and c) or (b.inv() and d)) to i
                1 -> ((d and b) or (d.inv() and c)) to (5 * i + 1) % 16
                2 -> (b xor c xor d) to (3 * i + 5) % 16
                else -> (c xor (b or d.inv())) to (7 * i) % 16
            }
            val turned = (a + mix + MD5_SINES[i] + words[word]).rotateLeft(MD5_TURNS[i / 16][i % 4])
            a = d
            d = c
            c = b
            b += turned
        }
        state[0] += a
        state[1] += b
        state[2] += c
        state[3] += d
    }
    return buildString {
        for (value in state) {
            for (at in 0 until 4) append(((value ushr (8 * at)) and 0xFF).toString(16).padStart(2, '0'))
        }
    }
}

private val MD5_TURNS = arrayOf(intArrayOf(7, 12, 17, 22), intArrayOf(5, 9, 14, 20), intArrayOf(4, 11, 16, 23), intArrayOf(6, 10, 15, 21))

private val MD5_SINES = IntArray(64) { (kotlin.math.abs(kotlin.math.sin(it + 1.0)) * 4294967296.0).toLong().toInt() }
