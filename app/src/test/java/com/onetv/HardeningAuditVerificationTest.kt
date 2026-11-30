package com.onetv

import com.onetv.core.player.dv.DoviBitstreamParser
import com.onetv.data.remote.WebDavAndSmbClient
import com.onetv.model.MediaServerConfig
import com.onetv.model.ServerType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
