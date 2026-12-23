package com.onetv.core.player

import org.junit.Assert.*
import org.junit.Test

class PlaybackPolicyTest {
    @Test fun customOutroRequiresActivePlaybackAndEligibleNextEpisode() {
        fun skip(playing: Boolean = true, scrubbing: Boolean = false, cancelled: Boolean = false,
                 canAdvance: Boolean = true) =
            PlaybackPolicy.skipOutro(110000, 120000, 10, playing, scrubbing, cancelled, canAdvance)
        assertTrue(skip())
        assertFalse(skip(playing = false))
        assertFalse(skip(scrubbing = true))
        assertFalse(skip(cancelled = true))
        assertFalse(skip(canAdvance = false))
    }

    @Test fun invalidOutroFallsBackToNaturalEnd() {
        for (seconds in listOf(0, -1, 120, 300)) assertEquals(120000L, PlaybackPolicy.nextAt(120000, seconds))
        assertEquals(100000L, PlaybackPolicy.nextAt(120000, 20))
        assertEquals(30000L, PlaybackPolicy.nextAt(30000, 10))
    }

    @Test fun nearEndThresholdMatchesResume() {
        assertTrue(PlaybackPolicy.nearEnd(105000, 120000))
        assertFalse(PlaybackPolicy.nearEnd(104999, 120000))
        assertFalse(PlaybackPolicy.nearEnd(20000, 30000))
    }
}
