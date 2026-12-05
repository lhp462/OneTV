package com.onetv

import androidx.media3.common.MimeTypes
import com.onetv.core.network.NetworkSecurityUtils
import com.onetv.core.player.SubtitleCharsetHelper
import com.onetv.core.player.dv.DoviBitstreamParser
import com.onetv.core.player.dv.DoviColorMatrices
import com.onetv.core.player.dv.DoviRpuSessionParser
import com.onetv.core.portal.PairingWindow
import com.onetv.core.update.AppUpdateParser
import com.onetv.data.remote.WebDavAndSmbClient
import com.onetv.data.repo.MediaRepository
import com.onetv.data.store.CredentialStore
import com.onetv.data.store.CredentialVaultPayload
import com.onetv.data.store.ServerSecretRecord
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaItemType
import com.onetv.model.ServerType
import com.onetv.ui.common.calculateOverscanPadding
import com.onetv.ui.common.formatEpisodeCode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.roundToInt

class OptimizationRegressionTest {

    @Test
    fun `IPTPQc2 inverse matrix matches official Dolby Vision Profile 5 reference coefficients`() {
        // Official Dolby Vision Profile 5 ycc_to_rgb_coef (scaled by 8192, dolby_vision profile5.rs):
        // [8192, 799, 1681, 8192, -933, 1091, 8192, 267, -5545]
        val expectedScaled = intArrayOf(
            8192, 799, 1681,
            8192, -933, 1091,
            8192, 267, -5545
        )
        val actual = DoviColorMatrices.IPTPQC2_TO_LMS
        for (i in 0 until 9) {
            val scaled = (actual[i] * 8192f).roundToInt()
            assertTrue(
                "Matrix coeff[$i] mismatch: expected ~${expectedScaled[i]}, got $scaled",
                abs(scaled - expectedScaled[i]) <= 3
            )
        }
        // Verify exact inverse identity: LMS_TO_IPTPQC2 * IPTPQC2_TO_LMS == I
        val eye = DoviColorMatrices.multiply3x3(DoviColorMatrices.LMS_TO_IPTPQC2, DoviColorMatrices.IPTPQC2_TO_LMS)
        for (r in 0..2) {
            for (c in 0..2) {
                val target = if (r == c) 1f else 0f
                assertTrue("Inverse product [$r,$c] = ${eye[r * 3 + c]}", abs(eye[r * 3 + c] - target) < 1e-4f)
            }
        }
    }

    @Test
    fun `Mobius tonemapper is C0 continuous at linear transition knee j`() {
        fun mobius(x: Float, maxPeak: Float): Float {
            val j = 0.3f
            val a = -j * j * (maxPeak - 1f) / (j * j - 2f * j + maxPeak)
            val b = (j * j - 2f * j * maxPeak + maxPeak) / maxOf(maxPeak - 1f, 1e-5f)
            return if (x <= j) x else (b * b + 2f * b * j + j * j) / (b - a) * ((x + a) / (x + b))
        }
        for (peak in floatArrayOf(2f, 5f, 10f, 50f)) {
            val left = mobius(0.3f, peak)
            val right = mobius(0.30001f, peak)
            assertTrue("Discontinuity at j for peak=$peak: left=$left right=$right", abs(left - right) < 1e-3f)
            assertTrue("Should approach 1.0 near peak=$peak, got ${mobius(peak, peak)}", abs(mobius(peak, peak) - 1f) < 1e-3f)
        }
    }

