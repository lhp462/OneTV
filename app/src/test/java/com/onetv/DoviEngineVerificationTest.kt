package com.onetv

import com.onetv.core.player.SubtitleCharsetHelper
import com.onetv.core.player.dv.DeviceCapabilitiesDetector
import com.onetv.core.player.dv.DoviBitstreamParser
import com.onetv.core.player.dv.DoviColorMatrices
import com.onetv.core.player.dv.DoviRpuSessionParser
import com.onetv.core.player.dv.DvPipelineStrategy
import com.onetv.core.player.dv.HardwareCapabilities
import com.onetv.data.remote.SmartFilenameParser
import com.onetv.model.DynamicRangeType
import com.onetv.model.PlayerSettings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset
import kotlin.math.abs

class DoviEngineVerificationTest {

    @Test
    fun `parse dvcC Profile 7 and rewrite to Profile 8_1`() {
        // Construct a 24-byte DOVIDecoderConfigurationRecord for Profile 7, Level 6, RPU=1, EL=1, BL=1, Compat=6
        val rawRecord = ByteArray(24)
        rawRecord[0] = 1 // major
        rawRecord[1] = 0 // minor
        // profile = 7 (0000111), top bit of level (6 = 000110 -> 0): 0000111_0 = 0x0E
        rawRecord[2] = 0x0E.toByte()
        // low 5 bits of level (00110) << 3 | rpu(1)<<2 | el(1)<<1 | bl(1) = 00110_111 = 0x37
        rawRecord[3] = 0x37.toByte()
        // compat = 6 -> 0x60
        rawRecord[4] = 0x60.toByte()

        val parsed = DoviBitstreamParser.parseDoviConfigRecord(rawRecord)
        assertNotNull(parsed)
        assertEquals(7, parsed!!.dvProfile)
        assertEquals(6, parsed.dvLevel)
        assertTrue(parsed.rpuPresentFlag)
        assertTrue(parsed.elPresentFlag)
        assertTrue(parsed.blPresentFlag)
        assertEquals(6, parsed.blSignalCompatibilityId)

        val rewritten = DoviBitstreamParser.rewriteConfigRecordToProfile81(rawRecord)
        val p81 = DoviBitstreamParser.parseDoviConfigRecord(rewritten)
        assertNotNull(p81)
        assertEquals(8, p81!!.dvProfile)
        assertEquals(6, p81.dvLevel)
        assertEquals(false, p81.elPresentFlag)
        assertTrue(p81.blPresentFlag)
        assertEquals(1, p81.blSignalCompatibilityId)
    }

    @Test
    fun `extract NAL 62 RPU and strip EL and RPU from length-prefixed HEVC sample`() {
        // NAL 1: IDR_W_RADL (type 19 -> header byte0 = 19<<1 = 0x26, byte1 = 0x01), payload = [0xAA, 0xBB]
        val blNal = byteArrayOf(0x00, 0x00, 0x00, 0x04, 0x26, 0x01, 0xAA.toByte(), 0xBB.toByte())
        // NAL 2: EL (type 63 -> header byte0 = 63<<1 = 0x7E, byte1 = 0x01), payload = [0x11, 0x22]
        val elNal = byteArrayOf(0x00, 0x00, 0x00, 0x04, 0x7E, 0x01, 0x11, 0x22)
        // NAL 3: RPU (type 62 -> header byte0 = 62<<1 = 0x7C, byte1 = 0x01), payload = [0x19, 0x08, 0x99]
        val rpuNal = byteArrayOf(0x00, 0x00, 0x00, 0x05, 0x7C, 0x01, 0x19, 0x08, 0x99.toByte())

        val combined = blNal + elNal + rpuNal
        val result = DoviBitstreamParser.filterSampleAndExtractRpu(
            sample = combined,
            sampleLength = combined.size,
            nalLengthSize = 4,
            stripRpuNal = true,
            stripElNal = true
        )

        assertNotNull(result.rpuPayload)
        assertArrayEquals(byteArrayOf(0x19, 0x08, 0x99.toByte()), result.rpuPayload)
        assertEquals(blNal.size, result.filteredLength)
        assertArrayEquals(blNal, result.filteredBytes.copyOf(result.filteredLength))
    }

