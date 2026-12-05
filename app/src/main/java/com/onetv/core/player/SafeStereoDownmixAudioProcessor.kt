@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package com.onetv.core.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import com.onetv.core.player.dv.NativeDoviBridge
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Universal TV-safe stereo downmix & sample-rate clamping AudioProcessor.
 *
 * Why this is essential for Xiaomi TV / Redmi TV / Hisense / Sony / monitors:
 * 1. Many TVs (both built-in 2.0 Audio HALs and HDMI LPCM inputs) silently mute or fail
 *    when fed 5.1 (6ch) / 7.1 (8ch) uncompressed PCM AudioTracks directly from FFmpeg.
 * 2. Many TVs and HDMI receivers silently mute when fed >48kHz (88.2/96/192kHz) PCM.
 *
 * This processor guarantees every PCM stream in `PCM_DECODE` mode reaches AudioTrack as
 * universal 16-bit 2.0 Stereo PCM at <= 48kHz, while passing native 2.0 <= 48kHz 16-bit PCM
 * through with zero overhead.
 */
class SafeStereoDownmixAudioProcessor(
    private val preserveMultichannel: Boolean = false
) : BaseAudioProcessor() {

    private var inputChannels: Int = 2
    private var decimFactor: Int = 1
    private var invDecimFactor: Float = 1f
    private var accumL: Float = 0f
    private var accumR: Float = 0f
    private var multiAccum = FloatArray(16)
    private var accumCount: Int = 0
    private val nativeFirState = FloatArray(32)
    private val nativeMcFirState = FloatArray(128)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount <= 0) {
            return AudioFormat.NOT_SET
        }

        val sr = inputAudioFormat.sampleRate
        val decim = when {
            sr <= 48_000 -> 1
            sr % 48_000 == 0 -> sr / 48_000
            sr % 44_100 == 0 -> sr / 44_100
            else -> ((sr + 47_999) / 48_000).coerceAtLeast(2)
        }

        val ch = inputAudioFormat.channelCount
        if (preserveMultichannel && decim == 1) {
            // Multichannel PCM already <= 48kHz: zero-copy bypass
            return AudioFormat.NOT_SET
        }
        if (!preserveMultichannel && ch == 2 && decim == 1) {
            // Native 2.0 stereo <= 48kHz 16-bit PCM: zero-copy bypass
            return AudioFormat.NOT_SET
        }

        inputChannels = ch
        decimFactor = decim
        invDecimFactor = 1f / decim.toFloat()
        accumL = 0f
        accumR = 0f
        if (multiAccum.size < ch) {
            multiAccum = FloatArray(ch)
        } else {
            multiAccum.fill(0f)
        }
        accumCount = 0
        nativeFirState.fill(0f)
        nativeMcFirState.fill(0f)

        val outChannels = if (preserveMultichannel) ch else 2
        return AudioFormat(sr / decim, outChannels, C.ENCODING_PCM_16BIT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val pos = inputBuffer.position()
        val limit = inputBuffer.limit()
        val remaining = limit - pos
        val frameBytes = inputChannels * 2
        if (frameBytes <= 0 || remaining < frameBytes) {
            return
        }

        val totalFrames = remaining / frameBytes
        if (preserveMultichannel) {
            val ch = inputChannels
            if (NativeDoviBridge.isNativeAvailable && inputBuffer.isDirect && ch in 1..8 && decimFactor > 1) {
                val maxOutFrames = (totalFrames / decimFactor) + 2
                val outCap = maxOutFrames * ch * 2
                val outBuf = replaceOutputBuffer(outCap)
                if (outBuf.isDirect) {
                    val packed = NativeDoviBridge.nativeDecimateMultichannelPcm16Direct(
                        inDirectBuf = inputBuffer,
                        inPos = pos,
                        inLimit = limit,
                        outDirectBuf = outBuf,
                        outCapacity = outCap,
                        channels = ch,
                        decimFactor = decimFactor,
                        mcStateFloats = nativeMcFirState
                    )
                    if (packed >= 0L) {
                        val consumedBytes = (packed ushr 32).toInt()
                        val writtenBytes = (packed and 0xFFFF_FFFFL).toInt()
                        inputBuffer.position(pos + consumedBytes)
                        outBuf.position(0)
                        outBuf.limit(writtenBytes)
                        return
                    }
                }
            }
            val outFrames = (accumCount + totalFrames) / decimFactor
            val outBuf = replaceOutputBuffer(outFrames * ch * 2)
            var readOffset = pos
            for (frame in 0 until totalFrames) {
                for (c in 0 until ch) {
                    multiAccum[c] += inputBuffer.getShort(readOffset + c * 2).toFloat()
                }
                readOffset += frameBytes
                accumCount++
                if (accumCount == decimFactor) {
                    for (c in 0 until ch) {
                        outBuf.putShort(softClip16(multiAccum[c] * invDecimFactor))
                        multiAccum[c] = 0f
                    }
                    accumCount = 0
                }
            }
            inputBuffer.position(readOffset)
            outBuf.flip()
            return
        }

        if (NativeDoviBridge.isNativeAvailable && inputBuffer.isDirect) {
            val maxOutFrames = (totalFrames / decimFactor) + 2
            val outBuf = replaceOutputBuffer(maxOutFrames * 4)
            if (outBuf.isDirect) {
                val packed = NativeDoviBridge.nativeDownmixPcm16Direct(
                    inDirectBuf = inputBuffer,
                    inPos = pos,
                    inLimit = limit,
                    outDirectBuf = outBuf,
                    outCapacity = maxOutFrames * 4,
                    inputChannels = inputChannels,
                    decimFactor = decimFactor,
                    stateFloats = nativeFirState
                )
                if (packed >= 0L) {
                    val consumedBytes = (packed ushr 32).toInt()
                    val writtenBytes = (packed and 0xFFFF_FFFFL).toInt()
                    inputBuffer.position(pos + consumedBytes)
                    outBuf.position(0)
                    outBuf.limit(writtenBytes)
                    return
                }
            }
        }

        val outFrames = (accumCount + totalFrames) / decimFactor
        val outBuf = replaceOutputBuffer(outFrames * 4)

        var readOffset = pos
        val ch = inputChannels

        for (frame in 0 until totalFrames) {
            val l: Float
            val r: Float
            when (ch) {
                1 -> {
                    val m = inputBuffer.getShort(readOffset).toFloat()
                    l = m
                    r = m
                }
                2 -> {
                    l = inputBuffer.getShort(readOffset).toFloat()
                    r = inputBuffer.getShort(readOffset + 2).toFloat()
                }
                3 -> {
                    // FL, FR, FC
                    val fl = inputBuffer.getShort(readOffset).toFloat()
                    val fr = inputBuffer.getShort(readOffset + 2).toFloat()
                    val fc = inputBuffer.getShort(readOffset + 4).toFloat()
                    l = 0.68f * fl + 0.48f * fc
                    r = 0.68f * fr + 0.48f * fc
                }
                4 -> {
                    // FL, FR, BL, BR
                    val fl = inputBuffer.getShort(readOffset).toFloat()
                    val fr = inputBuffer.getShort(readOffset + 2).toFloat()
                    val bl = inputBuffer.getShort(readOffset + 4).toFloat()
                    val br = inputBuffer.getShort(readOffset + 6).toFloat()
                    l = 0.68f * fl + 0.48f * bl
                    r = 0.68f * fr + 0.48f * br
                }
                5 -> {
                    // FL, FR, FC, BL, BR
                    val fl = inputBuffer.getShort(readOffset).toFloat()
                    val fr = inputBuffer.getShort(readOffset + 2).toFloat()
                    val fc = inputBuffer.getShort(readOffset + 4).toFloat()
                    val bl = inputBuffer.getShort(readOffset + 6).toFloat()
                    val br = inputBuffer.getShort(readOffset + 8).toFloat()
                    l = 0.58f * fl + 0.45f * fc + 0.40f * bl
                    r = 0.58f * fr + 0.45f * fc + 0.40f * br
                }
                6 -> {
                    // 5.1: FL, FR, FC, LFE, BL/SL, BR/SR (dialogue-clear ITU-R BS.775 weighting)
                    val fl = inputBuffer.getShort(readOffset).toFloat()
                    val fr = inputBuffer.getShort(readOffset + 2).toFloat()
                    val fc = inputBuffer.getShort(readOffset + 4).toFloat()
                    val lfe = inputBuffer.getShort(readOffset + 6).toFloat()
                    val bl = inputBuffer.getShort(readOffset + 8).toFloat()
                    val br = inputBuffer.getShort(readOffset + 10).toFloat()
                    l = 0.58f * fl + 0.45f * fc + 0.40f * bl + 0.14f * lfe
                    r = 0.58f * fr + 0.45f * fc + 0.40f * br + 0.14f * lfe
                }
                7 -> {
                    // 6.1: FL, FR, FC, LFE, BC, SL, SR
                    val fl = inputBuffer.getShort(readOffset).toFloat()
                    val fr = inputBuffer.getShort(readOffset + 2).toFloat()
                    val fc = inputBuffer.getShort(readOffset + 4).toFloat()
                    val lfe = inputBuffer.getShort(readOffset + 6).toFloat()
                    val bc = inputBuffer.getShort(readOffset + 8).toFloat()
                    val sl = inputBuffer.getShort(readOffset + 10).toFloat()
                    val sr = inputBuffer.getShort(readOffset + 12).toFloat()
                    l = 0.54f * fl + 0.44f * fc + 0.30f * bc + 0.34f * sl + 0.12f * lfe
                    r = 0.54f * fr + 0.44f * fc + 0.30f * bc + 0.34f * sr + 0.12f * lfe
                }
                8 -> {
                    // 7.1: FL, FR, FC, LFE, BL, BR, SL, SR
                    val fl = inputBuffer.getShort(readOffset).toFloat()
                    val fr = inputBuffer.getShort(readOffset + 2).toFloat()
                    val fc = inputBuffer.getShort(readOffset + 4).toFloat()
                    val lfe = inputBuffer.getShort(readOffset + 6).toFloat()
                    val bl = inputBuffer.getShort(readOffset + 8).toFloat()
                    val br = inputBuffer.getShort(readOffset + 10).toFloat()
                    val sl = inputBuffer.getShort(readOffset + 12).toFloat()
                    val sr = inputBuffer.getShort(readOffset + 14).toFloat()
                    l = 0.52f * fl + 0.43f * fc + 0.30f * bl + 0.30f * sl + 0.12f * lfe
                    r = 0.52f * fr + 0.43f * fc + 0.30f * br + 0.30f * sr + 0.12f * lfe
                }
                else -> {
                    var sumL = 0f
                    var sumR = 0f
                    for (c in 0 until ch) {
                        val sample = inputBuffer.getShort(readOffset + c * 2).toFloat()
                        if (c % 2 == 0) sumL += sample else sumR += sample
                    }
                    val norm = 1f / sqrt((ch / 2f).coerceAtLeast(1f))
                    l = sumL * norm
                    r = sumR * norm
                }
            }
            readOffset += frameBytes

            if (decimFactor == 1) {
                outBuf.putShort(softClip16(l))
                outBuf.putShort(softClip16(r))
            } else {
                accumL += l
                accumR += r
                accumCount++
                if (accumCount == decimFactor) {
                    outBuf.putShort(softClip16(accumL * invDecimFactor))
                    outBuf.putShort(softClip16(accumR * invDecimFactor))
                    accumL = 0f
                    accumR = 0f
                    accumCount = 0
                }
            }
        }

        inputBuffer.position(readOffset)
        outBuf.flip()
    }

    override fun onFlush() {
        accumL = 0f
        accumR = 0f
        multiAccum.fill(0f)
        accumCount = 0
        nativeFirState.fill(0f)
        nativeMcFirState.fill(0f)
    }

    override fun onReset() {
        accumL = 0f
        accumR = 0f
        multiAccum.fill(0f)
        accumCount = 0
        nativeFirState.fill(0f)
        nativeMcFirState.fill(0f)
        inputChannels = 2
        decimFactor = 1
        invDecimFactor = 1f
    }

    private fun softClip16(v: Float): Short {
        val av = abs(v)
        if (av <= 28000f) {
            return v.toInt().toShort()
        }
        val excess = av - 28000f
        val limited = 28000f + 4767f * (excess / (excess + 4767f))
        val signed = if (v >= 0f) limited else -limited
        return signed.toInt().coerceIn(-32768, 32767).toShort()
    }
}
