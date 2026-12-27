package io.github.yuroyami.kiteplayer.srt

/**
 * The key material message of SRT's encryption. The sender of the keys picks a random stream key
 * and a random salt, derives a key from the passphrase and the salt, and wraps the stream key with
 * it. The receiver derives the same key and unwraps. One message can carry the even key, the odd
 * key or both, so the sender can change keys without a gap.
 */
internal class KeyMaterial(
    /** 1 for the even key, 2 for the odd key, 3 for both. */
    val keyFlags: Int,
    val salt: ByteArray,
    val keyLength: Int,
    val wrapped: ByteArray,
) {
    fun encode(): ByteArray {
        val out = ByteArray(HEADER + salt.size + wrapped.size)
        out[0] = 0x12
        out[1] = 0x20
        out[2] = 0x29
        out[3] = (keyFlags and 3).toByte()
        // Bytes 4 to 7 are the key encryption key index, which is 0 here.
        out[8] = CIPHER_AES_CTR.toByte()
        out[10] = STREAM_ENCAPSULATION_SRT.toByte()
        out[14] = (salt.size / 4).toByte()
        out[15] = (keyLength / 4).toByte()
        salt.copyInto(out, HEADER)
        wrapped.copyInto(out, HEADER + salt.size)
        return out
    }

    /** The stream keys, even first, or null when [passphrase] does not unwrap them. */
    fun unwrap(passphrase: String): List<ByteArray>? {
        val keys = aesKeyUnwrap(kek(passphrase, salt, keyLength), wrapped) ?: return null
        val count = if (keyFlags == 3) 2 else 1
        if (keys.size != keyLength * count) return null
        return List(count) { keys.copyOfRange(it * keyLength, (it + 1) * keyLength) }
    }

    companion object {
        const val HEADER = 16
        private const val CIPHER_AES_CTR = 2
        private const val STREAM_ENCAPSULATION_SRT = 2
        private const val PBKDF2_ITERATIONS = 2048

        /** The key that wraps the stream keys: PBKDF2 over the passphrase and the last 8 bytes of the salt. */
        fun kek(passphrase: String, salt: ByteArray, keyLength: Int): ByteArray =
            pbkdf2HmacSha1(passphrase.encodeToByteArray(), salt.copyOfRange(salt.size - 8, salt.size), PBKDF2_ITERATIONS, keyLength)

        /** A new even stream key of [keyLength] bytes, wrapped for [passphrase]. Returns the message and the key. */
        fun create(passphrase: String, keyLength: Int, random: (Int) -> ByteArray = ::secureRandomBytes): Pair<KeyMaterial, ByteArray> {
            val salt = random(16)
            val key = random(keyLength)
            val wrapped = aesKeyWrap(kek(passphrase, salt, keyLength), key)
            return KeyMaterial(1, salt, keyLength, wrapped) to key
        }

        /** Reads a message, or null when it is not one this receiver understands. */
        fun decode(bytes: ByteArray): KeyMaterial? {
            if (bytes.size < HEADER) return null
            if (bytes[0] != 0x12.toByte() || bytes[1] != 0x20.toByte() || bytes[2] != 0x29.toByte()) return null
            if (bytes[8].toInt() != CIPHER_AES_CTR) return null
            val keyFlags = bytes[3].toInt() and 3
            val saltLength = (bytes[14].toInt() and 0xFF) * 4
            val keyLength = (bytes[15].toInt() and 0xFF) * 4
            if (keyFlags == 0 || keyLength !in setOf(16, 24, 32) || saltLength != 16) return null
            val count = if (keyFlags == 3) 2 else 1
            val wrappedLength = 8 + keyLength * count
            if (bytes.size < HEADER + saltLength + wrappedLength) return null
            return KeyMaterial(
                keyFlags,
                bytes.copyOfRange(HEADER, HEADER + saltLength),
                keyLength,
                bytes.copyOfRange(HEADER + saltLength, HEADER + saltLength + wrappedLength),
            )
        }
    }
}

/**
 * The stream keys in use. Each key keeps the salt of the message that brought it, because that
 * salt seeds the counter of every packet the key encrypts.
 */
internal class PayloadKeys {
    private val ciphers = arrayOfNulls<CtrCipher>(2)
    private val salts = arrayOfNulls<ByteArray>(2)

    /** Takes the keys of [material] unwrapped with [passphrase], or answers false when it is the wrong one. */
    fun load(material: KeyMaterial, passphrase: String): Boolean {
        val keys = material.unwrap(passphrase) ?: return false
        val flags = if (material.keyFlags == 3) listOf(1, 2) else listOf(material.keyFlags)
        flags.forEachIndexed { index, flag ->
            ciphers[flag - 1] = aesCtr(keys[index])
            salts[flag - 1] = material.salt
        }
        return true
    }

    /** Uses [key] as the even key, for the side that created it. */
    fun setEven(key: ByteArray, salt: ByteArray) {
        ciphers[0] = aesCtr(key)
        salts[0] = salt
    }

    /** Decrypts the payload of a data packet in place, or answers false when its key is unknown. */
    fun decrypt(packet: ByteArray, length: Int): Boolean {
        val flag = Srt.keyFlags(packet)
        if (flag == 0) return true
        if (flag !in 1..2) return false
        val cipher = ciphers[flag - 1] ?: return false
        cipher.apply(counter(packet, salts[flag - 1]!!), packet, Srt.HEADER, length - Srt.HEADER)
        return true
    }

    companion object {
        /** The first counter block: the sequence word of [packet] at bytes 10 to 13, mixed with the first 14 bytes of [salt]. */
        fun counter(packet: ByteArray, salt: ByteArray): ByteArray {
            val iv = ByteArray(16)
            packet.copyInto(iv, 10, 0, 4)
            for (i in 0 until 14) iv[i] = (iv[i].toInt() xor salt[i].toInt()).toByte()
            return iv
        }
    }
}
