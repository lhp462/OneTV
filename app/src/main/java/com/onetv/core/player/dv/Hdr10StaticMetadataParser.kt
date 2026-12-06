package com.onetv.core.player.dv

import androidx.compose.runtime.Immutable

/**
 * Parsed HDR10 static mastering & content light-level metadata (CTA-861.3 / ITU-T H.265 SEI 137 & 144).
 * Allows GPU SDR tone-mapping to adapt to the real content peak (e.g. 500-nit anime HDR10 vs
 * 1000-nit or 4000-nit theatrical HDR10) instead of blindly assuming 1000 nits.
 */
@Immutable
data class Hdr10StaticMetadata(
    val maxMasteringNits: Float = 0f,
    val minMasteringNits: Float = 0f,
    val maxCllNits: Float = 0f,
    val maxFallNits: Float = 0f
) {
    val hasValidData: Boolean
        get() = maxCllNits > 0f || maxMasteringNits > 0f

    /**
     * Merges container metadata (MP4/MKV boxes) with in-band HEVC SEI metadata, keeping any
     * non-zero values discovered from either source.
     */
    fun mergeWith(other: Hdr10StaticMetadata?): Hdr10StaticMetadata {
        if (other == null) return this
        return Hdr10StaticMetadata(
            maxMasteringNits = if (maxMasteringNits > 0f) maxMasteringNits else other.maxMasteringNits,
            minMasteringNits = if (minMasteringNits > 0f) minMasteringNits else other.minMasteringNits,
            maxCllNits = if (maxCllNits > 0f) maxCllNits else other.maxCllNits,
            maxFallNits = if (maxFallNits > 0f) maxFallNits else other.maxFallNits
        )
    }

    /**
     * Computes a realistic, libplacebo-aligned effective source peak luminance (nits) for BT.2390
     * SDR tone-mapping:
     * - Trusts valid MaxCLL (250..10000 nits) unless blatantly corrupted (> 1.5x mastering peak).
     * - Falls back to MasteringDisplay max luminance, softly capping unflagged 4000-nit containers
     *   at 1600 nits so normal 600–1000 nit scenes do not become overly dim.
     * - Defaults to 850 nits when neither MaxCLL nor MasteringDisplay is present.
     */
    fun effectiveTonemapPeakNits(): Float {
        val validMaster = maxMasteringNits in 300f..10000f
        val validCll = maxCllNits in 250f..10000f
        if (validCll) {
            if (validMaster && maxCllNits > maxMasteringNits * 1.5f) {
                return maxMasteringNits.coerceIn(400f, 4000f)
            }
            return maxCllNits.coerceIn(380f, 4000f)
        }
        if (validMaster) {
            return when {
                maxMasteringNits <= 1200f -> (maxMasteringNits * 0.90f).coerceIn(450f, 1080f)
                else -> 1600f
            }
        }
        return DEFAULT_FALLBACK_PEAK_NITS
    }

    companion object {
        const val DEFAULT_FALLBACK_PEAK_NITS = 850f
    }
}

object Hdr10StaticMetadataParser {

    /**
     * Parses Media3 / Android 25-byte CTA-861.3 Static Metadata Type 1 payload (`ColorInfo.hdrStaticInfo`).
     */
    fun parseCta861StaticInfo(hdrStaticInfo: ByteArray?): Hdr10StaticMetadata? {
        if (hdrStaticInfo == null || hdrStaticInfo.size < 25) return null
        // Byte 0 is Static Metadata Descriptor ID (0 = Type 1)
        if ((hdrStaticInfo[0].toInt() and 0xFF) != 0) return null
        val maxMaster = readLeUint16(hdrStaticInfo, 17).toFloat()
        val minMasterRaw = readLeUint16(hdrStaticInfo, 19)
        val maxCll = readLeUint16(hdrStaticInfo, 21).toFloat()
        val maxFall = readLeUint16(hdrStaticInfo, 23).toFloat()
        val meta = Hdr10StaticMetadata(
            maxMasteringNits = if (maxMaster in 100f..10000f) maxMaster else 0f,
            minMasteringNits = minMasterRaw / 10000f,
            maxCllNits = if (maxCll in 100f..10000f) maxCll else 0f,
            maxFallNits = if (maxFall in 10f..10000f) maxFall else 0f
        )
        return meta.takeIf { it.hasValidData }
    }

