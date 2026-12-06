package com.onetv.core.player.dv

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

data class DoviConfigRecord(
    val dvVersionMajor: Int,
    val dvVersionMinor: Int,
    val dvProfile: Int,
    val dvLevel: Int,
    val rpuPresentFlag: Boolean,
    val elPresentFlag: Boolean,
    val blPresentFlag: Boolean,
    val blSignalCompatibilityId: Int
)

/**
 * Parsed frame-level Dolby Vision metadata, pre-evaluated 1024-entry 1D reshaping LUT,
 * and optional 3D MMR (Multivariate Multiple Regression) GPU texel row.
 */
class DoviFrameMetadata(
    val ptsUs: Long,
    val vdrRpuProfile: Int,
    val signalColorSpace: Int, // 0 = YCbCr, 1 = RGB, 2 = IPT (Profile 5)
    val blBitDepth: Int,
    val sceneRefreshFlag: Boolean = false,
    val hasIdentityLut: Boolean,
    val lutRgbInterleaved: FloatArray, // length = 1024 * 3 (1D Polynomial reshaped [0..1])
    val mmrFlags: IntArray = NO_MMR_FLAGS, // length = 3 (1 if channel uses 3D MMR, else 0)
    val mmrPackedRow: FloatArray? = null,  // length = 1024 * 4 when any mmrFlags[c] == 1
    val nonlinearOffset: FloatArray,       // length = 3
    val nonlinearMatrix: FloatArray,       // length = 9 (row-major)
    val linearMatrix: FloatArray,          // length = 9 (row-major)
    val sourceMinPq: Int,                  // 12-bit PQ [0..4095]
    val sourceMaxPq: Int,                  // 12-bit PQ [0..4095]
    val sceneMinPq: Int,                   // L1 dynamic min_pq [0..4095]
    val sceneMaxPq: Int,                   // L1 dynamic max_pq [0..4095]
    val sceneAvgPq: Int,                   // L1 dynamic avg_pq [0..4095]
    val nonlinearColMajor: FloatArray = DoviColorMatrices.toColumnMajor(nonlinearMatrix),
    val linearColMajor: FloatArray = DoviColorMatrices.toColumnMajor(linearMatrix),
    val l6MaxMasteringNits: Float = 0f,    // Optional L6 MDCV max luminance (nits)
    val l6MaxCllNits: Float = 0f,          // Optional L6 MaxCLL (nits)
    val l6MaxFallNits: Float = 0f          // Optional L6 MaxFALL (nits)
) {
    /** Raw Level 1 scene peak luminance (for telemetry & unit test verification). */
    val effectiveMaxNits: Float = when {
        sceneMaxPq > 0 -> DoviColorMatrices.pq12BitToNits(sceneMaxPq)
        l6MaxCllNits in 100f..10000f -> l6MaxCllNits
        sourceMaxPq > 0 -> DoviColorMatrices.pq12BitToNits(sourceMaxPq)
        l6MaxMasteringNits in 100f..10000f -> l6MaxMasteringNits
        else -> 1000f
    }.coerceIn(100f, 10000f)

    /** Mastering display peak luminance from DM source_max_pq or L6 MDCV. */
    val masterPeakNits: Float = when {
        sourceMaxPq > 0 -> DoviColorMatrices.pq12BitToNits(sourceMaxPq)
        l6MaxMasteringNits in 100f..10000f -> l6MaxMasteringNits
        else -> 1000f
    }.coerceIn(300f, 10000f)

    /**
     * Curve-aware stabilized tone-mapping peak luminance:
     * - HDR10 output: tracks real L1 scene peak directly so scenes that fit within display peak pass through 1:1.
     * - BT.2390 SDR (shaderId == 0): identity below the knee, so no midtone pumping; tracks true L1 down to
     *   `max(targetPeak * 1.5, 350)` even on 4000-nit masters instead of locking at a 2480-nit floor.
     * - Hable / Mobius / Reinhard SDR: curve shape scales with source peak, so applies a moderate anti-pumping
     *   floor (`max(min(master * 0.45, 900), 480)`) while still tracking bright scenes dynamically.
     */
    fun stabilizedPeakForPipeline(
        tonemapCurveId: Int,
        targetPeakNits: Float,
        outputHdr10: Boolean
    ): Float {
        if (outputHdr10) {
            return effectiveMaxNits.coerceIn(100f, 10000f)
        }
        return if (tonemapCurveId == 0) {
            val btFloor = max(targetPeakNits * 1.5f, 350f)
            max(effectiveMaxNits, btFloor).coerceIn(350f, 10000f)
        } else {
            val curveFloor = max(minOf(masterPeakNits * 0.45f, 900f), 480f)
            max(effectiveMaxNits, curveFloor).coerceIn(480f, 10000f)
        }
    }

    /** Default BT.2390 SDR stabilized peak luminance (kept for backward compatibility). */
    val stabilizedTonemapPeakNits: Float
        get() = stabilizedPeakForPipeline(tonemapCurveId = 0, targetPeakNits = 203f, outputHdr10 = false)

    val effectiveAvgNits: Float = when {
        sceneAvgPq > 0 -> DoviColorMatrices.pq12BitToNits(sceneAvgPq)
        l6MaxFallNits in 10f..4000f -> l6MaxFallNits
        else -> 28f
    }.coerceIn(2f, 4000f)

    companion object {
        val NO_MMR_FLAGS = intArrayOf(0, 0, 0)
    }
}

object DoviColorMatrices {
    const val LUT_SIZE = 1024
    const val MMR_TEXELS = 256
    const val MMR_FLOATS = MMR_TEXELS * 4

    val LMS_TO_IPT = floatArrayOf(
        0.4000f, 0.4000f, 0.2000f,
        4.4550f, -4.8510f, 0.3960f,
        0.8056f, 0.3572f, -1.1628f
    )

    // Official Dolby Vision Profile 5 forward LMS(PQ) -> IPTPQc2 matrix matches LMS_TO_IPT
    // (inverse matches official dolby_vision profile5.rs: [8192, 799, 1681, 8192, -933, 1091, 8192, 267, -5545] / 8192)
    val LMS_TO_IPTPQC2: FloatArray = LMS_TO_IPT.copyOf()

    val IPTPQC2_TO_LMS: FloatArray = invert3x3(LMS_TO_IPT)

    val DEFAULT_IPT_OFFSET = floatArrayOf(0.0f, 0.5f, 0.5f)
    val DEFAULT_YCC_LIMITED_OFFSET = floatArrayOf(16f / 255f, 0.5f, 0.5f)

    val CROSSTALK_C2 = floatArrayOf(
        0.96f, 0.02f, 0.02f,
        0.02f, 0.96f, 0.02f,
        0.02f, 0.02f, 0.96f
    )

    val INVERSE_CROSSTALK_C2: FloatArray = invert3x3(CROSSTALK_C2)

    val BT2020_TO_XYZ = floatArrayOf(
        0.6369580f, 0.1446169f, 0.1688810f,
        0.2627002f, 0.6779981f, 0.0593017f,
        0.0000000f, 0.0280727f, 1.0609851f
    )

    private val RAW_XYZ_TO_LMS_HPE = floatArrayOf(
        0.4002f, 0.7076f, -0.0808f,
        -0.2263f, 1.1653f, 0.0457f,
        0.0000f, 0.0000f, 0.9182f
    )

    val XYZ_TO_LMS_HPE: FloatArray = run {
        val d65 = floatArrayOf(0.9504559f, 1.0f, 1.0890578f)
        val w = multiply3x3Vec(RAW_XYZ_TO_LMS_HPE, d65)
        floatArrayOf(
            RAW_XYZ_TO_LMS_HPE[0] / w[0], RAW_XYZ_TO_LMS_HPE[1] / w[0], RAW_XYZ_TO_LMS_HPE[2] / w[0],
            RAW_XYZ_TO_LMS_HPE[3] / w[1], RAW_XYZ_TO_LMS_HPE[4] / w[1], RAW_XYZ_TO_LMS_HPE[5] / w[1],
            RAW_XYZ_TO_LMS_HPE[6] / w[2], RAW_XYZ_TO_LMS_HPE[7] / w[2], RAW_XYZ_TO_LMS_HPE[8] / w[2]
        )
    }

