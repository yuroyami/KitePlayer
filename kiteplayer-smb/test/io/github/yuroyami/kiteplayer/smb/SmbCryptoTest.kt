package io.github.yuroyami.kiteplayer.smb

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The hashes and ciphers written here, against the published test vectors. */
class SmbCryptoTest {

    @Test
    fun md4MatchesRfc1320() {
        assertEquals("31d6cfe0d16ae931b73c59d7e0c089c0", md4(ByteArray(0)).hex())
        assertEquals("a448017aaf21d8525fc10ae87aa6729d", md4("abc".encodeToByteArray()).hex())
        assertEquals(
            "e33b4ddc9c38f2199c3e7b164fcc0536",
            md4("12345678901234567890123456789012345678901234567890123456789012345678901234567890".encodeToByteArray()).hex(),
        )
    }

    @Test
    fun aesCmacMatchesRfc4493() {
        val key = "2b7e151628aed2a6abf7158809cf4f3c".unhex()
        val message = ("6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51" +
            "30c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710").unhex()
        assertEquals("bb1d6929e95937287fa37d129b756746", aesCmac(key, ByteArray(0)).hex())
        assertEquals("070a16b46b4d4144f79bdd9dd04a287c", aesCmac(key, message.copyOf(16)).hex())
        assertEquals("dfa66747de9ae63030ca32611497c827", aesCmac(key, message.copyOf(40)).hex())
        assertEquals("51f0bebf7e3b9d92fc49741779363cfe", aesCmac(key, message).hex())
    }

    /** MS-NLMP 4.2.4.1.1: NTOWFv2 of "Password" for "User" in "Domain". */
    @Test
    fun ntowfV2MatchesTheSpecification() {
        assertEquals("0c868a403bfd7a93a3001ef22ef02e3f", NtlmSignIn.ntowfV2("Password", "User", "Domain").hex())
    }

    /** MS-NLMP 4.2.4.2.2: the NTProofStr over the specification's challenge, time and target information. */
    @Test
    fun ntlmV2ResponseMatchesTheSpecification() {
        val targetInfo = ("02000c0044006f006d00610069006e0001000c0053006500720076006500720000000000").unhex()
        val domain = "Domain".utf16le()
        val bytes = LeWriter(64)
            .bytes("NTLMSSP".encodeToByteArray() + 0).u32(2)
            .u16(domain.size).u16(domain.size).u32(48)
            .u32(0xe28a8233.toInt())
            .bytes("0123456789abcdef".unhex()).zeros(8)
            .u16(targetInfo.size).u16(targetInfo.size).u32(48 + domain.size)
            .bytes(domain).bytes(targetInfo)
            .toByteArray()
        val signIn = NtlmSignIn("User", "Password", "Domain", clientChallenge = "aaaaaaaaaaaaaaaa".unhex(), now = { 0L })
        val message = signIn.authenticateMessage(bytes)
        val ntLength = message.u16(20)
        val ntOffset = message.u32(24)
        val proof = message.copyOfRange(ntOffset, ntOffset + 16)
        assertEquals("68cd0ab851e51c96aabc927bebef6a1c", proof.hex())
        assertEquals(16 + 28 + targetInfo.size + 4, ntLength)
        assertEquals("8de40ccadbc14a82f15cb0ad0de95ca3", assertNotNull(signIn.sessionKey).hex())
    }

    @Test
    fun aesCcmRoundTripsAndRefusesATamperedMessage() {
        val key = "000102030405060708090a0b0c0d0e0f".unhex()
        val nonce = "101112131415161718191a".unhex()
        val aad = ByteArray(32) { it.toByte() }
        for (size in listOf(0, 1, 15, 16, 17, 1000)) {
            val plain = ByteArray(size) { (it * 7).toByte() }
            val sealed = AesCcm.seal(key, nonce, aad, plain)
            assertEquals(size + 16, sealed.size)
            assertContentEquals(plain, AesCcm.open(key, nonce, aad, sealed))
            sealed[sealed.size / 2] = (sealed[sealed.size / 2].toInt() xor 1).toByte()
            assertNull(AesCcm.open(key, nonce, aad, sealed))
        }
    }

    /**
     * Counts 40 and 41 of NIST's CAVP file VNT128.rsp, which have SMB's shape: an 11-byte nonce and a
     * 16-byte tag. The last 16 bytes are the tag, which decides whether a message is accepted (#1340).
     */
    @Test
    fun aesCcmMatchesTheNistVectors() {
        val key = "e6ab9e70a4fb51b01c2e262233e64c0d".unhex()
        val counts = listOf(
            listOf(
                "74e689eb5af9441dd690a6", "42f6518ee0fbe42f28e13b4bb2eb60517b37c9744394d9143393a879c3e107c7",
                "ba15916733550d7aa82b2f6b117cd3f54c83ddc16cd0288a",
                "dcc151443288f35d39ed8fae6f0ce1d1eb656f4f7fd65c0b16f322ce85d7c54e71ac560fd4da9651",
            ),
            listOf(
                "eb118fb41284bfcb1bc338", "b5a6067fbac46578cfc8d3fe04108588c9de077eb009249374f205553bba9d02",
                "863da00c7accf45418d47c1eda72338734dcc49cd599f328",
                "d64de7a56146b971e21bf5784d67bab32dd837cfb81591da4a0177883346dc896eb39e8a32bc1393",
            ),
        )
        for ((nonce, aad, plain, sealed) in counts) {
            assertEquals(sealed, AesCcm.seal(key, nonce.unhex(), aad.unhex(), plain.unhex()).hex())
            assertEquals(plain, assertNotNull(AesCcm.open(key, nonce.unhex(), aad.unhex(), sealed.unhex())).hex())
        }
    }

    /** RFC 4231, test cases 1 and 2. */
    @Test
    fun hmacSha256MatchesRfc4231() {
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            hmacSha256(ByteArray(20) { 0x0b }, "Hi There".encodeToByteArray()).hex(),
        )
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            hmacSha256("Jefe".encodeToByteArray(), "what do ya want ".encodeToByteArray(), "for nothing?".encodeToByteArray()).hex(),
        )
    }

    /** FIPS 180, the example "abc". */
    @Test
    fun sha512MatchesFips180() {
        assertEquals(
            "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a" +
                "2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f",
            sha512("a".encodeToByteArray(), "bc".encodeToByteArray()).hex(),
        )
    }

    /** The key of NIST SP 800-108 in counter mode, as Python's hmac module computes it over the same fixed input. */
    @Test
    fun smbKdfMatchesAnOutsideValue() {
        val key = "000102030405060708090a0b0c0d0e0f".unhex()
        val label = "SMBSigningKey".encodeToByteArray() + 0
        assertEquals("f7e5401ecc6e79ef9eab401b05004e4f", smbKdf(key, label, ByteArray(64) { it.toByte() }).hex())
    }

    /** The first block of the counter stream is plain AES-CTR, built here from ECB. */
    @Test
    fun aesCcmMatchesNistWhereTheShapesAgree() {
        val key = "404142434445464748494a4b4c4d4e4f".unhex()
        val nonce = "101112131415161718191a".unhex()
        val sealed = AesCcm.seal(key, nonce, ByteArray(0), ByteArray(16))
        val counter1 = ByteArray(16).also {
            it[0] = 3
            nonce.copyInto(it, 1)
            it[15] = 1
        }
        assertContentEquals(aesEcbEncrypt(key, counter1), sealed.copyOf(16))
    }
}

internal fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

internal fun String.unhex(): ByteArray = ByteArray(length / 2) { substring(2 * it, 2 * it + 2).toInt(16).toByte() }
