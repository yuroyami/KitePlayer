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
}
