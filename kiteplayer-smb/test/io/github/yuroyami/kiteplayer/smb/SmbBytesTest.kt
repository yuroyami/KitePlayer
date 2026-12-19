package io.github.yuroyami.kiteplayer.smb

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SmbBytesTest {

    @Test
    fun sameBytesComparesAtAnOffset() {
        val signature = byteArrayOf(1, 2, 3, 4)
        assertTrue(sameBytes(signature, byteArrayOf(9, 9, 1, 2, 3, 4), 2))
        assertFalse(sameBytes(signature, byteArrayOf(9, 9, 1, 2, 3, 5), 2))
        assertFalse(sameBytes(signature, byteArrayOf(9, 9, 1, 2, 3), 2), "a message too short to hold the signature")
        assertFalse(sameBytes(signature, byteArrayOf(1, 2, 3, 4), -1))
    }
}