    @Test
    fun `Annex-B filter handles H265 leading_zero_8bits and all-stripped EL packets`() {
        // Legal H.265 leading_zero_8bits: 00 00 00 00 01 before NAL header
        val leadingZeroBl = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0xAA.toByte(), 0xBB.toByte())
        val rpu = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x7C, 0x01, 0x19, 0x08, 0x42)
        val combined = leadingZeroBl + rpu
        val res = DoviBitstreamParser.filterSampleAndExtractRpu(
            sample = combined,
            sampleLength = combined.size,
            nalLengthSize = 4,
            stripRpuNal = true,
            stripElNal = true
        )
        assertNotNull(res.rpuPayload)
        assertArrayEquals(byteArrayOf(0x19, 0x08, 0x42), res.rpuPayload)
        // Leading zero padding byte is normalized to canonical 4-byte Annex-B start code
        val expectedCanonicalBl = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0xAA.toByte(), 0xBB.toByte())
        assertEquals(expectedCanonicalBl.size, res.filteredLength)
        assertArrayEquals(expectedCanonicalBl, res.filteredBytes.copyOf(res.filteredLength))

        // All-stripped EL+RPU packet MUST return outLen = 0 (not fall back to leaking raw EL bytes!)
        val elOnly = byteArrayOf(0x00, 0x00, 0x00, 0x04, 0x7E, 0x01, 0x11, 0x22)
        val rpuOnly = byteArrayOf(0x00, 0x00, 0x00, 0x05, 0x7C, 0x01, 0x19, 0x08, 0x55)
        val elAndRpu = elOnly + rpuOnly
        val scratch = ByteArray(64)
        val packed = DoviBitstreamParser.filterSampleInPlace(
            sampleBuffer = elAndRpu,
            sampleLength = elAndRpu.size,
            nalLengthSize = 4,
            stripRpuNal = true,
            stripElNal = true,
            convertP7ToP81 = false,
            rpuScratchOut = scratch
        )
        val outLen = (packed and 0xFFFF_FFFFL).toInt()
        val rpuLen = (packed ushr 32).toInt()
        assertEquals("All-stripped EL+RPU sample must produce 0 bytes", 0, outLen)
        assertEquals(3, rpuLen)
    }

    @Test
    fun `Kotlin RPU parser supports ETSI linear_interp_flag and compressed DM without crashing`() {
        class Bits {
            private val b = ArrayList<Int>()
            fun bit(v: Int) { b += (v and 1) }
            fun bits(v: Long, n: Int) { for (i in n - 1 downTo 0) bit(((v ushr i) and 1L).toInt()) }
            fun ue(v: Int) {
                val c = v + 1
                val len = 32 - Integer.numberOfLeadingZeros(c)
                repeat(len - 1) { bit(0) }
                bits(c.toLong(), len)
            }
            fun se(v: Int) = ue(if (v <= 0) -2 * v else 2 * v - 1)
            fun toPayload(): ByteArray {
                while (b.size % 8 != 0) bit(0)
                val out = ByteArray(1 + b.size / 8)
                out[0] = 0x19
                for (i in b.indices) {
                    if (b[i] == 1) out[1 + i / 8] = (out[1 + i / 8].toInt() or (1 shl (7 - i % 8))).toByte()
                }
                return out
            }
        }

        val bp = Bits()
        val denom = 14
        bp.bits(2, 6); bp.bits(18, 11); bp.bits(1, 4); bp.bits(0, 4)
        bp.bit(1); bp.bit(0); bp.bits(0, 2); bp.ue(denom); bp.bits(1, 2); bp.bit(1)
        bp.ue(2); bp.ue(2); bp.ue(4); bp.bit(0)
        bp.bits(1, 3) // reserved_zero_3bits = 1 -> compressed DM!
        bp.bit(0); bp.bit(1)
        bp.bit(1); bp.bit(0) // dm present, use_prev=0
        bp.ue(0); bp.ue(2); bp.ue(0)

        // 2 pivots [0, 1023] for each component
        repeat(3) {
            bp.ue(0); bp.bits(0, 10); bp.bits(1023, 10)
        }
        bp.ue(0); bp.ue(0)

        // Component 0: linear_interp_flag = 1 with endpoints y0=0.25, y1=0.75 (stored as sp0_int=0, sp0_frac=4096, sp1_int=0, sp1_frac=12288)
        bp.ue(0) // poly
        bp.ue(0) // order 1
        bp.bit(1) // linear_interp_flag = 1
        bp.se(0); bp.bits(1L shl (denom - 2), denom) // 0.25
        bp.se(0); bp.bits(3L shl (denom - 2), denom) // 0.75

        // Components 1 & 2: identity
        repeat(2) {
            bp.ue(0); bp.ue(0); bp.bit(0)
            bp.se(0); bp.bits(0, denom)
            bp.se(1); bp.bits(0, denom)
        }

        // Compressed DM payload: omits matrices & static fields, goes straight to ext blocks
        bp.ue(0); bp.ue(0); bp.ue(1)
        bp.ue(0) // 0 ext blocks

        val parser = DoviRpuSessionParser()
        try {
            val parsed = parser.parseRpuPayload(bp.toPayload(), 1000L)
            assertEquals(1L, parser.parsedFrameCount)
            val lutStart = parsed.lutRgbInterleaved[0]
            val lutMid = parsed.lutRgbInterleaved[512 * 3]
            val lutEnd = parsed.lutRgbInterleaved[1023 * 3]
            assertTrue("Expected start ~0.25, got $lutStart", abs(lutStart - 0.25f) < 0.01f)
            assertTrue("Expected mid ~0.50, got $lutMid", abs(lutMid - 0.50f) < 0.01f)
            assertTrue("Expected end ~0.75, got $lutEnd", abs(lutEnd - 0.75f) < 0.01f)
        } finally {
            parser.close()
        }
    }

    @Test
    fun `SubtitleCharsetHelper supports PGS VobSub TX3G MIME types and UTF-32 Big5 tolerant UTF-8`() {
        assertEquals(MimeTypes.APPLICATION_PGS, SubtitleCharsetHelper.inferSubtitleMimeType("pgssub"))
        assertEquals(MimeTypes.APPLICATION_PGS, SubtitleCharsetHelper.inferSubtitleMimeType("sup"))
        assertEquals(MimeTypes.APPLICATION_VOBSUB, SubtitleCharsetHelper.inferSubtitleMimeType("vobsub"))
        assertEquals(MimeTypes.APPLICATION_TX3G, SubtitleCharsetHelper.inferSubtitleMimeType("mov_text"))

        // UTF-32 LE BOM must NOT be misread as UTF-16 LE!
        val text = "OneTV 字幕"
        val utf32LeBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00) +
            text.toByteArray(Charset.forName("UTF-32LE"))
        assertEquals(text, SubtitleCharsetHelper.decodeSmartCharset(utf32LeBytes))

        // Big5 Traditional Chinese subtitle
        val trad = "這是繁體中文電影字幕測試，畫質清晰流暢！"
        val big5Bytes = trad.toByteArray(Charset.forName("Big5"))
        assertEquals(trad, SubtitleCharsetHelper.decodeSmartCharset(big5Bytes))
    }

    @Test
    fun `isPrivateLanHost handles IPv6 ULA link-local and rejects malformed or public IPv6`() {
        assertTrue(OneTvApp.isPrivateLanHost("::1"))
        assertTrue(OneTvApp.isPrivateLanHost("[fc00::1]"))
        assertTrue(OneTvApp.isPrivateLanHost("[fd12:3456:789a::1]"))
        assertTrue(OneTvApp.isPrivateLanHost("[fe80::abcd:1234]"))
        assertTrue(OneTvApp.isPrivateLanHost("[febf::1]"))

        assertFalse(OneTvApp.isPrivateLanHost("[2001:4860:4860::8888]"))
        assertFalse(OneTvApp.isPrivateLanHost("[fe7f::1]"))
        assertFalse(OneTvApp.isPrivateLanHost("[fec0::1]"))
        assertFalse(OneTvApp.isPrivateLanHost("[fdzz::1]"))
    }

    @Test
    fun `NetworkSecurityUtils sanitizes secrets checks sameOrigin and blocks dangerous URLs`() {
        val leak = "GET http://nas:8096/Items/1/Images/Primary?api_key=SECRET123&Token=\"TOK999\" Authorization: Basic dXNlcjpwYXNz X-Emby-Token: ABC {\"Pw\":\"mySecret\"}"
        val clean = NetworkSecurityUtils.sanitizeSensitiveText(leak)
        assertFalse(clean.contains("SECRET123"))
        assertFalse(clean.contains("TOK999"))
        assertFalse(clean.contains("dXNlcjpwYXNz"))
        assertFalse(clean.contains("ABC"))
        assertFalse(clean.contains("mySecret"))

        assertTrue(NetworkSecurityUtils.sameOrigin("https://emby.example.com:443/Videos/1/stream.mkv", "https://emby.example.com"))
        assertFalse(NetworkSecurityUtils.sameOrigin("https://cdn.other.com/movie.mkv", "https://emby.example.com"))
        assertFalse(NetworkSecurityUtils.sameOrigin("http://emby.example.com/movie.mkv", "https://emby.example.com"))

        assertTrue(NetworkSecurityUtils.isAllowedHttpUrl("https://emby.example.com:8920", allowLoopback = false))
        assertTrue(NetworkSecurityUtils.isAllowedHttpUrl("http://192.168.1.50:8096", allowLoopback = false))
        assertFalse(NetworkSecurityUtils.isAllowedHttpUrl("file:///etc/passwd", allowLoopback = true))
        assertFalse(NetworkSecurityUtils.isAllowedHttpUrl("javascript:alert(1)", allowLoopback = true))
        assertFalse(NetworkSecurityUtils.isAllowedHttpUrl("http://127.0.0.1:18888/smb/1", allowLoopback = false))
        assertFalse(NetworkSecurityUtils.isAllowedHttpUrl("http://169.254.169.254/latest/meta-data", allowLoopback = false))
    }

    @Test
    fun `AppUpdateParser enforces trusted GitHub HTTPS release download hosts`() {
        assertTrue(AppUpdateParser.isTrustedDownloadUrl("https://github.com/lhp462/OneTV/releases/download/v2.4.1/OneTV-v2.4.1-release.apk"))
        assertTrue(AppUpdateParser.isTrustedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/123"))
        assertTrue(AppUpdateParser.isTrustedDownloadUrl("https://release-assets.githubusercontent.com/abc"))
        assertFalse(AppUpdateParser.isTrustedDownloadUrl("http://github.com/lhp462/OneTV/releases/download/v2.4.1/a.apk"))
        assertFalse(AppUpdateParser.isTrustedDownloadUrl("https://github.com/attacker/OneTV/releases/download/v9.9.9/evil.apk"))
        assertFalse(AppUpdateParser.isTrustedDownloadUrl("https://evil.example.com/OneTV-v2.4.1-release.apk"))
    }

    @Test
    fun `PairingWindow auto-revokes after max failed guesses`() {
        val window = PairingWindow()
        repeat(PairingWindow.MAX_FAILED_ATTEMPTS - 1) {
            assertFalse(window.accepts("bad-guess-$it"))
        }
        // Still valid before hitting threshold
        assertTrue(window.accepts(window.token))
        // One more bad guess reaches MAX_FAILED_ATTEMPTS -> permanently revoked!
        assertFalse(window.accepts("final-bad-guess"))
        assertFalse(window.accepts(window.token))
    }

    @Test
    fun `SMB path sanitizer blocks traversal root escape and non-media extensions`() {
        val client = WebDavAndSmbClient()
        try {
            assertEquals("Movies\\Dune.mkv", client.sanitizeSmbRelativePath("Movies/Dune.mkv", "/Movies"))
            assertEquals("Movies\\Dune.srt", client.sanitizeSmbRelativePath("Movies\\Dune.srt", "Movies"))
            assertNull(client.sanitizeSmbRelativePath("../secret.mkv", "/Movies"))
            assertNull(client.sanitizeSmbRelativePath("Movies/../../Windows/win.mkv", "/Movies"))
            assertNull(client.sanitizeSmbRelativePath("OtherDir/Dune.mkv", "/Movies"))
            assertNull(client.sanitizeSmbRelativePath("Movies/passwords.txt", "/Movies"))
            assertNull(client.sanitizeSmbRelativePath("Movies/Dune.mkv\u0000.txt", "/Movies"))
            assertTrue(client.smbProxyAuthHeaders().isNotEmpty())
        } finally {
            client.close()
        }
    }

    @Test
    fun `CredentialStore round-trips secrets cleanly in temp directory`() {
        val dir = Files.createTempDirectory("onetv_cred_test").toFile()
        try {
            val store1 = CredentialStore(dir)
            val payload = CredentialVaultPayload(
                servers = mapOf("srv1" to ServerSecretRecord(password = "p@ss", accessToken = "tok-xyz")),
                tmdbApiKey = "tmdb-123"
            )
            store1.saveVault(payload)
            assertTrue(File(dir, "credentials.vault").exists())

            val store2 = CredentialStore(dir)
            val loaded = store2.loadVault()
            assertEquals("p@ss", loaded.servers["srv1"]?.password)
            assertEquals("tok-xyz", loaded.servers["srv1"]?.accessToken)
            assertEquals("tmdb-123", loaded.tmdbApiKey)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `O(N) deduplicateWatchHistoryBySeries handles transitive seriesId and seriesName merges`() {
        val epByIdOnly = MediaItemModel(
            id = "ep1", serverId = "s1", serverType = ServerType.EMBY, title = "Ep 1", type = MediaItemType.EPISODE,
            seriesId = "ser1", seriesName = null, parentIndexNumber = 1, indexNumber = 1,
            lastPlayedEpochMs = 1_000L
        )
        val epByNameOnly = MediaItemModel(
            id = "ep2", serverId = "s1", serverType = ServerType.EMBY, title = "Ep 2", type = MediaItemType.EPISODE,
            seriesId = null, seriesName = "Severance", parentIndexNumber = 1, indexNumber = 2,
            lastPlayedEpochMs = 2_000L
        )
        val epBridge = MediaItemModel(
            id = "ep3", serverId = "s1", serverType = ServerType.EMBY, title = "Ep 3", type = MediaItemType.EPISODE,
            seriesId = "ser1", seriesName = "Severance", parentIndexNumber = 1, indexNumber = 3,
            lastPlayedEpochMs = 5_000L
        )
        val deduped = MediaRepository.deduplicateWatchHistoryBySeries(listOf(epByIdOnly, epByNameOnly, epBridge))
        assertEquals(1, deduped.size)
        assertEquals("ep3", deduped.first().id)
    }

    @Test
    fun `UiFormatters compute proportional overscan and consistent episode codes`() {
        val (h1080, v1080) = calculateOverscanPadding(4, 960, 540)
        assertEquals(19.2f, h1080.value, 0.01f)
        assertEquals(10.8f, v1080.value, 0.01f)
        val (hZero, vZero) = calculateOverscanPadding(0, 960, 540)
        assertEquals(0f, hZero.value, 0.01f)
        assertEquals(0f, vZero.value, 0.01f)

        val ep = MediaItemModel(
            id = "e", serverId = "s", serverType = ServerType.EMBY, title = "Pilot",
            type = MediaItemType.EPISODE, parentIndexNumber = 2, indexNumber = 5
        )
        assertEquals("S2E5", formatEpisodeCode(ep))
        assertEquals("S2E05", formatEpisodeCode(ep, zeroPadEpisode = true))
        assertEquals("第5集", formatEpisodeCode(ep, includeSeason = false))
    }
}