    val BT2020_TO_LMS_HPE: FloatArray = multiply3x3(XYZ_TO_LMS_HPE, BT2020_TO_XYZ)
    val LMS_HPE_TO_BT2020: FloatArray = invert3x3(BT2020_TO_LMS_HPE)

    val BT709_TO_XYZ = floatArrayOf(
        0.4123908f, 0.3575843f, 0.1804808f,
        0.2126390f, 0.7151687f, 0.0721923f,
        0.0193308f, 0.1191948f, 0.9505322f
    )
    val BT2020_TO_BT709: FloatArray = multiply3x3(invert3x3(BT709_TO_XYZ), BT2020_TO_XYZ)

    val IDENTITY_LUT: FloatArray = FloatArray(LUT_SIZE * 3) { idx ->
        (idx / 3).toFloat() / (LUT_SIZE - 1).toFloat()
    }

    fun defaultProfile5Metadata(ptsUs: Long = 0L): DoviFrameMetadata {
        return DoviFrameMetadata(
            ptsUs = ptsUs,
            vdrRpuProfile = 5,
            signalColorSpace = 2,
            blBitDepth = 10,
            sceneRefreshFlag = false,
            hasIdentityLut = true,
            lutRgbInterleaved = IDENTITY_LUT,
            nonlinearOffset = DEFAULT_IPT_OFFSET,
            nonlinearMatrix = IPTPQC2_TO_LMS,
            linearMatrix = INVERSE_CROSSTALK_C2,
            sourceMinPq = 62,
            sourceMaxPq = 3079,
            sceneMinPq = 62,
            sceneMaxPq = 3079,
            sceneAvgPq = 2048
        )
    }

    fun pqEotf(e: Float): Float {
        val ep = e.coerceIn(0f, 1f).toDouble()
        val m1 = 2610.0 / 16384.0
        val m2 = 2523.0 / 32.0
        val c1 = 3424.0 / 4096.0
        val c2 = 2413.0 / 128.0
        val c3 = 2392.0 / 128.0
        val p = ep.pow(1.0 / m2)
        val num = (p - c1).coerceAtLeast(0.0)
        val den = (c2 - c3 * p).coerceAtLeast(1e-6)
        return (num / den).pow(1.0 / m1).toFloat()
    }

    fun pqOetf(linearNormalized10k: Float): Float {
        val y = linearNormalized10k.coerceIn(0f, 1f).toDouble()
        val m1 = 2610.0 / 16384.0
        val m2 = 2523.0 / 32.0
        val c1 = 3424.0 / 4096.0
        val c2 = 2413.0 / 128.0
        val c3 = 2392.0 / 128.0
        val ym = y.pow(m1)
        return ((c1 + c2 * ym) / (1.0 + c3 * ym)).pow(m2).toFloat()
    }

    private val PQ_12BIT_TO_NITS_LUT: FloatArray = FloatArray(4096) { code ->
        pqEotf(code / 4095f) * 10000f
    }

    fun pq12BitToNits(pq12: Int): Float {
        return PQ_12BIT_TO_NITS_LUT[pq12.coerceIn(0, 4095)]
    }

    fun multiply3x3(a: FloatArray, b: FloatArray): FloatArray {
        val r = FloatArray(9)
        for (row in 0..2) {
            for (col in 0..2) {
                r[row * 3 + col] =
                    a[row * 3 + 0] * b[0 * 3 + col] +
                        a[row * 3 + 1] * b[1 * 3 + col] +
                        a[row * 3 + 2] * b[2 * 3 + col]
            }
        }
        return r
    }

    fun multiply3x3Vec(m: FloatArray, v: FloatArray): FloatArray {
        return floatArrayOf(
            m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
            m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
            m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
        )
    }

    fun toColumnMajor(rowMajor: FloatArray): FloatArray {
        return floatArrayOf(
            rowMajor[0], rowMajor[3], rowMajor[6],
            rowMajor[1], rowMajor[4], rowMajor[7],
            rowMajor[2], rowMajor[5], rowMajor[8]
        )
    }

    fun invert3x3(m: FloatArray): FloatArray {
        val a = m[0].toDouble(); val b = m[1].toDouble(); val c = m[2].toDouble()
        val d = m[3].toDouble(); val e = m[4].toDouble(); val f = m[5].toDouble()
        val g = m[6].toDouble(); val h = m[7].toDouble(); val i = m[8].toDouble()

        val co00 = e * i - f * h
        val co01 = -(d * i - f * g)
        val co02 = d * h - e * g
        val co10 = -(b * i - c * h)
        val co11 = a * i - c * g
        val co12 = -(a * h - b * g)
        val co20 = b * f - c * e
        val co21 = -(a * f - c * d)
        val co22 = a * e - b * d

        val det = a * co00 + b * co01 + c * co02
        if (abs(det) < 1e-12) {
            return floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        }
        val invDet = 1.0 / det
        return floatArrayOf(
            (co00 * invDet).toFloat(), (co10 * invDet).toFloat(), (co20 * invDet).toFloat(),
            (co01 * invDet).toFloat(), (co11 * invDet).toFloat(), (co21 * invDet).toFloat(),
            (co02 * invDet).toFloat(), (co12 * invDet).toFloat(), (co22 * invDet).toFloat()
        )
    }
}

class RbspBitReader(
    data: ByteArray,
    startOffset: Int = 0,
    length: Int = data.size - startOffset,
    reusableBuffer: ByteArray? = null
) {
    private val rbsp: ByteArray
    val totalBits: Int
    var bitPos: Int = 0
        private set

    init {
        val targetBuf = if (reusableBuffer != null && reusableBuffer.size >= length) {
            reusableBuffer
        } else {
            ByteArray(length.coerceAtLeast(0))
        }
        val unescapedLen = unescapeRbspInto(data, startOffset, length, targetBuf)
        rbsp = targetBuf
        totalBits = unescapedLen * 8
    }

    fun bitsRemaining(): Int = (totalBits - bitPos).coerceAtLeast(0)

    fun readBit(): Int {
        if (bitPos >= totalBits) return 0
        val byteIdx = bitPos ushr 3
        val bitInByte = 7 - (bitPos and 7)
        bitPos++
        return (rbsp[byteIdx].toInt() ushr bitInByte) and 1
    }

    fun readBits(n: Int): Int {
        if (n <= 0) return 0
        var res = 0
        for (i in 0 until n) {
            res = (res shl 1) or readBit()
        }
        return res
    }

    fun readBitsLong(n: Int): Long {
        if (n <= 0) return 0L
        var res = 0L
        for (i in 0 until n) {
            res = (res shl 1) or readBit().toLong()
        }
        return res
    }

    fun readSignedBits(n: Int): Int {
        if (n <= 0) return 0
        val raw = readBits(n)
        val signBit = 1 shl (n - 1)
        return if ((raw and signBit) != 0) raw - (1 shl n) else raw
    }

    fun readUe(): Int {
        var leadingZeros = 0
        while (bitPos < totalBits && readBit() == 0 && leadingZeros < 31) {
            leadingZeros++
        }
        if (leadingZeros == 0) return 0
        return ((1 shl leadingZeros) - 1) + readBits(leadingZeros)
    }

    fun readSe(): Int {
        val codeNum = readUe()
        val absVal = (codeNum + 1) ushr 1
        return if ((codeNum and 1) == 1) absVal else -absVal
    }

    companion object {
        fun unescapeRbspInto(src: ByteArray, offset: Int, length: Int, dst: ByteArray): Int {
            var outIdx = 0
            var zeroCount = 0
            val end = (offset + length).coerceAtMost(src.size)
            for (i in offset until end) {
                val b = src[i].toInt() and 0xFF
                if (zeroCount == 2 && b == 0x03) {
                    zeroCount = 0
                    continue
                }
                dst[outIdx++] = b.toByte()
                if (b == 0x00) zeroCount++ else zeroCount = 0
            }
            return outIdx
        }
    }
}

object DoviBitstreamParser {
    const val HEVC_NAL_RPU = 62
    const val HEVC_NAL_EL = 63

