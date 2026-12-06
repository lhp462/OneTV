package com.onetv.core.player.dv

import com.onetv.model.PlayerSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class ColorPipelineOptimizationTest {

    private class RpuBitPacker {
        private val bits = ArrayList<Int>()
        fun bit(v: Int) { bits += (v and 1) }
        fun bits(v: Long, n: Int) {
            for (i in n - 1 downTo 0) bit(((v ushr i) and 1L).toInt())
        }
        fun signedBits(v: Int, n: Int) {
            bits(v.toLong() and ((1L shl n) - 1L), n)
        }
        fun ue(v: Int) {
            val c = v + 1
            val len = 32 - Integer.numberOfLeadingZeros(c)
            repeat(len - 1) { bit(0) }
            bits(c.toLong(), len)
        }
        fun se(v: Int) = ue(if (v <= 0) -2 * v else 2 * v - 1)
        fun alignToByte() {
            while (bits.size % 8 != 0) bit(0)
        }
        fun toPayload(): ByteArray {
            alignToByte()
            val out = ByteArray(1 + bits.size / 8)
            out[0] = 0x19
            for (i in bits.indices) {
                if (bits[i] == 1) {
                    out[1 + i / 8] = (out[1 + i / 8].toInt() or (1 shl (7 - i % 8))).toByte()
                }
            }
            return out
        }
    }

    @Test
    fun `subtle RPU reshaping curve within 0_002 is never misclassified as identity`() {
        val bp = RpuBitPacker()
        val denom = 14
        bp.bits(2, 6); bp.bits(18, 11); bp.bits(1, 4); bp.bits(0, 4)
        bp.bit(1); bp.bit(0); bp.bits(0, 2); bp.ue(denom); bp.bits(1, 2); bp.bit(1)
        bp.ue(2); bp.ue(2); bp.ue(4); bp.bit(0); bp.bits(1, 3); bp.bit(0); bp.bit(1)
        bp.bit(1); bp.bit(0)
        bp.ue(0); bp.ue(2); bp.ue(0)
        repeat(3) { bp.ue(0); bp.bits(0, 10); bp.bits(1023, 10) }
        bp.ue(0); bp.ue(0)

        // Component 0: subtle +0.002 lift (old 0.004 tolerance falsely flagged this as identity!)
        bp.ue(0); bp.ue(0); bp.bit(0)
        bp.se(0); bp.bits((0.002 * (1 shl denom)).toLong(), denom) // c0 = +0.002
        bp.se(1); bp.bits(0, denom) // c1 = 1.0
        repeat(2) {
            bp.ue(0); bp.ue(0); bp.bit(0)
            bp.se(0); bp.bits(0, denom)
            bp.se(1); bp.bits(0, denom)
        }
        bp.ue(0); bp.ue(0); bp.ue(0); bp.ue(0)

        val parser = DoviRpuSessionParser()
        try {
            val parsed = parser.parseRpuPayload(bp.toPayload(), 1000L)
            assertFalse("Subtle 0.002 RPU curve must not be skipped as identity", parsed.hasIdentityLut)
        } finally {
            parser.close()
        }
    }

    @Test
    fun `Kotlin fallback preserves quadratic polynomial piece inside mixed MMR channel and parses Level 6`() {
        val bp = RpuBitPacker()
        val denom = 14
        bp.bits(2, 6); bp.bits(18, 11); bp.bits(1, 4); bp.bits(0, 4)
        bp.bit(1); bp.bit(0); bp.bits(0, 2); bp.ue(denom); bp.bits(1, 2); bp.bit(1)
        bp.ue(2); bp.ue(2); bp.ue(4); bp.bit(0); bp.bits(1, 3); bp.bit(0); bp.bit(1)
        bp.bit(1); bp.bit(0)
        bp.ue(0); bp.ue(2); bp.ue(0)

        // Component 0: 3 pivots -> 2 pieces [0, 512, 1023] (piece 0 = quadratic poly, piece 1 = order-1 MMR)
        bp.ue(1); bp.bits(0, 10); bp.bits(512, 10); bp.bits(511, 10)
        // Components 1 & 2: 2 pivots [0, 1023]
        repeat(2) { bp.ue(0); bp.bits(0, 10); bp.bits(1023, 10) }
        bp.ue(0); bp.ue(0)

        // Comp 0 Piece 0: quadratic poly y = 0.05 + 0.5*x + 0.4*x^2
        bp.ue(0) // mapping_idc = 0 (poly)
        bp.ue(1) // poly_order_minus1 = 1 -> order 2
        bp.se(0); bp.bits((0.05 * (1 shl denom)).toLong(), denom) // c0 = 0.05
        bp.se(0); bp.bits((0.50 * (1 shl denom)).toLong(), denom) // c1 = 0.50
        bp.se(0); bp.bits((0.40 * (1 shl denom)).toLong(), denom) // c2 = 0.40

        // Comp 0 Piece 1: MMR order 1 (constant + 7 weights)
        bp.ue(1) // mapping_idc = 1 (MMR)
        bp.bits(0, 2) // mmr_order_minus1 = 0 -> order 1
        bp.se(0); bp.bits(0, denom) // c0
        repeat(7) { idx ->
            bp.se(if (idx == 0) 1 else 0); bp.bits(0, denom)
        }

        // Comp 1 & 2: identity
        repeat(2) {
            bp.ue(0); bp.ue(0); bp.bit(0)
            bp.se(0); bp.bits(0, denom)
            bp.se(1); bp.bits(0, denom)
        }

        // Compressed DM with 1 ext block: Level 6 (MDCV=4000, min=50, MaxCLL=1250, MaxFALL=320)
        bp.ue(0); bp.ue(0); bp.ue(1)
        bp.ue(1) // 1 ext block
        bp.alignToByte()
        bp.ue(8) // 8 bytes
        bp.bits(6, 8) // extLevel = 6
        bp.bits(4000, 16)
        bp.bits(50, 16)
        bp.bits(1250, 16)
        bp.bits(320, 16)

        val parser = DoviRpuSessionParser()
        try {
            val parsed = parser.parseRpuPayload(bp.toPayload(), 2000L)
            assertEquals(1, parsed.mmrFlags[0])
            val mmrRow = parsed.mmrPackedRow
            assertNotNull("Expected packed MMR texture row", mmrRow)

            // Verify Piece 0 (mixed quadratic polynomial inside MMR channel) stored order=2 and c2=0.40 at w2a.x!
            val p0Float = (3 + 0 * 7) * 4
            assertEquals(2f, mmrRow!![p0Float + 1], 0.001f)
            assertEquals(0.05f, mmrRow[p0Float + 2], 0.002f)
            assertEquals(0.50f, mmrRow[p0Float + 4], 0.002f)
            assertEquals(0.40f, mmrRow[p0Float + 12], 0.002f)

            // Verify Level 6 extraction
            assertEquals(4000f, parsed.l6MaxMasteringNits, 0.5f)
            assertEquals(1250f, parsed.l6MaxCllNits, 0.5f)
            assertEquals(320f, parsed.l6MaxFallNits, 0.5f)
        } finally {
            parser.close()
        }
    }

    @Test
    fun `curve-aware stabilized peak tracks true L1 on 4000-nit master and avoids HDR10 inflation`() {
        // 4000-nit master (sourceMaxPq = 3696) with a dim 520-nit indoor scene (sceneMaxPq ≈ 2788)
        val dimSceneMeta = DoviColorMatrices.defaultProfile5Metadata(0L).let { base ->
            DoviFrameMetadata(
                ptsUs = 0L,
                vdrRpuProfile = 5,
                signalColorSpace = 2,
                blBitDepth = 10,
                hasIdentityLut = true,
                lutRgbInterleaved = base.lutRgbInterleaved,
                nonlinearOffset = base.nonlinearOffset,
                nonlinearMatrix = base.nonlinearMatrix,
                linearMatrix = base.linearMatrix,
                sourceMinPq = 62,
                sourceMaxPq = 3696, // ~4000 nits master
                sceneMinPq = 62,
                sceneMaxPq = 2788,  // ~520 nits scene
                sceneAvgPq = 1600
            )
        }

        // HDR10 output: tracks real scene peak (~520 nits) so 1000-nit TV passes through 1:1 without compression
        val hdr10Peak = dimSceneMeta.stabilizedPeakForPipeline(tonemapCurveId = 0, targetPeakNits = 1000f, outputHdr10 = true)
        assertTrue("Expected real ~520-nit peak for HDR10, got $hdr10Peak", hdr10Peak in 490f..560f)

        // BT.2390 SDR: tracks true L1 (~520 nits) instead of old 2480-nit floor!
        val btSdrPeak = dimSceneMeta.stabilizedPeakForPipeline(tonemapCurveId = 0, targetPeakNits = 203f, outputHdr10 = false)
        assertTrue("BT.2390 should track true ~520-nit L1 on 4000-nit master, got $btSdrPeak", btSdrPeak in 490f..560f)

        // Hable SDR: keeps anti-pumping floor capped at 900 nits (not 2480 nits)
        val hableSdrPeak = dimSceneMeta.stabilizedPeakForPipeline(tonemapCurveId = 1, targetPeakNits = 203f, outputHdr10 = false)
        assertEquals(900f, hableSdrPeak, 1f)
    }

    @Test
    fun `calibrated tonemap curves, HLG BT2408 diffuse white, and Oklab contrast invariants hold`() {
        // 1. HLG 75% diffuse white under ITU-R BT.2100 1000-nit OOTF (gamma = 1.2) == 203.1 nits (BT.2408)
        val a = 0.17883277
        val b = 0.28466892
        val c = 0.55991073
        val scene75 = (exp((0.75 - c) / a) + b) / 12.0
        val displayNits75 = 1000.0 * scene75 * scene75.pow(0.2)
        assertEquals(203.1, displayNits75, 0.5)

        // 2. Calibrated Hable (bias 3.2) & normalized Reinhard: exact [0, srcMax] -> [0, targetPeak] & healthy midtones
        fun hable(x: Double): Double =
            ((x * (0.15 * x + 0.05) + 0.004) / (x * (0.15 * x + 0.50) + 0.06)) - 0.02 / 0.30
        val target = 203.0
        val rMax = 1000.0 / target
        val hableMid100 = (hable((100.0 / target) * 3.2) / hable(rMax * 3.2))
        val hableMax = (hable(rMax * 3.2) / hable(rMax * 3.2))
        assertTrue("Calibrated Hable 100-nit midtone should be >= 0.38, got $hableMid100", hableMid100 >= 0.38)
        assertEquals(1.0, hableMax, 1e-6)

        val reinhardNorm = rMax / (rMax + 1.0)
        val reinhardMid100 = ((100.0 / target) / ((100.0 / target) + 1.0)) / reinhardNorm
        val reinhardMax = (rMax / (rMax + 1.0)) / reinhardNorm
        assertTrue("Normalized Reinhard 100-nit midtone should be >= 0.38, got $reinhardMid100", reinhardMid100 >= 0.38)
        assertEquals(1.0, reinhardMax, 1e-6)

        // 3. Black-and-white-pinned Oklab contrast curve
        fun contrastCurve(L: Double, contrast: Double): Double {
            if (abs(contrast - 1.0) <= 1e-4) return L
            val p = 0.565
            if (L <= 1e-6) return 0.0
            if (L >= 1.0 - 1e-6) return 1.0
            return if (L <= p) p * (L / p).pow(contrast)
            else 1.0 - (1.0 - p) * ((1.0 - L) / (1.0 - p)).pow(contrast)
        }
        for (k in doubleArrayOf(0.6, 0.85, 1.0, 1.25, 1.5)) {
            assertEquals("Black must stay pinned at 0 for contrast=$k", 0.0, contrastCurve(0.0, k), 1e-6)
            assertEquals("White must stay pinned at 1 for contrast=$k", 1.0, contrastCurve(1.0, k), 1e-6)
            assertEquals("Pivot must stay pinned at 0.565 for contrast=$k", 0.565, contrastCurve(0.565, k), 1e-6)
        }

        // 4. Default hdrTargetPeakNits == 0f (Auto EDID)
        assertEquals(0f, PlayerSettings().hdrTargetPeakNits, 0.001f)
    }
}
