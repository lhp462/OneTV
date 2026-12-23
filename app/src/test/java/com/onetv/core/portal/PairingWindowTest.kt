package com.onetv.core.portal

import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PairingWindowTest {
    @Test fun countdownUsesSameWindowAsCredential() {
        var nanos = 0L
        val window = PairingWindow { nanos }
        assertEquals(300000L, window.remainingMs())
        nanos = TimeUnit.MILLISECONDS.toNanos(299500L)
        assertEquals(500L, window.remainingMs())
        window.revoke()
        assertEquals(0L, window.remainingMs())
    }

    @Test fun onlyTheCurrentCredentialIsAccepted() {
        val window = PairingWindow()
        assertFalse(window.accepts(null))
        assertFalse(window.accepts(""))
        assertFalse(window.accepts("wrong"))
        assertTrue(window.accepts(window.token))
    }

    @Test fun closingAndReopeningDoesNotReviveOldCredentials() {
        val old = PairingWindow()
        old.revoke()
        val next = PairingWindow()
        assertFalse(old.accepts(old.token))
        assertFalse(next.accepts(old.token))
        assertTrue(next.accepts(next.token))
    }

    @Test fun expiresExactlyFiveMinutesAfterOpening() {
        var time = 100L
        val window = PairingWindow { time }
        time += TimeUnit.MINUTES.toNanos(5) - 1
        assertTrue(window.accepts(window.token))
        time++
        assertFalse(window.accepts(window.token))
    }
}