    @Test
    fun `IPTPQc2 Profile 5 forward and inverse color pipeline eliminates green-purple tint`() {
        // Test multiple reference colors in linear BT.2020 (normalized to 10000 nits = 1.0):
        // 1. 100 nits D65 White (0.01, 0.01, 0.01)
        // 2. Warm skin tone (0.018, 0.011, 0.008)
        // 3. Saturated Crimson Red (0.025, 0.002, 0.002)
        // 4. Deep Forest Green (0.002, 0.020, 0.003)
        val testColors = listOf(
            floatArrayOf(0.01f, 0.01f, 0.01f),
            floatArrayOf(0.018f, 0.011f, 0.008f),
            floatArrayOf(0.025f, 0.002f, 0.002f),
            floatArrayOf(0.002f, 0.020f, 0.003f)
        )

        for (srcBt2020 in testColors) {
            // Forward encode into Dolby Vision Profile 5 IPTPQc2 codewords [0..1]
            val lmsHpe = DoviColorMatrices.multiply3x3Vec(DoviColorMatrices.BT2020_TO_LMS_HPE, srcBt2020)
            val lmsC2 = DoviColorMatrices.multiply3x3Vec(DoviColorMatrices.CROSSTALK_C2, lmsHpe)
            val lmsPq = floatArrayOf(
                DoviColorMatrices.pqOetf(lmsC2[0]),
                DoviColorMatrices.pqOetf(lmsC2[1]),
                DoviColorMatrices.pqOetf(lmsC2[2])
            )
            val iptCentered = DoviColorMatrices.multiply3x3Vec(DoviColorMatrices.LMS_TO_IPTPQC2, lmsPq)
            val encodedIpt = floatArrayOf(
                iptCentered[0] + DoviColorMatrices.DEFAULT_IPT_OFFSET[0],
                iptCentered[1] + DoviColorMatrices.DEFAULT_IPT_OFFSET[1],
                iptCentered[2] + DoviColorMatrices.DEFAULT_IPT_OFFSET[2]
            )

            // Inverse decode using our shader's exact default Profile 5 matrices
            val meta = DoviColorMatrices.defaultProfile5Metadata()
            val centered = floatArrayOf(
                encodedIpt[0] - meta.nonlinearOffset[0],
                encodedIpt[1] - meta.nonlinearOffset[1],
                encodedIpt[2] - meta.nonlinearOffset[2]
            )
            val recLmsPq = DoviColorMatrices.multiply3x3Vec(meta.nonlinearMatrix, centered)
            val recLmsC2 = floatArrayOf(
                DoviColorMatrices.pqEotf(recLmsPq[0]),
                DoviColorMatrices.pqEotf(recLmsPq[1]),
                DoviColorMatrices.pqEotf(recLmsPq[2])
            )
            val recLmsHpe = DoviColorMatrices.multiply3x3Vec(meta.linearMatrix, recLmsC2)
            val recBt2020 = DoviColorMatrices.multiply3x3Vec(DoviColorMatrices.LMS_HPE_TO_BT2020, recLmsHpe)

            for (ch in 0..2) {
                assertTrue(
                    "Channel $ch mismatch: expected ${srcBt2020[ch]}, got ${recBt2020[ch]}",
                    abs(srcBt2020[ch] - recBt2020[ch]) < 1e-4f
                )
            }
        }
    }

    @Test
    fun `adaptive strategy routes Profile 5, 7, 8 accurately across TV box capabilities`() {
        val defaultSettings = PlayerSettings()

        // Case 1: Non-DV TV box connected to HDR10 TV playing Profile 5 -> HW HEVC + GPU Reshape to HDR10
        val nonDvBoxHdr10Tv = HardwareCapabilities(
            displaySupportsDolbyVision = false,
            displaySupportsHdr10 = true,
            codecSupportsHwDvP5 = false,
            codecSupportsHwHevcMain10 = true
        )
        assertEquals(
            DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_HDR10,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P5, 5, nonDvBoxHdr10Tv, defaultSettings)
        )

