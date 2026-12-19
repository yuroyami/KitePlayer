package io.github.yuroyami.kiteplayer.smb

/**
 * What the SMB reader speaks (#704). It is a client for reading one file, and nothing more.
 *
 * - Dialects 2.1, 3.0, 3.0.2 and 3.1.1, the highest the server offers. SMB 1 and 2.0.2 are refused.
 *   An address can raise the lowest one it offers with `?minversion=`.
 * - On 3.0 and 3.0.2 the negotiation is confirmed with FSCTL_VALIDATE_NEGOTIATE_INFO. On 3.1.1 the
 *   keys come from a hash of the negotiation, and the client checks the signed final sign-in reply.
 * - Sign-in with NTLMv2 inside SPNEGO, or as a guest. Kerberos is not offered, so a server that
 *   requires it refuses the sign-in, and the open fails with a typed error. MD4, which NTLMv2 needs
 *   and no platform offers, is written here: it is a hash, not a cipher.
 * - Signing with HMAC-SHA256 on 2.1 and AES-CMAC from 3.0 on, of requests and of replies. A
 *   sign-in with a password requires signing, and refuses to end as a guest.
 * - Encryption when the server or the share asks for it, with AES-128-CCM on every platform and
 *   AES-128-GCM where the platform has it: `javax.crypto` on Android and the JVM. CommonCrypto has
 *   no GCM, so a server that takes only GCM is refused on Apple platforms with a typed error.
 *   AES-CMAC and AES-CCM are composed here from the platform's AES, as CommonCrypto has neither.
 * - Requests: negotiate, session setup, tree connect, the negotiation check, create for reading and
 *   read at an offset.
 *   Closing the connection closes the file and ends the session. No listing, no writing, no
 *   change notification.
 */
internal object SmbDialects {
    const val SMB_2_1: Int = 0x0210
    const val SMB_3_0: Int = 0x0300
    const val SMB_3_0_2: Int = 0x0302
    const val SMB_3_1_1: Int = 0x0311

    /** Offered in this order in the negotiate request, from the lowest the address allows. */
    val OFFERED: List<Int> = listOf(SMB_2_1, SMB_3_0, SMB_3_0_2, SMB_3_1_1)

    private val NAMES = mapOf(SMB_2_1 to "2.1", SMB_3_0 to "3.0", SMB_3_0_2 to "3.0.2", SMB_3_1_1 to "3.1.1")

    /** The dialect that [name] names, such as `3.0.2`, or null when this reader does not speak it. */
    fun named(name: String): Int? = NAMES.entries.firstOrNull { it.value == name }?.key

    /** The name of [dialect], such as `3.0.2`. */
    fun nameOf(dialect: Int): String = NAMES[dialect] ?: "0x" + dialect.toString(16)
}

internal fun dialectName(dialect: Int): String = SmbDialects.nameOf(dialect)
