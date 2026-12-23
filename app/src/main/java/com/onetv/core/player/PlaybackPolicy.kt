package com.onetv.core.player

internal object PlaybackPolicy {
    fun nearEnd(positionMs: Long, durationMs: Long) =
        durationMs > 60_000L && positionMs >= durationMs - 15_000L

    fun nextAt(durationMs: Long, outroSeconds: Int): Long {
        val skip = outroSeconds * 1000L
        return if (durationMs > 60_000L && skip in 1 until durationMs) durationMs - skip else durationMs
    }

    fun skipOutro(position: Long, duration: Long, outroSeconds: Int, playing: Boolean,
                  scrubbing: Boolean, cancelled: Boolean, canAdvance: Boolean) =
        playing && !scrubbing && !cancelled && canAdvance && position in nextAt(duration, outroSeconds) until duration
}
