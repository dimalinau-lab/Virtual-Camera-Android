package com.example.ccamera

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Аппаратно-ускоренное шифрование потока AES-256-GCM (ARMv8 Crypto Extensions).
 * Совместимо с Windows CNG StreamCrypto (src/stream_crypto.hpp).
 * Формат зашифрованного payload: [12-byte Nonce] [Ciphertext] [16-byte GCM Tag].
 */
class StreamCrypto(authToken: String) {
    companion object {
        const val MC_FLAG_ENCRYPTED: Int = 0x04
        const val NONCE_SIZE: Int = 12
        const val TAG_SIZE: Int = 16
        const val OVERHEAD: Int = NONCE_SIZE + TAG_SIZE

        fun deriveKeyBytes(authToken: String): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            return md.digest("vcam-aes256gcm-v1:$authToken".toByteArray(Charsets.UTF_8))
        }
    }

    private val secretKey = SecretKeySpec(deriveKeyBytes(authToken), "AES")
    private val salt = ByteArray(4).apply { SecureRandom().nextBytes(this) }
    private val counter = AtomicLong(1L)

    fun encrypt(plaintext: ByteArray, length: Int, aad: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE_SIZE)
        System.arraycopy(salt, 0, nonce, 0, 4)
        val seq = counter.getAndIncrement()
        nonce[4] = ((seq ushr 56) and 0xFF).toByte()
        nonce[5] = ((seq ushr 48) and 0xFF).toByte()
        nonce[6] = ((seq ushr 40) and 0xFF).toByte()
        nonce[7] = ((seq ushr 32) and 0xFF).toByte()
        nonce[8] = ((seq ushr 24) and 0xFF).toByte()
        nonce[9] = ((seq ushr 16) and 0xFF).toByte()
        nonce[10] = ((seq ushr 8) and 0xFF).toByte()
        nonce[11] = (seq and 0xFF).toByte()

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(TAG_SIZE * 8, nonce))
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        val cipherAndTag = cipher.doFinal(plaintext, 0, length)
        val out = ByteArray(NONCE_SIZE + cipherAndTag.size)
        System.arraycopy(nonce, 0, out, 0, NONCE_SIZE)
        System.arraycopy(cipherAndTag, 0, out, NONCE_SIZE, cipherAndTag.size)
        return out
    }

    fun decrypt(encrypted: ByteArray, length: Int, aad: ByteArray): ByteArray {
        require(length >= OVERHEAD) { "Encrypted payload too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(TAG_SIZE * 8, encrypted, 0, NONCE_SIZE))
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(encrypted, NONCE_SIZE, length - NONCE_SIZE)
    }
}
