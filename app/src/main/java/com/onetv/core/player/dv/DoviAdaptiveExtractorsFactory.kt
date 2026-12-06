@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package com.onetv.core.player.dv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import com.onetv.model.DynamicRangeType
import java.nio.ByteBuffer

class DoviAdaptiveExtractorsFactory(
    private val sessionBridge: DoviSessionBridge
) : ExtractorsFactory {

    private val delegateFactory = DefaultExtractorsFactory()
        .setConstantBitrateSeekingEnabled(true)

    override fun createExtractors(): Array<Extractor> {
        return delegateFactory.createExtractors()
            .map { DoviWrappingExtractor(it, sessionBridge) }
            .toTypedArray()
    }

    override fun createExtractors(
        uri: Uri,
        responseHeaders: Map<String, List<String>>
    ): Array<Extractor> {
        return delegateFactory.createExtractors(uri, responseHeaders)
            .map { DoviWrappingExtractor(it, sessionBridge) }
            .toTypedArray()
    }
}

private class DoviWrappingExtractor(
    private val delegate: Extractor,
    private val sessionBridge: DoviSessionBridge
) : Extractor {

    private val wrappedTracks = mutableListOf<DoviInterceptorTrackOutput>()
    private var primaryVideoTrack: DoviInterceptorTrackOutput? = null

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        delegate.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                val rawTrack = output.track(id, type)
                return if (type == C.TRACK_TYPE_VIDEO) {
                    DoviInterceptorTrackOutput(
                        delegate = rawTrack,
                        sessionBridge = sessionBridge,
                        claimPrimaryTrack = { candidate ->
                            if (primaryVideoTrack == null) {
                                primaryVideoTrack = candidate
                                true
                            } else {
                                primaryVideoTrack === candidate
                            }
                        }
                    ).also {
                        wrappedTracks.add(it)
                    }
                } else {
                    rawTrack
                }
            }

            override fun endTracks() = output.endTracks()
            override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
        })
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        return delegate.read(input, seekPosition)
    }

    override fun seek(position: Long, timeUs: Long) {
        sessionBridge.onExtractorSeek()
        for (track in wrappedTracks) {
            track.onSeek()
        }
        delegate.seek(position, timeUs)
    }

    override fun release() {
        for (track in wrappedTracks) {
            track.release()
        }
        wrappedTracks.clear()
        primaryVideoTrack = null
        delegate.release()
    }

    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}

private class DirectByteBufferDataReader : DataReader {
    private var buf: ByteBuffer? = null
    private var remaining: Int = 0

    fun reset(buffer: ByteBuffer, length: Int) {
        buffer.position(0)
        buffer.limit(length)
        buf = buffer
        remaining = length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val src = buf ?: return C.RESULT_END_OF_INPUT
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        val toRead = minOf(length, remaining)
        src.get(buffer, offset, toRead)
        remaining -= toRead
        return toRead
    }
}

