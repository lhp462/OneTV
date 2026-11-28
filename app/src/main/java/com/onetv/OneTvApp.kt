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
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

class OneTvApp : Application(), ImageLoaderFactory {

    companion object {
        /**
         * Unified OkHttp connection pool shared across Emby API, WebDAV/TMDB, and Coil posters
         * so TLS handshakes and HTTP/2 multiplexed sockets are reused cleanly everywhere.
         */
        val sharedOkHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }
    }

    override fun onCreate() {
        super.onCreate()
        installCrashHandler()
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
