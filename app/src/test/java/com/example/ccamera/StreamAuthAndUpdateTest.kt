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
    }
}
