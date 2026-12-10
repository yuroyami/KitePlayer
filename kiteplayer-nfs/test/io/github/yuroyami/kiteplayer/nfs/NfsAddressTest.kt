package io.github.yuroyami.kiteplayer.nfs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class NfsAddressTest {

    @Test
    fun aPlainAddressAsksThePortMapperAsNobody() {
        val address = NfsAddress.parse("nfs://nas.local/volume1/media/film.mkv")!!
        assertEquals("nas.local", address.host)
        assertEquals(0, address.nfsPort)
        assertEquals(0, address.mountPort)
        assertEquals("/volume1/media/film.mkv", address.path)
        assertEquals(NfsAddress.NOBODY, address.uid)
        assertEquals(NfsAddress.NOBODY, address.gid)
    }

    @Test
    fun thePortAndTheQueryNameTheServicesAndTheUser() {
        val address = NfsAddress.parse("NFS://10.0.0.2:2049/srv/My%20Films/a.mkv?uid=1000&gid=100&mountport=20048")!!
        assertEquals(2049, address.nfsPort)
        assertEquals(20048, address.mountPort)
        assertEquals("/srv/My Films/a.mkv", address.path)
        assertEquals(1000, address.uid)
        assertEquals(100, address.gid)
    }

    @Test
    fun anIpv6HostSitsInBrackets() {
        val address = NfsAddress.parse("nfs://[fe80::1]:2049/export/a.mkv")!!
        assertEquals("fe80::1", address.host)
        assertEquals(2049, address.nfsPort)
    }

    @Test
    fun otherSchemesAreNotNfs() {
        assertNull(NfsAddress.parse("smb://nas/media/a.mkv"))
        assertNull(NfsAddress.parse("/srv/a.mkv"))
    }

    @Test
    fun aBrokenAddressSaysWhy() {
        assertFailsWith<IllegalArgumentException> { NfsAddress.parse("nfs://nas") }
        assertFailsWith<IllegalArgumentException> { NfsAddress.parse("nfs:///export/a.mkv") }
        assertFailsWith<IllegalArgumentException> { NfsAddress.parse("nfs://nas/export/../etc/passwd") }
        assertFailsWith<IllegalArgumentException> { NfsAddress.parse("nfs://nas:0/export/a.mkv") }
        assertFailsWith<IllegalArgumentException> { NfsAddress.parse("nfs://nas/export/a.mkv?uid=-1") }
        assertFailsWith<IllegalArgumentException> { NfsAddress.parse("nfs://nas/export/a.mkv?mountprot=1") }
        assertFailsWith<IllegalArgumentException> { NfsAddress.parse("nfs://anna@nas/export/a.mkv") }
    }

    @Test
    fun theRedactedAddressKeepsOnlyTheHostAndTheFileName() {
        assertEquals("nfs://nas/a.mkv", NfsAddress.parse("nfs://nas/export/deep/a.mkv?uid=1000")!!.redacted)
    }
}
