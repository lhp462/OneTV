package com.onetv.core.portal

import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class PairingWindow(private val now: () -> Long = System::nanoTime) {
    val token: String = UUID.randomUUID().toString()
    private val tokenBytes = token.toByteArray(Charsets.UTF_8)
    private val opened = now()
    private val failedAttempts = AtomicInteger(0)
    @Volatile private var revoked = false

    fun accepts(candidate: String?): Boolean {
        if (revoked) return false
        if (now() - opened >= TimeUnit.MILLISECONDS.toNanos(LIFETIME_MS)) return false
        val ok = candidate != null &&
            MessageDigest.isEqual(candidate.toByteArray(Charsets.UTF_8), tokenBytes)
        if (!ok) {
            if (failedAttempts.incrementAndGet() >= MAX_FAILED_ATTEMPTS) {
                revoked = true
            }
            return false
        }
        return true
    }

    fun remainingMs(): Long = if (revoked) 0L else
        (LIFETIME_MS - TimeUnit.NANOSECONDS.toMillis(now() - opened)).coerceAtLeast(0L)

    fun revoke() { revoked = true }

    companion object {
        const val LIFETIME_MS = 300_000L
        const val MAX_FAILED_ATTEMPTS = 10
    }
}