    fun parseDoviConfigRecord(bytes: ByteArray): DoviConfigRecord? {
        val offset = findDoviRecordOffset(bytes) ?: return null
        if (bytes.size - offset < 5) return null
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        val b2 = bytes[offset + 2].toInt() and 0xFF
        val b3 = bytes[offset + 3].toInt() and 0xFF
        val b4 = bytes[offset + 4].toInt() and 0xFF

        val profile = (b2 ushr 1) and 0x7F
        val level = ((b2 and 0x01) shl 5) or ((b3 ushr 3) and 0x1F)
        val rpuPresent = ((b3 ushr 2) and 0x01) == 1
        val elPresent = ((b3 ushr 1) and 0x01) == 1
        val blPresent = (b3 and 0x01) == 1
        val compatId = (b4 ushr 4) and 0x0F

        if (b0 != 1 || profile !in 0..20) return null
        return DoviConfigRecord(
            dvVersionMajor = b0,
            dvVersionMinor = b1,
            dvProfile = profile,
            dvLevel = level,
            rpuPresentFlag = rpuPresent,
            elPresentFlag = elPresent,
            blPresentFlag = blPresent,
            blSignalCompatibilityId = compatId
        )
    }

    fun findDoviConfigInInitData(initData: List<ByteArray>): DoviConfigRecord? {
        for (buf in initData) {
            parseDoviConfigRecord(buf)?.let { return it }
        }
        return null
    }

    fun rewriteConfigRecordToProfile81(bytes: ByteArray): ByteArray {
        val copy = bytes.copyOf()
        val offset = findDoviRecordOffset(copy) ?: return copy
        if (copy.size - offset < 5) return copy

        val origRecord = parseDoviConfigRecord(copy) ?: return copy
        val newProfile = 8
        val level = origRecord.dvLevel
        val b2 = ((newProfile and 0x7F) shl 1) or ((level ushr 5) and 0x01)
        val rpuBit = 1
        val elBit = 0
        val blBit = 1
        val b3 = ((level and 0x1F) shl 3) or (rpuBit shl 2) or (elBit shl 1) or blBit
        val b4 = (1 shl 4) or (copy[offset + 4].toInt() and 0x0F)

        copy[offset + 2] = b2.toByte()
        copy[offset + 3] = b3.toByte()
        copy[offset + 4] = b4.toByte()
        return copy
    }

    fun isDoviConfigInitBlock(bytes: ByteArray): Boolean = findDoviRecordOffset(bytes) != null

    private fun findDoviRecordOffset(bytes: ByteArray): Int? {
        if (bytes.size >= 13) {
            for (i in 0..bytes.size - 9) {
                if (bytes[i] == 'd'.code.toByte() &&
                    bytes[i + 1] == 'v'.code.toByte() &&
                    (bytes[i + 2] == 'c'.code.toByte() || bytes[i + 2] == 'v'.code.toByte() || bytes[i + 2] == 'w'.code.toByte()) &&
                    bytes[i + 3] == 'C'.code.toByte()
                ) {
                    val recOffset = i + 4
                    if (bytes.size - recOffset >= 5 && (bytes[recOffset].toInt() and 0xFF) == 1) {
                        return recOffset
                    }
                }
            }
        }
        if (bytes.size in 5..32 && (bytes[0].toInt() and 0xFF) == 1 && (bytes[1].toInt() and 0xFF) in 0..2) {
            val isAnnexB = bytes.size >= 4 && bytes[0].toInt() == 0 && bytes[1].toInt() == 0
            val trailingZeros = (6 until bytes.size).all { bytes[it].toInt() == 0 }
            if (!isAnnexB && trailingZeros) {
                return 0
            }
        }
        return null
    }

    fun detectHvccNalLengthSize(initData: List<ByteArray>): Int {
        for (block in initData) {
            if (!isDoviConfigInitBlock(block) && block.size >= 23 && (block[0].toInt() and 0xFF) == 1) {
                return ((block[21].toInt() and 0x03) + 1).coerceIn(1, 4)
            }
        }
        return 4
    }

    class FilteredSampleResult(
        val filteredBytes: ByteArray,
        val filteredLength: Int,
        val rpuPayload: ByteArray?,
        val rpuLength: Int = rpuPayload?.size ?: 0
    )

    fun filterSampleInPlace(
        sampleBuffer: ByteArray,
        sampleLength: Int,
        nalLengthSize: Int,
        stripRpuNal: Boolean,
        stripElNal: Boolean,
        convertP7ToP81: Boolean,
        rpuScratchOut: ByteArray
    ): Long {
        if (sampleLength < 4) return sampleLength.toLong() and 0xFFFF_FFFFL

        if (NativeDoviBridge.isNativeAvailable) {
            return NativeDoviBridge.nativeFilterHevcSampleInPlace(
                sampleBuffer = sampleBuffer,
                sampleLength = sampleLength,
                nalLengthSize = nalLengthSize,
                stripRpu = stripRpuNal,
                stripEl = stripElNal,
                convertP7ToP81 = convertP7ToP81,
                rpuOutBuffer = rpuScratchOut
            )
        }

        return if (looksLikeAnnexB(sampleBuffer, sampleLength)) {
            filterAnnexBSampleInPlace(sampleBuffer, sampleLength, stripRpuNal, stripElNal, rpuScratchOut)
        } else {
            filterLengthPrefixedInPlace(sampleBuffer, sampleLength, nalLengthSize, stripRpuNal, stripElNal, rpuScratchOut)
        }
    }

    fun filterSampleAndExtractRpu(
        sample: ByteArray,
        sampleLength: Int,
        nalLengthSize: Int,
        stripRpuNal: Boolean,
        stripElNal: Boolean
    ): FilteredSampleResult {
        val copy = sample.copyOf(sampleLength)
        val rpuBuf = ByteArray(8192)
        val packed = filterSampleInPlace(
            sampleBuffer = copy,
            sampleLength = sampleLength,
            nalLengthSize = nalLengthSize,
            stripRpuNal = stripRpuNal,
            stripElNal = stripElNal,
            convertP7ToP81 = false,
            rpuScratchOut = rpuBuf
        )
        val outLen = (packed and 0xFFFF_FFFFL).toInt()
        val rpuLen = (packed ushr 32).toInt()
        return FilteredSampleResult(
            filteredBytes = copy,
            filteredLength = outLen,
            rpuPayload = if (rpuLen > 0) rpuBuf.copyOf(rpuLen) else null,
            rpuLength = rpuLen
        )
    }

    private fun isValidHvccChain4(data: ByteArray, len: Int): Boolean {
        var pos = 0
        var count = 0
        while (pos <= len - 4) {
            val nalSize = ((data[pos].toInt() and 0xFF) shl 24) or
                ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or
                (data[pos + 3].toInt() and 0xFF)
            val nalStart = pos + 4
            if (nalSize <= 0 || nalSize > len - nalStart) return false
            // HEVC NAL header has forbidden_zero_bit (MSB) == 0
            if ((data[nalStart].toInt() and 0x80) != 0) return false
            pos = nalStart + nalSize
            count++
        }
        return count > 0 && pos == len
    }

    private fun looksLikeAnnexB(data: ByteArray, len: Int): Boolean {
        if (len < 4 || data[0].toInt() != 0 || data[1].toInt() != 0) return false
        if (data[2].toInt() == 1) {
            if (isValidHvccChain4(data, len)) return false
            return (data[3].toInt() and 0x80) == 0
        }
        if (data[2].toInt() == 0) {
            if (data[3].toInt() == 1) return true
            if (data[3].toInt() == 0) {
                var z = 4
                while (z < len && data[z].toInt() == 0) z++
                if (z < len && data[z].toInt() == 1 && z + 1 < len) {
                    return (data[z + 1].toInt() and 0x80) == 0
                }
            }
        }
        return false
    }