    /**
     * Scans `Format.initializationData` (hvcC box or Annex-B parameter sets) for embedded HEVC
     * PREFIX_SEI NAL units carrying MDCV (137) or CLLI (144).
     */
    fun parseHvccInitData(initData: List<ByteArray>): Hdr10StaticMetadata? {
        var result: Hdr10StaticMetadata? = null
        for (block in initData) {
            if (block.size < 6) continue
            // Case 1: ISO BMFF hvcC record (configurationVersion == 1, at least 23 bytes)
            if ((block[0].toInt() and 0xFF) == 1 && block.size >= 23) {
                val parsed = parseHvccBox(block)
                if (parsed != null) {
                    result = result?.mergeWith(parsed) ?: parsed
                }
            }
            // Case 2: Annex-B stream in initData (0x00 0x00 0x01 or 0x00 0x00 0x00 0x01)
            val annexB = parseAnnexBHevcSei(block, 0, block.size)
            if (annexB != null) {
                result = result?.mergeWith(annexB) ?: annexB
            }
        }
        return result?.takeIf { it.hasValidData }
    }

    /**
     * Scans a length-prefixed (HVCC) or Annex-B HEVC access unit for PREFIX_SEI (NAL type 39)
     * containing Mastering Display Colour Volume (137) and Content Light Level Info (144).
     * Never mutates [buffer].
     */
    fun parseHevcAccessUnitSei(
        buffer: ByteArray,
        offset: Int,
        length: Int,
        nalLengthSize: Int
    ): Hdr10StaticMetadata? {
        if (length < 8 || offset < 0 || offset + length > buffer.size) return null
        val end = offset + length

        // Check for Annex-B start code at beginning of access unit
        if (length >= 4 &&
            buffer[offset].toInt() == 0 && buffer[offset + 1].toInt() == 0 &&
            (buffer[offset + 2].toInt() == 1 ||
                (buffer[offset + 2].toInt() == 0 && buffer[offset + 3].toInt() == 1))
        ) {
            return parseAnnexBHevcSei(buffer, offset, length)
        }

        val lenSize = nalLengthSize.coerceIn(1, 4)
        var pos = offset
        var result: Hdr10StaticMetadata? = null
        while (pos + lenSize + 2 <= end) {
            var nalLen = 0
            for (i in 0 until lenSize) {
                nalLen = (nalLen shl 8) or (buffer[pos + i].toInt() and 0xFF)
            }
            pos += lenSize
            if (nalLen <= 2 || pos + nalLen > end) break
            val nalType = (buffer[pos].toInt() shr 1) and 0x3F
            if (nalType == HEVC_NAL_PREFIX_SEI) {
                val parsed = parsePrefixSeiNalPayload(buffer, pos + 2, nalLen - 2)
                if (parsed != null) {
                    result = result?.mergeWith(parsed) ?: parsed
                }
            }
            pos += nalLen
        }
        return result?.takeIf { it.hasValidData }
    }

    private fun parseHvccBox(hvcc: ByteArray): Hdr10StaticMetadata? {
        val numArrays = hvcc[22].toInt() and 0xFF
        var pos = 23
        var result: Hdr10StaticMetadata? = null
        for (a in 0 until numArrays) {
            if (pos + 3 > hvcc.size) break
            val nalType = hvcc[pos].toInt() and 0x3F
            val numNalus = readBeUint16(hvcc, pos + 1)
            pos += 3
            for (n in 0 until numNalus) {
                if (pos + 2 > hvcc.size) return result
                val nalLen = readBeUint16(hvcc, pos)
                pos += 2
                if (nalLen <= 0 || pos + nalLen > hvcc.size) return result
                if (nalType == HEVC_NAL_PREFIX_SEI && nalLen > 2) {
                    val parsed = parsePrefixSeiNalPayload(hvcc, pos + 2, nalLen - 2)
                    if (parsed != null) {
                        result = result?.mergeWith(parsed) ?: parsed
                    }
                }
                pos += nalLen
            }
        }
        return result
    }

    private fun parseAnnexBHevcSei(buf: ByteArray, offset: Int, length: Int): Hdr10StaticMetadata? {
        val end = offset + length
        var pos = offset
        var result: Hdr10StaticMetadata? = null

        while (pos + 4 < end) {
            val scStart = findStartCode(buf, pos, end)
            if (scStart < 0) break
            val scLen = if (scStart + 3 < end && buf[scStart + 2].toInt() == 0 && buf[scStart + 3].toInt() == 1) 4 else 3
            val nalStart = scStart + scLen
            if (nalStart + 2 >= end) break
            val nextSc = findStartCode(buf, nalStart, end)
            val nalEnd = if (nextSc >= 0) nextSc else end
            val nalType = (buf[nalStart].toInt() shr 1) and 0x3F
            if (nalType == HEVC_NAL_PREFIX_SEI && nalEnd - nalStart > 2) {
                val parsed = parsePrefixSeiNalPayload(buf, nalStart + 2, nalEnd - nalStart - 2)
                if (parsed != null) {
                    result = result?.mergeWith(parsed) ?: parsed
                }
            }
            pos = nalEnd
        }
        return result
    }

