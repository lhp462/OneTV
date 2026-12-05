package com.onetv.core.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Owned by the player main thread; retries and progress never outlive their media. */
internal class PlaybackSessionWork(private val scope: CoroutineScope) {
    private var active = false
    private var ticker: Job? = null
    private var retry: Job? = null

    fun begin() { stop(); active = true }

    fun prepared(tick: suspend CoroutineScope.() -> Unit) {
        ticker?.cancel()
        if (active) ticker = scope.launch(block = tick)
    }

    fun retry(block: suspend CoroutineScope.() -> Unit) {
        cancelRetry()
        if (active) retry = scope.launch(block = block)
    }

    fun cancelRetry() { retry?.cancel(); retry = null }

    fun stop() {
        active = false
        ticker?.cancel()
        ticker = null
        cancelRetry()
    }
}
