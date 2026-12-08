package com.example.ccamera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StreamAuthAndUpdateTest {

    @Test
    fun parseSha256Sums_matchesAssetAndIgnoresPrefix() {
        val expected = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val sums = """
            deadbeef00000000000000000000000000000000000000000000000000000000  other.apk
            ${expected.uppercase()}  installer_output/VirtualCam-v3.1.0.apk
        """.trimIndent()

        assertEquals(expected, UpdateManager.parseSha256Sums(sums, "VirtualCam-v3.1.0.apk"))
        assertEquals("", UpdateManager.parseSha256Sums(sums, "missing.apk"))
    }

    @Test
    fun computeSha256_computesKnownDigest() {
        val tmp = File.createTempFile("vcam_sha_test", ".bin")
        try {
            tmp.writeBytes("abc".toByteArray(Charsets.UTF_8))
            assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                UpdateManager.computeSha256(tmp)
            )
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun isNewerVersion_handlesSemverProperly() {
        assertTrue(UpdateManager.isNewerVersion("3.2.0", "3.1.0"))
        assertTrue(UpdateManager.isNewerVersion("3.1.1", "3.1.0"))
        assertFalse(UpdateManager.isNewerVersion("3.1.0", "3.1.0"))
        assertFalse(UpdateManager.isNewerVersion("3.0.9", "3.1.0"))
    }

    @Test
    fun pairingManager_ephemeralTokenLifecycle() {
        PairingManager.ephemeralTokens.clear()
        PairingManager.addEphemeralToken("ephem-xyz", durationMs = 60_000L)
        assertTrue(PairingManager.isEphemeralTokenValid("ephem-xyz"))
        assertFalse(PairingManager.isEphemeralTokenValid(""))
        assertFalse(PairingManager.isEphemeralTokenValid("wrong"))
        PairingManager.ephemeralTokens["expired"] = System.currentTimeMillis() - 1000L
        assertFalse(PairingManager.isEphemeralTokenValid("expired"))
        PairingManager.ephemeralTokens.clear()
    }

    @Test
    fun streamCrypto_aes256GcmRoundTripAndTamperDetection() {
        val crypto = StreamCrypto("test-pairing-token-1234567890")
        val aad = "MC\u0002\u00070123456789ab".toByteArray(Charsets.UTF_8)
        val plain = "Hello VirtualCam AES-256-GCM!".toByteArray(Charsets.UTF_8)

        val enc = crypto.encrypt(plain, plain.size, aad)
        assertEquals(plain.size + StreamCrypto.OVERHEAD, enc.size)

        val dec = crypto.decrypt(enc, enc.size, aad)
        assertEquals(String(plain, Charsets.UTF_8), String(dec, Charsets.UTF_8))

        // Tamper 1 byte -> must throw AEADBadTagException
        val tampered = enc.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0xFF).toByte()
        var threw = false
        try {
            crypto.decrypt(tampered, tampered.size, aad)
        } catch (_: Exception) {
            threw = true
        }
        assertTrue(threw)
    }
}