        // Case 2: Non-DV TV box connected to SDR TV playing Profile 5 -> HW HEVC + GPU Reshape to SDR
        val nonDvBoxSdrTv = HardwareCapabilities(
            displaySupportsDolbyVision = false,
            displaySupportsHdr10 = false,
            codecSupportsHwHevcMain10 = true
        )
        assertEquals(
            DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_SDR,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P5, 5, nonDvBoxSdrTv, defaultSettings)
        )

        // Case 3: DV P8 box (no P7) connected to DV TV playing Blu-ray Remux Profile 7 -> Real-time P7 to P8.1
        val dvP8Box = HardwareCapabilities(
            displaySupportsDolbyVision = true,
            displaySupportsHdr10 = true,
            codecSupportsHwDvP5 = true,
            codecSupportsHwDvP7 = false,
            codecSupportsHwDvP8 = true
        )
        assertEquals(
            DvPipelineStrategy.DV_P7_TO_P81_CONVERSION,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P7, 7, dvP8Box, defaultSettings)
        )

        // Case 4: Non-DV box + HDR10 TV playing Profile 8 -> Strip DV to Base Layer HDR10 Passthrough
        assertEquals(
            DvPipelineStrategy.BASE_LAYER_HDR10_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P8, 8, nonDvBoxHdr10Tv, defaultSettings)
        )

        // Case 5: HK1 RBOX S905X3 (Android 9 Amlogic OSD GL plane + AVE-10 amvideo) connected to HDR10 TV:
        // - Profile 5 must route to DV_P5_GPU_RESHAPE_TO_SDR (avoids grey raw PQ on Android 9 8-bit OSD plane)
        // - Profile 7 & 8 must route to BASE_LAYER_HDR10_PASSTHROUGH (lights up native HDR10 via /dev/amvideo!)
        val hk1RboxS905x3 = HardwareCapabilities(
            deviceModelTag = "HK1 RBOX X3 (SDK 28)",
            isAmlogicSoC = true,
            isS905x3OrUncertifiedAmlogic = true,
            glOsdSupportsTrueHdr10Output = false,
            displaySupportsDolbyVision = false,
            displaySupportsHdr10 = true,
            codecSupportsHwDvP5 = false,
            codecSupportsHwHevcMain10 = true
        )
        assertEquals(
            DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_SDR,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P5, 5, hk1RboxS905x3, defaultSettings)
        )
        assertEquals(
            DvPipelineStrategy.BASE_LAYER_HDR10_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P7, 7, hk1RboxS905x3, defaultSettings)
        )
        assertEquals(
            DvPipelineStrategy.BASE_LAYER_HDR10_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P8, 8, hk1RboxS905x3, defaultSettings)
        )
    }

    @Test
    fun `GB18030 and UTF-8 Chinese subtitles decode cleanly without Mojibake`() {
        val sampleSub = "1\n00:00:01,000 --> 00:00:04,000\n杜比视界自适应色彩还原成功！"
        val gbBytes = sampleSub.toByteArray(Charset.forName("GB18030"))
        val utf8Bytes = sampleSub.toByteArray(Charsets.UTF_8)

        assertEquals(sampleSub, SubtitleCharsetHelper.decodeSmartCharset(gbBytes))
        assertEquals(sampleSub, SubtitleCharsetHelper.decodeSmartCharset(utf8Bytes))
    }

    @Test
    fun `smart filename parser identifies 4K Dolby Vision Profile 5 and Atmos`() {
        val info = SmartFilenameParser.parse("Severance.S02E01.2025.2160p.ATVP.WEB-DL.DDP5.1.Atmos.DV.P5.HEVC.mkv")
        assertEquals("Severance", info.cleanTitle)
        assertEquals(2, info.season)
        assertEquals(1, info.episode)
        assertEquals(DynamicRangeType.DOLBY_VISION_P5, info.videoSpec.dynamicRange)
        assertEquals(5, info.videoSpec.dvProfile)
        assertEquals("4K", info.videoSpec.resolutionBadge)
        assertNull(SmartFilenameParser.parse("Plain.Movie.1080p.x264.mp4").videoSpec.dvProfile)
    }

    @Test
    fun `bit-level DoviRpuSessionParser decodes ETSI Profile 5 RPU curve, matrices, and Level 1 nits`() {
        class BitPacker {
            private val bits = ArrayList<Int>()
            fun writeBit(b: Int) { bits += (b and 1) }
            fun writeBits(v: Long, n: Int) {
                for (i in n - 1 downTo 0) writeBit(((v ushr i) and 1L).toInt())
            }
            fun writeSignedBits(v: Int, n: Int) {
                val mask = (1L shl n) - 1L
                writeBits(v.toLong() and mask, n)
            }
            fun writeUe(v: Int) {
                val codeNum = v + 1
                val bitLen = 32 - Integer.numberOfLeadingZeros(codeNum)
                val leadingZeros = bitLen - 1
                repeat(leadingZeros) { writeBit(0) }
                writeBits(codeNum.toLong(), bitLen)
            }
            fun writeSe(v: Int) {
                val codeNum = if (v <= 0) -2 * v else 2 * v - 1
                writeUe(codeNum)
            }
            fun alignToByte() {
                while (bits.size % 8 != 0) writeBit(0)
            }
            fun toRpuPayloadWithPrefix(): ByteArray {
                alignToByte()
                val out = ByteArray(1 + bits.size / 8)
                out[0] = 0x19 // rpu_nal_prefix
                for (i in bits.indices) {
                    if (bits[i] == 1) {
                        val byteIdx = 1 + (i / 8)
                        val bitInByte = 7 - (i % 8)
                        out[byteIdx] = (out[byteIdx].toInt() or (1 shl bitInByte)).toByte()
                    }
                }
                return out
            }
        }

        val bp = BitPacker()
        val denom = 14
        bp.writeBits(2, 6)    // rpu_type = 2
        bp.writeBits(18, 11)  // rpu_format = 18 ((18 & 0x700) == 0)
        bp.writeBits(1, 4)    // vdr_rpu_profile = 1 (Profile 5)
        bp.writeBits(0, 4)    // vdr_rpu_level = 0
        bp.writeBit(1)        // vdr_seq_info_present_flag = 1
        bp.writeBit(0)        // chroma_resampling_explicit_filter_flag = 0
        bp.writeBits(0, 2)    // coef_data_type = 0 (fixed-point)
        bp.writeUe(denom)     // coef_log2_denom = 14
        bp.writeBits(1, 2)    // vdr_rpu_normalized_idc = 1
        bp.writeBit(1)        // BL_video_full_range_flag = 1
        bp.writeUe(2)         // bl_bit_depth_minus8 = 2 -> 10-bit
        bp.writeUe(2)         // el_bit_depth_minus8 = 2
        bp.writeUe(4)         // vdr_bit_depth_minus8 = 4 -> 12-bit
        bp.writeBit(0)        // spatial_resampling_filter_flag
        bp.writeBits(0, 3)    // reserved_zero_3bits
        bp.writeBit(0)        // el_spatial_resampling_filter_flag
        bp.writeBit(1)        // disable_residual_flag = 1 (single-layer P5)

        bp.writeBit(1)        // vdr_dm_metadata_present_flag = 1
        bp.writeBit(0)        // use_prev_vdr_rpu_flag = 0

        bp.writeUe(0)         // vdr_rpu_id = 0
        bp.writeUe(2)         // mapping_color_space = 2 (IPT)
        bp.writeUe(0)         // mapping_chroma_format_idc = 0

        // 2 pivots [0, 1023] for each of the 3 components
        repeat(3) {
            bp.writeUe(0)        // num_pivots_minus_2 = 0 -> 2 pivots
            bp.writeBits(0, 10)
            bp.writeBits(1023, 10)
        }
        bp.writeUe(0)            // num_x_partitions_minus1 = 0
        bp.writeUe(0)            // num_y_partitions_minus1 = 0

        // Component 0 (I): quadratic curve y = x^2 (order 2 -> poly_order_minus1 = 1, c = [0, 0, 1])
        bp.writeUe(0)            // mapping_idc = 0 (polynomial)
        bp.writeUe(1)            // poly_order_minus1 = 1 -> order 2
        bp.writeSe(0); bp.writeBits(0, denom) // c0 = 0.0
        bp.writeSe(0); bp.writeBits(0, denom) // c1 = 0.0
        bp.writeSe(1); bp.writeBits(0, denom) // c2 = 1.0

        // Components 1 & 2 (P, T): identity y = x (order 1, linear_interp_flag = 0, c = [0, 1])
        repeat(2) {
            bp.writeUe(0)        // mapping_idc = 0
            bp.writeUe(0)        // poly_order_minus1 = 0 -> order 1
            bp.writeBit(0)       // linear_interp_flag = 0
            bp.writeSe(0); bp.writeBits(0, denom) // c0 = 0.0
            bp.writeSe(1); bp.writeBits(0, denom) // c1 = 1.0
        }

        // vdr_dm_data_payload
        bp.writeUe(0)            // affected_dm_metadata_id
        bp.writeUe(0)            // current_dm_metadata_id
        bp.writeUe(1)            // scene_refresh_flag

        // ycc_to_rgb_coef (scaled by 8192)
        for (f in DoviColorMatrices.IPTPQC2_TO_LMS) {
            bp.writeSignedBits((f * 8192f).toInt(), 16)
        }
        // ycc_to_rgb_offset [0.0, 0.5, 0.5] scaled by (1 << 28)
        bp.writeBits(0L, 32)
        bp.writeBits(1L shl 27, 32)
        bp.writeBits(1L shl 27, 32)

        // rgb_to_lms_coef (scaled by 16384)
        for (f in DoviColorMatrices.INVERSE_CROSSTALK_C2) {
            bp.writeSignedBits((f * 16384f).toInt(), 16)
        }

        bp.writeBits(0xFFFF, 16) // signal_eotf
        bp.writeBits(0, 16)
        bp.writeBits(0, 16)
        bp.writeBits(0, 32)
        bp.writeBits(12, 5)      // signal_bit_depth
        bp.writeBits(2, 2)       // signal_color_space = 2 (IPT)
        bp.writeBits(0, 2)       // signal_chroma_format
        bp.writeBits(1, 2)       // signal_full_range_flag
        bp.writeBits(62, 12)     // source_min_PQ
        bp.writeBits(3079, 12)   // source_max_PQ (~1000 nits)
        bp.writeBits(42, 10)     // source_diagonal

        // 1 Extension block: Level 1 with scene max_pq = 3696 (~4000 nits)
        bp.writeUe(1)
        bp.alignToByte()
        bp.writeUe(5)            // extLengthBytes = 5 (40 bits)
        bp.writeBits(1, 8)       // extLevel = 1
        bp.writeBits(62, 12)     // l1 min_pq
        bp.writeBits(3696, 12)   // l1 max_pq (~4000 nits)
        bp.writeBits(2500, 12)   // l1 avg_pq
        bp.writeBits(0, 4)       // 40 - 36 = 4 padding bits

        val rpuBytes = bp.toRpuPayloadWithPrefix()
        val parser = DoviRpuSessionParser()
        val parsed = parser.parseRpuPayload(rpuBytes, 41_667L)

        assertEquals(1L, parser.parsedFrameCount)
        assertEquals(false, parsed.hasIdentityLut)
        assertEquals(2, parsed.signalColorSpace)
        assertEquals(3696, parsed.sceneMaxPq)
        assertTrue(parsed.effectiveMaxNits in 3900f..4100f)

        // Verify quadratic reshaping curve on component 0 at x = 0.5 (index 512 -> ~0.25)
        val midX = 512f / 1023f
        val lutI = parsed.lutRgbInterleaved[512 * 3 + 0]
        val lutP = parsed.lutRgbInterleaved[512 * 3 + 1]
        assertTrue("Expected quadratic I ~ ${midX * midX}, got $lutI", abs(lutI - midX * midX) < 0.002f)
        assertTrue("Expected linear P ~ $midX, got $lutP", abs(lutP - midX) < 0.002f)

        // Verify FNV-1a curve signature cache reuses exact LUT FloatArray reference (0 allocations & 0 GPU uploads)
        val parsedNextFrame = parser.parseRpuPayload(rpuBytes, 83_333L)
        assertSame(parsed.lutRgbInterleaved, parsedNextFrame.lutRgbInterleaved)
    }

    @Test
    fun `zero-allocation in-place Annex-B sample filter strips EL and RPU cleanly`() {
        val blAnnexB = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0x55, 0x66)
        val elAnnexB = byteArrayOf(0x00, 0x00, 0x01, 0x7E, 0x01, 0x11)
        val rpuAnnexB = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x7C, 0x01, 0x19, 0x08, 0x77)
        val buf = blAnnexB + elAnnexB + rpuAnnexB
        val scratchRpu = ByteArray(128)

        val packed = DoviBitstreamParser.filterSampleInPlace(
            sampleBuffer = buf,
            sampleLength = buf.size,
            nalLengthSize = 4,
            stripRpuNal = true,
            stripElNal = true,
            convertP7ToP81 = false,
            rpuScratchOut = scratchRpu
        )
        val outLen = (packed and 0xFFFF_FFFFL).toInt()
        val rpuLen = (packed ushr 32).toInt()

        assertEquals(blAnnexB.size, outLen)
        assertArrayEquals(blAnnexB, buf.copyOf(outLen))
        assertEquals(3, rpuLen)
        assertArrayEquals(byteArrayOf(0x19, 0x08, 0x77), scratchRpu.copyOf(rpuLen))
    }

    @Test
    fun `8192-slot DoviSessionBridge preserves frame 0 RPU under 90s read-ahead buffering`() {
        val bridge = com.onetv.core.player.dv.DoviSessionBridge(
            HardwareCapabilities(),
            PlayerSettings()
        )
        bridge.resetForNewMedia(DynamicRangeType.DOLBY_VISION_P5, 5)

        // Push 2,400 frames (100 seconds at 24fps) simulating aggressive network read-ahead
        for (f in 0 until 2400) {
            val pts = f * 41_667L
            val meta = DoviColorMatrices.defaultProfile5Metadata(pts)
            bridge.pushFrameMetadata(meta, (f + 1).toLong())
        }

        // Frame at t = 0.5s (frame 12) must STILL match exact PTS instead of jumping to t = 100s!
        val targetPts = 12 * 41_667L
        val matched = bridge.findMetadataForPts(targetPts)
        assertNotNull(matched)
        assertEquals(targetPts, matched!!.ptsUs)
    }

    @Test
    fun `SmartPinyinMatcher matches Chinese Pinyin initials wbsys and English word initials dh`() {
        val yaoshen = com.onetv.core.search.SmartPinyinMatcher.buildSearchKeys(
            title = "我不是药神",
            originalTitle = "Dying to Survive"
        )
        assertTrue("wbsys exact match", com.onetv.core.search.SmartPinyinMatcher.scoreMatch(yaoshen, "wbsys") >= 95)
        assertTrue("WBSYS uppercase match", com.onetv.core.search.SmartPinyinMatcher.scoreMatch(yaoshen, "WBSYS") >= 95)
        assertTrue("wbs prefix match", com.onetv.core.search.SmartPinyinMatcher.scoreMatch(yaoshen, "wbs") >= 85)
        assertTrue("dts English original initials match", com.onetv.core.search.SmartPinyinMatcher.scoreMatch(yaoshen, "dts") >= 95)

        val dh = com.onetv.core.search.SmartPinyinMatcher.buildSearchKeys("Desperate Housewives")
        assertTrue("dh English word acronym match", com.onetv.core.search.SmartPinyinMatcher.scoreMatch(dh, "dh") >= 95)

        val lotr = com.onetv.core.search.SmartPinyinMatcher.buildSearchKeys("The Lord of the Rings")
        assertTrue("lotr article-stripped acronym match", com.onetv.core.search.SmartPinyinMatcher.scoreMatch(lotr, "lotr") >= 95)
        assertTrue("tlotr full acronym match", com.onetv.core.search.SmartPinyinMatcher.scoreMatch(lotr, "tlotr") >= 95)

        val chongqing = com.onetv.core.search.SmartPinyinMatcher.buildSearchKeys("重庆森林")
        assertTrue("cqsl polyphone match", com.onetv.core.search.SmartPinyinMatcher.scoreMatch(chongqing, "cqsl") >= 95)

        val zhenhuan = com.onetv.core.search.SmartPinyinMatcher.buildSearchKeys("甄嬛传")
        assertTrue("zhz rare Hanzi + polyphone match", com.onetv.core.search.SmartPinyinMatcher.scoreMatch(zhenhuan, "zhz") >= 95)

        val aq = com.onetv.core.search.SmartPinyinMatcher.buildSearchKeys("阿Q正传")
        assertTrue("aqzz mixed CN+EN match", com.onetv.core.search.SmartPinyinMatcher.scoreMatch(aq, "aqzz") >= 95)
    }
}
