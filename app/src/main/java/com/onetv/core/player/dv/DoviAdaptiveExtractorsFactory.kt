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

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        delegate.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                val rawTrack = output.track(id, type)
                return if (type == C.TRACK_TYPE_VIDEO) {
                    DoviInterceptorTrackOutput(rawTrack, sessionBridge).also {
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
        delegate.release()
    }

    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}

private class DoviInterceptorTrackOutput(
    private val delegate: TrackOutput,
    private val sessionBridge: DoviSessionBridge
) : TrackOutput {

    private val rpuParser = DoviRpuSessionParser()
    private var interceptSamples = false
    private var stripRpuNal = false
    private var stripElNal = false
    private var parseRpuForGl = false
    private var convertP7ToP81 = false
    private var nalLengthSize = 4

    // Lazily allocated only when sample interception is active -> 0 bytes allocated for plain passthrough streams!
    private var stagingBuffer: ByteArray = ByteArray(0)
    private var nativeDirectSampleBuf: ByteBuffer? = null
    private var nativeDirectRpuBuf: ByteBuffer? = null
    private var rpuScratchBuffer: ByteArray = ByteArray(0)
    private var stagingLen = 0
    private val reusableParsable = ParsableByteArray()

    fun onSeek() {
        stagingLen = 0
    }

    override fun format(format: Format) {
        val mime = format.sampleMimeType.orEmpty()
        val codecs = format.codecs.orEmpty()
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

        val detectedRange = when {
            detectedProfile == 5 -> DynamicRangeType.DOLBY_VISION_P5
            detectedProfile == 7 -> DynamicRangeType.DOLBY_VISION_P7
            detectedProfile == 8 -> DynamicRangeType.DOLBY_VISION_P8
            detectedProfile == 10 || detectedProfile == 4 || isMimeDv -> DynamicRangeType.DOLBY_VISION
            format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> DynamicRangeType.HLG
            isHdrTransfer -> DynamicRangeType.HDR10
            sessionBridge.mediaHintDynamicRange != DynamicRangeType.SDR -> sessionBridge.mediaHintDynamicRange
            else -> DynamicRangeType.SDR
        }

        val strategy = DeviceCapabilitiesDetector.selectStrategy(
            dynamicRange = detectedRange,
            dvProfile = detectedProfile,
            caps = sessionBridge.hardwareCaps,
            settings = sessionBridge.playerSettings
        )

        rpuParser.reset()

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
                format.buildUpon()
                    .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
                    .setCodecs("dvhe.08.06")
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
                        .setCodecs("hev1.2.4.L153.B0")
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
                parseRpuForGl = interceptSamples && (
                    strategy == DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_HDR10 ||
                        strategy == DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_SDR
                )
                convertP7ToP81 = false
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
                        builder.setCodecs("hev1.2.4.L153.B0")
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
            if (sampleStart > 0) {
                System.arraycopy(stagingBuffer, sampleStart, stagingBuffer, 0, actualSampleLen)
            }

            val filteredLen: Int
            val rpuLen: Int
            val directRpu = if (NativeDoviBridge.isNativeAvailable) {
                nativeDirectRpuBuf ?: ByteBuffer.allocateDirect(32 * 1024).also { nativeDirectRpuBuf = it }
            } else null
            if (NativeDoviBridge.isNativeAvailable && directRpu != null) {
                val directSample = ensureDirectCapacity(actualSampleLen + 512)
                directSample.clear()
                directSample.put(stagingBuffer, 0, actualSampleLen)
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

                // Only copy modified sample bytes back when NALs were stripped or rewritten (0 writeback on untouched frames!)
                if (filteredLen != actualSampleLen || convertP7ToP81) {
                    ensureCapacity(filteredLen)
                    directSample.position(0)
                    directSample.limit(filteredLen)
                    directSample.get(stagingBuffer, 0, filteredLen)
                }

                if (rpuLen > 0 && parseRpuForGl) {
                    val meta = rpuParser.parseRpuDirect(directRpu, rpuLen, timeUs)
                    sessionBridge.pushFrameMetadata(meta, rpuParser.parsedFrameCount)
                }
            } else {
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
            }

            reusableParsable.reset(stagingBuffer, filteredLen)
            delegate.sampleData(reusableParsable, filteredLen)
            delegate.sampleMetadata(timeUs, flags, filteredLen, 0, null)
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
        val regex = Regex("""(?:dvhe|dvh1|dvav|dva1|dav1)\.?0?(\d{1,2})""", RegexOption.IGNORE_CASE)
        return regex.find(codecs)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }
}
