package com.onetv.core.player.dv

import java.nio.ByteBuffer

/**
 * Unified JNI Bridge to OneTV's native Rust core (`libonetv_dovi.so` built from `rust_core`).
 *
 * Accelerates three hot paths with zero JVM GC pressure and panic-safe JNI boundaries:
 * 1. Zero-copy DirectByteBuffer HEVC NAL filtering (`memchr` SIMD Annex-B + HVCC), P7->P8.1 Mode-2 conversion,
 *    and per-session `dolby_vision` 3.4 CM v2.9/v4.0 RPU parsing + 1D Poly / 8-piece 3D MMR LUT evaluation.
 * 2. Zero-copy DirectByteBuffer multi-channel PCM16 -> 2.0 Stereo & Multichannel 7-tap Half-Band FIR decimation.
 * 3. Off-heap 20,992-Hanzi Chinese Pinyin + Polyphone + English Acronym search index.
 */
object NativeDoviBridge {

    val isNativeAvailable: Boolean = runCatching {
        System.loadLibrary("onetv_dovi")
        true
    }.getOrDefault(false)

    // -------------------------------------------------------------------------
    // 1. Dolby Vision HEVC Filter & Per-Session RPU Parser
    // -------------------------------------------------------------------------

    @JvmStatic
    external fun nativeCreateRpuSession(): Long

    @JvmStatic
    external fun nativeDestroyRpuSession(sessionHandle: Long)

    @JvmStatic
    external fun nativeResetRpuSessionHandle(sessionHandle: Long)

    @JvmStatic
    external fun nativeFilterHevcDirectBufferInPlace(
        sampleDirectBuf: ByteBuffer,
        sampleLength: Int,
        nalLengthSize: Int,
        stripRpu: Boolean,
        stripEl: Boolean,
        convertP7ToP81: Boolean,
        rpuOutDirectBuf: ByteBuffer
    ): Long

    @JvmStatic
    external fun nativeFilterHevcSampleInPlace(
        sampleBuffer: ByteArray,
        sampleLength: Int,
        nalLengthSize: Int,
        stripRpu: Boolean,
        stripEl: Boolean,
        convertP7ToP81: Boolean,
        rpuOutBuffer: ByteArray
    ): Long

    @JvmStatic
    external fun nativeResetRpuSession()

    @JvmStatic
    external fun nativeParseRpuDirect(
        rpuDirectBuf: ByteBuffer,
        rpuLength: Int,
        lutRgbOut: FloatArray,
        mmrRowOut: FloatArray,
        metaOutFloats: FloatArray,
        flagsOutInts: IntArray
    ): Int

    @JvmStatic
    external fun nativeParseRpuDirectSession(
        sessionHandle: Long,
        rpuDirectBuf: ByteBuffer,
        rpuLength: Int,
        lutRgbOut: FloatArray,
        mmrRowOut: FloatArray,
        metaOutFloats: FloatArray,
        flagsOutInts: IntArray
    ): Int

    // -------------------------------------------------------------------------
    // 2. Stereo & Multichannel PCM16 Downmix / Half-Band FIR Decimator
    // -------------------------------------------------------------------------

    @JvmStatic
    external fun nativeDownmixPcm16Direct(
        inDirectBuf: ByteBuffer,
        inPos: Int,
        inLimit: Int,
        outDirectBuf: ByteBuffer,
        outCapacity: Int,
        inputChannels: Int,
        decimFactor: Int,
        stateFloats: FloatArray
    ): Long

    @JvmStatic
    external fun nativeDecimateMultichannelPcm16Direct(
        inDirectBuf: ByteBuffer,
        inPos: Int,
        inLimit: Int,
        outDirectBuf: ByteBuffer,
        outCapacity: Int,
        channels: Int,
        decimFactor: Int,
        mcStateFloats: FloatArray
    ): Long

    // -------------------------------------------------------------------------
    // 3. Off-Heap 20k-Hanzi Chinese Pinyin & English Acronym Search Engine
    // -------------------------------------------------------------------------

    @JvmStatic
    external fun nativeSearchIngestBatch(tsvUtf8Bytes: ByteArray): Int

    @JvmStatic
    external fun nativeSearchQuery(
        query: String,
        filterServerId: String?,
        allowedServersTsv: String?,
        limit: Int
    ): Array<String>?

    @JvmStatic
    external fun nativeSearchScoreCachedOrCompute(
        serverId: String,
        itemId: String,
        title: String,
        origTitle: String,
        query: String
    ): Int

    @JvmStatic
    external fun nativeSearchRemoveServer(serverId: String): Int

    @JvmStatic
    external fun nativeSearchClear()
}
