package com.onetv

import com.onetv.core.network.NetworkSecurityUtils
import com.onetv.core.player.dv.DoviBitstreamParser
import com.onetv.data.remote.WebDavAndSmbClient
import com.onetv.data.store.CredentialStore
import com.onetv.data.store.CredentialVaultPayload
import com.onetv.data.store.ServerSecretRecord
import com.onetv.model.MediaServerConfig
import com.onetv.model.ServerType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class HardeningAuditVerificationTest {

    @Test
    fun `multi-NAL HVCC frame with 256-511 byte first NAL is not misclassified as Annex-B`() {
        // First NAL length = 300 (0x0000012C -> begins with bytes 00 00 01!), followed by RPU NAL
        val firstNalLen = 300
        val blNal = ByteArray(4 + firstNalLen)
        blNal[0] = 0x00
        blNal[1] = 0x00
        blNal[2] = 0x01
        blNal[3] = 0x2C
        blNal[4] = (19 shl 1).toByte() // IDR_W_RADL, forbidden_zero_bit = 0
        blNal[5] = 0x01
        for (i in 6 until blNal.size) blNal[i] = 0x5A

        val rpuNal = byteArrayOf(0x00, 0x00, 0x00, 0x06, (62 shl 1).toByte(), 0x01, 0x19, 0x0A, 0x0B, 0x0C)
        val combined = blNal + rpuNal

        val result = DoviBitstreamParser.filterSampleAndExtractRpu(
            sample = combined,
            sampleLength = combined.size,
            nalLengthSize = 4,
            stripRpuNal = true,
            stripElNal = true
        )

        assertEquals(blNal.size, result.filteredLength)
        assertArrayEquals(blNal, result.filteredBytes.copyOf(result.filteredLength))
        assertNotNull(result.rpuPayload)
        assertArrayEquals(byteArrayOf(0x19, 0x0A, 0x0B, 0x0C), result.rpuPayload)
    }

    @Test
    fun `corrupted huge HVCC nal size never overflows or crashes`() {
        // 0x7FFFFFFC + 4 would wrap signed 32-bit int addition if not checked via subtraction
        val corrupted = byteArrayOf(0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFC.toByte(), 0x26, 0x01, 0x11, 0x22)
        val result = DoviBitstreamParser.filterSampleAndExtractRpu(
            sample = corrupted,
            sampleLength = corrupted.size,
            nalLengthSize = 4,
            stripRpuNal = true,
            stripElNal = true
        )
        assertEquals(corrupted.size, result.filteredLength)
        assertEquals(0, result.rpuLength)
    }

    @Test
    fun `isPrivateLanHost accurately classifies LAN vs public hosts without DNS`() {
        assertTrue(OneTvApp.isPrivateLanHost("localhost"))
        assertTrue(OneTvApp.isPrivateLanHost("127.0.0.1"))
        assertTrue(OneTvApp.isPrivateLanHost("192.168.6.108"))
        assertTrue(OneTvApp.isPrivateLanHost("10.0.0.5"))
        assertTrue(OneTvApp.isPrivateLanHost("172.16.0.1"))
        assertTrue(OneTvApp.isPrivateLanHost("172.31.255.254"))
        assertTrue(OneTvApp.isPrivateLanHost("100.64.0.10")) // Tailscale / CGNAT
        assertTrue(OneTvApp.isPrivateLanHost("169.254.1.2"))
        assertTrue(OneTvApp.isPrivateLanHost("emby.local"))
        assertTrue(OneTvApp.isPrivateLanHost("nas.lan"))
        assertTrue(OneTvApp.isPrivateLanHost("homeserver"))
        assertTrue(OneTvApp.isPrivateLanHost("[fd00::1]"))
        assertTrue(OneTvApp.isPrivateLanHost("[fe80::1]"))

        assertFalse(OneTvApp.isPrivateLanHost(""))
        assertFalse(OneTvApp.isPrivateLanHost("172.15.0.1"))
        assertFalse(OneTvApp.isPrivateLanHost("172.32.0.1"))
        assertFalse(OneTvApp.isPrivateLanHost("100.128.0.1"))
        assertFalse(OneTvApp.isPrivateLanHost("8.8.8.8"))
        assertFalse(OneTvApp.isPrivateLanHost("api.github.com"))
        assertFalse(OneTvApp.isPrivateLanHost("media.example.com"))
        assertFalse(OneTvApp.isPrivateLanHost("999.168.1.1"))
    }

    @Test
    fun `SMB logical and legacy proxy URLs resolve dynamically across proxy restarts`() {
        val client = WebDavAndSmbClient()
        try {
            val servers = listOf(
                MediaServerConfig(
                    id = "smb_nas_1",
                    name = "客厅 NAS",
                    type = ServerType.SMB,
                    baseUrl = "smb://192.168.1.10",
                    shareName = "Media"
                )
            )

            // Non-SMB URLs pass through untouched without starting SMB proxy
            val embyUrl = "https://emby.example.com/Videos/123/stream.mkv"
            assertEquals(embyUrl, client.resolveSmbPlaybackUrl(embyUrl, servers))

            // Logical URI resolves to live loopback proxy port
            val resolvedLogical = client.resolveSmbPlaybackUrl(
                "onetv-smb://smb_nas_1?path=4K%2FDune.mkv",
                servers
            )
            assertTrue(
                "Expected live loopback proxy URL, got $resolvedLogical",
                resolvedLogical.matches(Regex("""^http://127\.0\.0\.1:\d+/smb/smb_nas_1\?path=4K%2FDune\.mkv$"""))
            )

            // Legacy cached URL with stale port (e.g. 19999) rewrites cleanly to the active port
            val resolvedLegacy = client.resolveSmbPlaybackUrl(
                "http://127.0.0.1:19999/smb/smb_nas_1?path=4K%2FDune.mkv",
                servers
            )
            assertEquals(resolvedLogical, resolvedLegacy)
        } finally {
            client.close()
        }
    }

    @Test
    fun `stripApiKeyParam preserves query structure for first middle and trailing api_key`() {
        assertEquals(
            "https://emby.example.com/Videos/1/stream.mkv?Static=true&mediaSourceId=abc",
            NetworkSecurityUtils.stripApiKeyParam(
                "https://emby.example.com/Videos/1/stream.mkv?Static=true&api_key=SECRET123&mediaSourceId=abc"
            )
        )
        assertEquals(
            "https://emby.example.com/Videos/1/stream.mkv?mediaSourceId=abc",
            NetworkSecurityUtils.stripApiKeyParam(
                "https://emby.example.com/Videos/1/stream.mkv?api_key=SECRET123&mediaSourceId=abc"
            )
        )
        assertEquals(
            "https://emby.example.com/Items/1/Images/Primary?maxWidth=600",
            NetworkSecurityUtils.stripApiKeyParam(
                "https://emby.example.com/Items/1/Images/Primary?maxWidth=600&API_KEY=SECRET123"
            )
        )
        assertEquals(
            "https://emby.example.com/Items/1/Images/Primary",
            NetworkSecurityUtils.stripApiKeyParam(
                "https://emby.example.com/Items/1/Images/Primary?api_key=SECRET123"
            )
        )
    }

    @Test
    fun `sameOrigin and isAllowedHttpUrl handle brackets spaces underscores and canonical loopback`() {
        assertTrue(
            NetworkSecurityUtils.sameOrigin(
                "http://192.168.1.10:5244/dav/[4K] Dune (2024).mkv",
                "http://192.168.1.10:5244/dav"
            )
        )
        assertTrue(
            NetworkSecurityUtils.sameOrigin(
                "http://my_nas:8096/Videos/1/stream.mkv",
                "http://my_nas:8096"
            )
        )
        assertFalse(
            NetworkSecurityUtils.sameOrigin(
                "https://cdn.other.com/video.mkv",
                "https://emby.example.com:8920"
            )
        )
        assertTrue(NetworkSecurityUtils.isAllowedHttpUrl("http://192.168.1.10:5244/dav/[4K] Movie.mkv", allowLoopback = false))
        assertFalse(NetworkSecurityUtils.isAllowedHttpUrl("http://127.1/secret", allowLoopback = false))
        assertFalse(NetworkSecurityUtils.isAllowedHttpUrl("http://[::ffff:127.0.0.1]/secret", allowLoopback = false))
        assertFalse(NetworkSecurityUtils.isAllowedHttpUrl("http://[0:0:0:0:0:0:0:1]/secret", allowLoopback = false))
    }

    @Test
    fun `decodeUrlPathSegment preserves CJK characters alongside percent-encoded spaces and plus`() {
        val client = WebDavAndSmbClient()
        try {
            assertEquals(
                "流浪地球 2019 HDR10+.mkv",
                client.decodeUrlPathSegment("流浪地球%202019%20HDR10+.mkv")
            )
            assertEquals(
                "沙丘2 [4K].mkv",
                client.decodeUrlPathSegment("%E6%B2%99%E4%B8%982%20%5B4K%5D.mkv")
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun `CredentialStore refuses to overwrite unreadable encrypted vault on non-explicit save`() {
        val tempDir = Files.createTempDirectory("onetv_cred_test").toFile()
        try {
            // Simulate an encrypted vault whose AndroidKeyStore key is transiently unavailable on JVM/TV
            val vaultFile = File(tempDir, "credentials.vault")
            val fakeEncrypted = byteArrayOf('O'.code.toByte(), 'T'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte()) +
                ByteArray(32) { 0x42 }
            vaultFile.writeBytes(fakeEncrypted)

            val store = CredentialStore(tempDir)
            val loaded = store.loadVault()
            assertTrue(loaded.servers.isEmpty())
            assertTrue("Expected lastLoadFailed=true for unreadable encrypted vault", store.lastLoadFailed)

            // Unrelated settings save (forceOverwriteCorrupt=false) MUST NOT wipe credentials.vault
            assertFalse(store.saveVault(CredentialVaultPayload(), forceOverwriteCorrupt = false))
            assertArrayEquals(fakeEncrypted, vaultFile.readBytes())

            // Explicit user credential save backs up unreadable vault and writes cleanly
            val saved = store.saveVault(
                CredentialVaultPayload(servers = mapOf("s1" to ServerSecretRecord(accessToken = "tok_new"))),
                forceOverwriteCorrupt = true
            )
            assertTrue(saved)
            assertTrue(File(tempDir, "credentials.vault.bak").exists())
            assertFalse(store.lastLoadFailed)
            assertEquals("tok_new", store.loadVault().servers["s1"]?.accessToken)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
