package com.onetv.core.player

import android.os.SystemClock
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Protocol
import okhttp3.Response

internal data class StartupTimings(
    val dns: Long? = null, val connect: Long? = null, val reused: Boolean = false,
    val headers: Long? = null, val firstRead: Long? = null, val decoder: Long? = null,
    val retries: Int = 0
)

/** Observe only the first successful media response. Never retain a URL, request or address. */
internal class StartupProbe(
    private val start: Long,
    private val publish: ((StartupTimings) -> StartupTimings) -> Unit
) : EventListener.Factory {
    private val gotHeaders = AtomicBoolean()
    private val gotBytes = AtomicBoolean()
    private fun elapsed() = SystemClock.elapsedRealtime() - start

    fun onRead() {
        if (!gotBytes.get() && gotBytes.compareAndSet(false, true)) {
            val time = elapsed()
            publish { it.copy(firstRead = time) }
        }
    }

    override fun create(call: Call): EventListener {
        if (gotHeaders.get()) return EventListener.NONE
        return object : EventListener() {
            private var dnsStartMs = 0L
            private var connectStartMs = 0L
            private var dnsMs: Long? = null
            private var connectMs: Long? = null
            private var reused = false
            override fun dnsStart(call: Call, domainName: String) { dnsStartMs = elapsed() }
            override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
                dnsMs = elapsed() - dnsStartMs
            }
            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                connectStartMs = elapsed()
            }
            override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
                connectMs = elapsed() - connectStartMs
            }
            override fun connectionAcquired(call: Call, connection: Connection) { reused = connectMs == null }
            override fun responseHeadersEnd(call: Call, response: Response) {
                if (response.isSuccessful && gotHeaders.compareAndSet(false, true)) {
                    val time = elapsed()
                    publish { it.copy(dns = dnsMs, connect = connectMs, reused = reused, headers = time) }
                }
            }
        }
    }
}
