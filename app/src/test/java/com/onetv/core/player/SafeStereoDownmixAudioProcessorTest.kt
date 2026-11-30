package com.onetv.core.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SafeStereoDownmixAudioProcessorTest {

    @Test
    fun nativeStereo48kPassesThroughInactive() {
        val processor = SafeStereoDownmixAudioProcessor()
        val outFmt = processor.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        assertEquals(AudioFormat.NOT_SET, outFmt)
        assertFalse(processor.isActive)
    }

    @Test
    fun downmix51ToStereoPreservesDialogueAndPreventsClipping() {
        val processor = SafeStereoDownmixAudioProcessor()
        val outFmt = processor.configure(AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT))
        assertEquals(48_000, outFmt.sampleRate)
        assertEquals(2, outFmt.channelCount)
        assertEquals(C.ENCODING_PCM_16BIT, outFmt.encoding)
        assertTrue(processor.isActive)
        processor.flush()

        // Frame 0: pure center dialogue (10000), Frame 1: extreme all-channel peak (32000)
        val input = ByteBuffer.allocateDirect(2 * 6 * 2).order(ByteOrder.LITTLE_ENDIAN)
        // Frame 0: FL=0, FR=0, FC=10000, LFE=0, BL=0, BR=0
        input.putShort(0).putShort(0).putShort(10000).putShort(0).putShort(0).putShort(0)
        // Frame 1: all 32000
        repeat(6) { input.putShort(32000) }
        input.flip()

        processor.queueInput(input)
        val out = processor.output
        assertEquals(2 * 2 * 2, out.remaining())

        val l0 = out.short
        val r0 = out.short
        assertEquals(4500, l0.toInt())
        assertEquals(4500, r0.toInt())

        val l1 = out.short
        val r1 = out.short
        assertTrue("Soft-clipped peak must stay positive and high without wraparound: $l1", l1 in 29000..32767)
        assertEquals(l1, r1)
    }

    @Test
    fun downmix71AndDecimate192kTo48kStereo() {
        val processor = SafeStereoDownmixAudioProcessor()
        val outFmt = processor.configure(AudioFormat(192_000, 8, C.ENCODING_PCM_16BIT))
        assertEquals(48_000, outFmt.sampleRate)
        assertEquals(2, outFmt.channelCount)
        assertEquals(C.ENCODING_PCM_16BIT, outFmt.encoding)
        processor.flush()

        // 8 input frames at 192kHz -> exactly 2 output frames at 48kHz
        val input = ByteBuffer.allocateDirect(8 * 8 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(8) {
            // FL=10000, FR=0, FC=0, LFE=0, BL=0, BR=0, SL=0, SR=0
            input.putShort(10000).putShort(0).putShort(0).putShort(0)
                .putShort(0).putShort(0).putShort(0).putShort(0)
        }
        input.flip()

        processor.queueInput(input)
        val out = processor.output
        assertEquals(2 * 4, out.remaining())
        val l0 = out.short
        val r0 = out.short
        assertEquals(5200, l0.toInt())
        assertEquals(0, r0.toInt())
    }

    @Test
    fun upmixMonoToStereo() {
        val processor = SafeStereoDownmixAudioProcessor()
        val outFmt = processor.configure(AudioFormat(44_100, 1, C.ENCODING_PCM_16BIT))
        assertEquals(44_100, outFmt.sampleRate)
        assertEquals(2, outFmt.channelCount)
        processor.flush()

        val input = ByteBuffer.allocateDirect(2).order(ByteOrder.LITTLE_ENDIAN)
        input.putShort(12345).flip()
        processor.queueInput(input)
        val out = processor.output
        assertEquals(4, out.remaining())
        assertEquals(12345, out.short.toInt())
        assertEquals(12345, out.short.toInt())
    }

    @Test
    fun multichannelModePreserves51AndClamps96kTo48k() {
        val processor = SafeStereoDownmixAudioProcessor(preserveMultichannel = true)
        // 48kHz 5.1 passes through untouched
        assertEquals(AudioFormat.NOT_SET, processor.configure(AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT)))

        // 96kHz 5.1 is clamped cleanly to 48kHz while keeping all 6 channels intact
        val outFmt = processor.configure(AudioFormat(96_000, 6, C.ENCODING_PCM_16BIT))
        assertEquals(48_000, outFmt.sampleRate)
        assertEquals(6, outFmt.channelCount)
        assertEquals(C.ENCODING_PCM_16BIT, outFmt.encoding)
        processor.flush()

        val input = ByteBuffer.allocateDirect(2 * 6 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(2) {
            input.putShort(1000).putShort(2000).putShort(3000)
                .putShort(4000).putShort(5000).putShort(6000)
        }
        input.flip()

        processor.queueInput(input)
        val out = processor.output
        assertEquals(6 * 2, out.remaining())
        assertEquals(1000, out.short.toInt())
        assertEquals(2000, out.short.toInt())
        assertEquals(3000, out.short.toInt())
        assertEquals(4000, out.short.toInt())
        assertEquals(5000, out.short.toInt())
        assertEquals(6000, out.short.toInt())
    }
}
