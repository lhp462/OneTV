package com.onetv

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.os.Build
import coil.Coil
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.onetv.core.network.NetworkSecurityUtils
import com.onetv.core.player.SubtitleCharsetHelper
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import kotlin.system.exitProcess

class OneTvApp : Application(), ImageLoaderFactory {

    companion object {
        /**
         * Non-blocking check for private home LAN hosts (RFC1918 / loopback / link-local / CGNAT / .local / .lan).
         * Never triggers synchronous DNS lookups on public hostnames during TLS handshake verification.
         */
        fun isPrivateLanHost(host: String): Boolean {
            val h = host.trim().lowercase().removeSurrounding("[", "]")
            if (h.isEmpty()) return false
            if (h == "localhost" ||
                h == "::1" ||
                h.endsWith(".local") ||
                h.endsWith(".lan") ||
                h.endsWith(".home") ||
                h.endsWith(".home.arpa") ||
                h.endsWith(".internal") ||
                h.endsWith(".localdomain")
            ) {
                return true
            }
            // Bare single-label LAN hostname (e.g., "nas", "emby-server") without TLD
            if (!h.contains('.') && !h.contains(':')) {
                return true
            }
            // Strict IPv6 ULA (fc00::/7 -> fc00..fdff) and link-local (fe80::/10 -> fe80..febf)
            if (h.contains(':')) {
                val firstGroup = h.substringBefore(':')
                if (firstGroup.length == 4) {
                    val v = firstGroup.toIntOrNull(16) ?: return false
                    return (v and 0xFE00) == 0xFC00 || (v and 0xFFC0) == 0xFE80
                }
                return false
            }
            // Strict numeric IPv4 parsing (no DNS!)
            val parts = h.split('.')
            if (parts.size == 4) {
                val o0 = parts[0].toIntOrNull() ?: return false
                val o1 = parts[1].toIntOrNull() ?: return false
                val o2 = parts[2].toIntOrNull() ?: return false
                val o3 = parts[3].toIntOrNull() ?: return false
                if (o0 !in 0..255 || o1 !in 0..255 || o2 !in 0..255 || o3 !in 0..255) return false
                return o0 == 10 ||
                    o0 == 127 ||
                    (o0 == 192 && o1 == 168) ||
                    (o0 == 172 && o1 in 16..31) ||
                    (o0 == 169 && o1 == 254) ||
                    (o0 == 100 && o1 in 64..127)
            }
            return false
        }

        /**
         * Allows self-signed TLS certificates strictly when the REQUESTED peer hostname (SNI / peerHost)
         * is a private LAN host — NEVER trusting a public domain merely because rogue LAN DNS
         * resolved it to a private IP address!
         */
        fun applyLanFriendlyTls(builder: OkHttpClient.Builder): OkHttpClient.Builder {
            runCatching {
                val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                    init(null as KeyStore?)
                }
                val defaultTm = tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull() ?: return builder
                val extendedDefaultTm = defaultTm as? X509ExtendedTrustManager
                val lanAwareTm = object : X509ExtendedTrustManager() {
                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                        defaultTm.checkClientTrusted(chain, authType)

                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
                        if (extendedDefaultTm != null) extendedDefaultTm.checkClientTrusted(chain, authType, socket)
                        else defaultTm.checkClientTrusted(chain, authType)

                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
                        if (extendedDefaultTm != null) extendedDefaultTm.checkClientTrusted(chain, authType, engine)
                        else defaultTm.checkClientTrusted(chain, authType)

                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                        defaultTm.checkServerTrusted(chain, authType)
                    }

                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
                        try {
                            // CRITICAL: Must delegate to 3-arg X509ExtendedTrustManager so Android's
                            // RootTrustManager receives hostname context whenever <domain-config> is present!
                            if (extendedDefaultTm != null) {
                                extendedDefaultTm.checkServerTrusted(chain, authType, socket)
                            } else {
                                defaultTm.checkServerTrusted(chain, authType)
                            }
                        } catch (ce: CertificateException) {
                            // Inspect requested peer hostname from TLS handshake, NEVER resolved IP!
                            val sslPeerHost = (socket as? SSLSocket)?.handshakeSession?.peerHost
                                ?.takeIf { it.isNotBlank() }
                                ?: (socket as? SSLSocket)?.session?.peerHost?.takeIf { it.isNotBlank() }
                                ?: ""
                            if (!isPrivateLanHost(sslPeerHost)) throw ce
                        }
                    }

                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
                        try {
                            if (extendedDefaultTm != null) {
                                extendedDefaultTm.checkServerTrusted(chain, authType, engine)
                            } else {
                                defaultTm.checkServerTrusted(chain, authType)
                            }
                        } catch (ce: CertificateException) {
                            val host = engine?.handshakeSession?.peerHost?.takeIf { it.isNotBlank() }
                                ?: engine?.peerHost.orEmpty()
                            if (!isPrivateLanHost(host)) throw ce
                        }
                    }

