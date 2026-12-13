package com.onetv.data.remote

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Keep only a fixed number of file jobs alive, preserving crawl order. */
internal suspend fun <T, R : Any> List<T>.mapBounded(
    workers: Int, transform: suspend (T) -> R
): List<R> {
    require(workers > 0)
    val cursor = AtomicInteger()
    val result = MutableList<R?>(size) { null }
    coroutineScope {
        repeat(minOf(workers, size)) {
            launch {
                while (true) {
                    ensureActive()
                    val i = cursor.getAndIncrement()
                    if (i >= size) break
                    result[i] = transform(this@mapBounded[i])
                }
            }
        }
    }
    return result.requireNoNulls()
}