    private fun filterLengthPrefixedInPlace(
        data: ByteArray,
        len: Int,
        nalLenSize: Int,
        stripRpu: Boolean,
        stripEl: Boolean,
        rpuScratchOut: ByteArray
    ): Long {
        var pos = 0
        var outPos = 0
        var rpuLen = 0
        var parsedAnyNal = false

        while (pos <= len - nalLenSize) {
            var nalSize = 0
            for (k in 0 until nalLenSize) {
                nalSize = (nalSize shl 8) or (data[pos + k].toInt() and 0xFF)
            }
            val nalStart = pos + nalLenSize
            if (nalSize <= 0 || nalSize > len - nalStart) {
                if (!parsedAnyNal) return len.toLong() and 0xFFFF_FFFFL
                break
            }
            parsedAnyNal = true
            val nalType = ((data[nalStart].toInt() and 0xFF) ushr 1) and 0x3F
            val layerId = ((data[nalStart].toInt() and 0x01) shl 5) or
                (((data.getOrElse(nalStart + 1) { 0 }.toInt() and 0xFF) ushr 3) and 0x1F)

            if (nalType == HEVC_NAL_RPU && nalSize > 2) {
                val payloadLen = (nalSize - 2).coerceAtMost(rpuScratchOut.size)
                System.arraycopy(data, nalStart + 2, rpuScratchOut, 0, payloadLen)
                rpuLen = payloadLen
            }

            val drop = (nalType == HEVC_NAL_RPU && stripRpu) ||
                ((nalType == HEVC_NAL_EL || layerId > 0) && stripEl)

            if (!drop) {
                val chunkLen = nalLenSize + nalSize
                if (outPos != pos) {
                    System.arraycopy(data, pos, data, outPos, chunkLen)
                }
                outPos += chunkLen
            }
            pos += nalLenSize + nalSize
        }

        val finalLen = if (parsedAnyNal) outPos else len
        return (rpuLen.toLong() shl 32) or (finalLen.toLong() and 0xFFFF_FFFFL)
    }

    private fun filterAnnexBSampleInPlace(
        data: ByteArray,
        len: Int,
        stripRpu: Boolean,
        stripEl: Boolean,
        rpuScratchOut: ByteArray
    ): Long {
        var outPos = 0
        var rpuLen = 0
        var parsedAnyNal = false

        var scStart = findNextStartCode(data, 0, len)
        if (scStart < 0) return len.toLong() and 0xFFFF_FFFFL

        while (scStart >= 0 && scStart < len) {
            val scLen = if (scStart + 3 < len && data[scStart + 2].toInt() == 0) 4 else 3
            val nalStart = scStart + scLen
            val nextSc = findNextStartCode(data, nalStart, len)
            val nalEnd = if (nextSc >= 0) nextSc else len
            val nalSize = nalEnd - nalStart

            if (nalSize > 0) {
                parsedAnyNal = true
                val nalType = ((data[nalStart].toInt() and 0xFF) ushr 1) and 0x3F
                val layerId = ((data[nalStart].toInt() and 0x01) shl 5) or
                    (((data.getOrElse(nalStart + 1) { 0 }.toInt() and 0xFF) ushr 3) and 0x1F)

                if (nalType == HEVC_NAL_RPU && nalSize > 2) {
                    val payloadLen = (nalSize - 2).coerceAtMost(rpuScratchOut.size)
                    System.arraycopy(data, nalStart + 2, rpuScratchOut, 0, payloadLen)
                    rpuLen = payloadLen
                }

                val drop = (nalType == HEVC_NAL_RPU && stripRpu) ||
                    ((nalType == HEVC_NAL_EL || layerId > 0) && stripEl)

                if (!drop) {
                    val chunkLen = nalEnd - scStart
                    if (outPos != scStart) {
                        System.arraycopy(data, scStart, data, outPos, chunkLen)
                    }
                    outPos += chunkLen
                }
            }
            scStart = nextSc
        }

        val finalLen = if (parsedAnyNal) outPos else len
        return (rpuLen.toLong() shl 32) or (finalLen.toLong() and 0xFFFF_FFFFL)
    }

    private fun findNextStartCode(data: ByteArray, from: Int, len: Int): Int {
        var i = from
        while (i + 3 <= len) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) return i
                if (i + 4 <= len && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) return i
            }
            i++
        }
        return -1
    }
}

/**
 * Stateful per-session Dolby Vision RPU parser compliant with ETSI GS CCM 001:
 * - Persists sequence header state across non-IDR frames (`vdr_seq_info_present_flag == 0`)
 * - Supports both 1D Polynomial (`mapping_idc == 0`) and full 3D MMR (`mapping_idc == 1`) reshaping
 * - Deduplicates evaluated curves in a 32-entry signature cache for zero-GC playback
 */
class DoviRpuSessionParser {

    private class BuiltMappingCurve(
        val lut: FloatArray,
        val isIdentity: Boolean,
        val mmrFlags: IntArray,
        val mmrPackedRow: FloatArray?
    )