                    override fun getAcceptedIssuers(): Array<X509Certificate> = defaultTm.acceptedIssuers
                }
                val sslCtx = SSLContext.getInstance("TLS").apply {
                    init(null, arrayOf(lanAwareTm), null)
                }
                val defaultVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
                builder.sslSocketFactory(sslCtx.socketFactory, lanAwareTm)
                builder.hostnameVerifier(HostnameVerifier { hostname, session ->
                    defaultVerifier.verify(hostname, session) || isPrivateLanHost(hostname)
                })
            }
            return builder
        }

        private val sharedConnectionPool: ConnectionPool by lazy {
            ConnectionPool(16, 5, TimeUnit.MINUTES)
        }

        /**
         * API & media streaming OkHttpClient with dedicated high-concurrency Dispatcher (`maxRequestsPerHost = 12`)
         * so Coil poster downloads NEVER head-of-line block interactive Emby/Jellyfin API calls.
         */
        val sharedOkHttpClient: OkHttpClient by lazy {
            val apiDispatcher = Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 12
            }
            applyLanFriendlyTls(
                OkHttpClient.Builder()
                    .connectionPool(sharedConnectionPool)
                    .dispatcher(apiDispatcher)
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
            ).build()
        }

        /**
         * Dedicated Coil image client sharing the TCP/TLS connection pool but isolated on its own Dispatcher.
         */
        val coilOkHttpClient: OkHttpClient by lazy {
            val imgDispatcher = Dispatcher().apply {
                maxRequests = 24
                maxRequestsPerHost = 6
            }
            sharedOkHttpClient.newBuilder()
                .dispatcher(imgDispatcher)
                .build()
        }

        /**
         * Strict public-internet HTTPS client (system CAs only, no LAN self-signed bypass, no HTTPS->HTTP downgrade)
         * for GitHub Releases OTA updates and TMDB API metadata.
         */
        val strictPublicOkHttpClient: OkHttpClient by lazy {
            val publicDispatcher = Dispatcher().apply {
                maxRequests = 16
                maxRequestsPerHost = 6
            }
            OkHttpClient.Builder()
                .dispatcher(publicDispatcher)
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(false)
                .build()
        }

        fun prepareImageCacheForPlayback(context: Context) {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            manager?.getMemoryInfo(info)
            val heap = Runtime.getRuntime()
            val headroom = heap.maxMemory() - (heap.totalMemory() - heap.freeMemory())
            if (manager == null || manager.isLowRamDevice || info.lowMemory || info.totalMem <= 3072L * 1024 * 1024 ||
                headroom < 96L * 1024 * 1024 || info.availMem < 2 * info.threshold) {
                trimImageMemoryCache(context)
            }
        }

        fun trimImageMemoryCache(context: Context) {
            runCatching {
                Coil.imageLoader(context).memoryCache?.clear()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val procName = getProcessNameCompat()
        installCrashHandler(procName)
        if (!procName.endsWith(":crash_reporter")) {
            Thread({ SubtitleCharsetHelper.cleanupStaleCache(applicationContext) }, "OneTvSubCacheCleanup")
                .apply { isDaemon = true }
                .start()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            trimImageMemoryCache(this)
        }
    }

    private fun installCrashHandler(procName: String) {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                PrintWriter(sw).use { pw ->
                    pw.println("App: OneTV v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
                    pw.println("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE} / ${Build.BOARD} / ${Build.HARDWARE})")
                    pw.println("Android SDK: ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE}) | ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
                    pw.println("Thread: ${thread.name}")
                    pw.println("----------------------------------------")
                    throwable.printStackTrace(pw)
                }
                val sanitized = NetworkSecurityUtils.sanitizeSensitiveText(sw.toString())
                File(filesDir, "last_crash.txt").writeText(sanitized)

                if (!procName.endsWith(":crash_reporter")) {
                    val intent = Intent(this, CrashDiagnosticActivity::class.java).apply {
                        // Pass only a tiny 4 KB preview via Binder to avoid secondary OOM; CrashDiagnosticActivity reads full file.
                        putExtra(CrashDiagnosticActivity.EXTRA_TRACE, sanitized.take(4_096))
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    }
                    startActivity(intent)
                    Thread.sleep(250L)
                    android.os.Process.killProcess(android.os.Process.myPid())
                    exitProcess(10)
                }
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun getProcessNameCompat(): String = runCatching {
        File("/proc/self/cmdline").readText().trim { it <= ' ' || it == '\u0000' }
    }.getOrDefault("")

    override fun newImageLoader(): ImageLoader {
        val totalMemMb = runCatching {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            mi.totalMem / (1024L * 1024L)
        }.getOrDefault(2048L)
        // Strict hard byte cap on GPU/RAM bitmap cache so largeHeap=true never lets Coil hoard 120MB+
        // of GL mtrack textures while 4K HEVC hardware decoders need unified memory on 2GB TV boxes.
        val maxImageMemBytes = if (totalMemMb <= 3072L) 32 * 1024 * 1024 else 52 * 1024 * 1024

        return ImageLoader.Builder(this)
            .okHttpClient { coilOkHttpClient }
            // Emby/Jellyfin reverse proxies frequently omit Cache-Control headers; honor local disk cache!
            .respectCacheHeaders(false)
            // Keep software bitmaps on Android 8/9 Mali-G31, enable zero-copy Hardware bitmaps on Android 10+
            .allowHardware(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizeBytes(maxImageMemBytes)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "onetv_poster_cache"))
                    .maxSizeBytes(96L * 1024L * 1024L)
                    .build()
            }
            .build()
    }
}
