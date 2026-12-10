package io.github.yuroyami.kiteplayer.internal

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The schemes whose failures a wait for the network covers (#461), the SMB share's (#704) and the NFS export's (#1011) among them. */
class ReadsOverNetworkTest {

    @Test
    fun networkAddressesReadOverTheNetwork() {
        for (uri in listOf("https://cdn.test/a.m3u8", "rtsp://cam.test/live", "srt://enc.test:9000", "smb://nas/media/film.mkv", "SMB://nas/media/film.mkv", "nfs://nas/export/film.mkv")) {
            assertTrue(readsOverNetwork(uri), uri)
        }
    }

    @Test
    fun localAddressesDoNot() {
        for (uri in listOf("/sdcard/film.mkv", "file:///sdcard/film.mkv", "content://media/1", "C:/film.mkv")) {
            assertFalse(readsOverNetwork(uri), uri)
        }
    }
}
