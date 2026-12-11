package com.onetv.core.player

import androidx.media3.exoplayer.SeekParameters
import com.onetv.model.PlayerSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class PlaybackSessionRegressionTest {
    @Test fun stoppedSessionCannotRetryOrKeepTicking() = runBlocking {
        val work = PlaybackSessionWork(this)
        val gate = CompletableDeferred<Unit>()
        var callbacks = 0
        work.begin()
        work.prepared { gate.await(); callbacks++ }
        work.retry { gate.await(); callbacks++ }
        yield()
        work.stop()
        gate.complete(Unit)
        work.prepared { callbacks++ }
        work.retry { callbacks++ }
        yield()
        assertEquals(0, callbacks)
    }

    @Test fun nextMovieRestartsProgressWithoutChangingPipeline() = runBlocking {
        val work = PlaybackSessionWork(this)
        val seen = mutableListOf<Int>()
        repeat(2) { movie ->
            work.begin()
            work.prepared { seen.add(movie) }
            yield()
            work.stop()
        }
        assertEquals(listOf(0, 1), seen)
    }

    @Test fun visualPreferencesDoNotRecreateDecoders() {
        val defaults = PlayerSettings()
        assertEquals(defaults.pipelineKey(), defaults.copy(subtitleSizeSp = 42f, toneExposureGain = 1.5f).pipelineKey())
        assertNotEquals(defaults.pipelineKey(), defaults.copy(preferHardwareDecode = false).pipelineKey())
        assertNotEquals(defaults.pipelineKey(), defaults.copy(bufferMaxMs = 20_000).pipelineKey())
    }

    @Test fun chunkedSubtitlesCannotBypassDownloadLimit() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        fun body(length: Long) = Buffer().write(bytes).asResponseBody(null, length)
        assertNull(SubtitleCharsetHelper.readBounded(body(4), 3))
        assertNull(SubtitleCharsetHelper.readBounded(body(-1), 3))
        assertArrayEquals(bytes, SubtitleCharsetHelper.readBounded(body(-1), 4))
    }

    @Test fun fastSeekParametersAvoidDecodeOnlyStallsAndRespectDirection() {
        val dur = 2_889_979L
        assertEquals(SeekParameters.PREVIOUS_SYNC, selectFastSeekParameters(60_000L, 0L, dur))
        assertEquals(SeekParameters.PREVIOUS_SYNC, selectFastSeekParameters(60_000L, 500L, dur))
        assertEquals(SeekParameters.NEXT_SYNC, selectFastSeekParameters(60_000L, 70_000L, dur))
        assertEquals(SeekParameters.PREVIOUS_SYNC, selectFastSeekParameters(60_000L, 50_000L, dur))
        assertEquals(SeekParameters.PREVIOUS_SYNC, selectFastSeekParameters(60_000L, 60_000L, dur))
        assertEquals(SeekParameters.CLOSEST_SYNC, selectFastSeekParameters(5_000L, 1_184_631L, dur))
        assertEquals(SeekParameters.CLOSEST_SYNC, selectFastSeekParameters(1_184_631L, 300_000L, dur))
        assertEquals(SeekParameters.PREVIOUS_SYNC, selectFastSeekParameters(2_870_000L, 2_885_000L, dur))
    }
}
