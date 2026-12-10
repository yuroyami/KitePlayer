package io.github.yuroyami.kiteplayer.smb

/**
 * What the SMB reader speaks (#704). It is a client for reading one file, and nothing more.
 *
 * - Dialects 2.1, 3.0, 3.0.2 and 3.1.1, the highest the server offers. SMB 1 and 2.0.2 are refused.
 * - Sign-in with NTLMv2 inside SPNEGO, or as a guest. Kerberos is not offered, so a server that
 *   requires it refuses the sign-in, and the open fails with a typed error. MD4, which NTLMv2 needs
 *   and no platform offers, is written here: it is a hash, not a cipher.
 * - Signing with HMAC-SHA256 on 2.1 and AES-CMAC from 3.0 on.
 * - Encryption when the server or the share asks for it, with AES-128-CCM on every platform and
 *   AES-128-GCM where the platform has it: `javax.crypto` on Android and the JVM. CommonCrypto has
 *   no GCM, so a server that takes only GCM is refused on Apple platforms with a typed error.
 *   AES-CMAC and AES-CCM are composed here from the platform's AES, as CommonCrypto has neither.
 * - Requests: negotiate, session setup, tree connect, create for reading and read at an offset.
 *   Closing the connection closes the file and ends the session. No listing, no writing, no
 *   change notification.
 */
internal object SmbDialects {
    const val SMB_2_1: Int = 0x0210
    const val SMB_3_0: Int = 0x0300
    const val SMB_3_0_2: Int = 0x0302
    const val SMB_3_1_1: Int = 0x0311

    /** Offered in this order in the negotiate request. */
    val OFFERED: List<Int> = listOf(SMB_2_1, SMB_3_0, SMB_3_0_2, SMB_3_1_1)
}
