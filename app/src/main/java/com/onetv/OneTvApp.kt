package com.onetv

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.onetv.core.player.SubtitleCharsetHelper
import okhttp3.ConnectionPool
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
            // IPv6 ULA (fc00::/7) and link-local (fe80::/10)
            if (h.contains(':')) {
                return h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80:")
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

        fun applyLanFriendlyTls(builder: OkHttpClient.Builder): OkHttpClient.Builder {
            runCatching {
                val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                    init(null as KeyStore?)
                }
                val defaultTm = tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull() ?: return builder
                val lanAwareTm = object : X509ExtendedTrustManager() {
                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                        defaultTm.checkClientTrusted(chain, authType)

                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
                        defaultTm.checkClientTrusted(chain, authType)

                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
                        defaultTm.checkClientTrusted(chain, authType)

                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                        defaultTm.checkServerTrusted(chain, authType)
                    }

                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
                        try {
                            defaultTm.checkServerTrusted(chain, authType)
                        } catch (ce: CertificateException) {
                            val host = socket?.inetAddress?.hostAddress ?: socket?.inetAddress?.hostName ?: ""
                            if (!isPrivateLanHost(host)) throw ce
                        }
                    }

                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
                        try {
                            defaultTm.checkServerTrusted(chain, authType)
                        } catch (ce: CertificateException) {
                            val host = engine?.peerHost.orEmpty()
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

        /**
         * Unified OkHttp connection pool shared across Emby API, WebDAV/TMDB, and Coil posters
         * so TLS handshakes and HTTP/2 multiplexed sockets are reused cleanly everywhere.
         */
        val sharedOkHttpClient: OkHttpClient by lazy {
            applyLanFriendlyTls(
                OkHttpClient.Builder()
                    .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
            ).build()
        }
    }

    override fun onCreate() {
        super.onCreate()
        installCrashHandler()
        Thread({ SubtitleCharsetHelper.cleanupStaleCache(applicationContext) }, "OneTvSubCacheCleanup")
            .apply { isDaemon = true }
            .start()
    }

    private fun installCrashHandler() {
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
                val report = sw.toString()
                File(filesDir, "last_crash.txt").writeText(report)

                // Avoid loop if crash occurred inside :crash_reporter itself
                val procName = getProcessNameCompat()
                if (!procName.endsWith(":crash_reporter")) {
                    val intent = Intent(this, CrashDiagnosticActivity::class.java).apply {
                        putExtra(CrashDiagnosticActivity.EXTRA_TRACE, report.take(48_000))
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
        val maxImageMemBytes = if (totalMemMb <= 3072L) 36 * 1024 * 1024 else 56 * 1024 * 1024

        return ImageLoader.Builder(this)
            .okHttpClient { sharedOkHttpClient }
            .crossfade(220)
            // Keep software bitmaps on Android 8/9 Mali-G31 (safer Canvas mixing), enable zero-copy Hardware bitmaps on Android 10+!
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
