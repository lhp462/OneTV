package com.onetv.core.player.dv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class Hdr10StaticMetadataParserTest {

    @Test
    fun parsesCta861StaticInfo25BytePayload() {
        val buf = ByteArray(25)
        buf[0] = 0 // Type 1
        // Max mastering luminance = 1000 nits (LE uint16 = 0x03E8 -> E8, 03)
        buf[17] = 0xE8.toByte()
        buf[18] = 0x03.toByte()
        // Min mastering luminance = 50 -> 0.0050 nits (LE uint16 = 0x0032)
        buf[19] = 0x32.toByte()
        buf[20] = 0x00.toByte()
        // MaxCLL = 520 nits (LE uint16 = 0x0208 -> 08, 02)
        buf[21] = 0x08.toByte()
        buf[22] = 0x02.toByte()
        // MaxFALL = 180 nits (LE uint16 = 0x00B4 -> B4, 00)
        buf[23] = 0xB4.toByte()
        buf[24] = 0x00.toByte()

        val parsed = Hdr10StaticMetadataParser.parseCta861StaticInfo(buf)
        assertNotNull(parsed)
        assertEquals(1000f, parsed!!.maxMasteringNits, 0.01f)
        assertEquals(0.005f, parsed.minMasteringNits, 0.0001f)
        assertEquals(520f, parsed.maxCllNits, 0.01f)
        assertEquals(180f, parsed.maxFallNits, 0.01f)
        assertEquals(520f, parsed.effectiveTonemapPeakNits(), 0.01f)
    }

    @Test
    fun parsesHvccHevcPrefixSeiMdcvAndClliWithEmulationPrevention() {
        // Build RBSP containing SEI 137 (MDCV: 1000 nits max, 0.005 min) + SEI 144 (CLLI: 600 / 210)
        val seiBody = mutableListOf<Byte>()
        // SEI 137, payloadSize = 24
        seiBody.add(137.toByte())
        seiBody.add(24.toByte())
        // 16 bytes of primaries/white point containing 0x00, 0x00, 0x01 (triggers emulation prevention 0x03!)
        repeat(13) { seiBody.add(0x00) }
        seiBody.add(0x03) // emulation prevention byte after 0x00 0x00 -> must be stripped!
        seiBody.add(0x01)
        seiBody.add(0x20)
        seiBody.add(0x30)
        // max_display_mastering_luminance = 10_000_000 (0x00989680 -> 1000.0 nits)
        seiBody.add(0x00)
        seiBody.add(0x98.toByte())
        seiBody.add(0x96.toByte())
        seiBody.add(0x80.toByte())
        // min_display_mastering_luminance = 50 (0x00000032 -> 0.0050 nits)
        seiBody.add(0x00)
        seiBody.add(0x00)
        seiBody.add(0x03) // emulation prevention byte inside minLum!
        seiBody.add(0x00)
        seiBody.add(0x32)
        // SEI 144 (CLLI), payloadSize = 4 -> MaxCLL = 600 (0x0258), MaxFALL = 210 (0x00D2)
        seiBody.add(144.toByte())
        seiBody.add(4.toByte())
        seiBody.add(0x02)
        seiBody.add(0x58)
        seiBody.add(0x00)
        seiBody.add(0xD2.toByte())
        seiBody.add(0x80.toByte()) // rbsp trailing bits

        // Wrap as 4-byte length-prefixed HEVC PREFIX_SEI NAL (type 39 -> first byte 39 << 1 = 78 = 0x4E, second = 0x01)
        val nalLen = 2 + seiBody.size
        val au = ByteArray(4 + nalLen)
        au[0] = ((nalLen ushr 24) and 0xFF).toByte()
        au[1] = ((nalLen ushr 16) and 0xFF).toByte()
        au[2] = ((nalLen ushr 8) and 0xFF).toByte()
        au[3] = (nalLen and 0xFF).toByte()
        au[4] = (39 shl 1).toByte()
        au[5] = 0x01
        seiBody.forEachIndexed { idx, b -> au[6 + idx] = b }

        val parsed = Hdr10StaticMetadataParser.parseHevcAccessUnitSei(au, 0, au.size, nalLengthSize = 4)
        assertNotNull(parsed)
        assertEquals(1000f, parsed!!.maxMasteringNits, 0.01f)
        assertEquals(0.005f, parsed.minMasteringNits, 0.0001f)
        assertEquals(600f, parsed.maxCllNits, 0.01f)
        assertEquals(210f, parsed.maxFallNits, 0.01f)
        assertEquals(600f, parsed.effectiveTonemapPeakNits(), 0.01f)
    }

    @Test
    fun effectivePeakHeuristicsHandleMissingAndUnflagged4000NitMasters() {
        assertEquals(850f, Hdr10StaticMetadata().effectiveTonemapPeakNits(), 0.01f)
        assertEquals(900f, Hdr10StaticMetadata(maxMasteringNits = 1000f).effectiveTonemapPeakNits(), 0.01f)
        assertEquals(1600f, Hdr10StaticMetadata(maxMasteringNits = 4000f).effectiveTonemapPeakNits(), 0.01f)
        assertEquals(1000f, Hdr10StaticMetadata(maxMasteringNits = 1000f, maxCllNits = 9500f).effectiveTonemapPeakNits(), 0.01f)
        assertNull(Hdr10StaticMetadataParser.parseCta861StaticInfo(ByteArray(10)))
    }
}