    private var lastValidMetadata: DoviFrameMetadata = DoviColorMatrices.defaultProfile5Metadata(0L)
    private val vdrIdCurveCache = HashMap<Int, BuiltMappingCurve>()
    private val signatureCurveCache = object : LinkedHashMap<Long, BuiltMappingCurve>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, BuiltMappingCurve>?): Boolean = size > 32
    }

    // Persistent sequence header state (inherited when vdr_seq_info_present_flag == 0!)
    private var seqCoefDataType: Int = 0
    private var seqCoefLog2Denom: Int = 23
    private var seqBlVideoFullRange: Boolean = true
    private var seqBlBitDepth: Int = 10
    private var seqElBitDepth: Int = 10
    private var seqVdrBitDepth: Int = 12
    private var seqDisableResidualFlag: Boolean = true
    private var seqCompressedDmData: Boolean = false

    private var nativeSessionHandle: Long = 0L
    private var rbspScratch = ByteArray(8192)
    private var fallbackRpuScratch = ByteArray(4096)
    private val dmYccToRgbScratch = FloatArray(9)
    private val dmYccOffsetScratch = FloatArray(3)
    private val dmRgbToLmsScratch = FloatArray(9)
    private val nativeLutScratch = FloatArray(DoviColorMatrices.LUT_SIZE * 3)
    private val nativeMmrScratch = FloatArray(DoviColorMatrices.MMR_FLOATS)
    private val nativeMetaScratch = FloatArray(31)
    private val nativeFlagsScratch = IntArray(12)
    private var nativeLastLutRef: FloatArray = DoviColorMatrices.IDENTITY_LUT
    private var nativeLastMmrRef: FloatArray? = null

    private fun ensureNativeSession(): Long {
        if (!NativeDoviBridge.isNativeAvailable) return 0L
        if (nativeSessionHandle == 0L) {
            nativeSessionHandle = NativeDoviBridge.nativeCreateRpuSession()
        }
        return nativeSessionHandle
    }

    fun close() {
        if (nativeSessionHandle != 0L && NativeDoviBridge.isNativeAvailable) {
            NativeDoviBridge.nativeDestroyRpuSession(nativeSessionHandle)
            nativeSessionHandle = 0L
        }
    }

    private fun reuseOrCopySlice(prev: FloatArray, src: FloatArray, srcOffset: Int, len: Int): FloatArray {
        if (prev.size == len) {
            var same = true
            for (i in 0 until len) {
                if (abs(prev[i] - src[srcOffset + i]) > 1e-4f) {
                    same = false
                    break
                }
            }
            if (same) return prev
        }
        return src.copyOfRange(srcOffset, srcOffset + len)
    }

    private fun reuseOrCopyArray(prev: FloatArray, candidate: FloatArray): FloatArray {
        if (prev === candidate) return prev
        if (prev.size == candidate.size) {
            var same = true
            for (i in prev.indices) {
                if (abs(prev[i] - candidate[i]) > 1e-4f) {
                    same = false
                    break
                }
            }
            if (same) return prev
        }
        return candidate.copyOf()
    }

    var parsedFrameCount: Long = 0L
        private set

    fun reset() {
        lastValidMetadata = DoviColorMatrices.defaultProfile5Metadata(0L)
        vdrIdCurveCache.clear()
        signatureCurveCache.clear()
        seqCoefDataType = 0
        seqCoefLog2Denom = 23
        seqBlVideoFullRange = true
        seqBlBitDepth = 10
        seqElBitDepth = 10
        seqVdrBitDepth = 12
        seqDisableResidualFlag = true
        seqCompressedDmData = false
        nativeLastLutRef = DoviColorMatrices.IDENTITY_LUT
        nativeLastMmrRef = null
        parsedFrameCount = 0L
        if (NativeDoviBridge.isNativeAvailable && nativeSessionHandle != 0L) {
            NativeDoviBridge.nativeResetRpuSessionHandle(nativeSessionHandle)
        }
    }

    /**
     * Zero-copy native Rust RPU parse path (`dolby_vision 3.4` CM v2.9 + CM v4.0 + 1D Poly + 8-piece 3D MMR).
     * Uses an isolated per-session native handle and syncs sequence header state to Kotlin so
     * non-IDR frames omitting `vdr_seq_info` fall back seamlessly without split-brain state.
     */
    fun parseRpuDirect(
        rpuDirectBuf: java.nio.ByteBuffer,
        payloadLength: Int,
        ptsUs: Long
    ): DoviFrameMetadata {
        if (payloadLength < 4 || !NativeDoviBridge.isNativeAvailable) {
            return copyWithPts(lastValidMetadata, ptsUs)
        }
        val handle = ensureNativeSession()
        val status = NativeDoviBridge.nativeParseRpuDirectSession(
            sessionHandle = handle,
            rpuDirectBuf = rpuDirectBuf,
            rpuLength = payloadLength,
            lutRgbOut = nativeLutScratch,
            mmrRowOut = nativeMmrScratch,
            metaOutFloats = nativeMetaScratch,
            flagsOutInts = nativeFlagsScratch
        )
        if (status < 0) {
            if (fallbackRpuScratch.size < payloadLength) {
                fallbackRpuScratch = ByteArray(payloadLength * 2)
            }
            rpuDirectBuf.position(0)
            rpuDirectBuf.limit(payloadLength)
            rpuDirectBuf.get(fallbackRpuScratch, 0, payloadLength)
            return parseRpuPayload(fallbackRpuScratch, ptsUs, payloadLength)
        }

        val lutChanged = nativeFlagsScratch[3] == 1
        val hasMmr = nativeFlagsScratch[7] == 1
        val isIdentity = nativeFlagsScratch[2] == 1
        if (lutChanged) {
            nativeLastLutRef = if (isIdentity) DoviColorMatrices.IDENTITY_LUT else nativeLutScratch.copyOf()
            nativeLastMmrRef = if (hasMmr) nativeMmrScratch.copyOf() else null
        }

        seqBlBitDepth = nativeMetaScratch[26].toInt().coerceIn(8, 16)
        seqCoefDataType = nativeFlagsScratch[8].coerceIn(0, 1)
        seqCoefLog2Denom = nativeFlagsScratch[9].coerceIn(1, 30)
        seqCompressedDmData = nativeFlagsScratch[10] == 1
        val vdrRpuId = nativeFlagsScratch[11]

        val prev = lastValidMetadata
        val offset = reuseOrCopySlice(prev.nonlinearOffset, nativeMetaScratch, 0, 3)
        val nlMat = reuseOrCopySlice(prev.nonlinearMatrix, nativeMetaScratch, 3, 9)
        val nlCol = if (nlMat === prev.nonlinearMatrix) prev.nonlinearColMajor else DoviColorMatrices.toColumnMajor(nlMat)
        val linMat = reuseOrCopySlice(prev.linearMatrix, nativeMetaScratch, 12, 9)
        val linCol = if (linMat === prev.linearMatrix) prev.linearColMajor else DoviColorMatrices.toColumnMajor(linMat)
        val mmrFlags = if (hasMmr) {
            val prevFlags = prev.mmrFlags
            if (prevFlags.size == 3 &&
                prevFlags[0] == nativeFlagsScratch[4] &&
                prevFlags[1] == nativeFlagsScratch[5] &&
                prevFlags[2] == nativeFlagsScratch[6]
            ) prevFlags else intArrayOf(nativeFlagsScratch[4], nativeFlagsScratch[5], nativeFlagsScratch[6])
        } else {
            DoviFrameMetadata.NO_MMR_FLAGS
        }
        if (lutChanged || vdrRpuId !in vdrIdCurveCache) {
            vdrIdCurveCache[vdrRpuId] = BuiltMappingCurve(
                lut = nativeLastLutRef,
                isIdentity = isIdentity,
                mmrFlags = mmrFlags,
                mmrPackedRow = nativeLastMmrRef
            )
        }

        parsedFrameCount++
        return DoviFrameMetadata(
            ptsUs = ptsUs,
            vdrRpuProfile = nativeFlagsScratch[0],
            signalColorSpace = nativeMetaScratch[27].toInt(),
            blBitDepth = nativeMetaScratch[26].toInt().coerceIn(8, 16),
            sceneRefreshFlag = nativeFlagsScratch[1] == 1,
            hasIdentityLut = isIdentity,
            lutRgbInterleaved = nativeLastLutRef,
            mmrFlags = mmrFlags,
            mmrPackedRow = nativeLastMmrRef,
            nonlinearOffset = offset,
            nonlinearMatrix = nlMat,
            linearMatrix = linMat,
            sourceMinPq = nativeMetaScratch[21].toInt(),
            sourceMaxPq = nativeMetaScratch[22].toInt(),
            sceneMinPq = nativeMetaScratch[23].toInt(),
            sceneMaxPq = nativeMetaScratch[24].toInt(),
            sceneAvgPq = nativeMetaScratch[25].toInt(),
            nonlinearColMajor = nlCol,
            linearColMajor = linCol,
            l6MaxMasteringNits = nativeMetaScratch[28],
            l6MaxCllNits = nativeMetaScratch[29],
            l6MaxFallNits = nativeMetaScratch[30]
        ).also { lastValidMetadata = it }
    }

    fun parseRpuPayload(
        rawPayload: ByteArray,
        ptsUs: Long,
        payloadLength: Int = rawPayload.size
    ): DoviFrameMetadata {
        if (payloadLength < 4) return copyWithPts(lastValidMetadata, ptsUs)

        return runCatching {
            val payloadOffset = if ((rawPayload[0].toInt() and 0xFF) == 0x19) 1 else 0
            val effectiveLen = payloadLength - payloadOffset
            if (rbspScratch.size < effectiveLen) {
                rbspScratch = ByteArray(effectiveLen * 2)
            }
            val br = RbspBitReader(rawPayload, payloadOffset, effectiveLen, rbspScratch)

            val rpuType = br.readBits(6)
            if (rpuType != 2) return copyWithPts(lastValidMetadata, ptsUs)

            val rpuFormat = br.readBits(11)
            val vdrRpuProfile = br.readBits(4)
            br.readBits(4) // vdr_rpu_level
            val vdrSeqInfoPresent = br.readBit() == 1

            if (vdrSeqInfoPresent) {
                br.readBit() // chroma_resampling_explicit_filter_flag
                seqCoefDataType = br.readBits(2)
                if (seqCoefDataType == 0) {
                    seqCoefLog2Denom = br.readUe().coerceIn(1, 30)
                }
                br.readBits(2) // vdr_rpu_normalized_idc
                seqBlVideoFullRange = br.readBit() == 1
                if ((rpuFormat and 0x700) == 0) {
                    seqBlBitDepth = (br.readUe() + 8).coerceIn(8, 16)
                    val elBitDepthRaw = br.readUe()
                    seqElBitDepth = ((elBitDepthRaw and 0xFF) + 8).coerceIn(8, 16)
                    seqVdrBitDepth = (br.readUe() + 8).coerceIn(8, 16)
                    br.readBit()   // spatial_resampling_filter_flag
                    val reserved3 = br.readBits(3) // reserved_zero_3bits (1 == compressed DM data)
                    seqCompressedDmData = (reserved3 == 1)
                    br.readBit()   // el_spatial_resampling_filter_flag
                    seqDisableResidualFlag = br.readBit() == 1
                }
            }

            val vdrDmMetadataPresent = br.readBit() == 1
            val usePrevVdrRpu = br.readBit() == 1

            var lut = lastValidMetadata.lutRgbInterleaved
            var isIdentityLut = lastValidMetadata.hasIdentityLut
            var mmrFlags = lastValidMetadata.mmrFlags
            var mmrPackedRow = lastValidMetadata.mmrPackedRow

            if (usePrevVdrRpu) {
                val prevVdrRpuId = br.readUe()
                vdrIdCurveCache[prevVdrRpuId]?.let { cached ->
                    lut = cached.lut
                    isIdentityLut = cached.isIdentity
                    mmrFlags = cached.mmrFlags
                    mmrPackedRow = cached.mmrPackedRow
                }
            } else if (br.bitsRemaining() > 16) {
                val vdrRpuId = br.readUe()
                br.readUe() // mapping_color_space
                br.readUe() // mapping_chroma_format_idc

                val built = parseMappingAndBuildCurve(
                    br = br,
                    rpuFormat = rpuFormat,
                    disableResidualFlag = seqDisableResidualFlag,
                    blBitDepth = seqBlBitDepth,
                    elBitDepth = seqElBitDepth,
                    coefDataType = seqCoefDataType,
                    coefLog2Denom = seqCoefLog2Denom
                )
                if (built != null) {
                    lut = built.lut
                    isIdentityLut = built.isIdentity
                    mmrFlags = built.mmrFlags
                    mmrPackedRow = built.mmrPackedRow
                    vdrIdCurveCache[vdrRpuId] = built
                }
            }

            var nonlinearOffset = lastValidMetadata.nonlinearOffset
            var nonlinearMatrix = lastValidMetadata.nonlinearMatrix
            var linearMatrix = lastValidMetadata.linearMatrix
            var signalColorSpace = lastValidMetadata.signalColorSpace
            var sourceMinPq = lastValidMetadata.sourceMinPq
            var sourceMaxPq = lastValidMetadata.sourceMaxPq
            var sceneMinPq = lastValidMetadata.sceneMinPq
            var sceneMaxPq = lastValidMetadata.sceneMaxPq
            var sceneAvgPq = lastValidMetadata.sceneAvgPq
            var l6MaxMastering = lastValidMetadata.l6MaxMasteringNits
            var l6MaxCll = lastValidMetadata.l6MaxCllNits
            var l6MaxFall = lastValidMetadata.l6MaxFallNits
            var sceneRefresh = false

            val minDmBits = if (seqCompressedDmData) 12 else 200
            if (vdrDmMetadataPresent && br.bitsRemaining() > minDmBits) {
                val dmParsed = parseDmMetadata(br, compressed = seqCompressedDmData)
                if (dmParsed != null) {
                    nonlinearOffset = dmParsed.nonlinearOffset
                    nonlinearMatrix = dmParsed.nonlinearMatrix
                    linearMatrix = dmParsed.linearMatrix
                    signalColorSpace = dmParsed.signalColorSpace
                    sourceMinPq = dmParsed.sourceMinPq
                    sourceMaxPq = dmParsed.sourceMaxPq
                    sceneMinPq = dmParsed.sceneMinPq
                    sceneMaxPq = dmParsed.sceneMaxPq
                    sceneAvgPq = dmParsed.sceneAvgPq
                    l6MaxMastering = dmParsed.l6MaxMasteringNits
                    l6MaxCll = dmParsed.l6MaxCllNits
                    l6MaxFall = dmParsed.l6MaxFallNits
                    sceneRefresh = dmParsed.sceneRefreshFlag
                }
            }

            val prev = lastValidMetadata
            val reusedOffset = reuseOrCopyArray(prev.nonlinearOffset, nonlinearOffset)
            val reusedNlMat = reuseOrCopyArray(prev.nonlinearMatrix, nonlinearMatrix)
            val reusedNlCol = if (reusedNlMat === prev.nonlinearMatrix) prev.nonlinearColMajor else DoviColorMatrices.toColumnMajor(reusedNlMat)
            val reusedLinMat = reuseOrCopyArray(prev.linearMatrix, linearMatrix)
            val reusedLinCol = if (reusedLinMat === prev.linearMatrix) prev.linearColMajor else DoviColorMatrices.toColumnMajor(reusedLinMat)

            parsedFrameCount++
            DoviFrameMetadata(
                ptsUs = ptsUs,
                vdrRpuProfile = vdrRpuProfile,
                signalColorSpace = signalColorSpace,
                blBitDepth = seqBlBitDepth,
                sceneRefreshFlag = sceneRefresh,
                hasIdentityLut = isIdentityLut,
                lutRgbInterleaved = lut,
                mmrFlags = mmrFlags,
                mmrPackedRow = mmrPackedRow,
                nonlinearOffset = reusedOffset,
                nonlinearMatrix = reusedNlMat,
                linearMatrix = reusedLinMat,
                sourceMinPq = sourceMinPq,
                sourceMaxPq = sourceMaxPq,
                sceneMinPq = sceneMinPq,
                sceneMaxPq = sceneMaxPq,
                sceneAvgPq = sceneAvgPq,
                nonlinearColMajor = reusedNlCol,
                linearColMajor = reusedLinCol,
                l6MaxMasteringNits = l6MaxMastering,
                l6MaxCllNits = l6MaxCll,
                l6MaxFallNits = l6MaxFall
            ).also { lastValidMetadata = it }
        }.getOrElse {
            copyWithPts(lastValidMetadata, ptsUs)
        }
    }

    private fun copyWithPts(src: DoviFrameMetadata, ptsUs: Long): DoviFrameMetadata {
        return DoviFrameMetadata(
            ptsUs = ptsUs,
            vdrRpuProfile = src.vdrRpuProfile,
            signalColorSpace = src.signalColorSpace,
            blBitDepth = src.blBitDepth,
            sceneRefreshFlag = false,
            hasIdentityLut = src.hasIdentityLut,
            lutRgbInterleaved = src.lutRgbInterleaved,
            mmrFlags = src.mmrFlags,
            mmrPackedRow = src.mmrPackedRow,
            nonlinearOffset = src.nonlinearOffset,
            nonlinearMatrix = src.nonlinearMatrix,
            linearMatrix = src.linearMatrix,
            sourceMinPq = src.sourceMinPq,
            sourceMaxPq = src.sourceMaxPq,
            sceneMinPq = src.sceneMinPq,
            sceneMaxPq = src.sceneMaxPq,
            sceneAvgPq = src.sceneAvgPq,
            nonlinearColMajor = src.nonlinearColMajor,
            linearColMajor = src.linearColMajor,
            l6MaxMasteringNits = src.l6MaxMasteringNits,
            l6MaxCllNits = src.l6MaxCllNits,
            l6MaxFallNits = src.l6MaxFallNits
        )
    }

    private fun parseMappingAndBuildCurve(
        br: RbspBitReader,
        rpuFormat: Int,
        disableResidualFlag: Boolean,
        blBitDepth: Int,
        elBitDepth: Int,
        coefDataType: Int,
        coefLog2Denom: Int
    ): BuiltMappingCurve? {
        val maxBl = ((1 shl blBitDepth) - 1).toFloat()
        val pivotsPerCmp = Array(3) { floatArrayOf(0f, 1f) }
        var curveSig = -3750763034362895579L

        for (cmp in 0..2) {
            val numPivotsMinus2 = br.readUe()
            if (numPivotsMinus2 > 16) return null
            val numPivots = numPivotsMinus2 + 2
            val pivots = FloatArray(numPivots)
            var acc = 0
            for (p in 0 until numPivots) {
                acc += br.readBits(blBitDepth)
                pivots[p] = (acc.toFloat() / maxBl).coerceIn(0f, 1f)
                curveSig = (curveSig xor acc.toLong()) * 1099511628211L
            }
            pivotsPerCmp[cmp] = pivots
        }

        var nlqMethodIdc = -1
        if ((rpuFormat and 0x700) == 0 && !disableResidualFlag) {
            nlqMethodIdc = br.readBits(3)
            br.readBits(blBitDepth)
            br.readBits(blBitDepth)
        }

        br.readUe() // num_x_partitions_minus1
        br.readUe() // num_y_partitions_minus1

        val allPolyCoeffs = Array(3) { cmp ->
            val numPieces = (pivotsPerCmp[cmp].size - 1).coerceAtLeast(1)
            Array(numPieces) { floatArrayOf(0f, 1f, 0f) }
        }

        var anyChannelMmr = false
        val mmrFlags = IntArray(3)
        // Store raw MMR pieces per channel: [piece][23 floats: order, c0, 21 weights]
        val mmrPiecesPerCmp = arrayOfNulls<Array<FloatArray>>(3)

        for (cmp in 0..2) {
            val pivots = pivotsPerCmp[cmp]
            val numPieces = (pivots.size - 1).coerceAtLeast(1)
            val polyCoeffs = allPolyCoeffs[cmp]
            val linearEndpoints = FloatArray(numPieces + 1)
            var hasDeferredLinearPieces = false
            val isLinearPiece = BooleanArray(numPieces)

            for (piece in 0 until numPieces) {
                val mappingIdc = br.readUe()
                curveSig = (curveSig xor mappingIdc.toLong()) * 1099511628211L

                if (mappingIdc == 0) {
                    val polyOrderMinus1 = br.readUe().coerceIn(0, 1)
                    val polyOrder = polyOrderMinus1 + 1
                    val linearInterpFlag = if (polyOrder == 1) br.readBit() == 1 else false

                    if (linearInterpFlag) {
                        // ETSI GS CCM 001: each piece reads endpoint[piece], and ONLY the last piece also reads endpoint[piece + 1]
                        linearEndpoints[piece] = readUnsignedFixedOrFloatCoef(br, coefDataType, coefLog2Denom)
                        if (piece == numPieces - 1) {
                            linearEndpoints[piece + 1] = readUnsignedFixedOrFloatCoef(br, coefDataType, coefLog2Denom)
                        }
                        isLinearPiece[piece] = true
                        hasDeferredLinearPieces = true
                    } else {
                        val c = FloatArray(polyOrder + 1)
                        for (k in 0..polyOrder) {
                            c[k] = readFixedOrFloatCoef(br, coefDataType, coefLog2Denom)
                        }
                        polyCoeffs[piece] = c
                    }

                    for (cf in polyCoeffs[piece]) {
                        curveSig = (curveSig xor java.lang.Float.floatToRawIntBits(cf).toLong()) * 1099511628211L
                    }
                } else if (mappingIdc == 1) {
                    anyChannelMmr = true
                    mmrFlags[cmp] = 1
                    val mmrOrderMinus1 = br.readBits(2)
                    val mmrOrder = (mmrOrderMinus1 + 1).coerceIn(1, 3)
                    val mmrArr = mmrPiecesPerCmp[cmp] ?: Array(numPieces) { FloatArray(23) }.also {
                        mmrPiecesPerCmp[cmp] = it
                    }
                    val pData = mmrArr[piece]
                    pData[0] = mmrOrder.toFloat()
                    pData[1] = readFixedOrFloatCoef(br, coefDataType, coefLog2Denom) // c0 constant
                    curveSig = (curveSig xor java.lang.Float.floatToRawIntBits(pData[1]).toLong()) * 1099511628211L

                    for (ord in 1..mmrOrder) {
                        val baseIdx = 2 + (ord - 1) * 7
                        for (t in 0 until 7) {
                            val w = readFixedOrFloatCoef(br, coefDataType, coefLog2Denom)
                            pData[baseIdx + t] = w
                            curveSig = (curveSig xor java.lang.Float.floatToRawIntBits(w).toLong()) * 1099511628211L
                        }
                    }
                } else {
                    return null
                }
            }
            if (hasDeferredLinearPieces) {
                for (piece in 0 until numPieces) {
                    if (!isLinearPiece[piece]) continue
                    val y0 = linearEndpoints[piece]
                    val y1 = linearEndpoints[piece + 1]
                    val x0 = pivots[piece]
                    val x1 = pivots[piece + 1]
                    val dx = (x1 - x0).coerceAtLeast(1e-5f)
                    val slope = (y1 - y0) / dx
                    val intercept = y0 - slope * x0
                    polyCoeffs[piece] = floatArrayOf(intercept, slope, 0f)
                    curveSig = (curveSig xor java.lang.Float.floatToRawIntBits(intercept).toLong()) * 1099511628211L
                    curveSig = (curveSig xor java.lang.Float.floatToRawIntBits(slope).toLong()) * 1099511628211L
                }
            }
        }

        if (nlqMethodIdc >= 0) {
            for (cmp in 0..2) {
                br.readBits(elBitDepth)
                readUnsignedFixedOrFloatCoef(br, coefDataType, coefLog2Denom)
                if (nlqMethodIdc == 0) {
                    readUnsignedFixedOrFloatCoef(br, coefDataType, coefLog2Denom)
                    readUnsignedFixedOrFloatCoef(br, coefDataType, coefLog2Denom)
                }
            }
        }

        signatureCurveCache[curveSig]?.let { return it }

        val lut = FloatArray(DoviColorMatrices.LUT_SIZE * 3)
        var isApproxIdentity = !anyChannelMmr

        for (cmp in 0..2) {
            if (mmrFlags[cmp] == 1) {
                for (idx in 0 until DoviColorMatrices.LUT_SIZE) {
                    lut[idx * 3 + cmp] = idx.toFloat() / (DoviColorMatrices.LUT_SIZE - 1).toFloat()
                }
                continue
            }
            val pivots = pivotsPerCmp[cmp]
            val numPieces = (pivots.size - 1).coerceAtLeast(1)
            val polyCoeffs = allPolyCoeffs[cmp]

            for (idx in 0 until DoviColorMatrices.LUT_SIZE) {
                val x = idx.toFloat() / (DoviColorMatrices.LUT_SIZE - 1).toFloat()
                var pieceIdx = 0
                while (pieceIdx + 1 < numPieces && x > pivots[pieceIdx + 1]) {
                    pieceIdx++
                }
                val coeffs = polyCoeffs[pieceIdx]
                var y = 0f
                var xp = 1f
                for (c in coeffs) {
                    y += c * xp
                    xp *= x
                }
                val clamped = y.coerceIn(0f, 1f)
                // Strict < 0.5 of a 10-bit step so subtle RPU reshaping polynomials are never skipped
                if (abs(clamped - x) > 0.0004f) {
                    isApproxIdentity = false
                }
                lut[idx * 3 + cmp] = clamped
            }
        }

        // Pack full 8-piece 3D MMR coefficients into dedicated 256x1 RGBA32F layout (1024 floats = 4 KB)
        val mmrPacked: FloatArray? = if (anyChannelMmr) {
            val row = FloatArray(DoviColorMatrices.MMR_FLOATS)
            for (cmp in 0..2) {
                if (mmrFlags[cmp] == 0) continue
                val mmrPieces = mmrPiecesPerCmp[cmp] ?: continue
                val pivots = pivotsPerCmp[cmp]
                val cappedPieces = (pivots.size - 1).coerceIn(1, 8)
                val chBaseFloat = cmp * 64 * 4

                row[chBaseFloat + 0] = cappedPieces.toFloat()
                row[chBaseFloat + 1] = pivots.getOrElse(0) { 0f }
                row[chBaseFloat + 2] = pivots.getOrElse(1) { 1f }
                row[chBaseFloat + 3] = pivots.getOrElse(2) { 1f }
                row[chBaseFloat + 4] = pivots.getOrElse(3) { 1f }
                row[chBaseFloat + 5] = pivots.getOrElse(4) { 1f }
                row[chBaseFloat + 6] = pivots.getOrElse(5) { 1f }
                row[chBaseFloat + 7] = pivots.getOrElse(6) { 1f }
                row[chBaseFloat + 8] = pivots.getOrElse(7) { 1f }
                row[chBaseFloat + 9] = pivots.getOrElse(8) { 1f }

                for (p in 0 until cappedPieces) {
                    val pSrc = mmrPieces[p]
                    val pFloat = chBaseFloat + (3 + p * 7) * 4
                    if (pSrc[0] < 1f) {
                        val polyC = allPolyCoeffs[cmp].getOrNull(p)
                        val c0 = polyC?.getOrElse(0) { 0f } ?: 0f
                        val c1 = polyC?.getOrElse(1) { 1f } ?: 1f
                        val c2 = polyC?.getOrElse(2) { 0f } ?: 0f
                        val hasQuad = abs(c2) > 1e-7f
                        row[pFloat + 0] = 1f
                        row[pFloat + 1] = if (hasQuad) 2f else 1f
                        row[pFloat + 2] = c0
                        val dstOrd1 = pFloat + 4
                        row[dstOrd1 + cmp] = c1
                        if (hasQuad) {
                            val dstOrd2 = pFloat + 12
                            row[dstOrd2 + cmp] = c2
                        }
                        continue
                    }
                    row[pFloat + 0] = 1f
                    row[pFloat + 1] = pSrc[0]
                    row[pFloat + 2] = pSrc[1]
                    for (ord in 0..2) {
                        val srcOrd = 2 + ord * 7
                        val dstOrd = pFloat + (1 + ord * 2) * 4
                        row[dstOrd + 0] = pSrc[srcOrd + 0]
                        row[dstOrd + 1] = pSrc[srcOrd + 1]
                        row[dstOrd + 2] = pSrc[srcOrd + 2]
                        row[dstOrd + 3] = pSrc[srcOrd + 3]
                        row[dstOrd + 4] = pSrc[srcOrd + 4]
                        row[dstOrd + 5] = pSrc[srcOrd + 5]
                        row[dstOrd + 6] = pSrc[srcOrd + 6]
                    }
                }
            }
            row
        } else null

        val built = BuiltMappingCurve(
            lut = lut,
            isIdentity = isApproxIdentity,
            mmrFlags = if (anyChannelMmr) mmrFlags else DoviFrameMetadata.NO_MMR_FLAGS,
            mmrPackedRow = mmrPacked
        )
        signatureCurveCache[curveSig] = built
        return built
    }

    private fun readFixedOrFloatCoef(br: RbspBitReader, coefDataType: Int, coefLog2Denom: Int): Float {
        return if (coefDataType == 0) {
            val intPart = br.readSe()
            val fracBits = br.readBitsLong(coefLog2Denom)
            val scale = (1L shl coefLog2Denom).toDouble()
            (intPart.toDouble() + fracBits.toDouble() / scale).toFloat()
        } else {
            java.lang.Float.intBitsToFloat(br.readBits(32))
        }
    }

    private fun readUnsignedFixedOrFloatCoef(br: RbspBitReader, coefDataType: Int, coefLog2Denom: Int): Float {
        return if (coefDataType == 0) {
            val intPart = br.readUe()
            val fracBits = br.readBitsLong(coefLog2Denom)
            val scale = (1L shl coefLog2Denom).toDouble()
            (intPart.toDouble() + fracBits.toDouble() / scale).toFloat()
        } else {
            java.lang.Float.intBitsToFloat(br.readBits(32))
        }
    }

    private class DmParsedData(
        val sceneRefreshFlag: Boolean,
        val nonlinearOffset: FloatArray,
        val nonlinearMatrix: FloatArray,
        val linearMatrix: FloatArray,
        val signalColorSpace: Int,
        val sourceMinPq: Int,
        val sourceMaxPq: Int,
        val sceneMinPq: Int,
        val sceneMaxPq: Int,
        val sceneAvgPq: Int,
        val l6MaxMasteringNits: Float = 0f,
        val l6MaxCllNits: Float = 0f,
        val l6MaxFallNits: Float = 0f
    )

    private fun parseDmMetadata(br: RbspBitReader, compressed: Boolean): DmParsedData? {
        br.readUe() // affected_dm_metadata_id
        br.readUe() // current_dm_metadata_id
        val sceneRefresh = br.readUe() > 0

        val prev = lastValidMetadata
        var finalOffset = prev.nonlinearOffset
        var finalNonLinear = prev.nonlinearMatrix
        var finalLinear = prev.linearMatrix
        var signalColorSpace = prev.signalColorSpace
        var sourceMinPq = prev.sourceMinPq
        var sourceMaxPq = prev.sourceMaxPq

        if (!compressed) {
            val yccToRgb = dmYccToRgbScratch
            for (i in 0 until 9) {
                yccToRgb[i] = br.readSignedBits(16) / 8192f
            }

            // ETSI GS CCM 001: ycc_to_rgb_offset is fixed Q4.28 unsigned (denominator = 1 << 28)
            val yccOffset = dmYccOffsetScratch
            val offsetDenom = (1L shl 28).toDouble()
            for (i in 0 until 3) {
                val rawOff = br.readBitsLong(32)
                yccOffset[i] = (rawOff.toDouble() / offsetDenom).toFloat()
            }

            val rgbToLms = dmRgbToLmsScratch
            for (i in 0 until 9) {
                rgbToLms[i] = br.readSignedBits(16) / 16384f
            }

            br.readBits(16) // signal_eotf
            br.readBits(16) // signal_eotf_param0
            br.readBits(16) // signal_eotf_param1
            br.readBitsLong(32) // signal_eotf_param2
            br.readBits(5)  // signal_bit_depth
            signalColorSpace = br.readBits(2) // 0=YCbCr, 1=RGB, 2=IPT
            br.readBits(2)  // signal_chroma_format
            br.readBits(2)  // signal_full_range_flag
            sourceMinPq = br.readBits(12)
            sourceMaxPq = br.readBits(12)
            br.readBits(10) // source_diagonal

            val nonLinValid = yccToRgb.all { it in -4.0f..4.0f } &&
                yccToRgb[0] in 0.4f..1.6f &&
                yccToRgb[3] in 0.4f..1.6f &&
                yccToRgb[6] in 0.4f..1.6f

            val offsetValid = yccOffset[0] in 0.0f..0.15f &&
                yccOffset[1] in 0.40f..0.60f &&
                yccOffset[2] in 0.40f..0.60f

            val linTrace = rgbToLms[0] + rgbToLms[4] + rgbToLms[8]
            val linValid = rgbToLms.all { it in -2.5f..2.5f } && linTrace in 1.2f..4.2f

            finalOffset = if (offsetValid) {
                yccOffset
            } else if (signalColorSpace == 2) {
                DoviColorMatrices.DEFAULT_IPT_OFFSET
            } else {
                DoviColorMatrices.DEFAULT_YCC_LIMITED_OFFSET
            }
            finalNonLinear = if (nonLinValid) yccToRgb else DoviColorMatrices.IPTPQC2_TO_LMS
            finalLinear = if (linValid) {
                rgbToLms
            } else if (signalColorSpace == 2) {
                DoviColorMatrices.INVERSE_CROSSTALK_C2
            } else {
                DoviColorMatrices.BT2020_TO_LMS_HPE
            }
        }

        var l1Min = if (compressed) prev.sceneMinPq else sourceMinPq
        var l1Max = if (compressed) prev.sceneMaxPq else sourceMaxPq
        var l1Avg = if (compressed) prev.sceneAvgPq else 2048
        var l6MaxMastering = prev.l6MaxMasteringNits
        var l6MaxCll = prev.l6MaxCllNits
        var l6MaxFall = prev.l6MaxFallNits

        if (br.bitsRemaining() >= 8) {
            val numExtBlocks = br.readUe().coerceAtMost(32)
            if (numExtBlocks > 0) {
                while ((br.totalBits - br.bitsRemaining()) % 8 != 0 && br.bitsRemaining() > 0) {
                    br.readBit()
                }
            }
            for (b in 0 until numExtBlocks) {
                if (br.bitsRemaining() < 16) break
                val extLengthBytes = br.readUe()
                val extLevel = br.readBits(8)
                val extBitsTotal = extLengthBytes * 8
                if (extLevel == 1 && extLengthBytes >= 5 && br.bitsRemaining() >= 36) {
                    l1Min = br.readBits(12)
                    l1Max = br.readBits(12)
                    l1Avg = br.readBits(12)
                    val remainingExtBits = (extBitsTotal - 36).coerceAtLeast(0)
                    for (skip in 0 until remainingExtBits) {
                        if (br.bitsRemaining() <= 0) break
                        br.readBit()
                    }
                } else if (extLevel == 6 && extLengthBytes >= 8 && br.bitsRemaining() >= 64) {
                    val maxMdcv = br.readBits(16)
                    br.readBits(16) // min_display_mastering_luminance
                    val maxCll = br.readBits(16)
                    val maxFall = br.readBits(16)
                    if (maxMdcv in 100..10000) l6MaxMastering = maxMdcv.toFloat()
                    if (maxCll in 100..10000) l6MaxCll = maxCll.toFloat()
                    if (maxFall in 10..10000) l6MaxFall = maxFall.toFloat()
                    val remainingExtBits = (extBitsTotal - 64).coerceAtLeast(0)
                    for (skip in 0 until remainingExtBits) {
                        if (br.bitsRemaining() <= 0) break
                        br.readBit()
                    }
                } else {
                    for (skip in 0 until extBitsTotal) {
                        if (br.bitsRemaining() <= 0) break
                        br.readBit()
                    }
                }
            }
        }

        return DmParsedData(
            sceneRefreshFlag = sceneRefresh,
            nonlinearOffset = finalOffset,
            nonlinearMatrix = finalNonLinear,
            linearMatrix = finalLinear,
            signalColorSpace = signalColorSpace,
            sourceMinPq = sourceMinPq,
            sourceMaxPq = sourceMaxPq,
            sceneMinPq = l1Min,
            sceneMaxPq = l1Max,
            sceneAvgPq = l1Avg,
            l6MaxMasteringNits = l6MaxMastering,
            l6MaxCllNits = l6MaxCll,
            l6MaxFallNits = l6MaxFall
        )
    }
}
