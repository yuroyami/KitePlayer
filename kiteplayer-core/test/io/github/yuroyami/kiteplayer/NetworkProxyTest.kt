package io.github.yuroyami.kiteplayer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

/** A proxy address is one `http://` host with an optional port, and its text never holds the credentials (#703). */
class NetworkProxyTest {

    @Test
    fun anAddressGivesItsHostAndPort() {
        assertEquals("NetworkProxy(host=proxy.test, port=3128)", NetworkProxy("http://proxy.test:3128").toString())
        assertEquals("NetworkProxy(host=proxy.test, port=80)", NetworkProxy("HTTP://proxy.test/").toString())
        assertEquals("NetworkProxy(host=[::1], port=8080)", NetworkProxy("http://[::1]:8080").toString())
        assertEquals("NetworkProxy(host=[::1], port=80)", NetworkProxy("http://[::1]").toString())
    }

    @Test
    fun anAddressThatIsNotOneHttpHostIsRefused() {
        val refused = listOf(
            "https://proxy.test:3128",
            "socks5://proxy.test:1080",
            "proxy.test:3128",
            "http://",
            "http://:3128",
            "http://ana:s3cret@proxy.test:3128",
            "http://proxy.test:3128/path",
            "http://proxy.test:3128?x=1",
            "http://proxy.test:0",
            "http://proxy.test:70000",
            "http://proxy.test:port",
        )
        refused.forEach { address -> assertFailsWith<IllegalArgumentException>(address) { NetworkProxy(address) } }
        assertFailsWith<IllegalArgumentException> { NetworkProxy("http://proxy.test", password = "s3cret") }
    }

    @Test
    fun theCredentialsCountInEqualityAndCopyKeepsThem() {
        val proxy = NetworkProxy("http://proxy.test:3128", "ana", "s3cret")
        assertEquals(proxy, proxy.copy())
        assertNotEquals(proxy, proxy.copy(password = "other"))
        assertEquals("NetworkProxy(host=proxy.test, port=3128)", proxy.toString())
        assertEquals(proxy, NetworkConfig(proxy = proxy).copy().proxy)
    }
}
