package io.github.yuroyami.kiteplayer.smb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmbAddressTest {

    @Test
    fun aFullAddressSplitsIntoItsParts() {
        val address = SmbAddress.parse("smb://HOME;anna:p%40ss%3Aw%2Frd@nas.local:4450/Films/Kids/Movie%20One.mkv")!!
        assertEquals("nas.local", address.host)
        assertEquals(4450, address.port)
        assertEquals("HOME", address.domain)
        assertEquals("anna", address.user)
        assertEquals("p@ss:w/rd", address.password)
        assertEquals("Films", address.share)
        assertEquals("Kids\\Movie One.mkv", address.path)
    }

    @Test
    fun anAddressWithNoUserSignsInAsAGuestOnPort445() {
        val address = SmbAddress.parse("SMB://192.168.1.4/media/a.mp4")!!
        assertNull(address.user)
        assertEquals("", address.password)
        assertEquals(445, address.port)
        assertEquals("a.mp4", address.path)
    }

    @Test
    fun anIpv6HostKeepsItsBrackets() {
        val address = SmbAddress.parse("smb://[fe80::1]:139/s/f.mkv")!!
        assertEquals("fe80::1", address.host)
        assertEquals(139, address.port)
        assertEquals("smb://[fe80::1]:139/s/f.mkv", address.redacted)
    }

    @Test
    fun thePasswordNeverReachesTheText() {
        val address = SmbAddress.parse("smb://anna:hunter22@nas/media/a.mp4")!!
        assertFalse("hunter22" in address.toString())
        assertFalse("anna" in address.redacted)
        assertEquals("smb://nas/media/a.mp4", address.redacted)
    }

    @Test
    fun theLowestVersionIs21UnlessTheQueryRaisesIt() {
        assertEquals(SmbDialects.SMB_2_1, SmbAddress.parse("smb://nas/media/a.mp4")!!.minimumDialect)
        assertEquals(SmbDialects.SMB_3_0, SmbAddress.parse("smb://nas/media/a.mp4?minversion=3.0")!!.minimumDialect)
        assertEquals(SmbDialects.SMB_3_0_2, SmbAddress.parse("smb://nas/media/a.mp4?minversion=3.0.2")!!.minimumDialect)
        val address = SmbAddress.parse("smb://anna:pw@nas/media/a.mp4?minversion=3.1.1")!!
        assertEquals(SmbDialects.SMB_3_1_1, address.minimumDialect)
        assertEquals("a.mp4", address.path)
        assertEquals("smb://nas/media/a.mp4", address.redacted)
    }

    @Test
    fun anUnknownOrMistypedQueryIsRefused() {
        assertFailsWith<IllegalArgumentException> { SmbAddress.parse("smb://nas/media/a.mp4?minversion=3.2") }
        assertFailsWith<IllegalArgumentException> { SmbAddress.parse("smb://nas/media/a.mp4?minversion=1") }
        assertFailsWith<IllegalArgumentException> { SmbAddress.parse("smb://nas/media/a.mp4?minverison=3.0") }
    }

    @Test
    fun otherSchemesAreNotSmb() {
        assertNull(SmbAddress.parse("https://nas/media/a.mp4"))
        assertNull(SmbAddress.parse("/media/a.mp4"))
    }

    @Test
    fun aMalformedAddressIsRefused() {
        assertFailsWith<IllegalArgumentException> { SmbAddress.parse("smb://nas") }
        assertFailsWith<IllegalArgumentException> { SmbAddress.parse("smb://nas/share-only") }
        assertFailsWith<IllegalArgumentException> { SmbAddress.parse("smb://nas:0/s/f") }
        assertFailsWith<IllegalArgumentException> { SmbAddress.parse("smb://nas/s/../f") }
        val broken = assertFailsWith<IllegalArgumentException> { SmbAddress.parse("smb://anna:secret%4@nas/s/f") }
        assertTrue("secret" !in broken.message.orEmpty())
    }

    /** A separator inside a part would name another file than the address shows (#1477). */
    @Test
    fun aPartWithAnEscapedSeparatorIsRefused() {
        for (path in listOf("a%2Fb.mkv", "a%5Cb.mkv", "a%00.mkv", "%2E%2E/b.mkv", "50%.mkv")) {
            assertFailsWith<IllegalArgumentException>(path) { SmbAddress.parse("smb://nas/media/$path") }
        }
        assertEquals("a+b 😀.mkv", SmbAddress.parse("smb://nas/media/a+b%20😀.mkv")!!.path)
    }
}