private class DoviInterceptorTrackOutput(
    private val delegate: TrackOutput,
    private val sessionBridge: DoviSessionBridge,
    private val claimPrimaryTrack: (DoviInterceptorTrackOutput) -> Boolean
) : TrackOutput {

    private val rpuParser = DoviRpuSessionParser()
    private var interceptSamples = false
    private var stripRpuNal = false
    private var stripElNal = false
    private var parseRpuForGl = false
    private var convertP7ToP81 = false
    private var nalLengthSize = 4
    private var hdr10SeiProbeFramesRemaining = 0
    private var seiProbeBuf: ByteArray = ByteArray(0)
    private var seiProbeLen = 0

    // Lazily allocated only when sample interception is active -> 0 bytes allocated for plain passthrough streams!
    private var stagingBuffer: ByteArray = ByteArray(0)
    private var nativeDirectSampleBuf: ByteBuffer? = null
    private var nativeDirectRpuBuf: ByteBuffer? = null
    private var rpuScratchBuffer: ByteArray = ByteArray(0)
    private var stagingLen = 0
    private val reusableParsable = ParsableByteArray()
    private val directReader = DirectByteBufferDataReader()

    fun onSeek() {
        stagingLen = 0
        seiProbeLen = 0
    }

    fun release() {
        rpuParser.close()
    }

    override fun format(format: Format) {
        val mime = format.sampleMimeType.orEmpty()
        val codecs = format.codecs.orEmpty()
        // Ignore attached cover-art/thumbnail tracks and secondary tracks so they NEVER clobber primary video telemetry!
        val isAttachedImage = mime.startsWith("image/", ignoreCase = true) ||
            mime.equals(MimeTypes.VIDEO_MJPEG, ignoreCase = true) ||
            mime.equals("video/png", ignoreCase = true)
        if (isAttachedImage || !claimPrimaryTrack(this)) {
            interceptSamples = false
            stripRpuNal = false
            stripElNal = false
            parseRpuForGl = false
            convertP7ToP81 = false
            delegate.format(format)
            return
        }
        val doviRecord = DoviBitstreamParser.findDoviConfigInInitData(format.initializationData)
        nalLengthSize = DoviBitstreamParser.detectHvccNalLengthSize(format.initializationData)

        val codecDvProfile = parseDvProfileFromCodecString(codecs)
        val isMimeDv = mime.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)
        val detectedProfile = doviRecord?.dvProfile
            ?: codecDvProfile
            ?: if (isMimeDv) (sessionBridge.mediaHintDvProfile ?: 5) else null

        val isHdrTransfer = format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 ||
            format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG

        val isAv1Base = mime.equals(MimeTypes.VIDEO_AV1, ignoreCase = true) ||
            codecs.startsWith("av01", ignoreCase = true) ||
            codecs.startsWith("dav1", ignoreCase = true) ||
            detectedProfile == 10
        val isAvcBase = mime.equals(MimeTypes.VIDEO_H264, ignoreCase = true) ||
            codecs.startsWith("avc", ignoreCase = true) ||
            codecs.startsWith("dvav", ignoreCase = true) ||
            codecs.startsWith("dva1", ignoreCase = true) ||
            detectedProfile == 9
        val isHevcBase = !isAv1Base && !isAvcBase && (
            isMimeDv ||
                mime.equals(MimeTypes.VIDEO_H265, ignoreCase = true) ||
                codecs.startsWith("hev", ignoreCase = true) ||
                codecs.startsWith("hvc", ignoreCase = true) ||
                codecs.startsWith("dvhe", ignoreCase = true) ||
                codecs.startsWith("dvh1", ignoreCase = true)
            )

        val colorTransfer = format.colorInfo?.colorTransfer ?: Format.NO_VALUE
        val detectedRange = when {
            detectedProfile == 5 -> DynamicRangeType.DOLBY_VISION_P5
            detectedProfile == 7 -> DynamicRangeType.DOLBY_VISION_P7
            detectedProfile == 8 -> DynamicRangeType.DOLBY_VISION_P8
            detectedProfile == 10 || detectedProfile == 4 || isMimeDv -> DynamicRangeType.DOLBY_VISION
            colorTransfer == C.COLOR_TRANSFER_HLG -> DynamicRangeType.HLG
            isHdrTransfer -> DynamicRangeType.HDR10
            colorTransfer == C.COLOR_TRANSFER_SDR -> DynamicRangeType.SDR
            sessionBridge.mediaHintDynamicRange != DynamicRangeType.SDR -> sessionBridge.mediaHintDynamicRange
            else -> DynamicRangeType.SDR
        }

        val effectiveFrameRate = format.frameRate.takeIf { it > 0f } ?: sessionBridge.mediaHintFrameRate
        val strategy = DeviceCapabilitiesDetector.selectStrategy(
            dynamicRange = detectedRange,
            dvProfile = detectedProfile,
            caps = sessionBridge.hardwareCaps,
            settings = sessionBridge.playerSettings,
            frameRate = effectiveFrameRate
        )

        rpuParser.reset()
        seiProbeLen = 0
        hdr10SeiProbeFramesRemaining = 0

        val staticFromColor = Hdr10StaticMetadataParser.parseCta861StaticInfo(format.colorInfo?.hdrStaticInfo)
        val staticFromInit = if (isHevcBase) Hdr10StaticMetadataParser.parseHvccInitData(format.initializationData) else null
        val mergedStaticHdr = staticFromColor?.mergeWith(staticFromInit) ?: staticFromInit
        sessionBridge.updateHdr10StaticMetadata(mergedStaticHdr)

        val rewrittenFormat: Format = when (strategy) {
            DvPipelineStrategy.STANDARD_PASSTHROUGH,
            DvPipelineStrategy.NATIVE_DV_PASSTHROUGH -> {
                interceptSamples = false
                stripRpuNal = false
                stripElNal = false
                parseRpuForGl = false
                convertP7ToP81 = false
                format
            }

            DvPipelineStrategy.DV_P7_TO_P81_CONVERSION -> {
                interceptSamples = true
                stripRpuNal = false
                stripElNal = true
                parseRpuForGl = false
                convertP7ToP81 = true
                val newInit = format.initializationData.map { block ->
                    if (DoviBitstreamParser.isDoviConfigInitBlock(block)) {
                        DoviBitstreamParser.rewriteConfigRecordToProfile81(block)
                    } else block
                }
                val p81Level = (doviRecord?.dvLevel ?: 6).coerceIn(1, 13)
                val p81Codec = "dvhe.08.%02d".format(java.util.Locale.ROOT, p81Level)
                format.buildUpon()
                    .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
                    .setCodecs(p81Codec)
                    .setInitializationData(newInit)
                    .build()
            }

            DvPipelineStrategy.BASE_LAYER_HDR10_PASSTHROUGH -> {
                // Only HEVC bitstreams carry HEVC NAL_UNIT_UNSPEC62/63; never feed AV1 OBUs or AVC NALUs to HEVC filter!
                interceptSamples = isHevcBase
                stripRpuNal = isHevcBase
                stripElNal = isHevcBase
                // Hardware SurfaceView passthrough never uses GL RPU LUTs -> skip 60fps RPU parsing!
                parseRpuForGl = false
                convertP7ToP81 = false
                val cleanInit = format.initializationData.filterNot {
                    DoviBitstreamParser.isDoviConfigInitBlock(it)
                }
                val isHlgBase = doviRecord?.blSignalCompatibilityId == 4 ||
                    format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG
                val hdrColor = format.colorInfo ?: ColorInfo.Builder()
                    .setColorSpace(C.COLOR_SPACE_BT2020)
                    .setColorRange(C.COLOR_RANGE_LIMITED)
                    .setColorTransfer(if (isHlgBase) C.COLOR_TRANSFER_HLG else C.COLOR_TRANSFER_ST2084)
                    .build()
                val builder = format.buildUpon()
                    .setInitializationData(cleanInit)
                    .setColorInfo(hdrColor)
                when {
                    isAv1Base -> builder
                        .setSampleMimeType(MimeTypes.VIDEO_AV1)
                        .setCodecs(if (codecs.startsWith("av01", true)) codecs else "av01.0.08M.10")
                    isAvcBase -> builder
                        .setSampleMimeType(MimeTypes.VIDEO_H264)
                        .setCodecs(if (codecs.startsWith("avc", true)) codecs else "avc1.640028")
                    else -> builder
                        .setSampleMimeType(MimeTypes.VIDEO_H265)
                        .setCodecs(if (codecs.startsWith("hev", true) || codecs.startsWith("hvc", true)) codecs else "hev1.2.4.L153.B0")
                }
                builder.build()
            }

            DvPipelineStrategy.HDR10_TO_SDR_SHADER,
            DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_HDR10,
            DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_SDR -> {
                val hasDolbyVisionStream = isMimeDv || detectedProfile != null || doviRecord != null
                // Plain HDR10 / HLG / HDR10+ / AV1 streams carry NO HEVC Dolby Vision RPU/EL NALs;
                // bypass per-sample staging buffer copies & NAL scans for zero-copy extractor passthrough!
                interceptSamples = isHevcBase && (
                    strategy != DvPipelineStrategy.HDR10_TO_SDR_SHADER || hasDolbyVisionStream
                )
                stripRpuNal = interceptSamples
                stripElNal = interceptSamples
                // Parse DoVi RPU metadata for BOTH Profile 5 reshaping AND Profile 7/8 dynamic L1 HDR10->SDR mapping!
                parseRpuForGl = interceptSamples
                convertP7ToP81 = false
                if (isHevcBase &&
                    (mergedStaticHdr == null || mergedStaticHdr.maxCllNits <= 0f || mergedStaticHdr.maxMasteringNits <= 0f)
                ) {
                    hdr10SeiProbeFramesRemaining = 4
                    if (!interceptSamples && seiProbeBuf.isEmpty()) seiProbeBuf = ByteArray(4096)
                }
                val cleanInit = format.initializationData.filterNot {
                    DoviBitstreamParser.isDoviConfigInitBlock(it)
                }
                val builder = format.buildUpon()
                when {
                    isAv1Base -> {
                        builder.setSampleMimeType(MimeTypes.VIDEO_AV1)
                        builder.setCodecs(if (codecs.startsWith("av01", true)) codecs else "av01.0.08M.10")
                        builder.setInitializationData(cleanInit)
                    }
                    isAvcBase -> {
                        builder.setSampleMimeType(MimeTypes.VIDEO_H264)
                        builder.setCodecs(if (codecs.startsWith("avc", true)) codecs else "avc1.640028")
                        builder.setInitializationData(cleanInit)
                    }
                    isHevcBase -> {
                        builder.setSampleMimeType(MimeTypes.VIDEO_H265)
                        builder.setCodecs(if (codecs.startsWith("hev", true) || codecs.startsWith("hvc", true)) codecs else "hev1.2.4.L153.B0")
                        builder.setInitializationData(cleanInit)
                    }
                }
                // Neutralize ColorInfo so Android vendor SurfaceTexture drivers do not distort IPTPQc2 pixels
                builder.setColorInfo(null)
                builder.build()
            }
        }

        sessionBridge.updateTelemetry {
            it.copy(
                streamDetectedRange = detectedRange,
                detectedDvProfile = detectedProfile,
                detectedDvCompatId = doviRecord?.blSignalCompatibilityId,
                activeStrategy = strategy,
                videoMimeIn = "$mime ($codecs)",
                videoMimeOut = "${rewrittenFormat.sampleMimeType} (${rewrittenFormat.codecs.orEmpty()})"
            )
        }

        delegate.format(rewrittenFormat)
    }

    override fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int
    ): Int {
        if (!interceptSamples) {
            if (hdr10SeiProbeFramesRemaining > 0 && seiProbeLen < seiProbeBuf.size) {
                val toRead = minOf(length, seiProbeBuf.size - seiProbeLen)
                val bytesRead = input.read(seiProbeBuf, seiProbeLen, toRead)
                if (bytesRead == C.RESULT_END_OF_INPUT) {
                    if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                    throw java.io.EOFException()
                }
                if (bytesRead > 0) {
                    reusableParsable.reset(seiProbeBuf, seiProbeLen + bytesRead)
                    reusableParsable.position = seiProbeLen
                    delegate.sampleData(reusableParsable, bytesRead, sampleDataPart)
                    seiProbeLen += bytesRead
                }
                return bytesRead
            }
            return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
        }
        ensureCapacity(stagingLen + length)
        val bytesRead = input.read(stagingBuffer, stagingLen, length)
        if (bytesRead == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw java.io.EOFException()
        }
        stagingLen += bytesRead
        return bytesRead
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (!interceptSamples) {
            if (hdr10SeiProbeFramesRemaining > 0 && seiProbeLen < seiProbeBuf.size) {
                val copyLen = minOf(length, seiProbeBuf.size - seiProbeLen, data.bytesLeft())
                if (copyLen > 0) {
                    System.arraycopy(data.data, data.position, seiProbeBuf, seiProbeLen, copyLen)
                    seiProbeLen += copyLen
                }
            }
            delegate.sampleData(data, length, sampleDataPart)
            return
        }
        ensureCapacity(stagingLen + length)
        data.readBytes(stagingBuffer, stagingLen, length)
        stagingLen += length
    }

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: TrackOutput.CryptoData?
    ) {
        if (!interceptSamples || cryptoData != null) {
            if (!interceptSamples && hdr10SeiProbeFramesRemaining > 0) {
                if (seiProbeLen >= 8) {
                    val found = Hdr10StaticMetadataParser.parseHevcAccessUnitSei(
                        seiProbeBuf, 0, seiProbeLen, nalLengthSize
                    )
                    if (found != null) {
                        sessionBridge.updateHdr10StaticMetadata(found)
                    }
                }
                seiProbeLen = 0
                val cur = sessionBridge.hdr10StaticMeta
                if (cur != null && cur.maxCllNits > 0f && cur.maxMasteringNits > 0f) {
                    hdr10SeiProbeFramesRemaining = 0
                } else {
                    hdr10SeiProbeFramesRemaining = (hdr10SeiProbeFramesRemaining - 1).coerceAtLeast(0)
                }
            }
            if (stagingLen > 0) {
                reusableParsable.reset(stagingBuffer, stagingLen)
                delegate.sampleData(reusableParsable, stagingLen)
                stagingLen = 0
            }
            delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            return
        }

        val sampleEnd = (stagingLen - offset).coerceIn(0, stagingLen)
        val sampleStart = (sampleEnd - size).coerceIn(0, sampleEnd)
        val actualSampleLen = sampleEnd - sampleStart

        if (actualSampleLen > 0) {
            // Also probe initial intercepted frames (e.g. DoVi P8 MKVs whose RPU lives in BlockAdditions)
            // for HEVC PREFIX_SEI MDCV/CLLI so HDR10->SDR mapping still gets exact MaxCLL/MDCV!
            if (hdr10SeiProbeFramesRemaining > 0 && rpuParser.parsedFrameCount == 0L) {
                val foundSei = Hdr10StaticMetadataParser.parseHevcAccessUnitSei(
                    stagingBuffer, sampleStart, minOf(actualSampleLen, 4096), nalLengthSize
                )
                if (foundSei != null) {
                    sessionBridge.updateHdr10StaticMetadata(foundSei)
                }
                val cur = sessionBridge.hdr10StaticMeta
                if (cur != null && cur.maxCllNits > 0f && cur.maxMasteringNits > 0f) {
                    hdr10SeiProbeFramesRemaining = 0
                } else {
                    hdr10SeiProbeFramesRemaining = (hdr10SeiProbeFramesRemaining - 1).coerceAtLeast(0)
                }
            }
            val filteredLen: Int
            val rpuLen: Int
            val directRpu = if (NativeDoviBridge.isNativeAvailable) {
                nativeDirectRpuBuf ?: ByteBuffer.allocateDirect(32 * 1024).also { nativeDirectRpuBuf = it }
            } else null
            if (NativeDoviBridge.isNativeAvailable && directRpu != null) {
                // Copy slice directly from stagingBuffer[sampleStart..sampleEnd) into DirectByteBuffer,
                // leaving trailing bytes [sampleEnd..stagingLen) for next TS/M2TS frame completely untouched!
                val directSample = ensureDirectCapacity(actualSampleLen + 512)
                directSample.clear()
                directSample.put(stagingBuffer, sampleStart, actualSampleLen)
                directRpu.clear()

                val packed = NativeDoviBridge.nativeFilterHevcDirectBufferInPlace(
                    sampleDirectBuf = directSample,
                    sampleLength = actualSampleLen,
                    nalLengthSize = nalLengthSize,
                    stripRpu = stripRpuNal,
                    stripEl = stripElNal,
                    convertP7ToP81 = convertP7ToP81,
                    rpuOutDirectBuf = directRpu
                )
                filteredLen = (packed and 0xFFFF_FFFFL).toInt()
                rpuLen = (packed ushr 32).toInt()

                if (rpuLen > 0 && parseRpuForGl) {
                    val meta = rpuParser.parseRpuDirect(directRpu, rpuLen, timeUs)
                    sessionBridge.pushFrameMetadata(meta, rpuParser.parsedFrameCount)
                }

                // Stream directly from DirectByteBuffer into Media3 SampleQueue (0 writeback copy, 0 next-frame overwrite!)
                if (filteredLen > 0) {
                    directReader.reset(directSample, filteredLen)
                    var emitted = 0
                    while (emitted < filteredLen) {
                        val n = delegate.sampleData(directReader, filteredLen - emitted, false)
                        if (n <= 0) break
                        emitted += n
                    }
                    delegate.sampleMetadata(timeUs, flags, emitted, 0, null)
                }
            } else {
                if (sampleStart > 0) {
                    System.arraycopy(stagingBuffer, sampleStart, stagingBuffer, 0, actualSampleLen)
                }
                if (rpuScratchBuffer.size < 32 * 1024) {
                    rpuScratchBuffer = ByteArray(32 * 1024)
                }
                val packed = DoviBitstreamParser.filterSampleInPlace(
                    sampleBuffer = stagingBuffer,
                    sampleLength = actualSampleLen,
                    nalLengthSize = nalLengthSize,
                    stripRpuNal = stripRpuNal,
                    stripElNal = stripElNal,
                    convertP7ToP81 = convertP7ToP81,
                    rpuScratchOut = rpuScratchBuffer
                )
                filteredLen = (packed and 0xFFFF_FFFFL).toInt()
                rpuLen = (packed ushr 32).toInt()

                if (rpuLen > 0 && parseRpuForGl) {
                    val meta = rpuParser.parseRpuPayload(rpuScratchBuffer, timeUs, rpuLen)
                    sessionBridge.pushFrameMetadata(meta, rpuParser.parsedFrameCount)
                }

                if (filteredLen > 0) {
                    reusableParsable.reset(stagingBuffer, filteredLen)
                    delegate.sampleData(reusableParsable, filteredLen)
                    delegate.sampleMetadata(timeUs, flags, filteredLen, 0, null)
                }
            }
        } else {
            delegate.sampleMetadata(timeUs, flags, 0, 0, null)
        }

        // Preserve any trailing bytes belonging to the next sample
        if (offset > 0 && sampleEnd + offset <= stagingLen) {
            System.arraycopy(stagingBuffer, sampleEnd, stagingBuffer, 0, offset)
            stagingLen = offset
        } else {
            stagingLen = 0
        }
    }

    private fun ensureCapacity(required: Int) {
        if (required <= stagingBuffer.size) return
        var newCap = stagingBuffer.size.coerceAtLeast(1024 * 1024)
        while (newCap < required) {
            newCap = newCap * 2
        }
        stagingBuffer = if (stagingBuffer.isEmpty()) ByteArray(newCap) else stagingBuffer.copyOf(newCap)
    }

    private fun ensureDirectCapacity(required: Int): ByteBuffer {
        val existing = nativeDirectSampleBuf
        if (existing != null && existing.capacity() >= required) {
            return existing
        }
        var newCap = existing?.capacity()?.coerceAtLeast(1024 * 1024) ?: (1024 * 1024)
        while (newCap < required) {
            newCap *= 2
        }
        return ByteBuffer.allocateDirect(newCap).also { nativeDirectSampleBuf = it }
    }

    private fun parseDvProfileFromCodecString(codecs: String): Int? {
        if (codecs.isBlank()) return null
        return DV_PROFILE_REGEX.find(codecs)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    companion object {
        private val DV_PROFILE_REGEX = Regex("""(?:dvhe|dvh1|dvav|dva1|dav1)\.?0?(\d{1,2})""", RegexOption.IGNORE_CASE)
    }
}