    private fun findStartCode(buf: ByteArray, from: Int, end: Int): Int {
        var i = from
        while (i + 3 <= end) {
            if (buf[i].toInt() == 0 && buf[i + 1].toInt() == 0) {
                if (buf[i + 2].toInt() == 1) return i
                if (i + 3 < end && buf[i + 2].toInt() == 0 && buf[i + 3].toInt() == 1) return i
            }
            i++
        }
        return -1
    }

    private fun parsePrefixSeiNalPayload(buf: ByteArray, offset: Int, length: Int): Hdr10StaticMetadata? {
        // Remove H.265 emulation prevention bytes (0x00 0x00 0x03 -> 0x00 0x00)
        val rbsp = ByteArray(length)
        var outLen = 0
        var zeros = 0
        val end = offset + length
        for (i in offset until end) {
            val b = buf[i]
            val bi = b.toInt() and 0xFF
            if (zeros >= 2 && bi == 0x03) {
                zeros = 0
                continue
            }
            rbsp[outLen++] = b
            zeros = if (bi == 0x00) zeros + 1 else 0
        }

        var pos = 0
        var maxMaster = 0f
        var minMaster = 0f
        var maxCll = 0f
        var maxFall = 0f

        while (pos < outLen) {
            // Trailing rbsp_trailing_bits (0x80)
            if ((rbsp[pos].toInt() and 0xFF) == 0x80 && pos == outLen - 1) break

            var payloadType = 0
            while (pos < outLen && (rbsp[pos].toInt() and 0xFF) == 0xFF) {
                payloadType += 255
                pos++
            }
            if (pos >= outLen) break
            payloadType += (rbsp[pos++].toInt() and 0xFF)

            var payloadSize = 0
            while (pos < outLen && (rbsp[pos].toInt() and 0xFF) == 0xFF) {
                payloadSize += 255
                pos++
            }
            if (pos >= outLen) break
            payloadSize += (rbsp[pos++].toInt() and 0xFF)

            if (payloadSize < 0 || pos + payloadSize > outLen) break

            when (payloadType) {
                SEI_TYPE_MASTERING_DISPLAY_COLOUR_VOLUME -> {
                    if (payloadSize >= 24) {
                        val maxLumRaw = readBeUint32(rbsp, pos + 16)
                        val minLumRaw = readBeUint32(rbsp, pos + 20)
                        val parsedMax = maxLumRaw / 10000.0f
                        if (parsedMax in 100f..10000f) {
                            maxMaster = parsedMax
                            minMaster = minLumRaw / 10000.0f
                        }
                    }
                }
                SEI_TYPE_CONTENT_LIGHT_LEVEL_INFO -> {
                    if (payloadSize >= 4) {
                        val cll = readBeUint16(rbsp, pos).toFloat()
                        val fall = readBeUint16(rbsp, pos + 2).toFloat()
                        if (cll in 100f..10000f) maxCll = cll
                        if (fall in 10f..10000f) maxFall = fall
                    }
                }
            }
            pos += payloadSize
        }

        val meta = Hdr10StaticMetadata(
            maxMasteringNits = maxMaster,
            minMasteringNits = minMaster,
            maxCllNits = maxCll,
            maxFallNits = maxFall
        )
        return meta.takeIf { it.hasValidData }
    }

    private fun readLeUint16(b: ByteArray, o: Int): Int {
        return (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    }

    private fun readBeUint16(b: ByteArray, o: Int): Int {
        return ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    }

    private fun readBeUint32(b: ByteArray, o: Int): Long {
        return (((b[o].toLong() and 0xFFL) shl 24) or
            ((b[o + 1].toLong() and 0xFFL) shl 16) or
            ((b[o + 2].toLong() and 0xFFL) shl 8) or
            (b[o + 3].toLong() and 0xFFL))
    }

    private const val HEVC_NAL_PREFIX_SEI = 39
    private const val SEI_TYPE_MASTERING_DISPLAY_COLOUR_VOLUME = 137
    private const val SEI_TYPE_CONTENT_LIGHT_LEVEL_INFO = 144
}
